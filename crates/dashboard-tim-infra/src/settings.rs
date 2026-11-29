//! Atomic persistence for `settings.json`, 100% compatible with Python `config/settings.py`.

use std::fs;
use std::path::Path;

use dashboard_tim_core::models::{AppSettings, DashboardError};
use suite_platform::atomic_write_text;
use tracing::warn;

pub fn load_settings(path: &Path) -> AppSettings {
    if !path.is_file() {
        return AppSettings::default();
    }
    match fs::read_to_string(path) {
        Ok(raw) => AppSettings::from_json_str(&raw),
        Err(err) => {
            warn!(
                "Impossibile leggere {} ({}), uso impostazioni predefinite",
                path.display(),
                err
            );
            AppSettings::default()
        }
    }
}

pub fn save_settings(settings: &AppSettings, path: &Path) -> Result<(), DashboardError> {
    let normalized = settings.normalized();
    let payload =
        serde_json::to_string_pretty(&normalized).map_err(|e| DashboardError::Io(e.to_string()))?;
    atomic_write_text(path, &payload).map_err(|e| DashboardError::Io(e.to_string()))
}
