//! Application state and update logic. The `view` modules only read this state.

mod days;
mod header;
mod period;
mod settings;
#[cfg(test)]
mod tests;
mod view;

use std::time::{Duration, Instant};

use dashboard_tim_core::constants::{AppMeta, TimDefaults, UIConstraints};
use dashboard_tim_core::date_ranges::{
    billing_cycle_for_date, calendar_month_range, days_inclusive, format_date_iso, format_date_it,
    last_n_days, parse_iso_date, parse_user_date,
};
use dashboard_tim_core::models::{
    AppSettings, ChartPoint, DailyRowItem, DashboardError, PeriodPhase, PeriodSummary, PresetMode,
    RenewalDetection, SimLine, SortMode, SyncResult,
};
use dashboard_tim_core::summary::{
    build_chart_points, build_daily_row_items, build_period_summary_from_map,
};
use dashboard_tim_core::volume_parser::format_msisdn;
use dashboard_tim_infra::paths::{AppPaths, FileLock};
use dashboard_tim_infra::session::{clear_saved_session, load_saved_session};
use dashboard_tim_infra::settings::save_settings;
use dashboard_tim_infra::storage::UsageStorage;
use dashboard_tim_infra::sync_service::{SyncRequest, run_sync};
use iced::keyboard::{self, Key, Modifiers};
use iced::widget::svg;
use iced::{Size, Subscription, Task, window};
use jiff::Zoned;
use jiff::civil::Date;
use tokio_util::sync::CancellationToken;
use tracing::{error, info, warn};

const CONFIRM_DELAY: Duration = Duration::from_millis(600);

pub const APP_ICON_SVG: &[u8] = include_bytes!("../../../../assets/icons/dashboard-tim.svg");

const ICON_PREV_SVG: &[u8] = br##"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 16 16"><polygon points="10.5,3.5 4.5,8 10.5,12.5" fill="#878787"/></svg>"##;
const ICON_NEXT_SVG: &[u8] = br##"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 16 16"><polygon points="5.5,3.5 11.5,8 5.5,12.5" fill="#878787"/></svg>"##;
const ICON_REFRESH_SVG: &[u8] = br##"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 16 16" fill="none" stroke="#878787" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round"><path d="M12.8 8a4.8 4.8 0 1 1-1.4-3.4"/><polyline points="12.8,2.8 12.8,5.8 9.8,5.8"/></svg>"##;
const ICON_GEAR_SVG: &[u8] = br##"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" fill="none" stroke="#ff6600" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="3.2"/><path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09a1.65 1.65 0 0 0-1-1.51 1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09a1.65 1.65 0 0 0 1.51-1 1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33h.08a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82v.08a1.65 1.65 0 0 0 1.51 1H21a2 2 0 1 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z"/></svg>"##;

#[derive(Debug, Clone)]
pub enum Message {
    // Navigation & presets
    SelectPreset(PresetMode, i32),
    StepCycle(i32),
    FromDateChanged(String),
    ToDateChanged(String),
    ApplyCustomRange,

    // Table & chart controls
    SetSortMode(SortMode),
    ToggleHideZeroDays,
    SelectDay(String),

    // Actions
    SyncNow,
    LoginAndSync,
    CancelSync,
    ExportCsv,

    // Sync lifecycle (driven by async worker)
    SyncProgress(String),
    SyncCompleted(Result<SyncResult, DashboardError>),

    // Settings modal
    OpenSettings,
    CloseSettings,
    DraftLimitChanged(String),
    DraftRenewalChanged(String),
    ToggleDraftAutoRenewal,
    ToggleDraftSyncHistory,
    AdjustDraftFontScale(f64),
    ResetDraftFontScale,
    SelectSimLine(String),
    SaveSettingsModal,
    ReconnectFromSettings,
    DisconnectAccount,
    ClearArchive,

    // Toast
    DismissToast(u64),

    // Shortcuts
    ShortcutEscape,
    ShortcutToggleSettings,
    ShortcutSync,
    ShortcutExport,

    // Window & system lifecycle
    WindowResized(Size),
    GeometrySettleTick(u64),
    CloseRequested,
    SignalQuit,
    QuitApp,
    NoOp,
}

