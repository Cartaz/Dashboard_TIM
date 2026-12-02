//! SQLite storage, settings/session JSON, files written by version 1 (Python), and the MyTIM
//! HTTP client against a local mock server.

mod common;

use std::time::Duration;

use dashboard_tim_core::constants::TimDefaults;
use dashboard_tim_core::models::{
    AppSettings, DashboardError, DataMovement, RenewalEvent, SavedSession, SimLine,
};
use dashboard_tim_infra::paths::AppPaths;
use dashboard_tim_infra::session::{load_saved_session, save_session};
use dashboard_tim_infra::settings::{load_settings, save_settings};
use dashboard_tim_infra::storage::UsageStorage;
use dashboard_tim_infra::tim_api::TimApiClient;
use jiff::civil::Date;
use serde_json::json;
use tempfile::TempDir;
use tokio_util::sync::CancellationToken;

fn d(y: i16, m: i8, day: i8) -> Date {
    Date::new(y, m, day).unwrap()
}

#[test]
fn storage_deduplication_aggregation_csv_and_renewals() {
    let dir = TempDir::new().unwrap();
    let storage = UsageStorage::open(&dir.path().join("usage.db")).unwrap();

    storage
        .upsert_sim_lines(&[SimLine::new("3330000000")])
        .unwrap();
    let block_192 = 192 * TimDefaults::BYTES_PER_MB;
    let batch = vec![
        DataMovement {
            msisdn: "3330000000".into(),
            event_datetime: "2026-11-15T08:00:00".into(),
            event_date: "2026-11-15".into(),
            volume_raw: "192.00 MB".into(),
            volume_bytes: block_192,
            description: "Traff. dati a vol.".into(),
            amount: 0.0,
            occurrence_index: 0,
            source_profile: "PROF16".into(),
        },
        DataMovement {
            msisdn: "3330000000".into(),
            event_datetime: "2026-11-15T08:20:00".into(),
            event_date: "2026-11-15".into(),
            volume_raw: "192.00 MB".into(),
            volume_bytes: block_192,
            description: "Traff. dati a vol.".into(),
            amount: 0.0,
            occurrence_index: 0,
            source_profile: "PROF16".into(),
        },
        DataMovement {
            msisdn: "3330000000".into(),
            event_datetime: "2026-11-16T10:00:00".into(),
            event_date: "2026-11-16".into(),
            volume_raw: "1.00 GB".into(),
            volume_bytes: TimDefaults::BYTES_PER_GB,
            description: "Traff. dati a vol.".into(),
            amount: 0.0,
            occurrence_index: 0,
            source_profile: "PROF16".into(),
        },
    ];

    storage.upsert_movements(&batch).unwrap();
    // Overlapping re-insert (PROF16 + PROF17): no double counting
    storage.upsert_movements(&batch).unwrap();
    assert_eq!(storage.count_movements("3330000000").unwrap(), 3);

    let summary = storage
        .build_period_summary(
            "3330000000",
            d(2026, 11, 15),
            d(2026, 11, 17),
            600.0,
            d(2026, 11, 16),
            Some(d(2026, 11, 16)),
        )
        .unwrap();
    assert_eq!(summary.total_days, 3);
    assert_eq!(summary.elapsed_days, 2);
    assert_eq!(summary.remaining_days, 1);
    assert_eq!(summary.total_blocks, 3);
    assert_eq!(summary.days.len(), 3);
    assert_eq!(summary.days[0].total_bytes, 2 * block_192);
    assert_eq!(summary.days[1].total_bytes, TimDefaults::BYTES_PER_GB);
    assert_eq!(summary.days[2].total_bytes, 0);
    assert_eq!(summary.peak_day.as_ref().unwrap().day, d(2026, 11, 16));
    assert!(summary.remaining_gb() < 600.0);

    let csv_path = dir.path().join("export.csv");
    let written = storage
        .export_period_csv(
            "3330000000",
            d(2026, 11, 15),
            d(2026, 11, 17),
            Some(d(2026, 11, 16)),
            &csv_path,
        )
        .unwrap();
    assert_eq!(written, 2, "days never downloaded are not zeros");
    let csv_text = std::fs::read_to_string(&csv_path).unwrap();
    assert!(csv_text.contains("2026-11-15"));

    storage
        .upsert_renewals(&[RenewalEvent {
            msisdn: "3330000000".into(),
            event_datetime: "2026-10-30T00:00:08".into(),
            event_date: "2026-10-30".into(),
            description: "Rinnovo offerta TIM".into(),
            amount: -11.98,
        }])
        .unwrap();
    let renewals = storage.renewals("3330000000").unwrap();
    assert_eq!(renewals[0].event_date, "2026-10-30");
}

