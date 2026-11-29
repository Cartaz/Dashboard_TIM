//! High-level MyTIM synchronization workflow (HTTP direct -> silent CDP refresh -> interactive login).

use dashboard_tim_core::constants::TimDefaults;
use dashboard_tim_core::date_ranges::parse_iso_date;
use dashboard_tim_core::models::{AppSettings, DashboardError, SavedSession, SyncResult};
use jiff::Zoned;
use tokio_util::sync::CancellationToken;
use tracing::info;

use crate::paths::AppPaths;
use crate::session::{load_saved_session, save_session};
use crate::settings::save_settings;
use crate::storage::UsageStorage;
use crate::tim_api::TimApiClient;
use crate::tim_auth::TimBrowserAuth;

pub struct SyncOutcome {
    pub result: SyncResult,
    pub updated_settings: AppSettings,
}

pub async fn run_login_and_sync<F>(
    paths: &AppPaths,
    storage: &UsageStorage,
    settings: AppSettings,
    full_history: bool,
    cancel: &CancellationToken,
    mut on_progress: F,
) -> Result<SyncOutcome, DashboardError>
where
    F: FnMut(&str),
{
    let auth = TimBrowserAuth::new(paths.browser_profile_dir(), paths.session_file());
    on_progress("Apro il browser su MyTIM per l'accesso…");
    let session = auth
        .interactive_login(TimDefaults::LOGIN_TIMEOUT_SECONDS, cancel)
        .await?;
    sync_with_token(
        paths,
        storage,
        settings,
        &session.auth_token,
        full_history,
        cancel,
        on_progress,
    )
    .await
}

pub async fn run_sync<F>(
    paths: &AppPaths,
    storage: &UsageStorage,
    settings: AppSettings,
    full_history: bool,
    allow_interactive: bool,
    cancel: &CancellationToken,
    mut on_progress: F,
) -> Result<SyncOutcome, DashboardError>
where
    F: FnMut(&str),
{
    let saved = load_saved_session(&paths.session_file());
    if saved.has_token() {
        on_progress("Connessione rapida alle API MyTIM…");
        match sync_with_token(
            paths,
            storage,
            settings.clone(),
            &saved.auth_token,
            full_history,
            cancel,
            &mut on_progress,
        )
        .await
        {
            Ok(outcome) => return Ok(outcome),
            Err(DashboardError::Auth(_)) => {
                info!("Token salvato scaduto, provo rinnovo silenzioso");
            }
            Err(other) => return Err(other),
        }
    }

    let auth = TimBrowserAuth::new(paths.browser_profile_dir(), paths.session_file());
    on_progress("Rinnovo sessione MyTIM in corso…");
    if let Some(refreshed) = auth
        .try_silent_refresh(TimDefaults::SILENT_REFRESH_TIMEOUT_SECONDS, cancel)
        .await
        && refreshed.has_token()
    {
        match sync_with_token(
            paths,
            storage,
            settings.clone(),
            &refreshed.auth_token,
            full_history,
            cancel,
            &mut on_progress,
        )
        .await
        {
            Ok(outcome) => return Ok(outcome),
            Err(DashboardError::Auth(_)) => {
                info!("Token rinnovato non accettato, richiesto accesso interattivo");
            }
            Err(other) => return Err(other),
        }
    }

    if !allow_interactive {
        return Err(DashboardError::Auth(
            "Sessione MyTIM scaduta. Clicca «Accedi a MyTIM» per riconnetterti.".to_string(),
        ));
    }

    on_progress("Sessione scaduta: apro MyTIM per accedere…");
    let session = auth
        .interactive_login(TimDefaults::LOGIN_TIMEOUT_SECONDS, cancel)
        .await?;
    sync_with_token(
        paths,
        storage,
        settings,
        &session.auth_token,
        full_history,
        cancel,
        on_progress,
    )
    .await
}