#[derive(Debug, Clone)]
struct ToastState {
    id: u64,
    title: String,
    message: String,
    error: bool,
}

#[derive(Debug, Clone)]
struct SettingsDraft {
    limit_text: String,
    renewal_text: String,
    auto_detect_renewal: bool,
    sync_history_months: bool,
    font_scale: f64,
    active_msisdn: String,
}

impl SettingsDraft {
    fn from_settings(settings: &AppSettings) -> Self {
        Self {
            limit_text: format_limit_for_input(settings.monthly_limit_gb),
            renewal_text: settings.renewal_day.to_string(),
            auto_detect_renewal: settings.auto_detect_renewal_day,
            sync_history_months: settings.sync_history_months,
            font_scale: settings.font_scale,
            active_msisdn: settings.active_msisdn.clone(),
        }
    }
}

pub struct DashboardTimApp {
    paths: AppPaths,
    storage: UsageStorage,
    settings: AppSettings,
    _instance_lock: FileLock,

    // Data loaded from storage
    msisdn: String,
    storage_error: Option<String>,
    has_session: bool,
    sim_lines: Vec<SimLine>,
    has_data: bool,
    total_movements_count: u64,
    data_bounds: (Option<Date>, Option<Date>),
    last_sync_at: String,
    last_renewal_label: String,

    // Current view state
    preset_mode: PresetMode,
    cycle_offset: i32,
    start_date: Date,
    end_date: Date,
    from_date_input: String,
    to_date_input: String,
    sort_mode: SortMode,
    hide_zero_days: bool,
    selected_day_iso: String,

    // Computed summary & models
    summary: PeriodSummary,
    rows: Vec<DailyRowItem>,
    chart_points: Vec<ChartPoint>,

    // Sync state
    syncing: bool,
    sync_status_text: String,
    sync_cancel: CancellationToken,
    sync_msisdn: String,
    quitting: bool,

    // Modal & toast
    settings_open: bool,
    /// When "Svuota archivio" was first clicked, while it waits for the confirming click.
    confirm_clear: Option<Instant>,
    draft: SettingsDraft,
    toast: Option<ToastState>,
    toast_seq: u64,

    // Responsive window geometry & settle debounce
    window_width: f32,
    window_height: f32,
    geometry_seq: u64,

    // Cached SVG handles (created once in `new()`)
    logo_svg: svg::Handle,
    icon_prev_svg: svg::Handle,
    icon_next_svg: svg::Handle,
    icon_refresh_svg: svg::Handle,
    icon_gear_svg: svg::Handle,
}

impl DashboardTimApp {
    pub fn new(
        paths: AppPaths,
        storage: UsageStorage,
        settings: AppSettings,
        instance_lock: FileLock,
    ) -> Self {
        let today = Zoned::now().date();
        let (start_date, end_date) = billing_cycle_for_date(today, settings.renewal_day, 0);
        let from_date_input = format_date_it(start_date);
        let to_date_input = format_date_it(end_date);

        let draft = SettingsDraft::from_settings(&settings);
        let summary = build_period_summary_from_map(
            start_date,
            end_date,
            settings.monthly_limit_gb,
            &Default::default(),
            today,
            None,
        );

        let mut app = Self {
            window_width: settings.window_width as f32,
            window_height: settings.window_height as f32,
            paths,
            storage,
            settings,
            _instance_lock: instance_lock,
            msisdn: String::new(),
            storage_error: None,
            has_session: false,
            sim_lines: Vec::new(),
            has_data: false,
            total_movements_count: 0,
            data_bounds: (None, None),
            last_sync_at: String::new(),
            last_renewal_label: String::new(),
            preset_mode: PresetMode::Cycle,
            cycle_offset: 0,
            start_date,
            end_date,
            from_date_input,
            to_date_input,
            sort_mode: SortMode::DateDesc,
            hide_zero_days: false,
            selected_day_iso: String::new(),
            summary,
            rows: Vec::new(),
            chart_points: Vec::new(),
            syncing: false,
            sync_status_text: String::new(),
            sync_cancel: CancellationToken::new(),
            sync_msisdn: String::new(),
            quitting: false,
            settings_open: false,
            confirm_clear: None,
            draft,
            toast: None,
            toast_seq: 0,
            geometry_seq: 0,
            logo_svg: svg::Handle::from_memory(APP_ICON_SVG),
            icon_prev_svg: svg::Handle::from_memory(ICON_PREV_SVG),
            icon_next_svg: svg::Handle::from_memory(ICON_NEXT_SVG),
            icon_refresh_svg: svg::Handle::from_memory(ICON_REFRESH_SVG),
            icon_gear_svg: svg::Handle::from_memory(ICON_GEAR_SVG),
        };
        app.refresh_from_storage();
        info!("{} v{} avviato", AppMeta::DISPLAY_NAME, AppMeta::VERSION);
        app
    }

