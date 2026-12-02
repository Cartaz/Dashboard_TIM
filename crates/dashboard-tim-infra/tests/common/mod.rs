//! Minimal scripted HTTP server: answers each request with the next canned response.

use std::collections::VecDeque;
use std::sync::{Arc, Mutex};

use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpListener;

pub async fn spawn_mock_http(responses: Vec<(u16, String)>) -> (String, Arc<Mutex<Vec<String>>>) {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let queue = Arc::new(Mutex::new(VecDeque::from(responses)));
    let requests = Arc::new(Mutex::new(Vec::new()));
    let requests_clone = Arc::clone(&requests);

    tokio::spawn(async move {
        while let Ok((mut stream, _)) = listener.accept().await {
            let mut buf = [0u8; 4096];
            let n = stream.read(&mut buf).await.unwrap_or(0);
            let req_text = String::from_utf8_lossy(&buf[..n]).to_string();
            requests_clone.lock().unwrap().push(req_text);

            let next = queue.lock().unwrap().pop_front();
            let Some((status, body)) = next else {
                break;
            };
            let status_text = match status {
                200 => "200 OK",
                401 => "401 Unauthorized",
                _ => "500 Internal Server Error",
            };
            let resp = format!(
                "HTTP/1.1 {status_text}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                body.len()
            );
            let _ = stream.write_all(resp.as_bytes()).await;
            if queue.lock().unwrap().is_empty() {
                break;
            }
        }
    });

    (format!("http://{addr}"), requests)
}
