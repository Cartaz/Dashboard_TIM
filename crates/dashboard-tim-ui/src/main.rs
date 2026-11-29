//! Dashboard TIM — Native Rust Dark Neumorphism desktop application.
//! Uses `iced` (`tiny-skia`) with bounded thread pools (2 Tokio + 2 Rayon workers)
//! and glibc allocator (`MALLOC_ARENA_MAX=2`) for ultra-low PSS on CachyOS / KDE Wayland.

mod app;
mod surfaces;
mod theme_ext;
mod widgets;

use std::path::PathBuf;
use std::time::Instant;

use app::{APP_ICON_SVG, DashboardTimApp};
use dashboard_tim_core::constants::{AppMeta, UIConstraints};
use dashboard_tim_core::date_ranges::billing_cycle_for_date;
use dashboard_tim_core::tim_payload::parse_data_movements_payload;
use dashboard_tim_core::volume_parser::parse_volume_to_bytes;
use dashboard_tim_infra::storage::UsageStorage;
use iced::window;
use jiff::civil::Date;
use serde_json::{Map, Value, json};
use suite_ui::theme::{ThemeTokens, app_theme};

fn load_window_icon() -> Option<window::Icon> {
    let opt = resvg::usvg::Options::default();
    let tree = resvg::usvg::Tree::from_data(APP_ICON_SVG, &opt).ok()?;
    let size = 64u32;
    let mut pixmap = tiny_skia::Pixmap::new(size, size)?;
    let scale = (size as f32) / tree.size().width().max(1.0);
    let transform = tiny_skia::Transform::from_scale(scale, scale);
    resvg::render(&tree, transform, &mut pixmap.as_mut());
    // Un-premultiply RGBA for window icon
    let mut rgba = pixmap.take();
    for px in rgba.as_chunks_mut::<4>().0 {
        let a = px[3];
        if a > 0 && a < 255 {
            let af = a as f32 / 255.0;
            px[0] = ((px[0] as f32 / af).min(255.0)) as u8;
            px[1] = ((px[1] as f32 / af).min(255.0)) as u8;
            px[2] = ((px[2] as f32 / af).min(255.0)) as u8;
        }
    }
    window::icon::from_rgba(rgba, size, size).ok()
}

fn run_core_benchmark(db_path: Option<PathBuf>) {
    let resolved_db =
        db_path.unwrap_or_else(|| dashboard_tim_infra::paths::AppPaths::from_env().database_file());
    let storage = UsageStorage::open(&resolved_db).expect("open benchmark sqlite db");

    // Load raw rows for payload parsing benchmark (apples-to-apples with Python M0)
    let raw_maps: Vec<Map<String, Value>> = storage
        .load_raw_movements_for_bench()
        .expect("read raw movements")
        .into_iter()
        .map(|(dt, vol, desc, amt)| {
            let mut m = Map::new();
            m.insert("dateTime".to_string(), json!(dt));
            m.insert("volume".to_string(), json!(vol));
            m.insert("desc".to_string(), json!(desc));
            m.insert("amount".to_string(), json!(amt));
            m
        })
        .collect();
    let map_refs: Vec<&Map<String, Value>> = raw_maps.iter().collect();
    println!("Loaded {} real movements", raw_maps.len());

    // Bench 1: parse_volume_to_bytes x 10_000
    let samples: Vec<String> = raw_maps
        .iter()
        .take(1000)
        .filter_map(|m| m.get("volume").and_then(Value::as_str).map(str::to_string))
        .collect();
    let t0 = Instant::now();
    let mut vol_acc = 0u64;
    for _ in 0..10 {
        for s in &samples {
            vol_acc = vol_acc.wrapping_add(parse_volume_to_bytes(s));
        }
    }
    let vol_ms = t0.elapsed().as_secs_f64() * 1000.0;
    println!("parse_volume_to_bytes (10k calls): {vol_ms:.3} ms (acc={vol_acc})");

    // Bench 2: parse_data_movements_payload (20 iters)
    let t0 = Instant::now();
    let mut parsed_len = 0usize;
    for _ in 0..20 {
        parsed_len = parse_data_movements_payload("3330000000", &map_refs, "PROF16").len();
    }
    let parse_ms = (t0.elapsed().as_secs_f64() * 1000.0) / 20.0;
    println!(
        "parse_data_movements_payload ({} rows, avg): {parse_ms:.3} ms (parsed={parsed_len})",
        raw_maps.len()
    );

    // Bench 3: build_period_summary (200 iters)
    let ref_date = Date::new(2026, 11, 28).unwrap();
    let (start_d, end_d) = billing_cycle_for_date(ref_date, 15, 0);
    let msisdn = storage
        .list_sim_lines()
        .ok()
        .and_then(|v| v.into_iter().next().map(|l| l.msisdn))
        .unwrap_or_else(|| "3330000000".to_string());
    let t0 = Instant::now();
    let mut last_used = 0.0;
    let mut last_blocks = 0u64;
    for _ in 0..200 {
        let s = storage
            .build_period_summary(&msisdn, start_d, end_d, 600.0, ref_date)
            .expect("summary");
        last_used = s.used_gb();
        last_blocks = s.total_blocks;
    }
    let summary_ms = (t0.elapsed().as_secs_f64() * 1000.0) / 200.0;
    println!(
        "build_period_summary (cycle {start_d}..{end_d}, avg): {summary_ms:.3} ms | used={last_used:.2} GB, blocks={last_blocks}"
    );

    // Bench 4: export_period_csv (100 iters)
    let out_csv = std::env::temp_dir().join("dashboard-tim-rust-bench.csv");
    let t0 = Instant::now();
    for _ in 0..100 {
        let _ = storage
            .export_period_csv(&msisdn, start_d, end_d, &out_csv)
            .expect("csv");
    }
    let csv_ms = (t0.elapsed().as_secs_f64() * 1000.0) / 100.0;
    let _ = std::fs::remove_file(&out_csv);
    println!("export_period_csv (avg): {csv_ms:.3} ms");
}

