//! XDG path resolution matching Python `config/constants.py::Paths`.

use std::path::PathBuf;

use dashboard_tim_core::constants::AppMeta;
use dashboard_tim_core::models::DashboardError;
use suite_platform::{XdgPaths, ensure_dir_0700};

#[derive(Debug, Clone)]
pub struct AppPaths {
    xdg: XdgPaths,
}

impl AppPaths {
    pub fn from_env() -> Self {
        Self {
            xdg: XdgPaths::for_app(AppMeta::NAME),
        }
    }

    pub fn from_roots(config_dir: PathBuf, data_dir: PathBuf, state_dir: PathBuf) -> Self {
        Self {
            xdg: XdgPaths {
                config_dir,
                data_dir,
                cache_dir: state_dir.clone(),
                state_dir,
                runtime_dir: std::env::temp_dir().join(AppMeta::NAME),
            },
        }
    }

    pub fn config_dir(&self) -> &std::path::Path {
        &self.xdg.config_dir
    }

    pub fn data_dir(&self) -> &std::path::Path {
        &self.xdg.data_dir
    }

    pub fn state_dir(&self) -> &std::path::Path {
        &self.xdg.state_dir
    }

    pub fn settings_file(&self) -> PathBuf {
        self.xdg.config_dir.join("settings.json")
    }

    pub fn database_file(&self) -> PathBuf {
        self.xdg.data_dir.join("usage.db")
    }

    pub fn browser_profile_dir(&self) -> PathBuf {
        self.xdg.data_dir.join("browser-profile")
    }

    pub fn exports_dir(&self) -> PathBuf {
        self.xdg.data_dir.join("exports")
    }

    pub fn session_file(&self) -> PathBuf {
        self.xdg.state_dir.join("session.json")
    }

    pub fn log_file(&self) -> PathBuf {
        self.xdg.state_dir.join("app.log")
    }

    pub fn ensure_user_dirs(&self) -> Result<(), DashboardError> {
        for dir in [
            self.xdg.config_dir.as_path(),
            self.xdg.data_dir.as_path(),
            self.xdg.state_dir.as_path(),
            self.browser_profile_dir().as_path(),
        ] {
            ensure_dir_0700(dir).map_err(|e| DashboardError::Io(e.to_string()))?;
        }
        Ok(())
    }
}