#[test]
fn settings_and_session_python_json_compat() {
    let dir = TempDir::new().unwrap();
    let settings_path = dir.path().join("settings.json");
    let python_json = r#"{
  "monthly_limit_gb": 600.0,
  "renewal_day": 15,
  "auto_detect_renewal_day": false,
  "sync_history_months": true,
  "active_msisdn": "3330000000",
  "font_scale": 1.0,
  "window_width": 1280,
  "window_height": 820,
  "obsolete_extra_field": "ignored"
}"#;
    std::fs::write(&settings_path, python_json).unwrap();
    let loaded = load_settings(&settings_path);
    assert_eq!(loaded.monthly_limit_gb, 600.0);
    assert_eq!(loaded.renewal_day, 15);
    assert!(!loaded.auto_detect_renewal_day);
    assert!(loaded.sync_history_months);
    assert_eq!(loaded.active_msisdn, "3330000000");
    assert_eq!(loaded.window_width, 1280);
    assert_eq!(loaded.window_height, 820);

    save_settings(
        &AppSettings {
            monthly_limit_gb: 99999.0,
            renewal_day: 99,
            ..loaded
        },
        &settings_path,
    )
    .unwrap();
    let reloaded = load_settings(&settings_path);
    assert_eq!(reloaded.monthly_limit_gb, 10_000.0);
    assert_eq!(reloaded.renewal_day, 31);

    let session_path = dir.path().join("session.json");
    let sess = SavedSession {
        auth_token: "tok-123".into(),
        msisdn: "3330000000".into(),
        updated_at: "2026-11-28T17:34:41".into(),
    };
    save_session(&sess, &session_path).unwrap();
    let sess_back = load_saved_session(&session_path);
    assert_eq!(sess_back, sess);
}

/// Schema and rows exactly as version 1 wrote them, including the line-less `last_sync_at`.
#[test]
fn version_1_database_opens_with_its_data() {
    let dir = TempDir::new().unwrap();
    let path = dir.path().join("usage.db");
    let old = rusqlite::Connection::open(&path).unwrap();
    old.execute_batch(
        "CREATE TABLE data_movements (
            msisdn TEXT NOT NULL, event_datetime TEXT NOT NULL, event_date TEXT NOT NULL,
            volume_raw TEXT NOT NULL, volume_bytes INTEGER NOT NULL, description TEXT NOT NULL,
            amount REAL NOT NULL DEFAULT 0.0, occurrence_index INTEGER NOT NULL DEFAULT 0,
            source_profile TEXT NOT NULL DEFAULT 'PROF16',
            PRIMARY KEY (msisdn, event_datetime, volume_raw, description, occurrence_index));
         CREATE TABLE sync_metadata (key TEXT PRIMARY KEY, value TEXT NOT NULL);
         INSERT INTO data_movements VALUES
            ('3330000000', '2026-11-28T16:08:36', '2026-11-28', '192.00 MB', 201326592,
             'Traff. dati a vol.', 0.0, 0, 'PROF16');
         INSERT INTO sync_metadata VALUES ('last_sync_at', '28/11/2026 17:34');",
    )
    .unwrap();
    drop(old);

    let storage = UsageStorage::open(&path).unwrap();
    assert_eq!(storage.count_movements("3330000000").unwrap(), 1);
    assert_eq!(storage.last_sync("3330000000").unwrap(), "28/11/2026 17:34");
    storage
        .set_last_sync("3330000000", "02/12/2026 09:00")
        .unwrap();
    assert_eq!(storage.last_sync("3330000000").unwrap(), "02/12/2026 09:00");
    assert_eq!(storage.last_sync("3331111111").unwrap(), "");
}

#[test]
fn corrupt_database_is_an_error() {
    let dir = TempDir::new().unwrap();
    let path = dir.path().join("usage.db");
    std::fs::write(&path, vec![0x5a; 5000]).unwrap();
    assert!(UsageStorage::open(&path).is_err());
}