fn main() -> iced::Result {
    // Bound worker thread pools BEFORE iced/tokio/rayon initialize (prevents 36+ idle threads on 18-core CPUs).
    // SAFETY: called at the very start of main() before any secondary threads exist.
    unsafe {
        if std::env::var_os("TOKIO_WORKER_THREADS").is_none() {
            std::env::set_var("TOKIO_WORKER_THREADS", "2");
        }
        if std::env::var_os("RAYON_NUM_THREADS").is_none() {
            std::env::set_var("RAYON_NUM_THREADS", "2");
        }
        if std::env::var_os("MALLOC_ARENA_MAX").is_none() {
            std::env::set_var("MALLOC_ARENA_MAX", "2");
        }
    }

    let args: Vec<String> = std::env::args().collect();
    if let Some(pos) = args.iter().position(|a| a == "--bench-core") {
        let db = args.get(pos + 1).map(PathBuf::from);
        run_core_benchmark(db);
        return Ok(());
    }

    let _ = tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_env("DASHBOARD_TIM_LOG_LEVEL")
                .unwrap_or_else(|_| tracing_subscriber::EnvFilter::new("warn")),
        )
        .try_init();

    let init_size = DashboardTimApp::initial_window_size();
    let window_settings = window::Settings {
        size: init_size,
        min_size: Some(iced::Size::new(
            UIConstraints::WINDOW_MIN_WIDTH as f32,
            UIConstraints::WINDOW_MIN_HEIGHT as f32,
        )),
        icon: load_window_icon(),
        exit_on_close_request: false,
        platform_specific: window::settings::PlatformSpecific {
            application_id: AppMeta::NAME.to_string(),
            ..Default::default()
        },
        ..Default::default()
    };

    iced::application(
        |_state: &DashboardTimApp| AppMeta::DISPLAY_NAME.to_string(),
        DashboardTimApp::update,
        DashboardTimApp::view,
    )
    .subscription(DashboardTimApp::subscription)
    .theme(|_| app_theme())
    .default_font(iced::Font::with_name(ThemeTokens::FONT_NAME))
    .settings(iced::Settings {
        default_text_size: iced::Pixels(13.0),
        default_font: iced::Font::with_name(ThemeTokens::FONT_NAME),
        ..Default::default()
    })
    .window(window_settings)
    .run_with(DashboardTimApp::new)
}
