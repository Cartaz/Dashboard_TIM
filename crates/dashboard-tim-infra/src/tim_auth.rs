//! Pure-Rust MyTIM browser authentication driving system Chromium over Chrome DevTools Protocol (CDP).
//! Zero Python/Playwright runtime required; reuses the exact same `~/.local/share/dashboard-tim/browser-profile`.

use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::time::{Duration, Instant};

use dashboard_tim_core::constants::TimDefaults;
use dashboard_tim_core::models::{DashboardError, SavedSession};
use futures_util::{SinkExt, StreamExt};
use jiff::Zoned;
use serde::Deserialize;
use serde_json::{Value, json};
use tokio::process::{Child, Command};
use tokio_tungstenite::tungstenite::Message;
use tokio_util::sync::CancellationToken;
use tracing::{debug, info, warn};

use crate::session::{load_saved_session, save_session};

#[derive(Debug, Deserialize)]
struct CdpTarget {
    #[serde(default)]
    r#type: String,
    #[serde(default)]
    url: String,
    #[serde(rename = "webSocketDebuggerUrl", default)]
    ws_url: String,
}

fn find_system_chromium() -> Option<PathBuf> {
    let candidates = [
        "chromium",
        "chromium-browser",
        "google-chrome",
        "google-chrome-stable",
    ];
    let path_var = std::env::var_os("PATH").unwrap_or_default();
    for dir in std::env::split_paths(&path_var) {
        for bin in candidates {
            let full = dir.join(bin);
            if full.is_file() {
                return Some(full);
            }
        }
    }
    for abs in [
        "/usr/bin/chromium",
        "/usr/bin/chromium-browser",
        "/usr/bin/google-chrome",
        "/usr/bin/google-chrome-stable",
    ] {
        let p = PathBuf::from(abs);
        if p.is_file() {
            return Some(p);
        }
    }
    None
}

pub struct TimBrowserAuth {
    profile_dir: PathBuf,
    session_path: PathBuf,
}

impl TimBrowserAuth {
    pub fn new(profile_dir: PathBuf, session_path: PathBuf) -> Self {
        Self {
            profile_dir,
            session_path,
        }
    }

    fn spawn_chromium(&self, headless: bool) -> Result<Child, DashboardError> {
        let browser = find_system_chromium().ok_or_else(|| {
            DashboardError::Auth(
                "Browser Chromium non trovato nel sistema. Installa chromium o google-chrome."
                    .to_string(),
            )
        })?;

        std::fs::create_dir_all(&self.profile_dir)
            .map_err(|e| DashboardError::Io(e.to_string()))?;

        // Remove stale DevToolsActivePort so we detect the freshly spawned instance cleanly.
        let active_port_file = self.profile_dir.join("DevToolsActivePort");
        let _ = std::fs::remove_file(&active_port_file);

        let mut cmd = Command::new(&browser);
        cmd.arg(format!("--user-data-dir={}", self.profile_dir.display()))
            .arg("--remote-debugging-port=0")
            .arg("--disable-blink-features=AutomationControlled")
            .arg("--no-first-run")
            .arg("--no-default-browser-check")
            .arg("--window-size=1200,820")
            .arg("--lang=it-IT");

        if headless {
            cmd.arg("--headless=new");
        }
        cmd.arg(TimDefaults::MYTIM_TRAFFIC_URL)
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .kill_on_drop(true);

        info!("Avvio {} (headless={headless})", browser.display());
        cmd.spawn()
            .map_err(|e| DashboardError::Auth(format!("Impossibile avviare Chromium: {e}")))
    }

    async fn wait_for_cdp_port(
        &self,
        child: &mut Child,
        deadline: Instant,
        cancel: &CancellationToken,
    ) -> Result<u16, DashboardError> {
        let port_file = self.profile_dir.join("DevToolsActivePort");
        while Instant::now() < deadline {
            if cancel.is_cancelled() {
                return Err(DashboardError::Auth("Accesso annullato.".to_string()));
            }
            if let Ok(Some(_)) = child.try_wait() {
                return Err(DashboardError::Auth(
                    "Finestra di accesso MyTIM chiusa prima del completamento.".to_string(),
                ));
            }
            if let Ok(content) = std::fs::read_to_string(&port_file)
                && let Some(first_line) = content.lines().next()
                && let Ok(port) = first_line.trim().parse::<u16>()
                && port > 0
            {
                return Ok(port);
            }
            tokio::select! {
                _ = cancel.cancelled() => {
                    return Err(DashboardError::Auth("Accesso annullato.".to_string()));
                }
                _ = tokio::time::sleep(Duration::from_millis(120)) => {}
            }
        }
        Err(DashboardError::Auth(
            "Chromium non ha risposto sul canale DevTools.".to_string(),
        ))
    }

    pub async fn try_silent_refresh(
        &self,
        timeout_seconds: u64,
        cancel: &CancellationToken,
    ) -> Option<SavedSession> {
        if !self.profile_dir.is_dir() {
            return None;
        }
        let has_files = std::fs::read_dir(&self.profile_dir)
            .ok()
            .and_then(|mut it| it.next())
            .is_some();
        if !has_files {
            return None;
        }

        info!("Tentativo rinnovo silenzioso sessione MyTIM via profilo salvato");
        let mut child = match self.spawn_chromium(true) {
            Ok(c) => c,
            Err(e) => {
                warn!("Rinnovo silenzioso non riuscito: {e}");
                return None;
            }
        };

        let result = self
            .poll_for_token(&mut child, timeout_seconds, true, cancel)
            .await;
        terminate_child(&mut child).await;

        match result {
            Ok(session) => Some(session),
            Err(e) => {
                debug!("Rinnovo silenzioso terminato senza token: {e}");
                None
            }
        }
    }

