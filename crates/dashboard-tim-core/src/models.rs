//! Typed domain models, error types, and persistent settings/session structures.

use jiff::civil::Date;
use serde::Serialize;

use crate::constants::{TimDefaults, UIConstraints};

#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum DashboardError {
    #[error("{0}")]
    Auth(String),
    #[error("{0}")]
    Api(String),
    /// MyTIM answered, but says it has no data for the request.
    #[error("{0}")]
    Unavailable(String),
    #[error("Operazione annullata.")]
    Cancelled,
    #[error("{0}")]
    Storage(String),
    #[error("{0}")]
    Io(String),
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SimLine {
    pub msisdn: String,
    pub status: String,
    pub line_type: String,
    pub active: bool,
}

impl SimLine {
    pub fn new(msisdn: impl Into<String>) -> Self {
        Self {
            msisdn: msisdn.into(),
            status: "ATTIVO".to_string(),
            line_type: "PP".to_string(),
            active: true,
        }
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct DataMovement {
    pub msisdn: String,
    /// Local ISO-8601 datetime e.g. "2026-11-28T12:51:01".
    pub event_datetime: String,
    /// "YYYY-MM-DD".
    pub event_date: String,
    /// Raw string e.g. "192.01 MB".
    pub volume_raw: String,
    pub volume_bytes: u64,
    pub description: String,
    pub amount: f64,
    pub occurrence_index: u32,
    pub source_profile: String,
}

#[derive(Debug, Clone, PartialEq)]
pub struct RenewalEvent {
    pub msisdn: String,
    pub event_datetime: String,
    pub event_date: String,
    pub description: String,
    pub amount: f64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DailyUsage {
    pub day: Date,
    pub total_bytes: u64,
    pub block_count: u64,
    pub first_event_time: String,
    pub last_event_time: String,
}

impl DailyUsage {
    pub fn total_gb(&self) -> f64 {
        self.total_bytes as f64 / (TimDefaults::BYTES_PER_GB as f64)
    }

    pub fn total_mb(&self) -> f64 {
        self.total_bytes as f64 / (TimDefaults::BYTES_PER_MB as f64)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PeriodPhase {
    Past,
    Current,
    Future,
}

#[derive(Debug, Clone, PartialEq)]
pub struct PeriodSummary {
    pub start_date: Date,
    pub end_date: Date,
    pub limit_gb: f64,
    pub total_bytes: u64,
    pub total_blocks: u64,
    pub days: Vec<DailyUsage>,
    pub phase: PeriodPhase,
    /// Last day covered by downloaded data (the last sync day, never after today).
    pub data_through: Date,
    /// Days of the period covered by downloaded data.
    pub elapsed_days: i32,
    pub total_days: i32,
    /// Days left after `data_through` (after yesterday when nothing in the period was
    /// downloaded yet); at least 1 while the period is running.
    pub remaining_days: i32,
    pub peak_day: Option<DailyUsage>,
}

impl PeriodSummary {
    pub fn used_gb(&self) -> f64 {
        self.total_bytes as f64 / (TimDefaults::BYTES_PER_GB as f64)
    }

    pub fn remaining_gb(&self) -> f64 {
        (self.limit_gb - self.used_gb()).max(0.0)
    }

    pub fn over_limit_gb(&self) -> f64 {
        (self.used_gb() - self.limit_gb).max(0.0)
    }

    pub fn is_over_limit(&self) -> bool {
        self.used_gb() > self.limit_gb
    }

    pub fn usage_percent(&self) -> f64 {
        if self.limit_gb <= 0.0 {
            return 0.0;
        }
        (self.used_gb() / self.limit_gb) * 100.0
    }

    pub fn avg_daily_gb(&self) -> f64 {
        if self.elapsed_days <= 0 {
            return 0.0;
        }
        self.used_gb() / (self.elapsed_days as f64)
    }

    pub fn daily_allowance_remaining_gb(&self) -> f64 {
        if self.remaining_days <= 0 {
            return 0.0;
        }
        self.remaining_gb() / (self.remaining_days as f64)
    }

    pub fn ideal_daily_budget_gb(&self) -> f64 {
        if self.total_days <= 0 {
            return 0.0;
        }
        self.limit_gb / (self.total_days as f64)
    }

    pub fn projected_total_gb(&self) -> f64 {
        if self.elapsed_days <= 0 {
            return self.used_gb();
        }
        self.avg_daily_gb() * (self.total_days as f64)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RenewalDetection {
    Unknown,
    Day(u8),
    /// Several offers renew on different days: the choice is the user's.
    Ambiguous,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SyncResult {
    pub msisdn: String,
    /// The line requested by the settings was missing, so `msisdn` was picked instead.
    pub line_replaced: bool,
    pub events_fetched: usize,
    pub renewal: RenewalDetection,
    /// Non-fatal problems the user must know about (partial downloads, unreadable rows).
    pub warnings: Vec<String>,
}

/// Persistent user settings (`settings.json`).
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct AppSettings {
    pub monthly_limit_gb: f64,
    pub renewal_day: u8,
    pub auto_detect_renewal_day: bool,
    pub sync_history_months: bool,
    pub active_msisdn: String,
    pub font_scale: f64,
    pub window_width: u32,
    pub window_height: u32,
}

impl Default for AppSettings {
    fn default() -> Self {
        Self {
            monthly_limit_gb: TimDefaults::DEFAULT_MONTHLY_LIMIT_GB,
            renewal_day: TimDefaults::DEFAULT_RENEWAL_DAY,
            auto_detect_renewal_day: true,
            sync_history_months: true,
            active_msisdn: String::new(),
            font_scale: 1.0,
            window_width: UIConstraints::WINDOW_DEFAULT_WIDTH,
            window_height: UIConstraints::WINDOW_DEFAULT_HEIGHT,
        }
    }
}

impl AppSettings {
    pub fn normalized(&self) -> Self {
        let limit = if self.monthly_limit_gb.is_finite() {
            self.monthly_limit_gb.clamp(
                TimDefaults::MIN_MONTHLY_LIMIT_GB,
                TimDefaults::MAX_MONTHLY_LIMIT_GB,
            )
        } else {
            TimDefaults::DEFAULT_MONTHLY_LIMIT_GB
        };
        let renewal = self.renewal_day.clamp(1, 31);
        let font = if self.font_scale.is_finite() {
            self.font_scale
                .clamp(UIConstraints::MIN_FONT_SCALE, UIConstraints::MAX_FONT_SCALE)
        } else {
            1.0
        };
        let width = self.window_width.clamp(
            UIConstraints::WINDOW_MIN_WIDTH,
            UIConstraints::WINDOW_MAX_DIMENSION,
        );
        let height = self.window_height.clamp(
            UIConstraints::WINDOW_MIN_HEIGHT,
            UIConstraints::WINDOW_MAX_DIMENSION,
        );
        Self {
            monthly_limit_gb: (limit * 100.0).round() / 100.0,
            renewal_day: renewal,
            auto_detect_renewal_day: self.auto_detect_renewal_day,
            sync_history_months: self.sync_history_months,
            active_msisdn: self.active_msisdn.trim().to_string(),
            font_scale: (font * 100.0).round() / 100.0,
            window_width: width,
            window_height: height,
        }
    }

    /// Tolerant parser: ignores unknown keys and falls back to defaults for any malformed individual field.
    pub fn from_json_str(raw: &str) -> Self {
        let Ok(serde_json::Value::Object(map)) = serde_json::from_str::<serde_json::Value>(raw)
        else {
            return Self::default();
        };
        let mut s = Self::default();
        if let Some(v) = map.get("monthly_limit_gb").and_then(|v| v.as_f64()) {
            s.monthly_limit_gb = v;
        }
        if let Some(v) = map.get("renewal_day").and_then(|v| v.as_i64()) {
            s.renewal_day = v.clamp(1, 31) as u8;
        }
        if let Some(v) = map.get("auto_detect_renewal_day").and_then(|v| v.as_bool()) {
            s.auto_detect_renewal_day = v;
        }
        if let Some(v) = map.get("sync_history_months").and_then(|v| v.as_bool()) {
            s.sync_history_months = v;
        }
        if let Some(v) = map.get("active_msisdn").and_then(|v| v.as_str()) {
            s.active_msisdn = v.to_string();
        }
        if let Some(v) = map.get("font_scale").and_then(|v| v.as_f64()) {
            s.font_scale = v;
        }
        if let Some(v) = map.get("window_width").and_then(|v| v.as_u64()) {
            s.window_width = v.min(u32::MAX as u64) as u32;
        }
        if let Some(v) = map.get("window_height").and_then(|v| v.as_u64()) {
            s.window_height = v.min(u32::MAX as u64) as u32;
        }
        s.normalized()
    }
}

/// Local session state (`session.json`).
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
pub struct SavedSession {
    pub auth_token: String,
    pub msisdn: String,
    pub updated_at: String,
}

impl SavedSession {
    pub fn has_token(&self) -> bool {
        !self.auth_token.trim().is_empty()
    }

    pub fn from_json_str(raw: &str) -> Self {
        let Ok(serde_json::Value::Object(map)) = serde_json::from_str::<serde_json::Value>(raw)
        else {
            return Self::default();
        };
        Self {
            auth_token: map
                .get("auth_token")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .trim()
                .to_string(),
            msisdn: map
                .get("msisdn")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .trim()
                .to_string(),
            updated_at: map
                .get("updated_at")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .trim()
                .to_string(),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SortMode {
    DateDesc,
    DateAsc,
    UsageDesc,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PresetMode {
    Cycle,
    Last30,
    MonthCurr,
    MonthPrev,
    Custom,
}

#[derive(Debug, Clone, PartialEq)]
pub struct DailyRowItem {
    pub iso_date: String,
    pub date_label: String,
    pub formatted_volume: String,
    pub block_count: u64,
    pub blocks_label: String,
    pub ratio: f32,
    pub is_today: bool,
    pub is_peak: bool,
    pub over_budget: bool,
}

#[derive(Debug, Clone, PartialEq)]
pub struct ChartPoint {
    pub iso_date: String,
    pub day_num: String,
    pub full_label: String,
    pub gb: f64,
    pub blocks: u64,
    pub is_today: bool,
    pub is_peak: bool,
}
