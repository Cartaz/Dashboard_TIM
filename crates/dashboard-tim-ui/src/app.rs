//! Main Iced MVU application for Dashboard TIM — pixel-faithful Dark Neumorphism.

use std::time::Duration;

use dashboard_tim_core::constants::{AppMeta, UIConstraints};
use dashboard_tim_core::date_ranges::{
    billing_cycle_for_date, calendar_month_range, format_date_iso, format_date_it,
    format_date_short_it, format_range_label_it, last_n_days, parse_user_date,
};
use dashboard_tim_core::models::{
    AppSettings, ChartPoint, DailyRowItem, PeriodSummary, PresetMode, SimLine, SortMode, SyncResult,
};
use dashboard_tim_core::summary::{build_chart_points, build_daily_row_items};
use dashboard_tim_core::volume_parser::{
    format_gb, format_int_it, format_msisdn, format_percent_it,
};
use dashboard_tim_infra::paths::AppPaths;
use dashboard_tim_infra::session::{clear_saved_session, load_saved_session};
use dashboard_tim_infra::settings::{load_settings, save_settings};
use dashboard_tim_infra::storage::UsageStorage;
use dashboard_tim_infra::sync_service::{SyncOutcome, run_login_and_sync, run_sync};
use iced::keyboard::{self, Key, Modifiers};
use iced::widget::{
    Column, Row, Space, button, column, container, mouse_area, row, scrollable, stack, svg, text,
    text_input,
};
use iced::{
    Alignment, Background, Border, Color, Element, Length, Padding, Size, Subscription, Task,
    window,
};
use jiff::Zoned;
use jiff::civil::Date;
use tokio_util::sync::CancellationToken;
use tracing::{error, info, warn};

use crate::surfaces::{
    NeuButtonOpts, inset_surface, neu_button, neu_button_custom, neu_toggle, raised_soft,
    raised_strong,
};
use crate::theme_ext::Palette;
use crate::widgets::{daily_bar_chart, row_usage_bar, usage_gauge_canvas};

pub const APP_ICON_SVG: &[u8] = include_bytes!("../../../assets/icons/dashboard-tim.svg");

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
    ExportCsv,

    // Sync lifecycle (driven by async worker)
    SyncProgress(String),
    SyncCompleted(Result<SyncOutcomeData, String>),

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
    DisconnectAccount(bool),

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

/// Cloneable wrapper for `SyncOutcome` so it fits `iced::Message: Clone`.
#[derive(Debug, Clone)]
pub struct SyncOutcomeData {
    pub result: SyncResult,
    pub updated_settings: AppSettings,
}

impl From<SyncOutcome> for SyncOutcomeData {
    fn from(o: SyncOutcome) -> Self {
        Self {
            result: o.result,
            updated_settings: o.updated_settings,
        }
    }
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
}

pub struct DashboardTimApp {
    paths: AppPaths,
    storage: UsageStorage,
    settings: AppSettings,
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

    // Modal & toast
    settings_open: bool,
    draft: SettingsDraft,
    toast: Option<ToastState>,
    toast_seq: u64,

    // Responsive window geometry & settle debounce
    window_width: f32,
    window_height: f32,
    geometry_seq: u64,

    // Cached SVG handles (created ONCE in `new()`, per §2.3!)
    logo_svg: svg::Handle,
    icon_prev_svg: svg::Handle,
    icon_next_svg: svg::Handle,
    icon_refresh_svg: svg::Handle,
    icon_gear_svg: svg::Handle,
}

impl DashboardTimApp {
    pub fn initial_window_size() -> Size {
        let paths = AppPaths::from_env();
        let settings = load_settings(&paths.settings_file());
        Size::new(settings.window_width as f32, settings.window_height as f32)
    }

