//! Full sync against a scripted MyTIM: what is stored, reported and left untouched.

mod common;

use std::time::Duration;

use dashboard_tim_core::models::{DashboardError, RenewalDetection, SyncResult};
use dashboard_tim_infra::paths::AppPaths;
use dashboard_tim_infra::session::load_saved_session;
use dashboard_tim_infra::storage::UsageStorage;
use dashboard_tim_infra::sync_service::{SyncRequest, sync_with_client};
use dashboard_tim_infra::tim_api::TimApiClient;
use serde_json::{Value, json};
use tempfile::TempDir;
use tokio_util::sync::CancellationToken;

const LINE: &str = "3330000000";

fn lines() -> Value {
    json!({"status": "OK", "sim": [{"fullMsisdn": LINE, "active": true}]})
}

fn aggr(events: u32) -> Value {
    json!({"status": "OK", "movements": [{"reqCategory": "DATI", "numOfEvents": events}]})
}

fn page(total_pages: u32, time: &str, volume: &str) -> Value {
    json!({
        "status": "OK",
        "totalPages": total_pages,
        "movements": [{"reqCategory": "DATI", "movementsDetails": [
            {"dateTime": format!("2026-11-28T{time}"), "volume": volume, "desc": "Traff. dati"}
        ]}]
    })
}

fn renewals(date: &str) -> Value {
    json!({"status": "OK", "movements": [{"movementsDetails": [
        {"dateTime": format!("{date}T00:00:08"), "desc": "Rinnovo offerta", "amount": -11.98}
    ]}]})
}

fn empty() -> Value {
    json!({"status": "OK", "movements": []})
}

fn ko() -> Value {
    json!({"status": "KO"})
}

struct Run {
    result: Result<SyncResult, DashboardError>,
    storage: UsageStorage,
    paths: AppPaths,
    requests: usize,
    _dir: TempDir,
}

async fn sync(responses: Vec<Value>) -> Run {
    let dir = TempDir::new().unwrap();
    let root = dir.path();
    let paths = AppPaths::from_roots(root.join("c"), root.join("d"), root.join("s"));
    paths.ensure_user_dirs().unwrap();
    let storage = UsageStorage::open(&paths.database_file()).unwrap();
    let scripted = responses.iter().map(|r| (200, r.to_string())).collect();
    let (url, recorded) = common::spawn_mock_http(scripted).await;
    let client = TimApiClient::with_base_url("tok", url, Duration::from_secs(5)).unwrap();
    let request = SyncRequest {
        msisdn: String::new(),
        full_history: true,
        force_login: false,
    };
    let cancel = CancellationToken::new();
    let result = sync_with_client(&paths, &storage, &request, &client, &cancel, |_| {}).await;
    let requests = recorded.lock().unwrap().len();
    Run {
        result,
        storage,
        paths,
        requests,
        _dir: dir,
    }
}

#[tokio::test]
async fn complete_sync_stores_data_and_never_writes_settings() {
    let run = sync(vec![
        lines(),
        empty(),
        empty(),
        aggr(2),
        page(2, "10:00:00", "192.00 MB"),
        page(2, "10:20:00", "192.00 MB"),
        renewals("2026-11-15"),
        empty(),
    ])
    .await;
    let result = run.result.unwrap();
    assert_eq!(result.msisdn, LINE);
    assert!(result.line_replaced);
    assert_eq!(result.events_fetched, 2);
    assert_eq!(result.renewal, RenewalDetection::Day(15));
    assert!(result.warnings.is_empty());
    assert_eq!(run.storage.count_movements(LINE).unwrap(), 2);
    assert!(!run.storage.last_sync(LINE).unwrap().is_empty());
    assert_eq!(
        load_saved_session(&run.paths.session_file()).auth_token,
        "tok"
    );
    assert!(!run.paths.settings_file().exists());
}

#[tokio::test]
async fn error_status_on_current_profile_fails_the_sync() {
    let run = sync(vec![lines(), empty(), empty(), ko()]).await;
    assert!(matches!(run.result, Err(DashboardError::Unavailable(_))));
    assert_eq!(run.storage.last_sync(LINE).unwrap(), "");
}

#[tokio::test]
async fn error_on_second_page_stores_nothing_of_that_profile() {
    let run = sync(vec![lines(), aggr(2), page(2, "10:00:00", "1 MB"), ko()]).await;
    assert!(matches!(run.result, Err(DashboardError::Api(_))));
    assert_eq!(run.storage.count_movements(LINE).unwrap(), 0);
}

#[tokio::test]
async fn announced_movements_that_never_arrive_are_reported() {
    let none = || vec![empty(), empty(), empty(), empty()];
    let mut missing = vec![lines(), aggr(500), page(1, "10:00:00", "1 MB")];
    missing.extend(none());
    let run = sync(missing).await;
    assert_eq!(run.result.unwrap().warnings.len(), 1);

    let mut cut_short = vec![lines(), aggr(2), page(2, "10:00:00", "1 MB"), empty()];
    cut_short[3]["totalPages"] = json!(3);
    let run = sync(cut_short).await;
    assert!(matches!(run.result, Err(DashboardError::Api(_))));
}

#[tokio::test]
async fn repeated_page_is_not_stored_as_new_traffic() {
    let same = page(2, "10:00:00", "1 MB");
    let run = sync(vec![lines(), aggr(2), same.clone(), same]).await;
    assert!(matches!(run.result, Err(DashboardError::Api(_))));
    assert_eq!(run.requests, 4);
    assert_eq!(run.storage.count_movements(LINE).unwrap(), 0);
}

#[tokio::test]
async fn missing_history_is_normal_and_unreadable_rows_are_reported() {
    let run = sync(vec![
        lines(),
        ko(),
        empty(),
        aggr(2),
        page(2, "10:00:00", "192.00 MB"),
        page(2, "10:20:00", "mezzo giga"),
        empty(),
        empty(),
    ])
    .await;
    let result = run.result.unwrap();
    assert_eq!(result.events_fetched, 1);
    assert_eq!(result.warnings.len(), 1, "{:?}", result.warnings);
}

#[tokio::test]
async fn interrupted_history_does_not_count_as_synced() {
    let run = sync(vec![lines(), aggr(1), ko()]).await;
    assert!(run.result.is_err());
    assert_eq!(run.storage.last_sync(LINE).unwrap(), "");
}

#[tokio::test]
async fn account_without_lines_does_not_trigger_a_new_login() {
    let run = sync(vec![json!({"status": "OK", "sim": []})]).await;
    assert!(matches!(run.result, Err(DashboardError::Api(_))));
}
