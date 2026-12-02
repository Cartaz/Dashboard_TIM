//! MyTIM synchronization workflow: saved token, then silent browser refresh, then interactive login.

use dashboard_tim_core::constants::TimDefaults;
use dashboard_tim_core::models::{DashboardError, SavedSession, SyncResult};
use dashboard_tim_core::tim_payload::detect_renewal_day;
use jiff::Zoned;
use tokio_util::sync::CancellationToken;
use tracing::{info, warn};

use crate::paths::AppPaths;
use crate::session::{load_saved_session, save_session};
use crate::storage::UsageStorage;
use crate::tim_api::TimApiClient;
use crate::tim_auth::TimBrowserAuth;

/// What to synchronize. The sync never writes the user settings: the caller applies the result.
#[derive(Debug, Clone)]
pub struct SyncRequest {
    /// Preferred line; empty or unknown falls back to the account's active line.
    pub msisdn: String,
    pub full_history: bool,
    /// Skip the saved session and go straight to the browser login.
    pub force_login: bool,
}

pub async fn run_sync<F>(
    paths: &AppPaths,
    storage: &UsageStorage,
    request: &SyncRequest,
    cancel: &CancellationToken,
    mut on_progress: F,
) -> Result<SyncResult, DashboardError>
where
    F: FnMut(&str),
{
    let auth = TimBrowserAuth::new(paths.browser_profile_dir(), paths.session_file());
    let saved = load_saved_session(&paths.session_file());
    let mut rejected_token = None;

    if request.force_login {
        // Reconnecting with the same token would only repeat the failure that led here.
        rejected_token = saved.has_token().then_some(saved.auth_token);
        on_progress("Apro il browser su MyTIM per l'accesso…");
    } else {
        if saved.has_token() {
            on_progress("Connessione rapida alle API MyTIM…");
            let client = TimApiClient::new(&saved.auth_token)?;
            match sync_with_client(paths, storage, request, &client, cancel, &mut on_progress).await
            {
                Err(DashboardError::Auth(_)) => {
                    info!("Token salvato scaduto, provo rinnovo silenzioso");
                    rejected_token = Some(saved.auth_token);
                }
                done => return done,
            }
        }

        on_progress("Rinnovo sessione MyTIM in corso…");
        let refreshed = auth
            .try_silent_refresh(
                TimDefaults::SILENT_REFRESH_TIMEOUT_SECONDS,
                rejected_token.as_deref(),
                cancel,
            )
            .await?;
        if let Some(session) = refreshed {
            let client = TimApiClient::new(&session.auth_token)?;
            match sync_with_client(paths, storage, request, &client, cancel, &mut on_progress).await
            {
                Err(DashboardError::Auth(_)) => {
                    info!("Token rinnovato non accettato, richiesto accesso interattivo");
                    rejected_token = Some(session.auth_token);
                }
                done => return done,
            }
        }
        on_progress("Sessione scaduta: apro MyTIM per accedere…");
    }

    let session = auth
        .interactive_login(
            TimDefaults::LOGIN_TIMEOUT_SECONDS,
            rejected_token.as_deref(),
            cancel,
        )
        .await?;
    let client = TimApiClient::new(&session.auth_token)?;
    sync_with_client(paths, storage, request, &client, cancel, &mut on_progress).await
}

pub async fn sync_with_client<F>(
    paths: &AppPaths,
    storage: &UsageStorage,
    request: &SyncRequest,
    client: &TimApiClient,
    cancel: &CancellationToken,
    mut on_progress: F,
) -> Result<SyncResult, DashboardError>
where
    F: FnMut(&str),
{
    on_progress("Lettura linea attiva da MyTIM…");
    let lines = client.get_sim_lines(cancel).await?;
    let Some(default_line) = lines.iter().find(|l| l.active).or(lines.first()) else {
        return Err(DashboardError::Api(
            "Nessuna linea mobile attiva trovata sull'account MyTIM.".to_string(),
        ));
    };
    storage.upsert_sim_lines(&lines)?;

    let line_replaced = !lines.iter().any(|l| l.msisdn == request.msisdn);
    let msisdn = if line_replaced {
        default_line.msisdn.clone()
    } else {
        request.msisdn.clone()
    };

    save_session(
        &SavedSession {
            auth_token: client.auth_token().to_string(),
            msisdn: msisdn.clone(),
            updated_at: Zoned::now().strftime("%Y-%m-%dT%H:%M:%S").to_string(),
        },
        &paths.session_file(),
    )?;

    let has_existing = storage.count_movements(&msisdn)? > 0;
    // The quick profile only covers the latest weeks: older gaps need the history ones.
    let this_month = Zoned::now().strftime("%m/%Y").to_string();
    let synced_this_month = storage.last_sync(&msisdn)?.get(3..10) == Some(this_month.as_str());
    let profiles: &[&str] = if request.full_history || !has_existing || !synced_this_month {
        TimDefaults::DEFAULT_PROFILES
    } else {
        TimDefaults::QUICK_PROFILES
    };

    let mut events_fetched = 0usize;
    let mut skipped = 0usize;
    let mut warnings = Vec::new();

    // Oldest first, so an interrupted sync leaves no hole behind the newest stored day.
    for (idx, prof) in profiles.iter().rev().enumerate() {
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
        match client.get_data_movements(&msisdn, prof, cancel).await {
            Ok(parsed) => {
                storage.upsert_movements(&parsed.movements)?;
                events_fetched += parsed.movements.len();
                skipped += parsed.skipped;
                if parsed.missing > 0 {
                    warn!("Profilo {prof}: {} movimenti non ricevuti", parsed.missing);
                    warnings.push(format!(
                        "{label}: {} movimenti annunciati da TIM non ricevuti.",
                        parsed.missing
                    ));
                }
            }
            // A young line has no older months; the current profile must always answer.
            Err(DashboardError::Unavailable(msg)) if *prof != "PROF16" => {
                warn!("Profilo {prof} non disponibile: {msg}");
            }
            Err(other) => return Err(other),
        }
    }
    if skipped > 0 {
        warn!("{skipped} movimenti con data o volume non riconosciuti");
        warnings.push(format!("{skipped} movimenti non riconosciuti, esclusi."));
    }

    on_progress("Rilevamento data rinnovo offerta…");
    for prof in ["PROF16", "PROF17"] {
        match client.get_renewals(&msisdn, prof, cancel).await {
            Ok(renewals) => storage.upsert_renewals(&renewals)?,
            Err(DashboardError::Api(msg)) => warn!("Rinnovi {prof} non scaricati: {msg}"),
            Err(other) => return Err(other),
        }
    }
    let renewal = detect_renewal_day(&storage.renewals(&msisdn)?);

    storage.set_last_sync(
        &msisdn,
        &Zoned::now().strftime("%d/%m/%Y %H:%M").to_string(),
    )?;
    info!("Sincronizzazione completata: {events_fetched} movimenti");

    Ok(SyncResult {
        msisdn,
        line_replaced,
        events_fetched,
        renewal,
        warnings,
    })
}
