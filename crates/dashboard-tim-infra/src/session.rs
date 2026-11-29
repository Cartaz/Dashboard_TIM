//! Persistent local session token (`session.json`, mode `0600`) and browser profile cleanup.

use std::fs;
use std::path::Path;

use dashboard_tim_core::models::{DashboardError, SavedSession};
use suite_platform::{atomic_write_bytes, ensure_dir_0700};
use tracing::warn;

pub fn load_saved_session(path: &Path) -> SavedSession {
    if !path.is_file() {
        return SavedSession::default();
    }
    match fs::read_to_string(path) {
        Ok(raw) => SavedSession::from_json_str(&raw),
        Err(err) => {
            warn!("Sessione salvata non leggibile ({err})");
            SavedSession::default()
        }
    }
}

pub fn save_session(session: &SavedSession, path: &Path) -> Result<(), DashboardError> {
    let payload =
        serde_json::to_string_pretty(session).map_err(|e| DashboardError::Io(e.to_string()))?;
    atomic_write_bytes(path, payload.as_bytes(), 0o600)
        .map_err(|e| DashboardError::Io(e.to_string()))
}

pub fn clear_saved_session(
    session_path: &Path,
    profile_dir: &Path,
    wipe_browser_profile: bool,
) -> Result<(), DashboardError> {
    if let Err(err) = fs::remove_file(session_path)
        && err.kind() != std::io::ErrorKind::NotFound
    {
        warn!("Impossibile rimuovere {}: {err}", session_path.display());
    }

    if wipe_browser_profile && profile_dir.exists() {
        let _ = fs::remove_dir_all(profile_dir);
        ensure_dir_0700(profile_dir).map_err(|e| DashboardError::Io(e.to_string()))?;
    }
    Ok(())
}
