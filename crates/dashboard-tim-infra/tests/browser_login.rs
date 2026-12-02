//! Real Chromium (headless) against a local fake MyTIM. Needs Chromium installed:
//! `cargo test -p dashboard-tim-infra --test browser_login -- --ignored`

use std::time::{Duration, Instant};

use dashboard_tim_core::models::DashboardError;
use dashboard_tim_infra::tim_auth::{LoginSite, TimBrowserAuth};
use tempfile::TempDir;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpListener;
use tokio_util::sync::CancellationToken;

/// `/login` creates a persistent SSO cookie and the token; `/` issues the token only to SSO
/// holders. The token is a session cookie, as on MyTIM.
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
                }
                if request.starts_with("GET /login ") || request.contains("sso=1") {
                    cookies.push_str("Set-Cookie: authToken=tok-1; Path=/\r\n");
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

/// Killing Chromium instead of closing it lost the cookie about one time in three.
#[tokio::test]
#[ignore = "needs Chromium"]
async fn sso_cookie_survives_closing_the_browser() {
    let addr = fake_mytim().await;
    let cancel = CancellationToken::new();
    for _ in 0..8 {
        let dir = TempDir::new().unwrap();
        let login = auth(&dir, &addr, "/login");
        let first = login.try_silent_refresh(20, None, &cancel).await.unwrap();
        assert_eq!(first.unwrap().auth_token, "tok-1");

        let again = auth(&dir, &addr, "/");
        let second = again.try_silent_refresh(20, None, &cancel).await.unwrap();
        assert_eq!(second.expect("SSO cookie lost").auth_token, "tok-1");
    }
}

#[tokio::test]
#[ignore = "needs Chromium"]
async fn rejected_token_is_not_accepted_again() {
    let addr = fake_mytim().await;
    let dir = TempDir::new().unwrap();
    let login = auth(&dir, &addr, "/login");
    let refreshed = login
        .try_silent_refresh(5, Some("tok-1"), &CancellationToken::new())
        .await
        .unwrap();
    assert_eq!(refreshed, None);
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
    let outcome = login.try_silent_refresh(60, None, &cancel).await;
    assert_eq!(outcome, Err(DashboardError::Cancelled));
    assert!(started.elapsed() < Duration::from_secs(15));
}
