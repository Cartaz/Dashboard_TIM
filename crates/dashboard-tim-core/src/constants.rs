//! Global application constants, MyTIM API defaults, and UI constraints.

pub struct AppMeta;

impl AppMeta {
    pub const NAME: &'static str = "dashboard-tim";
    pub const DISPLAY_NAME: &'static str = "Dashboard TIM";
    pub const VERSION: &'static str = env!("CARGO_PKG_VERSION");
}

pub struct TimDefaults;

impl TimDefaults {
    pub const API_BASE_URL: &'static str = "https://api.tim.it";
    pub const MYTIM_TRAFFIC_URL: &'static str =
        "https://mytim.tim.it/it/estratto-conto.html#/traffico";
    pub const MYTIM_ORIGIN: &'static str = "https://mytim.tim.it";

    pub const REQUEST_TIMEOUT_SECONDS: u64 = 30;
    pub const LOGIN_TIMEOUT_SECONDS: u64 = 300;
    pub const SILENT_REFRESH_TIMEOUT_SECONDS: u64 = 20;

    /// Temporal profiles exposed by MyTIM's Movimenti > Traffico:
    /// PROF16 = last 30 days, PROF17 = previous month, PROF18 = two months ago.
    pub const DEFAULT_PROFILES: &'static [&'static str] = &["PROF16", "PROF17", "PROF18"];
    pub const QUICK_PROFILES: &'static [&'static str] = &["PROF16"];

    pub const DEFAULT_MONTHLY_LIMIT_GB: f64 = 600.0;
    pub const MIN_MONTHLY_LIMIT_GB: f64 = 1.0;
    pub const MAX_MONTHLY_LIMIT_GB: f64 = 10_000.0;
    pub const DEFAULT_RENEWAL_DAY: u8 = 1;
    /// Longest custom range the dashboard renders (one leap year).
    pub const MAX_RANGE_DAYS: i32 = 366;

    pub const BYTES_PER_KB: u64 = 1024;
    pub const BYTES_PER_MB: u64 = 1024 * 1024;
    pub const BYTES_PER_GB: u64 = 1024 * 1024 * 1024;
    pub const BYTES_PER_TB: u64 = 1024 * 1024 * 1024 * 1024;

    pub const USER_AGENT: &'static str = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 \
         (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
}

pub struct UIConstraints;

impl UIConstraints {
    pub const WINDOW_MIN_WIDTH: u32 = 980;
    pub const WINDOW_MIN_HEIGHT: u32 = 660;
    pub const WINDOW_DEFAULT_WIDTH: u32 = 1280;
    pub const WINDOW_DEFAULT_HEIGHT: u32 = 820;
    pub const WINDOW_MAX_DIMENSION: u32 = 32_768;
    pub const MIN_FONT_SCALE: f64 = 0.85;
    pub const MAX_FONT_SCALE: f64 = 1.35;
}