pub async fn sync_with_token<F>(
    paths: &AppPaths,
    storage: &UsageStorage,
    mut settings: AppSettings,
    auth_token: &str,
    full_history: bool,
    cancel: &CancellationToken,
    mut on_progress: F,
) -> Result<SyncOutcome, DashboardError>
where
    F: FnMut(&str),
{
    let client = TimApiClient::new(auth_token)?;
    on_progress("Lettura linea attiva da MyTIM…");
    let lines = client.get_sim_lines(cancel).await?;
    if lines.is_empty() {
        return Err(DashboardError::Auth(
            "Nessuna linea mobile attiva trovata sull'account MyTIM.".to_string(),
        ));
    }
    storage.upsert_sim_lines(&lines)?;

    let mut msisdn = settings.active_msisdn.clone();
    let known = lines.iter().any(|l| l.msisdn == msisdn);
    if msisdn.is_empty() || !known {
        let active_line = lines.iter().find(|l| l.active).unwrap_or(&lines[0]);
        msisdn = active_line.msisdn.clone();
        settings.active_msisdn = msisdn.clone();
        save_settings(&settings, &paths.settings_file())?;
    }

    save_session(
        &SavedSession {
            auth_token: auth_token.to_string(),
            msisdn: msisdn.clone(),
            updated_at: Zoned::now().strftime("%Y-%m-%dT%H:%M:%S").to_string(),
        },
        &paths.session_file(),
    )?;

    let has_existing = storage.count_movements(Some(&msisdn))? > 0;
    let profiles: &[&str] = if full_history || !has_existing {
        TimDefaults::DEFAULT_PROFILES
    } else {
        TimDefaults::QUICK_PROFILES
    };

    let mut total_fetched = 0usize;
    let mut total_stored = 0usize;
    let mut synced_profiles = Vec::new();

    for (idx, prof) in profiles.iter().enumerate() {
        let label = match *prof {
            "PROF16" => "Ultimi 30 giorni",
            "PROF17" => "Mese precedente",
            "PROF18" => "Due mesi fa",
            other => other,
        };
        on_progress(&format!(
            "Scarico consumi ({}/{}): {label}…",
            idx + 1,
            profiles.len()
        ));
        let aggr = client.get_aggregate_summary(&msisdn, prof, cancel).await?;
        let movements = client
            .get_data_movements(&msisdn, prof, Some(&aggr), cancel)
            .await?;
        total_fetched += movements.len();
        if !movements.is_empty() {
            total_stored += storage.upsert_movements(&movements)?;
            synced_profiles.push((*prof).to_string());
        }
    }

    on_progress("Rilevamento data rinnovo offerta…");
    let mut detected_renewal_day: Option<u8> = None;
    let mut last_renewal_desc = String::new();
    let mut renewals = client.get_renewals(&msisdn, "PROF16", cancel).await?;
    if renewals.is_empty() {
        renewals = client.get_renewals(&msisdn, "PROF17", cancel).await?;
    }
    if !renewals.is_empty() {
        storage.upsert_renewals(&renewals)?;
        if let Some(latest) = storage.latest_renewal(&msisdn)? {
            if let Some(d) = parse_iso_date(&latest.event_date) {
                detected_renewal_day = Some(d.day() as u8);
            }
            last_renewal_desc = latest.description;
            if let Some(day) = detected_renewal_day
                && settings.auto_detect_renewal_day
                && day != settings.renewal_day
            {
                settings.renewal_day = day;
                save_settings(&settings, &paths.settings_file())?;
            }
        }
    }

    let synced_at = Zoned::now().strftime("%d/%m/%Y %H:%M").to_string();
    storage.set_metadata("last_sync_at", &synced_at)?;

    Ok(SyncOutcome {
        result: SyncResult {
            msisdn,
            profiles_synced: synced_profiles,
            events_fetched: total_fetched,
            events_stored: total_stored,
            detected_renewal_day,
            last_renewal_desc,
            synced_at,
        },
        updated_settings: settings.normalized(),
    })
}