#[test]
fn backup_keeps_the_data_that_clearing_removes() {
    let dir = TempDir::new().unwrap();
    let storage = UsageStorage::open(&dir.path().join("usage.db")).unwrap();
    storage
        .upsert_sim_lines(&[SimLine::new("3330000000")])
        .unwrap();
    let backup = dir.path().join("backup.db");
    storage.backup_to(&backup).unwrap();
    storage.clear_all_data().unwrap();

    assert!(storage.list_sim_lines().unwrap().is_empty());
    let copy = UsageStorage::open(&backup).unwrap();
    assert_eq!(copy.list_sim_lines().unwrap().len(), 1);
}

#[test]
fn user_dirs_become_private_and_only_one_instance_runs() {
    use std::os::unix::fs::PermissionsExt;
    let dir = TempDir::new().unwrap();
    let data = dir.path().join("data");
    std::fs::create_dir(&data).unwrap();
    std::fs::set_permissions(&data, std::fs::Permissions::from_mode(0o755)).unwrap();
    let paths = AppPaths::from_roots(
        dir.path().join("config"),
        data.clone(),
        dir.path().join("state"),
    );

    paths.ensure_user_dirs().unwrap();
    let mode = std::fs::metadata(&data).unwrap().permissions().mode();
    assert_eq!(mode & 0o777, 0o700);

    let lock = paths.lock_instance().unwrap();
    assert!(paths.lock_instance().is_err());
    drop(lock);
    paths.lock_instance().unwrap();
}

#[tokio::test]
async fn tim_client_fetches_lines_paginated_dati_and_handles_401() {
    let responses = vec![
        (
            200,
            json!({
                "status": "OK",
                "sim": [{"fullMsisdn": "3330000000", "stato": "ATTIVO", "type": "PP", "active": true}]
            })
            .to_string(),
        ),
        (
            200,
            json!({
                "status": "OK",
                "finalCR": 16.94,
                "movements": [{"reqCategory": "DATI", "numOfEvents": 2, "totalUsage": "384.00 MB"}]
            })
            .to_string(),
        ),
        (
            200,
            json!({
                "status": "OK",
                "pageNumber": 1,
                "totalPages": 2,
                "lastEventId": "evt1",
                "lastEventCdrKey": "cdr1",
                "movements": [{
                    "reqCategory": "DATI",
                    "movementsDetails": [
                        {"dateTime": "2026-11-28T10:00:00", "volume": "192.00 MB", "desc": "Traff. dati a vol.", "amount": 0}
                    ]
                }]
            })
            .to_string(),
        ),
        (
            200,
            json!({
                "status": "OK",
                "pageNumber": 2,
                "totalPages": 2,
                "movements": [{
                    "reqCategory": "DATI",
                    "movementsDetails": [
                        {"dateTime": "2026-11-28T10:25:00", "volume": "192.00 MB", "desc": "Traff. dati a vol.", "amount": 0}
                    ]
                }]
            })
            .to_string(),
        ),
        (401, json!({"error": "unauthorized"}).to_string()),
    ];

    let (base_url, recorded) = common::spawn_mock_http(responses).await;
    let client =
        TimApiClient::with_base_url("test-token", &base_url, Duration::from_secs(5)).unwrap();
    let cancel = CancellationToken::new();

    let lines = client.get_sim_lines(&cancel).await.unwrap();
    assert_eq!(lines.len(), 1);
    assert_eq!(lines[0].msisdn, "3330000000");

    let movements = client
        .get_data_movements("3330000000", "PROF16", &cancel)
        .await
        .unwrap()
        .movements;
    assert_eq!(movements.len(), 2);

    let err = client.get_sim_lines(&cancel).await.unwrap_err();
    assert!(matches!(err, DashboardError::Auth(_)));

    let reqs = recorded.lock().unwrap();
    assert!(
        reqs[0]
            .to_ascii_lowercase()
            .contains("authorization: bearer test-token")
    );
    assert!(reqs[0].to_ascii_lowercase().contains("channel: mytimweb"));
    assert!(reqs[3].contains("next=Y"));
    assert!(reqs[3].contains("pageNumber=2"));
}
