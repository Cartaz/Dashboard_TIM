//! Window layout, workspace and toast.

use iced::widget::{Space, column, container, row, stack, text};
use iced::{Alignment, Background, Border, Element, Length};

use super::{DashboardTimApp, Message, ToastState};
use crate::surfaces::raised_soft;
use crate::theme_ext::Palette;

impl DashboardTimApp {
    pub fn view(&self) -> Element<'_, Message> {
        let compact = self.window_width < 1160.0;
        let shell_margin: f32 = if compact { 14.0 } else { 20.0 };
        let panel_gap: f32 = if compact { 12.0 } else { 16.0 };

        let main_shell = container(
            column![
                self.view_header(compact),
                self.view_range_bar(compact),
                self.view_workspace(compact, panel_gap),
            ]
            .spacing(panel_gap)
            .width(Length::Fill)
            .height(Length::Fill),
        )
        .width(Length::Fill)
        .height(Length::Fill)
        .padding(shell_margin)
        .style(|_| container::Style {
            background: Some(Background::Color(Palette::SURFACE)),
            ..Default::default()
        });

        let mut layers: Vec<Element<'_, Message>> = vec![main_shell.into()];

        if self.settings_open {
            layers.push(self.view_settings_modal());
        }

        if let Some(toast) = &self.toast {
            layers.push(self.view_toast(toast));
        }

        stack(layers)
            .width(Length::Fill)
            .height(Length::Fill)
            .into()
    }

    pub(super) fn view_workspace(&self, compact: bool, panel_gap: f32) -> Element<'_, Message> {
        let left_width = if compact { 330.0 } else { 376.0 };

        let left_col = column![self.view_gauge_card(), self.view_kpi_card(),]
            .spacing(panel_gap)
            .width(Length::Fixed(left_width))
            .height(Length::Fill);

        let right_col: Element<'_, Message> = if !self.has_data {
            self.view_welcome_card()
        } else {
            column![self.view_chart_card(), self.view_daily_list_card(),]
                .spacing(panel_gap)
                .width(Length::Fill)
                .height(Length::Fill)
                .into()
        };

        row![left_col, right_col]
            .spacing(panel_gap)
            .width(Length::Fill)
            .height(Length::Fill)
            .into()
    }

    pub(super) fn view_toast<'a>(&'a self, toast: &'a ToastState) -> Element<'a, Message> {
        let bar_color = if toast.error {
            Palette::DANGER
        } else {
            Palette::ACCENT
        };

        let toast_card = raised_soft(
            row![
                container(Space::new(4, Length::Fill)).style(move |_| container::Style {
                    background: Some(Background::Color(bar_color)),
                    border: Border {
                        radius: 2.0.into(),
                        ..Default::default()
                    },
                    ..Default::default()
                }),
                column![
                    text(&toast.title)
                        .size(self.px(13.0))
                        .font(Palette::FONT_BOLD)
                        .color(Palette::TEXT_PRIMARY),
                    text(&toast.message)
                        .size(self.px(11.0))
                        .font(Palette::FONT_REGULAR)
                        .color(Palette::TEXT_SECONDARY),
                ]
                .spacing(4)
                .width(Length::Fill),
            ]
            .spacing(12)
            .width(Length::Fill)
            .height(Length::Fill),
        )
        .radius(Palette::RADIUS_MD)
        .selected(!toast.error)
        .padding([14, 14])
        .width(Length::Fixed(350.0))
        .height(Length::Fixed(if toast.message.chars().count() > 90 {
            128.0
        } else {
            86.0
        }));

        container(toast_card)
            .width(Length::Fill)
            .height(Length::Fill)
            .align_x(Alignment::End)
            .align_y(Alignment::End)
            .padding(22)
            .into()
    }
}
