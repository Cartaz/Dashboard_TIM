use dashboard_tim_core::models::DataMovement;
use dashboard_tim_infra::settings::load_settings;
use tempfile::TempDir;

use super::*;

const LINE: &str = "3330000000";

fn app(settings: AppSettings) -> (DashboardTimApp, TempDir) {
    let dir = TempDir::new().unwrap();
    let root = dir.path();
    let paths = AppPaths::from_roots(root.join("c"), root.join("d"), root.join("s"));
    paths.ensure_user_dirs().unwrap();
    let lock = paths.lock_instance().unwrap();
    let storage = UsageStorage::open(&paths.database_file()).unwrap();
    let settings = AppSettings {
        active_msisdn: LINE.into(),
        ..settings
    };
    (DashboardTimApp::new(paths, storage, settings, lock), dir)
}

fn store_one_block(app: &mut DashboardTimApp) {
    store_block_on(app, Zoned::now().date());
}

fn store_block_on(app: &mut DashboardTimApp, day: Date) {
    let iso = format_date_iso(day);
    app.storage
        .upsert_movements(&[DataMovement {
            msisdn: LINE.into(),
            event_datetime: format!("{iso}T00:00:01"),
            event_date: iso,
            volume_raw: "192.00 MB".into(),
            volume_bytes: 192 * TimDefaults::BYTES_PER_MB,
            description: "Traff. dati".into(),
            amount: 0.0,
            occurrence_index: 0,
            source_profile: "PROF16".into(),
        }])
        .unwrap();
    app.refresh_from_storage();
}

fn synced(line_replaced: bool, renewal: RenewalDetection) -> Message {
    Message::SyncCompleted(Ok(SyncResult {
        msisdn: LINE.into(),
        line_replaced,
        events_fetched: 1,
        renewal,
        warnings: Vec::new(),
    }))
}

fn toast_title(app: &DashboardTimApp) -> &str {
    app.toast.as_ref().map_or("", |t| t.title.as_str())
}

#[test]
fn settings_saved_while_syncing_survive_the_sync() {
    let (mut app, _dir) = app(AppSettings::default());
    let _ = app.start_sync_task(false);
    let _ = app.update(Message::OpenSettings);
    let _ = app.update(Message::DraftLimitChanged("300".into()));
    let _ = app.update(Message::SaveSettingsModal);
    let _ = app.update(synced(false, RenewalDetection::Day(20)));

    assert_eq!(app.settings.monthly_limit_gb, 300.0);
    assert_eq!(app.settings.renewal_day, 20);
    assert_eq!(load_settings(&app.paths.settings_file()), app.settings);
}

#[test]
fn manual_renewal_day_is_never_replaced() {
    let (mut app, _dir) = app(AppSettings {
        renewal_day: 15,
        auto_detect_renewal_day: false,
        ..Default::default()
    });
    let _ = app.start_sync_task(false);
    let _ = app.update(synced(false, RenewalDetection::Day(30)));
    assert_eq!(app.settings.renewal_day, 15);
}

#[test]
fn clearing_needs_a_deliberate_second_click_and_leaves_a_backup() {
    let (mut app, _dir) = app(AppSettings::default());
    store_one_block(&mut app);

    let _ = app.update(Message::ClearArchive);
    let _ = app.update(Message::ClearArchive);
    assert!(app.has_data, "a double click must not clear");
    std::thread::sleep(CONFIRM_DELAY);
    let _ = app.update(Message::NoOp);
    let _ = app.update(Message::ClearArchive);
    assert!(app.has_data, "an interrupted confirmation must not clear");

    std::thread::sleep(CONFIRM_DELAY);
    let _ = app.update(Message::DismissToast(0));
    let _ = app.update(Message::ClearArchive);
    assert!(!app.has_data);
    let backups: Vec<_> = std::fs::read_dir(app.paths.backups_dir())
        .unwrap()
        .map(|entry| entry.unwrap().path())
        .collect();
    assert_eq!(backups.len(), 1);
    let copy = UsageStorage::open(&backups[0]).unwrap();
    assert_eq!(copy.count_movements(LINE).unwrap(), 1);
}

#[test]
fn archive_is_kept_when_the_backup_fails() {
    let (mut app, _dir) = app(AppSettings::default());
    store_one_block(&mut app);
    std::fs::remove_dir(app.paths.backups_dir()).unwrap();
    let _ = app.update(Message::ClearArchive);
    std::thread::sleep(CONFIRM_DELAY);
    let _ = app.update(Message::ClearArchive);
    assert!(app.has_data);
    assert_eq!(toast_title(&app), "Svuotamento non riuscito");
}

