//! Real Chromium (headless) against a local fake MyTIM. Needs Chromium installed:
//! `cargo test -p dashboard-tim-infra --test browser_login -- --ignored`

use std::time::{Duration, Instant};

use dashboard_tim_core::models::DashboardError;
use dashboard_tim_infra::tim_auth::{LoginSite, TimBrowserAuth};
use tempfile::TempDir;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpListener;
use tokio_util::sync::CancellationToken;

/// `/login` creates persistent SSO and token cookies. `/` issues a new token to SSO holders, but
/// like MyTIM it leaves a token already in the browser alone, even an expired one.
async fn fake_mytim() -> String {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        while let Ok((mut stream, _)) = listener.accept().await {
            tokio::spawn(async move {
                let mut buf = [0u8; 4096];
                let n = stream.read(&mut buf).await.unwrap_or(0);
                let request = String::from_utf8_lossy(&buf[..n]).to_string();
                let mut cookies = String::new();
                if request.starts_with("GET /login ") {
                    cookies.push_str("Set-Cookie: sso=1; Max-Age=86400; Path=/\r\n");
                    cookies.push_str("Set-Cookie: authToken=login; Max-Age=86400; Path=/\r\n");
                } else if request.contains("sso=1") && !request.contains("authToken=") {
                    cookies.push_str("Set-Cookie: authToken=renewed; Max-Age=86400; Path=/\r\n");
                }
                let reply = format!(
                    "HTTP/1.1 200 OK\r\n{cookies}Content-Type: text/html\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
                );
                let _ = stream.write_all(reply.as_bytes()).await;
            });
        }
    });
    addr.to_string()
}

fn auth(dir: &TempDir, addr: &str, path: &str) -> TimBrowserAuth {
    let profile = dir.path().join("profile");
    std::fs::create_dir_all(&profile).unwrap();
    std::fs::write(profile.join("First Run"), "").unwrap();
    TimBrowserAuth::with_site(
        profile,
        dir.path().join("session.json"),
        LoginSite {
            start_url: format!("http://{addr}{path}"),
            host: addr.to_string(),
            cookie_urls: vec![format!("http://{addr}")],
        },
    )
}

/// Killing Chromium instead of closing it lost the SSO cookie about one time in three, and the
/// token left in the profile was returned again instead of being renewed.
#[tokio::test]
#[ignore = "needs Chromium"]
async fn leftover_token_is_renewed_through_the_sso_cookie() {
    let addr = fake_mytim().await;
    let cancel = CancellationToken::new();
    for _ in 0..8 {
        let dir = TempDir::new().unwrap();
        let login = auth(&dir, &addr, "/login");
        let first = login.try_silent_refresh(20, &cancel).await.unwrap();
        assert_eq!(first.unwrap().auth_token, "login");

        let again = auth(&dir, &addr, "/");
        let second = again.try_silent_refresh(20, &cancel).await.unwrap();
        assert_eq!(second.expect("SSO cookie lost").auth_token, "renewed");
    }
}

#[tokio::test]
#[ignore = "needs Chromium"]
async fn cancelling_stops_the_login_and_the_browser() {
    let addr = fake_mytim().await;
    let dir = TempDir::new().unwrap();
    let login = auth(&dir, &addr, "/");
    let cancel = CancellationToken::new();
    let trigger = cancel.clone();
    tokio::spawn(async move {
        tokio::time::sleep(Duration::from_secs(3)).await;
        trigger.cancel();
    });
    let started = Instant::now();
    let outcome = login.try_silent_refresh(60, &cancel).await;
    assert_eq!(outcome, Err(DashboardError::Cancelled));
    assert!(started.elapsed() < Duration::from_secs(15));
}

#[tokio::test]
async fn unreachable_site_is_reported_without_opening_the_browser() {
    let dir = TempDir::new().unwrap();
    let closed = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = closed.local_addr().unwrap().to_string();
    drop(closed);
    let login = auth(&dir, &addr, "/");
    let cancel = CancellationToken::new();
    let silent = login.try_silent_refresh(20, &cancel).await;
    assert!(matches!(silent, Err(DashboardError::Api(_))), "{silent:?}");
    let interactive = login.interactive_login(20, &cancel).await;
    assert!(matches!(interactive, Err(DashboardError::Api(_))));
}