    pub fn new() -> (Self, Task<Message>) {
        let paths = AppPaths::from_env();
        if let Err(err) = paths.ensure_user_dirs() {
            warn!("Impossibile creare directory XDG: {err}");
        }
        let settings = load_settings(&paths.settings_file());
        let storage = match UsageStorage::open(paths.database_file()) {
            Ok(s) => s,
            Err(err) => {
                error!("Errore apertura database SQLite: {err}");
                UsageStorage::open(std::env::temp_dir().join("dashboard-tim-fallback.db"))
                    .expect("fallback sqlite")
            }
        };

        let today = Zoned::now().date();
        let (start_date, end_date) = billing_cycle_for_date(today, settings.renewal_day, 0);
        let from_date_input = format_date_it(start_date);
        let to_date_input = format_date_it(end_date);

        let draft = SettingsDraft {
            limit_text: format_limit_for_input(settings.monthly_limit_gb),
            renewal_text: settings.renewal_day.to_string(),
            auto_detect_renewal: settings.auto_detect_renewal_day,
            sync_history_months: settings.sync_history_months,
            font_scale: settings.font_scale,
        };

        let empty_summary = PeriodSummary {
            start_date,
            end_date,
            limit_gb: settings.monthly_limit_gb,
            total_bytes: 0,
            total_blocks: 0,
            days: Vec::new(),
            elapsed_days: 1,
            total_days: 30,
            remaining_days: 0,
            peak_day: None,
        };

        let mut app = Self {
            window_width: settings.window_width as f32,
            window_height: settings.window_height as f32,
            paths,
            storage,
            settings,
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
            summary: empty_summary,
            rows: Vec::new(),
            chart_points: Vec::new(),
            syncing: false,
            sync_status_text: String::new(),
            sync_cancel: CancellationToken::new(),
            settings_open: false,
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
        (app, Task::none())
    }

    fn active_msisdn(&self) -> String {
        if !self.settings.active_msisdn.is_empty() {
            return self.settings.active_msisdn.clone();
        }
        let saved = load_saved_session(&self.paths.session_file());
        if !saved.msisdn.is_empty() {
            return saved.msisdn;
        }
        if let Some(first) = self.sim_lines.first() {
            return first.msisdn.clone();
        }
        String::new()
    }

    fn font_scale(&self) -> f32 {
        let viewport_scale = (1.0 + (self.window_width - 1280.0) / 4200.0).clamp(0.93, 1.14);
        (self.settings.font_scale as f32) * viewport_scale
    }

    fn px(&self, base: f32) -> f32 {
        (base * self.font_scale()).round()
    }

    fn refresh_from_storage(&mut self) {
        self.has_session = load_saved_session(&self.paths.session_file()).has_token();
        self.sim_lines = self.storage.list_sim_lines().unwrap_or_default();
        self.last_sync_at = self
            .storage
            .get_metadata("last_sync_at", "")
            .unwrap_or_default();

        let msisdn = self.active_msisdn();
        if msisdn.is_empty() {
            self.total_movements_count = 0;
            self.has_data = false;
            self.data_bounds = (None, None);
            self.last_renewal_label.clear();
        } else {
            self.total_movements_count = self.storage.count_movements(Some(&msisdn)).unwrap_or(0);
            self.has_data = self.total_movements_count > 0;
            self.data_bounds = self
                .storage
                .data_date_bounds(&msisdn)
                .unwrap_or((None, None));
            self.last_renewal_label = match self.storage.latest_renewal(&msisdn) {
                Ok(Some(r)) if r.event_date.len() >= 10 => {
                    format!(
                        "{}/{}/{} · {}",
                        &r.event_date[8..10],
                        &r.event_date[5..7],
                        &r.event_date[0..4],
                        r.description
                    )
                }
                _ => String::new(),
            };
        }

        let today = Zoned::now().date();
        self.summary = self
            .storage
            .build_period_summary(
                &msisdn,
                self.start_date,
                self.end_date,
                self.settings.monthly_limit_gb,
                today,
            )
            .unwrap_or_else(|_| PeriodSummary {
                start_date: self.start_date,
                end_date: self.end_date,
                limit_gb: self.settings.monthly_limit_gb,
                total_bytes: 0,
                total_blocks: 0,
                days: Vec::new(),
                elapsed_days: 1,
                total_days: 30,
                remaining_days: 0,
                peak_day: None,
            });

        let today_iso = format_date_iso(today);
        let peak_iso = self
            .summary
            .peak_day
            .as_ref()
            .map(|p| format_date_iso(p.day))
            .unwrap_or_default();
        let budget = self.summary.ideal_daily_budget_gb();

        self.rows = build_daily_row_items(
            &self.summary.days,
            &today_iso,
            &peak_iso,
            budget,
            self.sort_mode,
            self.hide_zero_days,
        );
        self.chart_points = build_chart_points(&self.summary.days, &today_iso, &peak_iso);

        if !self.selected_day_iso.is_empty()
            && !self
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

    fn start_sync_task(&mut self, interactive_first: bool) -> Task<Message> {
        if self.syncing {
            return self.show_toast(
                "Operazione in corso",
                "Sincronizzazione già in corso.",
                true,
            );
        }
        self.syncing = true;
        self.sync_status_text = if interactive_first {
            "Apro il browser su MyTIM per l'accesso…".to_string()
        } else {
            "Connessione a MyTIM…".to_string()
        };
        self.sync_cancel = CancellationToken::new();

        let paths = self.paths.clone();
        let storage = self.storage.clone();
        let settings = self.settings.clone();
        let full_history = if interactive_first {
            true
        } else {
            settings.sync_history_months
        };
        let cancel = self.sync_cancel.clone();

        Task::stream(iced::stream::channel(
            32,
            move |mut output: iced::futures::channel::mpsc::Sender<Message>| async move {
                use iced::futures::SinkExt as _;
                let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel::<String>();

                let worker = tokio::spawn(async move {
                    let emit = |msg: &str| {
                        let _ = tx.send(msg.to_string());
                    };
                    if interactive_first {
                        run_login_and_sync(&paths, &storage, settings, full_history, &cancel, emit)
                            .await
                    } else {
                        run_sync(
                            &paths,
                            &storage,
                            settings,
                            full_history,
                            true,
                            &cancel,
                            emit,
                        )
                        .await
                    }
                });

                while let Some(msg) = rx.recv().await {
                    let _ = output.send(Message::SyncProgress(msg)).await;
                }

                let final_msg = match worker.await {
                    Ok(Ok(outcome)) => Message::SyncCompleted(Ok(outcome.into())),
                    Ok(Err(err)) => Message::SyncCompleted(Err(err.to_string())),
                    Err(join_err) => {
                        Message::SyncCompleted(Err(format!("Errore imprevisto: {join_err}")))
                    }
                };
                let _ = output.send(final_msg).await;
            },
        ))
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
            let _ = save_settings(&self.settings, &self.paths.settings_file());
        }
    }

    pub fn update(&mut self, message: Message) -> Task<Message> {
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
                    self.refresh_from_storage();
                }
                Task::none()
            }
            Message::ToggleHideZeroDays => {
                self.hide_zero_days = !self.hide_zero_days;
                self.refresh_from_storage();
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
                self.sync_status_text = text;
                Task::none()
            }
            Message::SyncCompleted(outcome) => {
                self.syncing = false;
                self.sync_status_text.clear();
                match outcome {
                    Ok(data) => {
                        self.settings = data.updated_settings;
                        if self.preset_mode == PresetMode::Cycle {
                            self.apply_preset_range(PresetMode::Cycle, self.cycle_offset);
                        }
                        self.refresh_from_storage();
                        self.show_toast(
                            "Sincronizzazione completata",
                            format!(
                                "{} blocchi TIM elaborati per {}.",
                                data.result.events_fetched,
                                format_msisdn(&data.result.msisdn)
                            ),
                            false,
                        )
                    }
                    Err(err_msg) => {
                        self.refresh_from_storage();
                        self.show_toast("Sincronizzazione non riuscita", err_msg, true)
                    }
                }
            }
            Message::ExportCsv => {
                let msisdn = self.active_msisdn();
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
                self.draft = SettingsDraft {
                    limit_text: format_limit_for_input(self.settings.monthly_limit_gb),
                    renewal_text: self.settings.renewal_day.to_string(),
                    auto_detect_renewal: self.settings.auto_detect_renewal_day,
                    sync_history_months: self.settings.sync_history_months,
                    font_scale: self.settings.font_scale,
                };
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
                let clean = msisdn.trim().to_string();
                if !clean.is_empty() && clean != self.settings.active_msisdn {
                    self.settings.active_msisdn = clean.clone();
                    let _ = save_settings(&self.settings, &self.paths.settings_file());
                    self.refresh_from_storage();
                    return self.show_toast("Linea selezionata", format_msisdn(&clean), false);
                }
                Task::none()
            }
            Message::SaveSettingsModal => {
                let parsed_limit = self
                    .draft
                    .limit_text
                    .trim()
                    .replace(',', ".")
                    .parse::<f64>()
                    .unwrap_or(self.settings.monthly_limit_gb);
                let parsed_renewal = self
                    .draft
                    .renewal_text
                    .trim()
                    .parse::<u8>()
                    .unwrap_or(self.settings.renewal_day);

                self.settings = AppSettings {
                    monthly_limit_gb: parsed_limit,
                    renewal_day: parsed_renewal,
                    auto_detect_renewal_day: self.draft.auto_detect_renewal,
                    sync_history_months: self.draft.sync_history_months,
                    font_scale: self.draft.font_scale,
                    ..self.settings.clone()
                }
                .normalized();

                if let Err(err) = save_settings(&self.settings, &self.paths.settings_file()) {
                    return self.show_toast("Errore salvataggio", err.to_string(), true);
                }
                if self.preset_mode == PresetMode::Cycle {
                    self.apply_preset_range(PresetMode::Cycle, self.cycle_offset);
                }
                self.refresh_from_storage();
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
            Message::DisconnectAccount(clear_data) => {
                let _ = clear_saved_session(
                    &self.paths.session_file(),
                    &self.paths.browser_profile_dir(),
                    true,
                );
                if clear_data {
                    let _ = self.storage.clear_all_data();
                    self.settings.active_msisdn.clear();
                    let _ = save_settings(&self.settings, &self.paths.settings_file());
                }
                self.refresh_from_storage();
                let msg = if clear_data {
                    "Sessione rimossa e archivio locale svuotato."
                } else {
                    "Sessione MyTIM scollegata."
                };
                self.show_toast("Account scollegato", msg, false)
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
                iced::exit()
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

    pub fn view(&self) -> Element<'_, Message> {
        let compact = self.window_width < 1160.0;
        let shell_margin: f32 = if compact { 14.0 } else { 20.0 };
        let panel_gap: f32 = if compact { 12.0 } else { 16.0 };

        let main_shell = container(
            column![
                self.view_header(compact),
                self.view_range_bar(compact),
                self.view_workspace(compact, panel_gap),
            ]
            .spacing(panel_gap)
            .width(Length::Fill)
            .height(Length::Fill),
        )
        .width(Length::Fill)
        .height(Length::Fill)
        .padding(shell_margin)
        .style(|_| container::Style {
            background: Some(Background::Color(Palette::SURFACE)),
            ..Default::default()
        });

        let mut layers: Vec<Element<'_, Message>> = vec![main_shell.into()];

        if self.settings_open {
            layers.push(self.view_settings_modal());
        }

        if let Some(toast) = &self.toast {
            layers.push(self.view_toast(toast));
        }

        stack(layers)
            .width(Length::Fill)
            .height(Length::Fill)
            .into()
    }

    fn view_header(&self, compact: bool) -> Element<'_, Message> {
        let icon_box = inset_surface(
            container(
                svg(self.logo_svg.clone())
                    .width(Length::Fixed(28.0))
                    .height(Length::Fixed(28.0)),
            )
            .width(Length::Fill)
            .height(Length::Fill)
            .center_x(Length::Fill)
            .center_y(Length::Fill),
        )
        .radius(Palette::RADIUS_MD)
        .depth(5.2)
        .border_color(Palette::ACCENT_LINE)
        .width(Length::Fixed(42.0))
        .height(Length::Fixed(42.0));

        let msisdn = self.active_msisdn();
        let subtitle = if self.syncing && !self.sync_status_text.is_empty() {
            self.sync_status_text.clone()
        } else if msisdn.is_empty() {
            "Collega il tuo account MyTIM per iniziare".to_string()
        } else if !self.last_sync_at.is_empty() {
            format!(
                "{} · Aggiornato {}",
                format_msisdn(&msisdn),
                self.last_sync_at
            )
        } else {
            format_msisdn(&msisdn)
        };

        let brand_block = row![
            icon_box,
            column![
                text(AppMeta::DISPLAY_NAME)
                    .size(self.px(16.0))
                    .font(Palette::FONT_SEMIBOLD)
                    .color(Palette::TEXT_PRIMARY),
                text(subtitle)
                    .size(self.px(11.0))
                    .font(Palette::FONT_REGULAR)
                    .color(if self.syncing {
                        Palette::ACCENT
                    } else {
                        Palette::TEXT_SECONDARY
                    }),
            ]
            .spacing(1)
            .width(Length::Fill),
        ]
        .spacing(12)
        .align_y(Alignment::Center)
        .width(Length::Fixed(if compact { 230.0 } else { 285.0 }));

        let preset_opts = |selected: bool| NeuButtonOpts {
            selected,
            text_size: self.px(12.0),
            height: 36.0,
            h_pad: 14.0,
            ..Default::default()
        };

        let mut presets_row = Row::new().spacing(7).align_y(Alignment::Center);
        presets_row = presets_row
            .push(neu_button(
                "Ciclo attivo",
                Some(Message::SelectPreset(PresetMode::Cycle, 0)),
                preset_opts(self.preset_mode == PresetMode::Cycle && self.cycle_offset == 0),
            ))
            .push(neu_button(
                "Ciclo prec.",
                Some(Message::SelectPreset(PresetMode::Cycle, -1)),
                preset_opts(self.preset_mode == PresetMode::Cycle && self.cycle_offset == -1),
            ))
            .push(neu_button(
                "Ultimi 30 gg",
                Some(Message::SelectPreset(PresetMode::Last30, 0)),
                preset_opts(self.preset_mode == PresetMode::Last30),
            ));

        if !compact {
            presets_row = presets_row
                .push(neu_button(
                    "Mese corr.",
                    Some(Message::SelectPreset(PresetMode::MonthCurr, 0)),
                    preset_opts(self.preset_mode == PresetMode::MonthCurr),
                ))
                .push(neu_button(
                    "Mese scorso",
                    Some(Message::SelectPreset(PresetMode::MonthPrev, 0)),
                    preset_opts(self.preset_mode == PresetMode::MonthPrev),
                ));
        }

        let primary_btn = if self.has_data && !self.syncing {
            neu_button_custom(
                row![
                    svg(self.icon_refresh_svg.clone())
                        .width(Length::Fixed(13.0))
                        .height(Length::Fixed(13.0)),
                    text("Aggiorna")
                        .size(self.px(12.0))
                        .font(Palette::FONT_SEMIBOLD),
                ]
                .spacing(6)
                .align_y(Alignment::Center),
                Some(Message::SyncNow),
                NeuButtonOpts {
                    accent: false,
                    enabled: true,
                    text_size: self.px(12.0),
                    width: Length::Fixed(116.0),
                    height: 40.0,
                    h_pad: 8.0,
                    ..Default::default()
                },
            )
        } else {
            let primary_label = if self.syncing {
                "Sincronizzo…"
            } else {
                "Accedi a MyTIM"
            };
            neu_button(
                primary_label,
                Some(if self.has_data {
                    Message::SyncNow
                } else {
                    Message::LoginAndSync
                }),
                NeuButtonOpts {
                    accent: !self.has_data,
                    enabled: !self.syncing,
                    text_size: self.px(12.0),
                    width: Length::Fixed(if self.has_data { 116.0 } else { 148.0 }),
                    height: 40.0,
                    h_pad: 8.0,
                    ..Default::default()
                },
            )
        };

        let csv_btn = neu_button(
            "CSV",
            Some(Message::ExportCsv),
            NeuButtonOpts {
                enabled: self.has_data,
                text_size: self.px(11.0),
                width: Length::Fixed(42.0),
                height: 40.0,
                h_pad: 4.0,
                ..Default::default()
            },
        );

        let settings_btn = neu_button_custom(
            svg(self.icon_gear_svg.clone())
                .width(Length::Fixed(17.0))
                .height(Length::Fixed(17.0)),
            Some(Message::OpenSettings),
            NeuButtonOpts {
                accent: true,
                text_size: self.px(16.0),
                width: Length::Fixed(42.0),
                height: 40.0,
                h_pad: 0.0,
                ..Default::default()
            },
        );

        let bar_row = row![
            brand_block,
            presets_row,
            Space::with_width(Length::Fill),
            primary_btn,
            csv_btn,
            settings_btn,
        ]
        .spacing(if compact { 10 } else { 14 })
        .align_y(Alignment::Center)
        .width(Length::Fill)
        .height(Length::Fill);

        let content: Element<'_, Message> = if self.syncing {
            column![
                container(bar_row)
                    .width(Length::Fill)
                    .height(Length::Fill)
                    .padding(Padding {
                        top: 0.0,
                        right: if compact { 14.0 } else { 18.0 },
                        bottom: 0.0,
                        left: if compact { 14.0 } else { 20.0 },
                    }),
                container(
                    container(Space::new(Length::Fill, Length::Fixed(3.0))).style(|_| {
                        container::Style {
                            background: Some(Background::Color(Palette::ACCENT)),
                            border: Border {
                                radius: 2.0.into(),
                                ..Default::default()
                            },
                            ..Default::default()
                        }
                    })
                )
                .width(Length::Fill)
                .padding(Padding {
                    top: 0.0,
                    right: 22.0,
                    bottom: 5.0,
                    left: 22.0,
                }),
            ]
            .into()
        } else {
            container(bar_row)
                .width(Length::Fill)
                .height(Length::Fill)
                .padding(Padding {
                    top: 0.0,
                    right: if compact { 14.0 } else { 18.0 },
                    bottom: 0.0,
                    left: if compact { 14.0 } else { 20.0 },
                })
                .into()
        };

