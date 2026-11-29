//! Exact visual tokens matching `ui/qml/Theme.qml` on top of `suite_ui::ThemeTokens`.

use iced::Color;
use suite_ui::ThemeTokens;

pub struct Palette;

impl Palette {
    pub const SURFACE: Color = ThemeTokens::SURFACE;
    pub const ACCENT: Color = ThemeTokens::ACCENT;
    pub const DANGER: Color = Color::from_rgb(1.0, 77.0 / 255.0, 61.0 / 255.0);
    pub const SUCCESS: Color = Color::from_rgb(76.0 / 255.0, 195.0 / 255.0, 138.0 / 255.0);

    pub const TEXT_PRIMARY: Color = ThemeTokens::TEXT;
    pub const TEXT_SECONDARY: Color = ThemeTokens::MUTED;
    pub const TEXT_MUTED: Color = Color::from_rgb(90.0 / 255.0, 90.0 / 255.0, 90.0 / 255.0);
    pub const LINE: Color = Color::from_rgba(1.0, 1.0, 1.0, 0.05);

    pub const ACCENT_BORDER: Color = Color::from_rgba(1.0, 0.4, 0.0, 0.28);
    pub const ACCENT_LINE: Color = Color::from_rgba(1.0, 0.4, 0.0, 0.16);

    pub const BAR_NORMAL: Color = Color::from_rgb(217.0 / 255.0, 87.0 / 255.0, 0.0);
    pub const BAR_TODAY: Color = Color::from_rgb(1.0, 145.0 / 255.0, 71.0 / 255.0);
    pub const BAR_HOVER: Color = Color::from_rgb(1.0, 123.0 / 255.0, 36.0 / 255.0);
    pub const BAR_EMPTY: Color = Color::from_rgb(42.0 / 255.0, 42.0 / 255.0, 42.0 / 255.0);

    pub const GAUGE_TRACK: Color = Color::from_rgb(28.0 / 255.0, 28.0 / 255.0, 28.0 / 255.0);
    pub const GAUGE_WARN: Color = Color::from_rgb(1.0, 136.0 / 255.0, 38.0 / 255.0);

    pub const RADIUS_XL: f32 = ThemeTokens::PANEL_RADIUS;
    pub const RADIUS_LG: f32 = ThemeTokens::CARD_RADIUS;
    pub const RADIUS_MD: f32 = ThemeTokens::CONTROL_RADIUS;
    pub const RADIUS_SM: f32 = ThemeTokens::SMALL_RADIUS;

    pub const FONT_REGULAR: iced::Font = iced::Font::with_name(ThemeTokens::FONT_NAME);
    pub const FONT_MEDIUM: iced::Font = iced::Font {
        weight: iced::font::Weight::Medium,
        ..Self::FONT_REGULAR
    };
    pub const FONT_SEMIBOLD: iced::Font = iced::Font {
        weight: iced::font::Weight::Semibold,
        ..Self::FONT_REGULAR
    };
    pub const FONT_BOLD: iced::Font = iced::Font {
        weight: iced::font::Weight::Bold,
        ..Self::FONT_REGULAR
    };
}
