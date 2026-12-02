//! Pure-Rust MyTIM browser authentication driving system Chromium over Chrome DevTools Protocol (CDP).

use std::path::PathBuf;
use std::process::Stdio;
use std::time::{Duration, Instant};

use dashboard_tim_core::constants::TimDefaults;
use dashboard_tim_core::models::{DashboardError, SavedSession};
use futures_util::{SinkExt, StreamExt};
use jiff::Zoned;
use rustix::process::{Pid, Signal, kill_process};
use serde::Deserialize;
use serde_json::{Value, json};
use tokio::process::{Child, Command};
use tokio_tungstenite::tungstenite::Message;
use tokio_util::sync::CancellationToken;
use tracing::{info, warn};

use crate::session::{load_saved_session, save_session};

const TOKEN_COOKIE: &str = "authToken";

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

/// The site the browser logs into. Only tests use something other than MyTIM.
#[derive(Debug, Clone)]
pub struct LoginSite {
    pub start_url: String,
    /// Pages whose URL contains this are considered logged in once the token cookie exists.
    pub host: String,
    pub cookie_urls: Vec<String>,
}

impl Default for LoginSite {
    fn default() -> Self {
        Self {
            start_url: TimDefaults::MYTIM_TRAFFIC_URL.to_string(),
            host: "mytim.tim.it".to_string(),
            cookie_urls: vec![
                TimDefaults::MYTIM_ORIGIN.to_string(),
                TimDefaults::API_BASE_URL.to_string(),
            ],
        }
    }
}

pub struct TimBrowserAuth {
    profile_dir: PathBuf,
    session_path: PathBuf,
    site: LoginSite,
}

impl TimBrowserAuth {
    pub fn new(profile_dir: PathBuf, session_path: PathBuf) -> Self {
        Self::with_site(profile_dir, session_path, LoginSite::default())
    }