#[test]
fn invalid_settings_are_reported_and_not_saved() {
    for (limit, day) in [("abc", "15"), ("0", "15"), ("600", "32"), ("600", "")] {
        let (mut app, _dir) = app(AppSettings::default());
        let before = app.settings.clone();
        let _ = app.update(Message::OpenSettings);
        let _ = app.update(Message::DraftLimitChanged(limit.into()));
        let _ = app.update(Message::DraftRenewalChanged(day.into()));
        let _ = app.update(Message::SaveSettingsModal);
        assert!(app.settings_open);
        assert!(
            toast_title(&app).ends_with("non valido") || toast_title(&app).ends_with("non valida")
        );
        assert_eq!(app.settings, before);
    }
}

#[test]
fn line_choice_is_discarded_by_cancel() {
    let (mut app, _dir) = app(AppSettings::default());
    let _ = app.update(Message::OpenSettings);
    let _ = app.update(Message::SelectSimLine("3331111111".into()));
    let _ = app.update(Message::CloseSettings);
    assert_eq!(app.msisdn, LINE);

    let _ = app.update(Message::OpenSettings);
    let _ = app.update(Message::SelectSimLine("3331111111".into()));
    let _ = app.update(Message::SaveSettingsModal);
    assert_eq!(app.msisdn, "3331111111");
}

#[test]
fn custom_range_is_bounded_and_keeps_the_cycle_budget() {
    let (mut app, _dir) = app(AppSettings {
        renewal_day: 15,
        ..Default::default()
    });
    let range = |app: &mut DashboardTimApp, from: &str, to: &str| {
        let _ = app.update(Message::FromDateChanged(from.into()));
        let _ = app.update(Message::ToDateChanged(to.into()));
        let _ = app.update(Message::ApplyCustomRange);
    };
    range(&mut app, "01/01/2020", "31/12/2026");
    assert_eq!(toast_title(&app), "Intervallo troppo lungo");
    assert_eq!(app.preset_mode, PresetMode::Cycle);

    range(&mut app, "16/11/2026", "16/11/2026");
    assert_eq!(app.preset_mode, PresetMode::Custom);
    assert_eq!(app.summary.ideal_daily_budget_gb(), 20.0);
}

#[test]
fn partial_and_cancelled_syncs_are_not_reported_as_complete() {
    let (mut app, _dir) = app(AppSettings::default());
    let _ = app.update(Message::SyncCompleted(Ok(SyncResult {
        msisdn: LINE.into(),
        line_replaced: false,
        events_fetched: 1,
        renewal: RenewalDetection::Unknown,
        warnings: vec!["Due mesi fa: errore".into()],
    })));
    assert_eq!(toast_title(&app), "Sincronizzazione parziale");

    let _ = app.update(Message::SyncCompleted(Err(DashboardError::Cancelled)));
    assert_eq!(toast_title(&app), "Sincronizzazione annullata");
}

#[test]
fn unreadable_archive_is_shown_to_the_user() {
    let (mut app, _dir) = app(AppSettings::default());
    let broken = rusqlite::Connection::open(app.paths.database_file()).unwrap();
    broken.execute_batch("DROP TABLE data_movements").unwrap();
    app.summary.total_bytes = 1;
    app.refresh_from_storage();
    assert!(app.storage_error.is_some());
    assert_eq!(app.summary.total_bytes, 0);
}

#[test]
fn saving_an_open_modal_keeps_what_the_sync_detected() {
    let (mut app, _dir) = app(AppSettings::default());
    app.settings.active_msisdn.clear();
    app.refresh_from_storage();
    let _ = app.start_sync_task(true);
    let _ = app.update(Message::OpenSettings);
    let _ = app.update(synced(true, RenewalDetection::Day(15)));
    let _ = app.update(Message::DraftLimitChanged("300".into()));
    let _ = app.update(Message::SaveSettingsModal);
    assert_eq!(app.settings.active_msisdn, LINE);
    assert_eq!(app.settings.renewal_day, 15);
    assert_eq!(app.settings.monthly_limit_gb, 300.0);
}

#[test]
fn interrupted_sync_covers_exactly_the_stored_days() {
    let (mut app, _dir) = app(AppSettings::default());
    let last = Zoned::now().date().yesterday().unwrap();
    store_block_on(&mut app, last);
    assert_eq!(app.summary.data_through, last);

    // A later sync that stops halfway leaves an older sync date next to newer movements.
    app.storage.set_last_sync(LINE, "01/01/2026 10:00").unwrap();
    app.refresh_from_storage();
    assert_eq!(app.summary.data_through, last);
}

#[test]
fn quitting_lets_the_running_sync_stop_first() {
    let (mut app, _dir) = app(AppSettings::default());
    let _ = app.start_sync_task(false);
    let _ = app.update(Message::QuitApp);
    assert!(app.quitting && app.sync_cancel.is_cancelled());
}
