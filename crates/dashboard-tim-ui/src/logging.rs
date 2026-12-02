//! Private log file (`app.log`), one previous file kept.

use std::fs::{self, OpenOptions};
use std::os::unix::fs::OpenOptionsExt;
use std::path::Path;
use std::sync::Mutex;

use dashboard_tim_core::models::DashboardError;
use tracing_subscriber::EnvFilter;

const MAX_BYTES: u64 = 1024 * 1024;
const DEFAULT_LEVEL: &str = "warn,dashboard_tim=info,dashboard_tim_infra=info";

pub fn init(path: &Path) -> Result<(), DashboardError> {
    let io = |e: std::io::Error| DashboardError::Io(format!("{}: {e}", path.display()));
    if fs::metadata(path).is_ok_and(|m| m.len() > MAX_BYTES) {
        fs::rename(path, path.with_extension("log.1")).map_err(io)?;
    }
    let file = OpenOptions::new()
        .create(true)
        .append(true)
        .mode(0o600)
        .open(path)
        .map_err(io)?;
    let filter = EnvFilter::try_from_env("DASHBOARD_TIM_LOG_LEVEL")
        .unwrap_or_else(|_| EnvFilter::new(DEFAULT_LEVEL));
    tracing_subscriber::fmt()
        .with_env_filter(filter)
        .with_ansi(false)
        .with_writer(Mutex::new(file))
        .init();
    // Release builds abort on panic, so the log is the only trace left.
    let default_hook = std::panic::take_hook();
    std::panic::set_hook(Box::new(move |info| {
        tracing::error!("{info}");
        default_hook(info);
    }));
    Ok(())
}