        raised_strong(content)
            .radius(Palette::RADIUS_LG)
            .width(Length::Fill)
            .height(Length::Fixed(76.0))
            .into()
    }

    fn view_range_bar(&self, compact: bool) -> Element<'_, Message> {
        let prev_btn = neu_button_custom(
            svg(self.icon_prev_svg.clone())
                .width(Length::Fixed(13.0))
                .height(Length::Fixed(13.0)),
            Some(Message::StepCycle(-1)),
            NeuButtonOpts {
                text_size: self.px(11.0),
                width: Length::Fixed(34.0),
                height: 34.0,
                h_pad: 0.0,
                ..Default::default()
            },
        );
        let next_btn = neu_button_custom(
            svg(self.icon_next_svg.clone())
                .width(Length::Fixed(13.0))
                .height(Length::Fixed(13.0)),
            Some(Message::StepCycle(1)),
            NeuButtonOpts {
                text_size: self.px(11.0),
                width: Length::Fixed(34.0),
                height: 34.0,
                h_pad: 0.0,
                ..Default::default()
            },
        );

        let range_label = format_range_label_it(self.start_date, self.end_date);
        let range_pill = inset_surface(
            container(
                text(range_label)
                    .size(self.px(13.0))
                    .font(Palette::FONT_SEMIBOLD)
                    .color(Palette::TEXT_PRIMARY),
            )
            .width(Length::Fill)
            .height(Length::Fill)
            .center_x(Length::Fill)
            .center_y(Length::Fill)
            .padding([0, 14]),
        )
        .radius(Palette::RADIUS_SM)
        .depth(4.5)
        .width(Length::Fixed(196.0))
        .height(Length::Fixed(34.0));

        let mut left_group = row![prev_btn, range_pill, next_btn]
            .spacing(10)
            .align_y(Alignment::Center);

        if !compact {
            let ren_badge = inset_surface(
                container(
                    text(format!("Rinnovo giorno {}", self.settings.renewal_day))
                        .size(self.px(11.0))
                        .font(Palette::FONT_REGULAR)
                        .color(Palette::TEXT_SECONDARY),
                )
                .height(Length::Fill)
                .center_y(Length::Fill)
                .padding([0, 12]),
            )
            .radius(15.0)
            .depth(4.0)
            .height(Length::Fixed(30.0));
            left_group = left_group.push(ren_badge);
        }

        let from_field = inset_surface(
            text_input("15/11/2026", &self.from_date_input)
                .on_input(Message::FromDateChanged)
                .on_submit(Message::ApplyCustomRange)
                .align_x(Alignment::Center)
                .size(self.px(13.0))
                .font(Palette::FONT_REGULAR)
                .padding([6, 10])
                .style(suite_ui::styles::neu_text_input),
        )
        .radius(Palette::RADIUS_MD)
        .depth(6.0)
        .width(Length::Fixed(112.0))
        .height(Length::Fixed(34.0));

        let to_field = inset_surface(
            text_input("14/12/2026", &self.to_date_input)
                .on_input(Message::ToDateChanged)
                .on_submit(Message::ApplyCustomRange)
                .align_x(Alignment::Center)
                .size(self.px(13.0))
                .font(Palette::FONT_REGULAR)
                .padding([6, 10])
                .style(suite_ui::styles::neu_text_input),
        )
        .radius(Palette::RADIUS_MD)
        .depth(6.0)
        .width(Length::Fixed(112.0))
        .height(Length::Fixed(34.0));

        let apply_btn = neu_button(
            "Applica",
            Some(Message::ApplyCustomRange),
            NeuButtonOpts {
                accent: self.preset_mode == PresetMode::Custom,
                text_size: self.px(12.0),
                width: Length::Fixed(78.0),
                height: 34.0,
                h_pad: 8.0,
                ..Default::default()
            },
        );

        let bar_row = row![
            left_group,
            Space::with_width(Length::Fill),
            text("DAL")
                .size(self.px(10.0))
                .font(Palette::FONT_BOLD)
                .color(Palette::TEXT_MUTED),
            from_field,
            text("AL")
                .size(self.px(10.0))
                .font(Palette::FONT_BOLD)
                .color(Palette::TEXT_MUTED),
            to_field,
            apply_btn,
        ]
        .spacing(10)
        .align_y(Alignment::Center)
        .width(Length::Fill)
        .height(Length::Fill);

        raised_soft(bar_row)
            .radius(Palette::RADIUS_MD)
            .padding(Padding {
                top: 0.0,
                right: 16.0,
                bottom: 0.0,
                left: 16.0,
            })
            .width(Length::Fill)
            .height(Length::Fixed(58.0))
            .into()
    }

    fn view_workspace(&self, compact: bool, panel_gap: f32) -> Element<'_, Message> {
        let left_width = if compact { 330.0 } else { 376.0 };

        let left_col = column![self.view_gauge_card(), self.view_kpi_card(),]
            .spacing(panel_gap)
            .width(Length::Fixed(left_width))
            .height(Length::Fill);

        let right_col: Element<'_, Message> = if !self.has_data {
            self.view_welcome_card()
        } else {
            column![self.view_chart_card(), self.view_daily_list_card(),]
                .spacing(panel_gap)
                .width(Length::Fill)
                .height(Length::Fill)
                .into()
        };

        row![left_col, right_col]
            .spacing(panel_gap)
            .width(Length::Fill)
            .height(Length::Fill)
            .into()
    }

    fn view_gauge_card(&self) -> Element<'_, Message> {
        let is_over = self.summary.is_over_limit();
        let used_label = format_gb(self.summary.used_gb(), 2);
        let remaining_label = if is_over {
            format!("+{}", format_gb(self.summary.over_limit_gb(), 2))
        } else {
            format_gb(self.summary.remaining_gb(), 2)
        };
        let limit_txt = format_gb(self.summary.limit_gb, 0);
        let caption = if is_over {
            format!("oltre la soglia di {limit_txt}")
        } else {
            format!("rimasti su {limit_txt}")
        };
        let pct_text = format!("{} usato", format_percent_it(self.summary.usage_percent()));

        let header = row![
            column![
                text("SOGLIA GIGA")
                    .size(self.px(10.0))
                    .font(Palette::FONT_BOLD)
                    .color(Palette::TEXT_MUTED),
                text("Consumo periodo")
                    .size(self.px(16.0))
                    .font(Palette::FONT_SEMIBOLD)
                    .color(Palette::TEXT_PRIMARY),
            ]
            .spacing(1),
            Space::with_width(Length::Fill),
            text(used_label)
                .size(self.px(16.0))
                .font(Palette::FONT_BOLD)
                .color(if is_over {
                    Palette::DANGER
                } else {
                    Palette::ACCENT
                }),
        ]
        .align_y(Alignment::Center)
        .width(Length::Fill);

        let pct_pill = inset_surface(
            container(
                text(pct_text)
                    .size(self.px(11.0))
                    .font(Palette::FONT_SEMIBOLD)
                    .color(if is_over {
                        Palette::DANGER
                    } else {
                        Palette::ACCENT
                    }),
            )
            .height(Length::Fill)
            .center_y(Length::Fill)
            .padding([0, 11]),
        )
        .radius(12.0)
        .depth(4.5)
        .active(is_over)
        .height(Length::Fixed(24.0));

        let center_text = container(
            column![
                text(if is_over {
                    "OLTRE SOGLIA"
                } else {
                    "DISPONIBILI"
                })
                .size(self.px(10.0))
                .font(Palette::FONT_BOLD)
                .color(if is_over {
                    Palette::DANGER
                } else {
                    Palette::TEXT_MUTED
                }),
                text(remaining_label)
                    .size(self.px(24.0))
                    .font(Palette::FONT_BOLD)
                    .color(if is_over {
                        Palette::DANGER
                    } else {
                        Palette::TEXT_PRIMARY
                    }),
                text(caption)
                    .size(self.px(12.0))
                    .font(Palette::FONT_REGULAR)
                    .color(Palette::TEXT_SECONDARY),
                Space::with_height(4),
                pct_pill,
            ]
            .spacing(3)
            .align_x(Alignment::Center),
        )
        .width(Length::Fill)
        .height(Length::Fill)
        .center_x(Length::Fill)
        .center_y(Length::Fill)
        .padding(Padding {
            top: 16.0,
            right: 0.0,
            bottom: 0.0,
            left: 0.0,
        });

        let gauge = stack![
            usage_gauge_canvas(self.summary.usage_percent() as f32, is_over),
            center_text,
        ]
        .width(Length::Fill)
        .height(Length::Fill);

        raised_strong(
            column![header, gauge]
                .spacing(6)
                .width(Length::Fill)
                .height(Length::Fill),
        )
        .radius(Palette::RADIUS_XL)
        .padding(18)
        .width(Length::Fill)
        .height(Length::Fixed(300.0))
        .into()
    }

    fn view_kpi_card(&self) -> Element<'_, Message> {
        let is_over = self.summary.is_over_limit();
        let proj_over = self.summary.elapsed_days > 0
            && self.summary.projected_total_gb() > self.summary.limit_gb;

        let avg_val = format!("{}/g", format_gb(self.summary.avg_daily_gb(), 2));
        let budget_sub = format!(
            "Budget: {}/g",
            format_gb(self.summary.ideal_daily_budget_gb(), 2)
        );

        let allow_val = if self.summary.remaining_days <= 0 {
            "Periodo concluso".to_string()
        } else if is_over {
            "Soglia superata".to_string()
        } else {
            format!(
                "{}/g",
                format_gb(self.summary.daily_allowance_remaining_gb(), 2)
            )
        };
        let allow_sub = if self.summary.remaining_days <= 0 {
            format!("{} giorni totali", self.summary.total_days)
        } else if self.summary.remaining_days == 1 {
            "per l'ultimo giorno".to_string()
        } else {
            format!("per i prossimi {} giorni", self.summary.remaining_days)
        };

        let proj_val = if self.summary.elapsed_days <= 0 {
            "—".to_string()
        } else {
            format!("~{}", format_gb(self.summary.projected_total_gb(), 1))
        };
        let proj_sub = if proj_over {
            "Ritmo sopra soglia".to_string()
        } else {
            format!("Entro i {}", format_gb(self.summary.limit_gb, 0))
        };

        let (peak_val, peak_sub) = match &self.summary.peak_day {
            Some(p) => (format_gb(p.total_gb(), 2), format_date_short_it(p.day)),
            None => ("—".to_string(), "Nessun dato nel periodo".to_string()),
        };

        let tile = |eyebrow: &'static str,
                    val: String,
                    val_col: Color,
                    sub: String,
                    sub_col: Color,
                    active: bool|
         -> Element<'_, Message> {
            inset_surface(
                column![
                    text(eyebrow)
                        .size(self.px(9.5))
                        .font(Palette::FONT_BOLD)
                        .color(Palette::TEXT_MUTED),
                    text(val)
                        .size(self.px(17.0))
                        .font(Palette::FONT_BOLD)
                        .color(val_col),
                    text(sub)
                        .size(self.px(10.5))
                        .font(Palette::FONT_REGULAR)
                        .color(sub_col),
                ]
                .spacing(4)
                .width(Length::Fill),
            )
            .radius(Palette::RADIUS_MD)
            .depth(5.5)
            .active(active)
            .padding(12)
            .width(Length::Fill)
            .height(Length::Fill)
            .into()
        };

        let grid_row1 = row![
            tile(
                "MEDIA / GIORNO",
                avg_val,
                Palette::TEXT_PRIMARY,
                budget_sub,
                Palette::TEXT_SECONDARY,
                false,
            ),
            tile(
                "MARGINE / GIORNO",
                allow_val,
                if is_over {
                    Palette::DANGER
                } else {
                    Palette::ACCENT
                },
                allow_sub,
                Palette::TEXT_SECONDARY,
                is_over,
            ),
        ]
        .spacing(10)
        .width(Length::Fill)
        .height(Length::Fill);

        let grid_row2 = row![
            tile(
                "PROIEZIONE CICLO",
                proj_val,
                if proj_over {
                    Palette::DANGER
                } else {
                    Palette::TEXT_PRIMARY
                },
                proj_sub,
                if proj_over {
                    Palette::DANGER
                } else {
                    Palette::SUCCESS
                },
                proj_over,
            ),
            tile(
                "PICCO GIORNALIERO",
                peak_val,
                Palette::TEXT_PRIMARY,
                peak_sub,
                Palette::TEXT_SECONDARY,
                false,
            ),
        ]
        .spacing(10)
        .width(Length::Fill)
        .height(Length::Fill);

        let archive_text = match self.data_bounds {
            (Some(first), Some(last)) => format!(
                "Archivio locale: {} – {} · {} blocchi TIM",
                format_date_it(first),
                format_date_it(last),
                format_int_it(self.total_movements_count)
            ),
            _ => "Archivio locale vuoto".to_string(),
        };

        let mut footer = column![
            text(archive_text)
                .size(self.px(10.5))
                .font(Palette::FONT_REGULAR)
                .color(Palette::TEXT_MUTED)
                .wrapping(text::Wrapping::None),
        ]
        .spacing(2)
        .width(Length::Fill);

        if !self.last_renewal_label.is_empty() {
            let mut full = format!("Ultimo rinnovo: {}", self.last_renewal_label);
            if full.chars().count() > 54 {
                full = format!("{}…", full.chars().take(53).collect::<String>());
            }
            footer = footer.push(
                text(full)
                    .size(self.px(10.5))
                    .font(Palette::FONT_REGULAR)
                    .color(Palette::TEXT_MUTED)
                    .wrapping(text::Wrapping::None),
            );
        }

        raised_strong(
            column![
                column![grid_row1, grid_row2]
                    .spacing(10)
                    .width(Length::Fill)
                    .height(Length::Fill),
                footer,
            ]
            .spacing(12)
            .width(Length::Fill)
            .height(Length::Fill),
        )
        .radius(Palette::RADIUS_XL)
        .padding(16)
        .width(Length::Fill)
        .height(Length::Fill)
        .into()
    }

    fn view_welcome_card(&self) -> Element<'_, Message> {
        let icon_tile = inset_surface(
            container(
                svg(self.logo_svg.clone())
                    .width(Length::Fixed(46.0))
                    .height(Length::Fixed(46.0)),
            )
            .width(Length::Fill)
            .height(Length::Fill)
            .center_x(Length::Fill)
            .center_y(Length::Fill),
        )
        .radius(22.0)
        .depth(6.0)
        .active(true)
        .width(Length::Fixed(74.0))
        .height(Length::Fixed(74.0));

        let cta = neu_button(
            if self.syncing {
                "Accesso in corso…"
            } else {
                "Accedi a MyTIM e sincronizza"
            },
            Some(Message::LoginAndSync),
            NeuButtonOpts {
                accent: true,
                enabled: !self.syncing,
                text_size: self.px(14.0),
                width: Length::Fixed(260.0),
                height: 46.0,
                ..Default::default()
            },
        );

        let inner = container(
            column![
                icon_tile,
                text("Collega il tuo account MyTIM")
                    .size(self.px(21.0))
                    .font(Palette::FONT_SEMIBOLD)
                    .color(Palette::TEXT_PRIMARY)
                    .align_x(Alignment::Center),
                text("Si aprirà una finestra Chromium su mytim.tim.it dove potrai effettuare l'accesso in sicurezza. L'app raggrupperà automaticamente tutti i blocchi da 192 MB per giorno e salverà lo storico in locale.")
                    .size(self.px(13.0))
                    .font(Palette::FONT_REGULAR)
                    .color(Palette::TEXT_SECONDARY)
                    .align_x(Alignment::Center),
                Space::with_height(6),
                cta,
            ]
            .spacing(14)
            .align_x(Alignment::Center)
            .max_width(460.0),
        )
        .width(Length::Fill)
        .height(Length::Fill)
        .center_x(Length::Fill)
        .center_y(Length::Fill)
        .padding(30);

        raised_strong(inner)
            .radius(Palette::RADIUS_XL)
            .width(Length::Fill)
            .height(Length::Fill)
            .into()
    }

    fn view_chart_card(&self) -> Element<'_, Message> {
        let budget_label = format!("{}/g", format_gb(self.summary.ideal_daily_budget_gb(), 2));

        let legend = row![
            row![
                container(Space::new(10, 10)).style(|_| container::Style {
                    background: Some(Background::Color(Palette::ACCENT)),
                    border: Border {
                        radius: 3.0.into(),
                        ..Default::default()
                    },
                    ..Default::default()
                }),
                text("GB / giorno")
                    .size(self.px(11.0))
                    .font(Palette::FONT_REGULAR)
                    .color(Palette::TEXT_SECONDARY),
            ]
            .spacing(5)
            .align_y(Alignment::Center),
            row![
                container(Space::new(12, 2)).style(|_| container::Style {
                    background: Some(Background::Color(Color {
                        a: 0.7,
                        ..Palette::ACCENT
                    })),
                    ..Default::default()
                }),
                text(format!("Budget {budget_label}"))
                    .size(self.px(11.0))
                    .font(Palette::FONT_REGULAR)
                    .color(Palette::TEXT_SECONDARY),
            ]
            .spacing(5)
            .align_y(Alignment::Center),
        ]
        .spacing(12)
        .align_y(Alignment::Center);

        let header = row![
            column![
                text("ANDAMENTO GIORNALIERO")
                    .size(self.px(10.0))
                    .font(Palette::FONT_BOLD)
                    .color(Palette::TEXT_MUTED),
                text("Consumo giorno per giorno")
                    .size(self.px(16.0))
                    .font(Palette::FONT_SEMIBOLD)
                    .color(Palette::TEXT_PRIMARY),
            ]
            .spacing(1),
            Space::with_width(Length::Fill),
            legend,
        ]
        .align_y(Alignment::Center)
        .width(Length::Fill);

        let chart = daily_bar_chart(
            &self.chart_points,
            self.summary.ideal_daily_budget_gb(),
            &self.selected_day_iso,
            self.font_scale(),
            Message::SelectDay,
        );

        raised_strong(
            column![header, chart]
                .spacing(8)
                .width(Length::Fill)
                .height(Length::Fill),
        )
        .radius(Palette::RADIUS_XL)
        .padding(18)
        .width(Length::Fill)
        .height(Length::Fixed(256.0))
        .into()
    }

    fn view_daily_list_card(&self) -> Element<'_, Message> {
        let meta = format!(
            "{} giorni · {} blocchi TIM raggruppati",
            self.summary.total_days,
            format_int_it(self.summary.total_blocks)
        );

        let filter_opts = |selected: bool| NeuButtonOpts {
            selected,
            text_size: self.px(11.0),
            height: 32.0,
            h_pad: 12.0,
            ..Default::default()
        };

        let header = row![
            column![
                text("DETTAGLIO GIORNALIERO")
                    .size(self.px(10.0))
                    .font(Palette::FONT_BOLD)
                    .color(Palette::TEXT_MUTED),
                text(meta)
                    .size(self.px(12.0))
                    .font(Palette::FONT_REGULAR)
                    .color(Palette::TEXT_SECONDARY),
            ]
            .spacing(1),
            Space::with_width(Length::Fill),
            neu_button(
                "Recenti",
                Some(Message::SetSortMode(SortMode::DateDesc)),
                filter_opts(self.sort_mode == SortMode::DateDesc),
            ),
            neu_button(
                "Cronologico",
                Some(Message::SetSortMode(SortMode::DateAsc)),
                filter_opts(self.sort_mode == SortMode::DateAsc),
            ),
            neu_button(
                "Più alti",
                Some(Message::SetSortMode(SortMode::UsageDesc)),
                filter_opts(self.sort_mode == SortMode::UsageDesc),
            ),
            neu_button(
                if self.hide_zero_days {
                    "Mostra 0 GB"
                } else {
                    "Solo attivi"
                },
                Some(Message::ToggleHideZeroDays),
                filter_opts(self.hide_zero_days),
            ),
        ]
        .spacing(8)
        .align_y(Alignment::Center)
        .width(Length::Fill);

        let mut list_col = Column::new().spacing(6).width(Length::Fill);
        for item in &self.rows {
            list_col = list_col.push(self.view_daily_row(item));
        }

        let scroll = scrollable(list_col)
            .width(Length::Fill)
            .height(Length::Fill)
            .style(suite_ui::styles::neu_scrollbar);

        raised_strong(
            column![header, scroll]
                .spacing(10)
                .width(Length::Fill)
                .height(Length::Fill),
        )
        .radius(Palette::RADIUS_XL)
        .padding(18)
        .width(Length::Fill)
        .height(Length::Fill)
        .into()
    }

    fn view_daily_row<'a>(&'a self, item: &'a DailyRowItem) -> Element<'a, Message> {
        let row_selected = self.selected_day_iso == item.iso_date;

        let mut date_group = Row::new()
            .spacing(6)
            .align_y(Alignment::Center)
            .width(Length::Fixed(168.0));

        date_group = date_group.push(
            text(&item.date_label)
                .size(self.px(12.5))
                .font(if item.is_today || row_selected {
                    Palette::FONT_SEMIBOLD
                } else {
                    Palette::FONT_REGULAR
                })
                .color(if item.is_today || row_selected {
                    Palette::ACCENT
                } else {
                    Palette::TEXT_PRIMARY
                }),
        );

        if item.is_peak {
            date_group = date_group.push(container(Space::new(6, 6)).style(|_| container::Style {
                background: Some(Background::Color(Palette::DANGER)),
                border: Border {
                    radius: 3.0.into(),
                    ..Default::default()
                },
                ..Default::default()
            }));
        }

        let bar = row_usage_bar(item.ratio, item.over_budget);

        let blocks_txt = container(
            text(&item.blocks_label)
                .size(self.px(11.0))
                .font(Palette::FONT_REGULAR)
                .color(Palette::TEXT_MUTED),
        )
        .width(Length::Fixed(94.0))
        .align_x(Alignment::End);

        let vol_color = if item.ratio > 0.0 {
            if item.over_budget {
                Palette::DANGER
            } else {
                Palette::TEXT_PRIMARY
            }
        } else {
            Palette::TEXT_MUTED
        };
        let vol_txt = container(
            text(&item.formatted_volume)
                .size(self.px(13.0))
                .font(if item.ratio > 0.0 {
                    Palette::FONT_BOLD
                } else {
                    Palette::FONT_REGULAR
                })
                .color(vol_color),
        )
        .width(Length::Fixed(82.0))
        .align_x(Alignment::End);

        let inner = row![date_group, bar, blocks_txt, vol_txt]
            .spacing(12)
            .align_y(Alignment::Center)
            .width(Length::Fill)
            .height(Length::Fill);

        let surface = inset_surface(inner)
            .radius(Palette::RADIUS_SM)
            .depth(4.5)
            .selected(row_selected)
            .active(item.is_today)
            .padding(Padding {
                top: 0.0,
                right: 14.0,
                bottom: 0.0,
                left: 14.0,
            })
            .width(Length::Fill)
            .height(Length::Fixed(46.0));

        button(surface)
            .padding(0)
            .width(Length::Fill)
            .style(|_, _| button::Style {
                background: None,
                ..Default::default()
            })
            .on_press(Message::SelectDay(item.iso_date.clone()))
            .into()
    }

    fn view_settings_modal(&self) -> Element<'_, Message> {
        let modal_w = (self.window_width - 70.0).clamp(360.0, 590.0);
        let modal_h = (self.window_height - 70.0).clamp(400.0, 620.0);

        let header = row![
            column![
                text("PREFERENZE")
                    .size(self.px(10.0))
                    .font(Palette::FONT_BOLD)
                    .color(Palette::TEXT_MUTED),
                text("Impostazioni Dashboard TIM")
                    .size(self.px(20.0))
                    .font(Palette::FONT_SEMIBOLD)
                    .color(Palette::TEXT_PRIMARY),
            ]
            .spacing(2),
            Space::with_width(Length::Fill),
            neu_button(
                "×",
                Some(Message::CloseSettings),
                NeuButtonOpts {
                    text_size: self.px(17.0),
                    width: Length::Fixed(38.0),
                    height: 38.0,
                    h_pad: 0.0,
                    ..Default::default()
                },
            ),
        ]
        .align_y(Alignment::Center)
        .width(Length::Fill);

        // Card 1: Monthly limit + renewal day
        let limit_field = inset_surface(
            text_input("600", &self.draft.limit_text)
                .on_input(Message::DraftLimitChanged)
                .on_submit(Message::SaveSettingsModal)
                .size(self.px(13.0))
                .padding([8, 12])
                .style(suite_ui::styles::neu_text_input),
        )
        .radius(Palette::RADIUS_MD)
        .depth(6.0)
        .width(Length::Fill)
        .height(Length::Fixed(38.0));

        let renewal_field = inset_surface(
            text_input("15", &self.draft.renewal_text)
                .on_input(Message::DraftRenewalChanged)
                .on_submit(Message::SaveSettingsModal)
                .size(self.px(13.0))
                .padding([8, 12])
                .style(suite_ui::styles::neu_text_input),
        )
        .radius(Palette::RADIUS_MD)
        .depth(6.0)
        .width(Length::Fill)
        .height(Length::Fixed(38.0));

        let card_limits = inset_surface(
            row![
                column![
                    text("SOGLIA MENSILE (GB)")
                        .size(self.px(10.0))
                        .font(Palette::FONT_BOLD)
                        .color(Palette::TEXT_MUTED),
                    limit_field,
                ]
                .spacing(6)
                .width(Length::Fill),
                column![
                    text("GIORNO RINNOVO (1–31)")
                        .size(self.px(10.0))
                        .font(Palette::FONT_BOLD)
                        .color(Palette::TEXT_MUTED),
                    renewal_field,
                ]
                .spacing(6)
                .width(Length::Fill),
            ]
            .spacing(16)
            .width(Length::Fill),
        )
        .radius(Palette::RADIUS_MD)
        .depth(5.5)
        .padding(16)
        .width(Length::Fill);

        // Card 2: Toggles
        let divider =
            container(Space::new(Length::Fill, Length::Fixed(1.0))).style(|_| container::Style {
                background: Some(Background::Color(Palette::LINE)),
                ..Default::default()
            });

        let card_toggles = inset_surface(
            column![
                row![
                    column![
                        text("Rileva automaticamente il giorno di rinnovo")
                            .size(self.px(13.0))
                            .font(Palette::FONT_MEDIUM)
                            .color(Palette::TEXT_PRIMARY),
                        text("Usa i rinnovi offerta trovati su MyTIM per allineare il ciclo.")
                            .size(self.px(11.0))
                            .font(Palette::FONT_REGULAR)
                            .color(Palette::TEXT_SECONDARY),
                    ]
                    .spacing(2)
                    .width(Length::Fill),
                    neu_toggle(
                        self.draft.auto_detect_renewal,
                        Message::ToggleDraftAutoRenewal,
                    ),
                ]
                .align_y(Alignment::Center)
                .width(Length::Fill),
                divider,
                row![
                    column![
                        text("Sincronizza anche i 2 mesi precedenti")
                            .size(self.px(13.0))
                            .font(Palette::FONT_MEDIUM)
                            .color(Palette::TEXT_PRIMARY),
                        text("Scarica PROF16, PROF17 e PROF18 per coprire cicli a cavallo di più mesi.")
                            .size(self.px(11.0))
                            .font(Palette::FONT_REGULAR)
                            .color(Palette::TEXT_SECONDARY),
                    ]
                    .spacing(2)
                    .width(Length::Fill),
                    neu_toggle(
                        self.draft.sync_history_months,
                        Message::ToggleDraftSyncHistory,
                    ),
                ]
                .align_y(Alignment::Center)
                .width(Length::Fill),
            ]
            .spacing(14)
            .width(Length::Fill),
        )
        .radius(Palette::RADIUS_MD)
        .depth(5.5)
        .padding(16)
        .width(Length::Fill);

        // Card 3: Font scale
        let card_font = inset_surface(
            row![
                column![
                    text("Dimensione testo interfaccia")
                        .size(self.px(13.0))
                        .font(Palette::FONT_MEDIUM)
                        .color(Palette::TEXT_PRIMARY),
                    text(format!(
                        "{}%",
                        (self.draft.font_scale * 100.0).round() as i32
                    ))
                    .size(self.px(11.0))
                    .font(Palette::FONT_BOLD)
                    .color(Palette::ACCENT),
                ]
                .spacing(2)
                .width(Length::Fill),
                neu_button(
                    "−",
                    Some(Message::AdjustDraftFontScale(-0.05)),
                    NeuButtonOpts {
                        width: Length::Fixed(36.0),
                        height: 34.0,
                        h_pad: 0.0,
                        ..Default::default()
                    },
                ),
                neu_button(
                    "100%",
                    Some(Message::ResetDraftFontScale),
                    NeuButtonOpts {
                        text_size: self.px(11.0),
                        width: Length::Fixed(56.0),
                        height: 34.0,
                        h_pad: 4.0,
                        ..Default::default()
                    },
                ),
                neu_button(
                    "+",
                    Some(Message::AdjustDraftFontScale(0.05)),
                    NeuButtonOpts {
                        width: Length::Fixed(36.0),
                        height: 34.0,
                        h_pad: 0.0,
                        ..Default::default()
                    },
                ),
            ]
            .spacing(10)
            .align_y(Alignment::Center)
            .width(Length::Fill),
        )
        .radius(Palette::RADIUS_MD)
        .depth(5.5)
        .padding([12, 16])
        .width(Length::Fill);

        let mut form_col = Column::new()
            .spacing(14)
            .width(Length::Fill)
            .push(card_limits)
            .push(card_toggles)
            .push(card_font);

        // Optional multi-SIM selector
        if self.sim_lines.len() > 1 {
            let active = self.active_msisdn();
            let mut sims_row = Row::new()
                .spacing(8)
                .align_y(Alignment::Center)
                .width(Length::Fill)
                .push(
                    text("LINEA ATTIVA")
                        .size(self.px(10.0))
                        .font(Palette::FONT_BOLD)
                        .color(Palette::TEXT_MUTED),
                )
                .push(Space::with_width(Length::Fill));

            for line in &self.sim_lines {
                sims_row = sims_row.push(neu_button(
                    format_msisdn(&line.msisdn),
                    Some(Message::SelectSimLine(line.msisdn.clone())),
                    NeuButtonOpts {
                        selected: line.msisdn == active,
                        text_size: self.px(12.0),
                        height: 34.0,
                        ..Default::default()
                    },
                ));
            }

            form_col = form_col.push(
                inset_surface(sims_row)
                    .radius(Palette::RADIUS_MD)
                    .depth(5.5)
                    .padding([14, 16])
                    .width(Length::Fill),
            );
        }

        // Card 4: Account MyTIM
        let msisdn = self.active_msisdn();
        let msisdn_fmt = if msisdn.is_empty() {
            "Nessuna linea collegata".to_string()
        } else {
            format_msisdn(&msisdn)
        };
        let sess_suffix = if self.has_session {
            " · Sessione salvata"
        } else {
            " · Accesso richiesto"
        };

        let card_account = inset_surface(
            column![
                column![
                    text("ACCOUNT MYTIM")
                        .size(self.px(10.0))
                        .font(Palette::FONT_BOLD)
                        .color(Palette::TEXT_MUTED),
                    text(format!("{msisdn_fmt}{sess_suffix}"))
                        .size(self.px(12.0))
                        .font(Palette::FONT_REGULAR)
                        .color(Palette::TEXT_SECONDARY),
                ]
                .spacing(2),
                row![
                    neu_button(
                        "Riconnetti MyTIM",
                        Some(Message::ReconnectFromSettings),
                        NeuButtonOpts {
                            accent: true,
                            enabled: !self.syncing,
                            text_size: self.px(12.0),
                            width: Length::Fill,
                            height: 36.0,
                            h_pad: 8.0,
                            ..Default::default()
                        },
                    ),
                    neu_button(
                        "Scollega sessione",
                        Some(Message::DisconnectAccount(false)),
                        NeuButtonOpts {
                            enabled: !self.syncing,
                            text_size: self.px(12.0),
                            width: Length::Fill,
                            height: 36.0,
                            h_pad: 8.0,
                            ..Default::default()
                        },
                    ),
                    neu_button(
                        "Svuota archivio",
                        Some(Message::DisconnectAccount(true)),
                        NeuButtonOpts {
                            danger: true,
                            enabled: !self.syncing,
                            text_size: self.px(12.0),
                            width: Length::Fill,
                            height: 36.0,
                            h_pad: 8.0,
                            ..Default::default()
                        },
                    ),
                ]
                .spacing(10)
                .width(Length::Fill),
            ]
            .spacing(10)
            .width(Length::Fill),
        )
        .radius(Palette::RADIUS_MD)
        .depth(5.5)
        .padding(16)
        .width(Length::Fill);

        form_col = form_col.push(card_account);

        let footer_btns = row![
            Space::with_width(Length::Fill),
            neu_button(
                "Annulla",
                Some(Message::CloseSettings),
                NeuButtonOpts {
                    width: Length::Fixed(112.0),
                    height: 40.0,
                    ..Default::default()
                },
            ),
            neu_button(
                "Salva",
                Some(Message::SaveSettingsModal),
                NeuButtonOpts {
                    accent: true,
                    width: Length::Fixed(132.0),
                    height: 40.0,
                    ..Default::default()
                },
            ),
        ]
        .spacing(12)
        .width(Length::Fill);

        let panel = mouse_area(
            raised_strong(
                column![
                    header,
                    scrollable(form_col)
                        .width(Length::Fill)
                        .height(Length::Fill)
                        .style(suite_ui::styles::neu_scrollbar),
                    footer_btns,
                ]
                .spacing(16)
                .width(Length::Fill)
                .height(Length::Fill),
            )
            .radius(Palette::RADIUS_XL)
            .padding(26)
            .width(Length::Fixed(modal_w))
            .height(Length::Fixed(modal_h)),
        )
        .on_press(Message::NoOp);

        mouse_area(
            container(panel)
                .width(Length::Fill)
                .height(Length::Fill)
                .center_x(Length::Fill)
                .center_y(Length::Fill)
                .style(|_| container::Style {
                    background: Some(Background::Color(Color::from_rgba(0.0, 0.0, 0.0, 0.58))),
                    ..Default::default()
                }),
        )
        .on_press(Message::CloseSettings)
        .into()
    }

    fn view_toast<'a>(&'a self, toast: &'a ToastState) -> Element<'a, Message> {
        let bar_color = if toast.error {
            Palette::DANGER
        } else {
            Palette::ACCENT
        };

        let toast_card = raised_soft(
            row![
                container(Space::new(4, Length::Fill)).style(move |_| container::Style {
                    background: Some(Background::Color(bar_color)),
                    border: Border {
                        radius: 2.0.into(),
                        ..Default::default()
                    },
                    ..Default::default()
                }),
                column![
                    text(&toast.title)
                        .size(self.px(13.0))
                        .font(Palette::FONT_BOLD)
                        .color(Palette::TEXT_PRIMARY),
                    text(&toast.message)
                        .size(self.px(11.0))
                        .font(Palette::FONT_REGULAR)
                        .color(Palette::TEXT_SECONDARY),
                ]
                .spacing(4)
                .width(Length::Fill),
            ]
            .spacing(12)
            .width(Length::Fill)
            .height(Length::Fill),
        )
        .radius(Palette::RADIUS_MD)
        .selected(!toast.error)
        .padding([14, 14])
        .width(Length::Fixed(350.0))
        .height(Length::Fixed(86.0));

        container(toast_card)
            .width(Length::Fill)
            .height(Length::Fill)
            .align_x(Alignment::End)
            .align_y(Alignment::End)
            .padding(22)
            .into()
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

            let wait_term = async {
                if let Some(ref mut s) = sigterm {
                    s.recv().await;
                } else {
                    std::future::pending::<()>().await;
                }
            };
            let wait_int = async {
                if let Some(ref mut s) = sigint {
                    s.recv().await;
                } else {
                    std::future::pending::<()>().await;
                }
            };

            tokio::select! {
                _ = wait_term => {}
                _ = wait_int => {}
            }
            let _ = output.send(Message::SignalQuit).await;

            // Keep stream alive until app exits
            std::future::pending::<()>().await;
        },
    )
}
