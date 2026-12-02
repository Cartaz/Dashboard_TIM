//! Right column: welcome card, chart and daily list.

use dashboard_tim_core::models::{DailyRowItem, SortMode};
use dashboard_tim_core::volume_parser::{format_gb, format_int_it};
use iced::widget::{Column, Row, Space, button, column, container, row, scrollable, svg, text};
use iced::{Alignment, Background, Border, Color, Element, Length, Padding};

use super::{DashboardTimApp, Message};
use crate::surfaces::{NeuButtonOpts, inset_surface, neu_button, raised_strong};
use crate::theme_ext::Palette;
use crate::widgets::{daily_bar_chart, row_usage_bar};

impl DashboardTimApp {
    pub(super) fn view_welcome_card(&self) -> Element<'_, Message> {
        let icon_tile = inset_surface(
            container(
                svg(self.logo_svg.clone())
                    .width(Length::Fixed(46.0))
                    .height(Length::Fixed(46.0)),
            )
            .width(Length::Fill)
            .height(Length::Fill)
            .center_x(Length::Fill)
            .center_y(Length::Fill),
        )
        .radius(22.0)
        .depth(6.0)
        .active(true)
        .width(Length::Fixed(74.0))
        .height(Length::Fixed(74.0));

        let cta = neu_button(
            if self.syncing {
                "Accesso in corso…"
            } else if self.has_session {
                "Scarica i consumi"
            } else {
                "Accedi a MyTIM e sincronizza"
            },
            Some(self.login_message()),
            NeuButtonOpts {
                accent: true,
                enabled: !self.syncing,
                text_size: self.px(14.0),
                width: Length::Fixed(260.0),
                height: 46.0,
                ..Default::default()
            },
        );

        let inner = container(
            column![
                icon_tile,
                text(if self.has_session {
                    "Nessun consumo in archivio"
                } else {
                    "Collega il tuo account MyTIM"
                })
                    .size(self.px(21.0))
                    .font(Palette::FONT_SEMIBOLD)
                    .color(Palette::TEXT_PRIMARY)
                    .align_x(Alignment::Center),
                text("Si aprirà una finestra Chromium su mytim.tim.it dove potrai effettuare l'accesso in sicurezza. L'app raggrupperà automaticamente tutti i blocchi da 192 MB per giorno e salverà lo storico in locale.")
                    .size(self.px(13.0))
                    .font(Palette::FONT_REGULAR)
                    .color(Palette::TEXT_SECONDARY)
                    .align_x(Alignment::Center),
                Space::with_height(6),
                cta,
            ]
            .spacing(14)
            .align_x(Alignment::Center)
            .max_width(460.0),
        )
        .width(Length::Fill)
        .height(Length::Fill)
        .center_x(Length::Fill)
        .center_y(Length::Fill)
        .padding(30);