    pub async fn interactive_login(
        &self,
        timeout_seconds: u64,
        cancel: &CancellationToken,
    ) -> Result<SavedSession, DashboardError> {
        info!("Avvio login interattivo MyTIM nel browser");
        let mut child = self.spawn_chromium(false)?;
        let result = self
            .poll_for_token(&mut child, timeout_seconds, false, cancel)
            .await;
        terminate_child(&mut child).await;
        result
    }

    async fn poll_for_token(
        &self,
        child: &mut Child,
        timeout_seconds: u64,
        silent: bool,
        cancel: &CancellationToken,
    ) -> Result<SavedSession, DashboardError> {
        let deadline = Instant::now() + Duration::from_secs(timeout_seconds);
        let port = self.wait_for_cdp_port(child, deadline, cancel).await?;
        let http = reqwest::Client::builder()
            .timeout(Duration::from_secs(3))
            .build()
            .map_err(|e| DashboardError::Auth(e.to_string()))?;

        let list_url = format!("http://127.0.0.1:{port}/json/list");
        let mut saw_page = false;

        while Instant::now() < deadline {
            if cancel.is_cancelled() {
                return Err(DashboardError::Auth("Accesso annullato.".to_string()));
            }
            if let Ok(Some(_)) = child.try_wait() {
                return Err(DashboardError::Auth(
                    "Finestra di accesso MyTIM chiusa prima del completamento.".to_string(),
                ));
            }

            if let Ok(resp) = http.get(&list_url).send().await
                && let Ok(targets) = resp.json::<Vec<CdpTarget>>().await
            {
                let page_targets: Vec<&CdpTarget> =
                    targets.iter().filter(|t| t.r#type == "page").collect();

                if !page_targets.is_empty() {
                    saw_page = true;
                } else if saw_page {
                    return Err(DashboardError::Auth(
                        "Finestra di accesso MyTIM chiusa prima del completamento.".to_string(),
                    ));
                }

                for page in page_targets {
                    if silent && page.url.contains("authorize/login") {
                        info!("Sessione SSO MyTIM scaduta: serve accesso manuale");
                        return Err(DashboardError::Auth("Sessione SSO scaduta".to_string()));
                    }

                    if page.url.contains("mytim.tim.it")
                        && !page.url.contains("authorize/login")
                        && !page.url.contains("login-token")
                        && !page.ws_url.is_empty()
                        && let Some(token) = fetch_auth_token_cdp(&page.ws_url).await
                    {
                        if !silent {
                            // Wait briefly so SSO cookies finish flushing to disk
                            tokio::time::sleep(Duration::from_millis(800)).await;
                        }
                        let final_token = fetch_auth_token_cdp(&page.ws_url).await.unwrap_or(token);
                        let prev = load_saved_session(&self.session_path);
                        let session = SavedSession {
                            auth_token: final_token,
                            msisdn: prev.msisdn,
                            updated_at: Zoned::now().strftime("%Y-%m-%dT%H:%M:%S").to_string(),
                        };
                        save_session(&session, &self.session_path)?;
                        info!("Sessione MyTIM salvata correttamente");
                        return Ok(session);
                    }
                }
            }

            let step_ms = if silent { 400 } else { 450 };
            tokio::select! {
                _ = cancel.cancelled() => {
                    return Err(DashboardError::Auth("Accesso annullato.".to_string()));
                }
                _ = tokio::time::sleep(Duration::from_millis(step_ms)) => {}
            }
        }

        Err(DashboardError::Auth(
            "Tempo scaduto in attesa del login su MyTIM.".to_string(),
        ))
    }

    pub fn profile_dir(&self) -> &Path {
        &self.profile_dir
    }
}

async fn fetch_auth_token_cdp(ws_url: &str) -> Option<String> {
    let (mut ws, _) = tokio::time::timeout(
        Duration::from_secs(3),
        tokio_tungstenite::connect_async(ws_url),
    )
    .await
    .ok()?
    .ok()?;

    let req = json!({
        "id": 1,
        "method": "Network.getCookies",
        "params": {
            "urls": ["https://mytim.tim.it", "https://api.tim.it"]
        }
    });
    ws.send(Message::Text(req.to_string().into())).await.ok()?;

    let deadline = Instant::now() + Duration::from_secs(3);
    while Instant::now() < deadline {
        let msg = tokio::time::timeout(Duration::from_secs(2), ws.next())
            .await
            .ok()??
            .ok()?;
        let Message::Text(txt) = msg else { continue };
        let Ok(val) = serde_json::from_str::<Value>(&txt) else {
            continue;
        };
        if val.get("id").and_then(Value::as_u64) != Some(1) {
            continue;
        }
        let cookies = val
            .get("result")
            .and_then(|r| r.get("cookies"))
            .and_then(Value::as_array)?;
        for cookie in cookies {
            if cookie.get("name").and_then(Value::as_str) == Some("authToken")
                && let Some(v) = cookie.get("value").and_then(Value::as_str)
            {
                let trimmed = v.trim();
                if !trimmed.is_empty() {
                    let _ = ws.close(None).await;
                    return Some(trimmed.to_string());
                }
            }
        }
        let _ = ws.close(None).await;
        return None;
    }
    None
}

async fn terminate_child(child: &mut Child) {
    let _ = child.start_kill();
    let _ = tokio::time::timeout(Duration::from_secs(3), child.wait()).await;
}