    pub fn with_site(profile_dir: PathBuf, session_path: PathBuf, site: LoginSite) -> Self {
        Self {
            profile_dir,
            session_path,
            site,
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
        cmd.arg("about:blank")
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
            if let Ok(Some(_)) = child.try_wait() {
                return Err(DashboardError::Auth(
                    "Chromium si è chiuso subito: il profilo di accesso potrebbe essere già \
                     aperto in un'altra finestra."
                        .to_string(),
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
                    return Err(DashboardError::Cancelled);
                }
                _ = tokio::time::sleep(Duration::from_millis(120)) => {}
            }
        }
        Err(DashboardError::Auth(
            "Chromium non ha risposto sul canale DevTools.".to_string(),
        ))
    }

    /// `Ok(None)` means the saved profile cannot log in without the user.
    pub async fn try_silent_refresh(
        &self,
        timeout_seconds: u64,
        cancel: &CancellationToken,
    ) -> Result<Option<SavedSession>, DashboardError> {
        let has_files =
            std::fs::read_dir(&self.profile_dir).is_ok_and(|mut entries| entries.next().is_some());
        if !has_files {
            return Ok(None);
        }

        info!("Tentativo rinnovo silenzioso sessione MyTIM via profilo salvato");
        match self.login(true, timeout_seconds, cancel).await {
            Ok(session) => Ok(Some(session)),
            Err(e @ (DashboardError::Cancelled | DashboardError::Api(_))) => Err(e),
            Err(e) => {
                info!("Rinnovo silenzioso non riuscito: {e}");
                Ok(None)
            }
        }
    }

    pub async fn interactive_login(
        &self,
        timeout_seconds: u64,
        cancel: &CancellationToken,
    ) -> Result<SavedSession, DashboardError> {
        info!("Avvio login interattivo MyTIM nel browser");
        self.login(false, timeout_seconds, cancel).await
    }

    async fn login(
        &self,
        headless: bool,
        timeout_seconds: u64,
        cancel: &CancellationToken,
    ) -> Result<SavedSession, DashboardError> {
        if cancel.is_cancelled() {
            return Err(DashboardError::Cancelled);
        }
        self.check_reachable(cancel).await?;
        let deadline = Instant::now() + Duration::from_secs(timeout_seconds);
        let mut child = self.spawn_chromium(headless)?;
        let port = self.wait_for_cdp_port(&mut child, deadline, cancel).await;
        let result = match &port {
            Ok(port) => {
                self.poll_for_token(&mut child, *port, deadline, headless, cancel)
                    .await
            }
            Err(e) => Err(e.clone()),
        };
        close_browser(&mut child, port.ok()).await;
        result
    }

    /// The browser would only show its own error page until the login times out.
    async fn check_reachable(&self, cancel: &CancellationToken) -> Result<(), DashboardError> {
        let http = reqwest::Client::builder()
            .connect_timeout(Duration::from_secs(10))
            .timeout(Duration::from_secs(15))
            .build()
            .map_err(|e| DashboardError::Api(e.to_string()))?;
        tokio::select! {
            _ = cancel.cancelled() => Err(DashboardError::Cancelled),
            response = http.get(&self.site.start_url).send() => match response {
                Err(e) if e.is_connect() => {
                    warn!("{} non raggiungibile: {}", self.site.host, e.without_url());
                    Err(DashboardError::Api(format!(
                        "Il sito {} non risponde da questa connessione: riprova più tardi o cambia rete.",
                        self.site.host
                    )))
                }
                _ => Ok(()),
            },
        }
    }

    async fn poll_for_token(
        &self,
        child: &mut Child,
        port: u16,
        deadline: Instant,
        silent: bool,
        cancel: &CancellationToken,
    ) -> Result<SavedSession, DashboardError> {
        let http = devtools_http().map_err(|e| DashboardError::Auth(e.to_string()))?;

        let list_url = format!("http://127.0.0.1:{port}/json/list");
        let mut saw_page = false;
        let mut opened = false;

        while Instant::now() < deadline {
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

                if !opened && let Some(page) = page_targets.iter().find(|p| !p.ws_url.is_empty()) {
                    opened = self.open_without_token(&page.ws_url).await.is_some();
                }

                for page in page_targets {
                    if silent && page.url.contains("authorize/login") {
                        info!("Sessione SSO MyTIM scaduta: serve accesso manuale");
                        return Err(DashboardError::Auth("Sessione SSO scaduta".to_string()));
                    }

                    if page.url.contains(&self.site.host)
                        && !page.url.contains("authorize/login")
                        && !page.url.contains("login-token")
                        && !page.ws_url.is_empty()
                        && let Some(token) = self.fetch_auth_token(&page.ws_url).await
                    {
                        let token = if silent {
                            token
                        } else {
                            // MyTIM may replace the token right after the login completes.
                            tokio::time::sleep(Duration::from_millis(800)).await;
                            self.fetch_auth_token(&page.ws_url).await.unwrap_or(token)
                        };
                        let prev = load_saved_session(&self.session_path);
                        let session = SavedSession {
                            auth_token: token,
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
                    return Err(DashboardError::Cancelled);
                }
                _ = tokio::time::sleep(Duration::from_millis(step_ms)) => {}
            }
        }

        Err(DashboardError::Auth(
            "Tempo scaduto in attesa del login su MyTIM.".to_string(),
        ))
    }

    /// Opens the site after dropping the token a previous login left in the profile, so that any
    /// token seen later was issued by this login. The SSO cookies stay.
    async fn open_without_token(&self, page_ws_url: &str) -> Option<()> {
        for cookie in self.token_cookies(page_ws_url).await? {
            let target = json!({
                "name": TOKEN_COOKIE,
                "domain": cookie.get("domain")?,
                "path": cookie.get("path")?,
            });
            cdp_call(page_ws_url, "Network.deleteCookies", target).await?;
        }
        if !self.token_cookies(page_ws_url).await?.is_empty() {
            return None;
        }
        let target = json!({ "url": self.site.start_url });
        // A slow site answers past the call's timeout, and navigating again would restart it.
        let _ = cdp_call(page_ws_url, "Page.navigate", target).await;
        Some(())
    }

    async fn token_cookies(&self, page_ws_url: &str) -> Option<Vec<Value>> {
        let params = json!({ "urls": self.site.cookie_urls });
        let mut result = cdp_call(page_ws_url, "Network.getCookies", params).await?;
        let Value::Array(mut cookies) = result.get_mut("cookies")?.take() else {
            return None;
        };
        cookies.retain(|c| c.get("name").and_then(Value::as_str) == Some(TOKEN_COOKIE));
        Some(cookies)
    }

    async fn fetch_auth_token(&self, page_ws_url: &str) -> Option<String> {
        let cookies = self.token_cookies(page_ws_url).await?;
        let token = cookies.first()?.get("value")?.as_str()?.trim();
        (!token.is_empty()).then(|| token.to_string())
    }
}

fn devtools_http() -> reqwest::Result<reqwest::Client> {
    reqwest::Client::builder()
        .no_proxy()
        .timeout(Duration::from_secs(3))
        .build()
}

/// Sends one command over a DevTools WebSocket and returns its `result`.
async fn cdp_call(ws_url: &str, method: &str, params: Value) -> Option<Value> {
    let exchange = async {
        let (mut ws, _) = tokio_tungstenite::connect_async(ws_url).await.ok()?;
        let request = json!({ "id": 1, "method": method, "params": params });
        ws.send(Message::Text(request.to_string().into()))
            .await
            .ok()?;
        loop {
            let Message::Text(text) = ws.next().await?.ok()? else {
                continue;
            };
            let mut reply: Value = serde_json::from_str(&text).ok()?;
            if reply.get("id").and_then(Value::as_u64) == Some(1) {
                return reply.get_mut("result").map(Value::take);
            }
        }
    };
    tokio::time::timeout(Duration::from_secs(5), exchange)
        .await
        .ok()?
}

/// Asks Chromium to quit so it flushes cookies to disk, escalating only if it does not.
/// Killing it outright loses the SSO cookies about one time in three.
async fn close_browser(child: &mut Child, port: Option<u16>) {
    if let Ok(Some(_)) = child.try_wait() {
        return;
    }
    if let Some(port) = port
        && let Some(ws_url) = browser_ws_url(port).await
    {
        let _ = cdp_call(&ws_url, "Browser.close", json!({})).await;
        if exited_within(child, 5).await {
            return;
        }
    }
    if let Some(pid) = child.id().and_then(|id| Pid::from_raw(id as i32)) {
        let _ = kill_process(pid, Signal::TERM);
        if exited_within(child, 3).await {
            return;
        }
    }
    warn!("Chromium non si è chiuso: lo termino");
    let _ = child.start_kill();
    exited_within(child, 3).await;
}

async fn browser_ws_url(port: u16) -> Option<String> {
    let url = format!("http://127.0.0.1:{port}/json/version");
    let info: Value = devtools_http()
        .ok()?
        .get(url)
        .send()
        .await
        .ok()?
        .json()
        .await
        .ok()?;
    Some(info.get("webSocketDebuggerUrl")?.as_str()?.to_string())
}

async fn exited_within(child: &mut Child, seconds: u64) -> bool {
    matches!(
        tokio::time::timeout(Duration::from_secs(seconds), child.wait()).await,
        Ok(Ok(_))
    )
}
