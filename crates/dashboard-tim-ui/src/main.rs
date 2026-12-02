//! Dashboard TIM: native dark-neumorphism desktop app (`iced` + `tiny-skia`).

mod app;
mod logging;
mod startup_error;
mod surfaces;
mod theme_ext;
mod widgets;

use app::{APP_ICON_SVG, DashboardTimApp};
use dashboard_tim_core::constants::{AppMeta, UIConstraints};
use dashboard_tim_core::models::DashboardError;
use dashboard_tim_infra::paths::{AppPaths, FileLock};
use dashboard_tim_infra::settings::load_settings;
use dashboard_tim_infra::storage::UsageStorage;
use iced::window;
use suite_ui::theme::{ThemeTokens, app_theme};
use tracing::error;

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

fn window_settings(size: iced::Size, min_size: Option<iced::Size>) -> window::Settings {
    window::Settings {
        size,
        min_size,
        icon: load_window_icon(),
        platform_specific: window::settings::PlatformSpecific {
            application_id: AppMeta::NAME.to_string(),
            ..Default::default()
        },
        ..Default::default()
    }
}

fn iced_settings() -> iced::Settings {
    iced::Settings {
        default_text_size: iced::Pixels(13.0),
        default_font: iced::Font::with_name(ThemeTokens::FONT_NAME),
        ..Default::default()
    }
}

fn prepare(paths: &AppPaths) -> Result<(FileLock, UsageStorage), DashboardError> {
    paths.ensure_user_dirs()?;
    let lock = paths.lock_instance()?;
    if let Err(err) = logging::init(&paths.log_file()) {
        eprintln!("Log su file non disponibile: {err}");
    }
    let database = paths.database_file();
    let storage = UsageStorage::open(&database).map_err(|e| {
        DashboardError::Storage(format!(
            "Impossibile aprire l'archivio {}: {e}",
            database.display()
        ))
    })?;
    Ok((lock, storage))
}

fn main() -> iced::Result {
    // Bound worker pools before iced/tokio/rayon start (36+ idle threads on 18-core CPUs otherwise).
    // SAFETY: called at the very start of main() before any secondary threads exist.
    unsafe {
        for pool in ["TOKIO_WORKER_THREADS", "RAYON_NUM_THREADS"] {
            if std::env::var_os(pool).is_none() {
                std::env::set_var(pool, "2");
            }
        }
    }

    let paths = AppPaths::from_env();
    let (lock, storage) = match prepare(&paths) {
        Ok(ready) => ready,
        Err(err) => {
            error!("Avvio non riuscito: {err}");
            eprintln!("Avvio non riuscito: {err}");
            return startup_error::run(err.to_string());
        }
    };

    let settings = load_settings(&paths.settings_file());
    let size = iced::Size::new(settings.window_width as f32, settings.window_height as f32);
    let min_size = iced::Size::new(
        UIConstraints::WINDOW_MIN_WIDTH as f32,
        UIConstraints::WINDOW_MIN_HEIGHT as f32,
    );

    iced::application(
        |_state: &DashboardTimApp| AppMeta::DISPLAY_NAME.to_string(),
        DashboardTimApp::update,
        DashboardTimApp::view,
    )
    .subscription(DashboardTimApp::subscription)
    .theme(|_| app_theme())
    .settings(iced_settings())
    .window(window::Settings {
        exit_on_close_request: false,
        ..window_settings(size, Some(min_size))
    })
    .run_with(move || {
        let app = DashboardTimApp::new(paths, storage, settings, lock);
        (app, iced::Task::none())
    })
}
