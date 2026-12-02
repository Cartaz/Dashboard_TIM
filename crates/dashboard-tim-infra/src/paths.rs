//! XDG path resolution.

use std::fs::{self, Permissions};
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};

use dashboard_tim_core::constants::AppMeta;
use dashboard_tim_core::models::DashboardError;
pub use suite_platform::FileLock;
use suite_platform::{PlatformError, XdgPaths};

#[derive(Debug, Clone)]
pub struct AppPaths {
    config_dir: PathBuf,
    data_dir: PathBuf,
    state_dir: PathBuf,
}

impl AppPaths {
    pub fn from_env() -> Self {
        let xdg = XdgPaths::for_app(AppMeta::NAME);
        Self::from_roots(xdg.config_dir, xdg.data_dir, xdg.state_dir)
    }

    pub fn from_roots(config_dir: PathBuf, data_dir: PathBuf, state_dir: PathBuf) -> Self {
        Self {
            config_dir,
            data_dir,
            state_dir,
        }
    }

    pub fn settings_file(&self) -> PathBuf {
        self.config_dir.join("settings.json")
    }

    pub fn database_file(&self) -> PathBuf {
        self.data_dir.join("usage.db")
    }

    pub fn browser_profile_dir(&self) -> PathBuf {
        self.data_dir.join("browser-profile")
    }

    pub fn exports_dir(&self) -> PathBuf {
        self.data_dir.join("exports")
    }

    pub fn backups_dir(&self) -> PathBuf {
        self.data_dir.join("backups")
    }

    pub fn session_file(&self) -> PathBuf {
        self.state_dir.join("session.json")
    }

    pub fn log_file(&self) -> PathBuf {
        self.state_dir.join("app.log")
    }

    /// Creates the private directories, tightening the ones that already exist.
    pub fn ensure_user_dirs(&self) -> Result<(), DashboardError> {
        for dir in [
            &self.config_dir,
            &self.data_dir,
            &self.state_dir,
            &self.browser_profile_dir(),
            &self.backups_dir(),
        ] {
            private_dir(dir).map_err(|e| {
                DashboardError::Io(format!("Impossibile preparare {}: {e}", dir.display()))
            })?;
        }
        Ok(())
    }

    /// Single-instance lock, held for as long as the returned value lives.
    pub fn lock_instance(&self) -> Result<FileLock, DashboardError> {
        FileLock::try_acquire(&self.state_dir.join("instance.lock")).map_err(|e| match e {
            PlatformError::LockBusy(_) => {
                DashboardError::Io("Dashboard TIM è già aperta.".to_string())
            }
            other => DashboardError::Io(other.to_string()),
        })
    }
}

fn private_dir(dir: &Path) -> std::io::Result<()> {
    fs::create_dir_all(dir)?;
    fs::set_permissions(dir, Permissions::from_mode(0o700))
}
