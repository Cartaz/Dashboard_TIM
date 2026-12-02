//! Window shown instead of the dashboard when the app cannot start.

use dashboard_tim_core::constants::AppMeta;
use iced::widget::{column, container, text};
use iced::{Alignment, Element, Length, Size, Task};
use suite_ui::theme::app_theme;

use crate::surfaces::{NeuButtonOpts, neu_button};
use crate::theme_ext::Palette;

#[derive(Debug, Clone)]
struct Close;

fn view(message: &String) -> Element<'_, Close> {
    container(
        column![
            text("Dashboard TIM non può avviarsi")
                .size(20)
                .font(Palette::FONT_SEMIBOLD)
                .color(Palette::DANGER),
            text(message).size(13).color(Palette::TEXT_PRIMARY),
            neu_button(
                "Chiudi",
                Some(Close),
                NeuButtonOpts {
                    width: Length::Fixed(120.0),
                    ..Default::default()
                },
            ),
        ]
        .spacing(20)
        .align_x(Alignment::Center),
    )
    .center(Length::Fill)
    .padding(30)
    .into()
}

pub fn run(message: String) -> iced::Result {
    iced::application(
        |_: &String| AppMeta::DISPLAY_NAME.to_string(),
        |_: &mut String, _: Close| iced::exit(),
        view,
    )
    .theme(|_| app_theme())
    .settings(crate::iced_settings())
    .window(crate::window_settings(Size::new(560.0, 280.0), None))
    .run_with(move || (message, Task::none()))
}