        raised_strong(inner)
            .radius(Palette::RADIUS_XL)
            .width(Length::Fill)
            .height(Length::Fill)
            .into()
    }

    pub(super) fn view_chart_card(&self) -> Element<'_, Message> {
        let budget_label = format!("{}/g", format_gb(self.summary.ideal_daily_budget_gb(), 2));

        let legend = row![
            row![
                container(Space::new(10, 10)).style(|_| container::Style {
                    background: Some(Background::Color(Palette::ACCENT)),
                    border: Border {
                        radius: 3.0.into(),
                        ..Default::default()
                    },
                    ..Default::default()
                }),
                text("GB / giorno")
                    .size(self.px(11.0))
                    .font(Palette::FONT_REGULAR)
                    .color(Palette::TEXT_SECONDARY),
            ]
            .spacing(5)
            .align_y(Alignment::Center),
            row![
                container(Space::new(12, 2)).style(|_| container::Style {
                    background: Some(Background::Color(Color {
                        a: 0.7,
                        ..Palette::ACCENT
                    })),
                    ..Default::default()
                }),
                text(format!("Budget {budget_label}"))
                    .size(self.px(11.0))
                    .font(Palette::FONT_REGULAR)
                    .color(Palette::TEXT_SECONDARY),
            ]
            .spacing(5)
            .align_y(Alignment::Center),
        ]
        .spacing(12)
        .align_y(Alignment::Center);

        let header = row![
            column![
                text("ANDAMENTO GIORNALIERO")
                    .size(self.px(10.0))
                    .font(Palette::FONT_BOLD)
                    .color(Palette::TEXT_MUTED),
                text("Consumo giorno per giorno")
                    .size(self.px(16.0))
                    .font(Palette::FONT_SEMIBOLD)
                    .color(Palette::TEXT_PRIMARY),
            ]
            .spacing(1),
            Space::with_width(Length::Fill),
            legend,
        ]
        .align_y(Alignment::Center)
        .width(Length::Fill);

        let chart = daily_bar_chart(
            &self.chart_points,
            self.summary.ideal_daily_budget_gb(),
            &self.selected_day_iso,
            self.font_scale(),
            Message::SelectDay,
        );

        raised_strong(
            column![header, chart]
                .spacing(8)
                .width(Length::Fill)
                .height(Length::Fill),
        )
        .radius(Palette::RADIUS_XL)
        .padding(18)
        .width(Length::Fill)
        .height(Length::Fixed(256.0))
        .into()
    }

    pub(super) fn view_daily_list_card(&self) -> Element<'_, Message> {
        let meta = format!(
            "{} giorni · {} blocchi TIM raggruppati",
            self.summary.total_days,
            format_int_it(self.summary.total_blocks)
        );

        let filter_opts = |selected: bool| NeuButtonOpts {
            selected,
            text_size: self.px(11.0),
            height: 32.0,
            h_pad: 12.0,
            ..Default::default()
        };

        let header = row![
            column![
                text("DETTAGLIO GIORNALIERO")
                    .size(self.px(10.0))
                    .font(Palette::FONT_BOLD)
                    .color(Palette::TEXT_MUTED),
                text(meta)
                    .size(self.px(12.0))
                    .font(Palette::FONT_REGULAR)
                    .color(Palette::TEXT_SECONDARY),
            ]
            .spacing(1),
            Space::with_width(Length::Fill),
            neu_button(
                "Recenti",
                Some(Message::SetSortMode(SortMode::DateDesc)),
                filter_opts(self.sort_mode == SortMode::DateDesc),
            ),
            neu_button(
                "Cronologico",
                Some(Message::SetSortMode(SortMode::DateAsc)),
                filter_opts(self.sort_mode == SortMode::DateAsc),
            ),
            neu_button(
                "Più alti",
                Some(Message::SetSortMode(SortMode::UsageDesc)),
                filter_opts(self.sort_mode == SortMode::UsageDesc),
            ),
            neu_button(
                if self.hide_zero_days {
                    "Mostra 0 GB"
                } else {
                    "Solo attivi"
                },
                Some(Message::ToggleHideZeroDays),
                filter_opts(self.hide_zero_days),
            ),
        ]
        .spacing(8)
        .align_y(Alignment::Center)
        .width(Length::Fill);

        let mut list_col = Column::new().spacing(6).width(Length::Fill);
        for item in &self.rows {
            list_col = list_col.push(self.view_daily_row(item));
        }

        let scroll = scrollable(list_col)
            .width(Length::Fill)
            .height(Length::Fill)
            .style(suite_ui::styles::neu_scrollbar);

        raised_strong(
            column![header, scroll]
                .spacing(10)
                .width(Length::Fill)
                .height(Length::Fill),
        )
        .radius(Palette::RADIUS_XL)
        .padding(18)
        .width(Length::Fill)
        .height(Length::Fill)
        .into()
    }

    pub(super) fn view_daily_row<'a>(&'a self, item: &'a DailyRowItem) -> Element<'a, Message> {
        let row_selected = self.selected_day_iso == item.iso_date;

        let mut date_group = Row::new()
            .spacing(6)
            .align_y(Alignment::Center)
            .width(Length::Fixed(168.0));

        date_group = date_group.push(
            text(&item.date_label)
                .size(self.px(12.5))
                .font(if item.is_today || row_selected {
                    Palette::FONT_SEMIBOLD
                } else {
                    Palette::FONT_REGULAR
                })
                .color(if item.is_today || row_selected {
                    Palette::ACCENT
                } else {
                    Palette::TEXT_PRIMARY
                }),
        );

        if item.is_peak {
            date_group = date_group.push(container(Space::new(6, 6)).style(|_| container::Style {
                background: Some(Background::Color(Palette::DANGER)),
                border: Border {
                    radius: 3.0.into(),
                    ..Default::default()
                },
                ..Default::default()
            }));
        }

        let bar = row_usage_bar(item.ratio, item.over_budget);

        let blocks_txt = container(
            text(&item.blocks_label)
                .size(self.px(11.0))
                .font(Palette::FONT_REGULAR)
                .color(Palette::TEXT_MUTED),
        )
        .width(Length::Fixed(self.px(98.0)))
        .align_x(Alignment::End);

        let vol_color = if item.ratio > 0.0 {
            if item.over_budget {
                Palette::DANGER
            } else {
                Palette::TEXT_PRIMARY
            }
        } else {
            Palette::TEXT_MUTED
        };
        let vol_txt = container(
            text(&item.formatted_volume)
                .size(self.px(13.0))
                .font(if item.ratio > 0.0 {
                    Palette::FONT_BOLD
                } else {
                    Palette::FONT_REGULAR
                })
                .color(vol_color),
        )
        .width(Length::Fixed(82.0))
        .align_x(Alignment::End);

        let inner = row![date_group, bar, blocks_txt, vol_txt]
            .spacing(12)
            .align_y(Alignment::Center)
            .width(Length::Fill)
            .height(Length::Fill);

        let surface = inset_surface(inner)
            .radius(Palette::RADIUS_SM)
            .depth(4.5)
            .selected(row_selected)
            .active(item.is_today)
            .padding(Padding {
                top: 0.0,
                right: 14.0,
                bottom: 0.0,
                left: 14.0,
            })
            .width(Length::Fill)
            .height(Length::Fixed(46.0));

        button(surface)
            .padding(0)
            .width(Length::Fill)
            .style(|_, _| button::Style {
                background: None,
                ..Default::default()
            })
            .on_press(Message::SelectDay(item.iso_date.clone()))
            .into()
    }
}