    fn resolve_msisdn(&self) -> String {
        if !self.settings.active_msisdn.is_empty() {
            return self.settings.active_msisdn.clone();
        }
        let saved = load_saved_session(&self.paths.session_file());
        if !saved.msisdn.is_empty() {
            return saved.msisdn;
        }
        self.sim_lines
            .first()
            .map(|line| line.msisdn.clone())
            .unwrap_or_default()
    }

    /// The visible cycle is running but days have passed since the last sync.
    fn is_stale(&self) -> bool {
        self.has_data
            && self.summary.phase == PeriodPhase::Current
            && self.summary.data_through < Zoned::now().date()
    }

    fn login_label(&self) -> &'static str {
        if self.has_session {
            "Sincronizza ora"
        } else {
            "Accedi a MyTIM"
        }
    }

    fn login_message(&self) -> Message {
        if self.has_session {
            Message::SyncNow
        } else {
            Message::LoginAndSync
        }
    }

    fn font_scale(&self) -> f32 {
        let viewport_scale = (1.0 + (self.window_width - 1280.0) / 4200.0).clamp(0.93, 1.14);
        (self.settings.font_scale as f32) * viewport_scale
    }

    fn px(&self, base: f32) -> f32 {
        (base * self.font_scale()).round()
    }

    /// Limit for the visible period: the monthly one for a cycle, its daily share otherwise.
    fn period_limit_gb(&self) -> f64 {
        let monthly = self.settings.monthly_limit_gb;
        if self.preset_mode == PresetMode::Cycle {
            return monthly;
        }
        let (start, end) = billing_cycle_for_date(self.start_date, self.settings.renewal_day, 0);
        let days = days_inclusive(self.start_date, self.end_date);
        monthly * f64::from(days) / f64::from(days_inclusive(start, end))
    }

    fn refresh_from_storage(&mut self) {
        self.has_session = load_saved_session(&self.paths.session_file()).has_token();
        self.storage_error = match self.load_from_storage() {
            Ok(()) => None,
            Err(err) => {
                error!("Lettura archivio non riuscita: {err}");
                // Nothing from the previous line or period may stay under the new label.
                self.has_data = false;
                self.total_movements_count = 0;
                self.data_bounds = (None, None);
                self.last_sync_at.clear();
                self.last_renewal_label.clear();
                self.summary = build_period_summary_from_map(
                    self.start_date,
                    self.end_date,
                    self.period_limit_gb(),
                    &Default::default(),
                    Zoned::now().date(),
                    None,
                );
                Some(format!("Errore archivio: {err}"))
            }
        };
        self.rebuild_rows();
    }

    fn load_from_storage(&mut self) -> Result<(), DashboardError> {
        self.msisdn = self.resolve_msisdn();
        self.sim_lines = self.storage.list_sim_lines()?;
        self.msisdn = self.resolve_msisdn();
        self.last_sync_at = self.storage.last_sync(&self.msisdn)?;
        self.total_movements_count = self.storage.count_movements(&self.msisdn)?;
        self.has_data = self.total_movements_count > 0;
        self.data_bounds = self.storage.data_date_bounds(&self.msisdn)?;
        self.last_renewal_label = match self.storage.renewals(&self.msisdn)?.first() {
            Some(r) => {
                let date = parse_iso_date(&r.event_date).map(format_date_it);
                format!("{} · {}", date.unwrap_or_default(), r.description)
            }
            None => String::new(),
        };
        let covered_to = self.covered_to();
        self.summary = self.storage.build_period_summary(
            &self.msisdn,
            self.start_date,
            self.end_date,
            self.period_limit_gb(),
            Zoned::now().date(),
            covered_to,
        )?;
        Ok(())
    }

    /// Last downloaded day. An interrupted sync stores movements without a new sync date.
    fn covered_to(&self) -> Option<Date> {
        let last_sync = self.last_sync_at.get(..10).and_then(parse_user_date);
        last_sync.max(self.data_bounds.1)
    }

    fn rebuild_rows(&mut self) {
        let today = Zoned::now().date();
        self.rows =
            build_daily_row_items(&self.summary, today, self.sort_mode, self.hide_zero_days);
        self.chart_points = build_chart_points(&self.summary, today);
        if !self
            .rows
            .iter()
            .any(|r| r.iso_date == self.selected_day_iso)
        {
            self.selected_day_iso.clear();
        }
    }

    fn apply_preset_range(&mut self, mode: PresetMode, offset: i32) {
        let today = Zoned::now().date();
        self.preset_mode = mode;
        self.cycle_offset = offset;
        let (s, e) = match mode {
            PresetMode::Cycle => billing_cycle_for_date(today, self.settings.renewal_day, offset),
            PresetMode::Last30 => last_n_days(today, 30),
            PresetMode::MonthCurr => calendar_month_range(today, 0),
            PresetMode::MonthPrev => calendar_month_range(today, -1),
            PresetMode::Custom => (self.start_date, self.end_date),
        };
        self.start_date = s;
        self.end_date = e;
        self.from_date_input = format_date_it(s);
        self.to_date_input = format_date_it(e);
    }

    fn show_toast(
        &mut self,
        title: impl Into<String>,
        message: impl Into<String>,
        error: bool,
    ) -> Task<Message> {
        self.toast_seq = self.toast_seq.wrapping_add(1);
        let id = self.toast_seq;
        self.toast = Some(ToastState {
            id,
            title: title.into(),
            message: message.into(),
            error,
        });
        Task::perform(
            async move {
                tokio::time::sleep(Duration::from_millis(4200)).await;
                id
            },
            Message::DismissToast,
        )
    }

    fn start_sync_task(&mut self, force_login: bool) -> Task<Message> {
        if self.syncing {
            return self.show_toast(
                "Operazione in corso",
                "Sincronizzazione già in corso.",
                true,
            );
        }
        self.syncing = true;
        self.sync_status_text = if force_login {
            "Apro il browser su MyTIM per l'accesso…".to_string()
        } else {
            "Connessione a MyTIM…".to_string()
        };
        self.sync_cancel = CancellationToken::new();
        self.sync_msisdn = self.msisdn.clone();

        let paths = self.paths.clone();
        let storage = self.storage.clone();
        let request = SyncRequest {
            msisdn: self.msisdn.clone(),
            full_history: force_login || self.settings.sync_history_months,
            force_login,
        };
        let cancel = self.sync_cancel.clone();

        Task::stream(iced::stream::channel(
            32,
            move |mut output: iced::futures::channel::mpsc::Sender<Message>| async move {
                use iced::futures::SinkExt as _;
                let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel::<String>();

                let worker = tokio::spawn(async move {
                    run_sync(&paths, &storage, &request, &cancel, |msg| {
                        let _ = tx.send(msg.to_string());
                    })
                    .await
                });

                while let Some(msg) = rx.recv().await {
                    let _ = output.send(Message::SyncProgress(msg)).await;
                }

                let outcome = worker.await.unwrap_or_else(|join_err| {
                    Err(DashboardError::Io(format!("Errore imprevisto: {join_err}")))
                });
                let _ = output.send(Message::SyncCompleted(outcome)).await;
            },
        ))
    }

    /// Applies what a sync discovered on top of the *current* settings, which the user may have
    /// changed while it ran.
    fn apply_sync_result(&mut self, result: &SyncResult) -> Result<(), DashboardError> {
        let mut updated = self.settings.clone();
        if result.line_replaced && self.msisdn == self.sync_msisdn {
            updated.active_msisdn = result.msisdn.clone();
        }
        if let RenewalDetection::Day(day) = result.renewal
            && updated.auto_detect_renewal_day
            && (updated.active_msisdn == result.msisdn || self.msisdn == result.msisdn)
        {
            updated.renewal_day = day;
        }
        if updated == self.settings {
            return Ok(());
        }
        // An open settings modal must not write the old values back, unless the user typed them.
        if self.draft.renewal_text == self.settings.renewal_day.to_string() {
            self.draft.renewal_text = updated.renewal_day.to_string();
        }
        if self.draft.active_msisdn == self.msisdn && !updated.active_msisdn.is_empty() {
            self.draft.active_msisdn = updated.active_msisdn.clone();
        }
        self.settings = updated;
        save_settings(&self.settings, &self.paths.settings_file())
    }

    fn reload_period(&mut self) {
        if self.preset_mode == PresetMode::Cycle {
            self.apply_preset_range(PresetMode::Cycle, self.cycle_offset);
        }
        self.refresh_from_storage();
    }

    fn backup_and_clear(&self) -> Result<std::path::PathBuf, DashboardError> {
        let name = Zoned::now().strftime("usage-%Y%m%d-%H%M%S.db").to_string();
        let backup = self.paths.backups_dir().join(name);
        self.storage.backup_to(&backup)?;
        self.storage.clear_all_data()?;
        Ok(backup)
    }

    fn persist_geometry_now(&mut self) {
        let w = (self.window_width.round() as u32).clamp(
            UIConstraints::WINDOW_MIN_WIDTH,
            UIConstraints::WINDOW_MAX_DIMENSION,
        );
        let h = (self.window_height.round() as u32).clamp(
            UIConstraints::WINDOW_MIN_HEIGHT,
            UIConstraints::WINDOW_MAX_DIMENSION,
        );
        if w != self.settings.window_width || h != self.settings.window_height {
            self.settings.window_width = w;
            self.settings.window_height = h;
            if let Err(err) = save_settings(&self.settings, &self.paths.settings_file()) {
                warn!("Dimensioni finestra non salvate: {err}");
            }
        }
    }

    pub fn update(&mut self, message: Message) -> Task<Message> {
        let clear_asked_at = self.confirm_clear;
        // Any other user action withdraws the confirmation; timers and window events do not.
        if !matches!(
            message,
            Message::DismissToast(_)
                | Message::WindowResized(_)
                | Message::GeometrySettleTick(_)
                | Message::SyncProgress(_)
        ) {
            self.confirm_clear = None;
        }
        match message {
            Message::SelectPreset(mode, offset) => {
                self.apply_preset_range(mode, offset);
                self.refresh_from_storage();
                Task::none()
            }
            Message::StepCycle(delta) => {
                let next_offset = if self.preset_mode == PresetMode::Cycle {
                    self.cycle_offset + delta
                } else {
                    delta
                };
                self.apply_preset_range(PresetMode::Cycle, next_offset);
                self.refresh_from_storage();
                Task::none()
            }
            Message::FromDateChanged(val) => {
                self.from_date_input = val;
                Task::none()
            }
            Message::ToDateChanged(val) => {
                self.to_date_input = val;
                Task::none()
            }
            Message::ApplyCustomRange => {
                let Some(start) = parse_user_date(&self.from_date_input) else {
                    return self.show_toast(
                        "Data non valida",
                        "Usa il formato GG/MM/AAAA (es. 15/11/2026) oppure AAAA-MM-GG.",
                        true,
                    );
                };
                let Some(end) = parse_user_date(&self.to_date_input) else {
                    return self.show_toast(
                        "Data non valida",
                        "Usa il formato GG/MM/AAAA (es. 15/11/2026) oppure AAAA-MM-GG.",
                        true,
                    );
                };
                if end < start {
                    return self.show_toast(
                        "Intervallo non valido",
                        "La data finale deve essere uguale o successiva a quella iniziale.",
                        true,
                    );
                }
                if days_inclusive(start, end) > TimDefaults::MAX_RANGE_DAYS {
                    return self.show_toast(
                        "Intervallo troppo lungo",
                        format!("Scegli al massimo {} giorni.", TimDefaults::MAX_RANGE_DAYS),
                        true,
                    );
                }
                self.preset_mode = PresetMode::Custom;
                self.start_date = start;
                self.end_date = end;
                self.from_date_input = format_date_it(start);
                self.to_date_input = format_date_it(end);
                self.refresh_from_storage();
                Task::none()
            }
            Message::SetSortMode(mode) => {
                if self.sort_mode != mode {
                    self.sort_mode = mode;
                    self.rebuild_rows();
                }
                Task::none()
            }
            Message::ToggleHideZeroDays => {
                self.hide_zero_days = !self.hide_zero_days;
                self.rebuild_rows();
                Task::none()
            }
            Message::SelectDay(iso) => {
                if self.selected_day_iso == iso {
                    self.selected_day_iso.clear();
                } else {
                    self.selected_day_iso = iso;
                }
                Task::none()
            }
            Message::SyncNow => self.start_sync_task(false),
            Message::LoginAndSync => self.start_sync_task(true),
            Message::SyncProgress(text) => {
                if !self.sync_cancel.is_cancelled() {
                    self.sync_status_text = text;
                }
                Task::none()
            }
            Message::CancelSync => {
                self.sync_cancel.cancel();
                self.sync_status_text = "Annullamento…".to_string();
                Task::none()
            }
            Message::SyncCompleted(outcome) => {
                self.syncing = false;
                self.sync_status_text.clear();
                let saved = match &outcome {
                    Ok(result) => self.apply_sync_result(result),
                    Err(_) => Ok(()),
                };
                if self.quitting {
                    return iced::exit();
                }
                self.reload_period();
                match (outcome, saved) {
                    (Err(DashboardError::Cancelled), _) => {
                        self.show_toast("Sincronizzazione annullata", "Nessun errore.", false)
                    }
                    (Err(err), _) => {
                        error!("Sincronizzazione non riuscita: {err}");
                        self.show_toast("Sincronizzazione non riuscita", err.to_string(), true)
                    }
                    (Ok(_), Err(err)) => {
                        self.show_toast("Impostazioni non salvate", err.to_string(), true)
                    }
                    (Ok(result), Ok(())) => {
                        let partial = !result.warnings.is_empty();
                        let (title, mut text) = if partial {
                            ("Sincronizzazione parziale", result.warnings.join(" "))
                        } else {
                            (
                                "Sincronizzazione completata",
                                format!(
                                    "{} blocchi TIM elaborati per {}.",
                                    result.events_fetched,
                                    format_msisdn(&result.msisdn)
                                ),
                            )
                        };
                        if self.settings.auto_detect_renewal_day
                            && result.renewal == RenewalDetection::Ambiguous
                        {
                            text.push_str(
                                " Più offerte con rinnovi diversi: imposta il giorno a mano.",
                            );
                        }
                        self.show_toast(title, text, partial)
                    }
                }
            }
            Message::ExportCsv => {
                let msisdn = self.msisdn.clone();
                if msisdn.is_empty() {
                    return self.show_toast(
                        "Nessun dato",
                        "Sincronizza prima il tuo account MyTIM.",
                        true,
                    );
                }
                let filename = format!(
                    "tim_{}_{}_{}.csv",
                    msisdn,
                    format_date_iso(self.start_date),
                    format_date_iso(self.end_date)
                );
                let output_path = self.paths.exports_dir().join(filename);
                match self.storage.export_period_csv(
                    &msisdn,
                    self.start_date,
                    self.end_date,
                    self.covered_to(),
                    &output_path,
                ) {
                    Ok(count) => self.show_toast(
                        "CSV esportato",
                        format!("{count} giorni salvati in {}", output_path.display()),
                        false,
                    ),
                    Err(err) => self.show_toast("Esportazione fallita", err.to_string(), true),
                }
            }
            Message::OpenSettings => {
                self.draft = SettingsDraft::from_settings(&self.settings);
                self.draft.active_msisdn = self.msisdn.clone();
                self.settings_open = true;
                Task::none()
            }
            Message::CloseSettings => {
                self.settings_open = false;
                Task::none()
            }
            Message::DraftLimitChanged(v) => {
                self.draft.limit_text = v;
                Task::none()
            }
            Message::DraftRenewalChanged(v) => {
                self.draft.renewal_text = v;
                Task::none()
            }
            Message::ToggleDraftAutoRenewal => {
                self.draft.auto_detect_renewal = !self.draft.auto_detect_renewal;
                Task::none()
            }
            Message::ToggleDraftSyncHistory => {
                self.draft.sync_history_months = !self.draft.sync_history_months;
                Task::none()
            }
            Message::AdjustDraftFontScale(delta) => {
                let next = ((self.draft.font_scale + delta) * 100.0).round() / 100.0;
                self.draft.font_scale =
                    next.clamp(UIConstraints::MIN_FONT_SCALE, UIConstraints::MAX_FONT_SCALE);
                Task::none()
            }
            Message::ResetDraftFontScale => {
                self.draft.font_scale = 1.0;
                Task::none()
            }
            Message::SelectSimLine(msisdn) => {
                self.draft.active_msisdn = msisdn;
                Task::none()
            }
            Message::SaveSettingsModal => {
                let limit_range =
                    TimDefaults::MIN_MONTHLY_LIMIT_GB..=TimDefaults::MAX_MONTHLY_LIMIT_GB;
                let limit_text = self.draft.limit_text.trim().replace(',', ".");
                let Some(monthly_limit_gb) = limit_text
                    .parse::<f64>()
                    .ok()
                    .filter(|v| limit_range.contains(v))
                else {
                    return self.show_toast(
                        "Soglia non valida",
                        "Inserisci un numero di GB tra 1 e 10000.",
                        true,
                    );
                };
                let Some(renewal_day) = self
                    .draft
                    .renewal_text
                    .trim()
                    .parse::<u8>()
                    .ok()
                    .filter(|day| (1..=31).contains(day))
                else {
                    return self.show_toast(
                        "Giorno di rinnovo non valido",
                        "Inserisci un giorno tra 1 e 31.",
                        true,
                    );
                };

                self.settings = AppSettings {
                    monthly_limit_gb,
                    renewal_day,
                    auto_detect_renewal_day: self.draft.auto_detect_renewal,
                    sync_history_months: self.draft.sync_history_months,
                    font_scale: self.draft.font_scale,
                    active_msisdn: self.draft.active_msisdn.clone(),
                    ..self.settings.clone()
                }
                .normalized();

                if let Err(err) = save_settings(&self.settings, &self.paths.settings_file()) {
                    return self.show_toast("Errore salvataggio", err.to_string(), true);
                }
                self.reload_period();
                self.settings_open = false;
                self.show_toast(
                    "Impostazioni salvate",
                    "Preferenze aggiornate correttamente.",
                    false,
                )
            }
            Message::ReconnectFromSettings => {
                self.settings_open = false;
                self.start_sync_task(true)
            }
            Message::DisconnectAccount => {
                let outcome = clear_saved_session(
                    &self.paths.session_file(),
                    &self.paths.browser_profile_dir(),
                );
                self.refresh_from_storage();
                match outcome {
                    Ok(()) => self.show_toast(
                        "Account scollegato",
                        "Sessione MyTIM rimossa. I dati restano in archivio.",
                        false,
                    ),
                    Err(err) => self.show_toast("Scollegamento fallito", err.to_string(), true),
                }
            }
            Message::ClearArchive => {
                // A double click is one gesture, not a confirmation.
                if clear_asked_at.is_none_or(|asked| asked.elapsed() < CONFIRM_DELAY) {
                    self.confirm_clear = clear_asked_at.or(Some(Instant::now()));
                    return Task::none();
                }
                let outcome = self.backup_and_clear();
                self.refresh_from_storage();
                match outcome {
                    Ok(backup) => {
                        info!("Archivio svuotato, copia in {}", backup.display());
                        self.show_toast(
                            "Archivio svuotato",
                            format!("Copia salvata in {}", backup.display()),
                            false,
                        )
                    }
                    Err(err) => {
                        error!("Svuotamento archivio non riuscito: {err}");
                        self.show_toast("Svuotamento non riuscito", err.to_string(), true)
                    }
                }
            }
            Message::DismissToast(id) => {
                if self.toast.as_ref().is_some_and(|t| t.id == id) {
                    self.toast = None;
                }
                Task::none()
            }
            Message::WindowResized(size) => {
                self.window_width = size.width;
                self.window_height = size.height;
                self.geometry_seq = self.geometry_seq.wrapping_add(1);
                let seq = self.geometry_seq;
                // 250ms settle debounce (zero polling timers!)
                Task::perform(
                    async move {
                        tokio::time::sleep(Duration::from_millis(250)).await;
                        seq
                    },
                    Message::GeometrySettleTick,
                )
            }
            Message::GeometrySettleTick(seq) => {
                if seq == self.geometry_seq {
                    self.persist_geometry_now();
                }
                Task::none()
            }
            Message::CloseRequested | Message::SignalQuit | Message::QuitApp => {
                self.sync_cancel.cancel();
                self.persist_geometry_now();
                if !self.syncing || self.quitting {
                    return iced::exit();
                }
                // Let the cancelled sync close Chromium cleanly; quitting again skips the wait.
                self.quitting = true;
                self.sync_status_text = "Chiusura in corso…".to_string();
                Task::perform(
                    async { tokio::time::sleep(Duration::from_secs(8)).await },
                    |()| Message::QuitApp,
                )
            }
            Message::ShortcutEscape => {
                if self.settings_open {
                    self.settings_open = false;
                }
                Task::none()
            }
            Message::ShortcutToggleSettings => {
                if self.settings_open {
                    self.settings_open = false;
                    Task::none()
                } else {
                    self.update(Message::OpenSettings)
                }
            }
            Message::ShortcutSync => {
                if !self.settings_open && !self.syncing {
                    self.update(Message::SyncNow)
                } else {
                    Task::none()
                }
            }
            Message::ShortcutExport => {
                if !self.settings_open && self.has_data {
                    self.update(Message::ExportCsv)
                } else {
                    Task::none()
                }
            }
            Message::NoOp => Task::none(),
        }
    }

    pub fn subscription(&self) -> Subscription<Message> {
        let keys = keyboard::on_key_press(|key, modifiers| match key.as_ref() {
            Key::Named(keyboard::key::Named::Escape) => Some(Message::ShortcutEscape),
            Key::Character("q") | Key::Character("Q") if modifiers.contains(Modifiers::CTRL) => {
                Some(Message::QuitApp)
            }
            Key::Character(",") if modifiers.contains(Modifiers::CTRL) => {
                Some(Message::ShortcutToggleSettings)
            }
            Key::Character("r") | Key::Character("R") if modifiers.contains(Modifiers::CTRL) => {
                Some(Message::ShortcutSync)
            }
            Key::Character("e") | Key::Character("E") if modifiers.contains(Modifiers::CTRL) => {
                Some(Message::ShortcutExport)
            }
            _ => None,
        });

        let win_events = iced::event::listen_with(|event, _status, _id| match event {
            iced::Event::Window(window::Event::Resized(size)) => Some(Message::WindowResized(size)),
            iced::Event::Window(window::Event::CloseRequested) => Some(Message::CloseRequested),
            _ => None,
        });

        // Native POSIX SIGINT/SIGTERM subscription (zero polling timers, instant clean shutdown!)
        let posix_signals = Subscription::run(posix_signal_stream);

        Subscription::batch([keys, win_events, posix_signals])
    }
}

fn format_limit_for_input(val: f64) -> String {
    if (val - val.round()).abs() < 1e-6 {
        format!("{:.0}", val)
    } else {
        format!("{val:.2}")
    }
}

fn posix_signal_stream() -> impl iced::futures::Stream<Item = Message> {
    iced::stream::channel(
        2,
        |mut output: iced::futures::channel::mpsc::Sender<Message>| async move {
            use iced::futures::SinkExt as _;
            use tokio::signal::unix::{SignalKind, signal};

            let mut sigterm = signal(SignalKind::terminate()).ok();
            let mut sigint = signal(SignalKind::interrupt()).ok();

            loop {
                let wait_term = async {
                    match sigterm.as_mut() {
                        Some(s) => s.recv().await,
                        None => std::future::pending().await,
                    }
                };
                let wait_int = async {
                    match sigint.as_mut() {
                        Some(s) => s.recv().await,
                        None => std::future::pending().await,
                    }
                };
                tokio::select! {
                    _ = wait_term => {}
                    _ = wait_int => {}
                }
                let _ = output.send(Message::SignalQuit).await;
            }
        },
    )
}
