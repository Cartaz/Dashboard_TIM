//! Header, presets and range bar.

use dashboard_tim_core::constants::AppMeta;
use dashboard_tim_core::date_ranges::format_range_label_it;
use dashboard_tim_core::models::PresetMode;
use dashboard_tim_core::volume_parser::format_msisdn;
use iced::widget::{Row, Space, column, container, row, svg, text, text_input};
use iced::{Alignment, Background, Border, Element, Length, Padding};

use super::{DashboardTimApp, Message};
use crate::surfaces::{
    NeuButtonOpts, inset_surface, neu_button, neu_button_custom, raised_soft, raised_strong,
};
use crate::theme_ext::Palette;

impl DashboardTimApp {
    pub(super) fn view_header(&self, compact: bool) -> Element<'_, Message> {
        let icon_box = inset_surface(
            container(
                svg(self.logo_svg.clone())
                    .width(Length::Fixed(28.0))
                    .height(Length::Fixed(28.0)),
            )
            .width(Length::Fill)
            .height(Length::Fill)
            .center_x(Length::Fill)
            .center_y(Length::Fill),
        )
        .radius(Palette::RADIUS_MD)
        .depth(5.2)
        .border_color(Palette::ACCENT_LINE)
        .width(Length::Fixed(42.0))
        .height(Length::Fixed(42.0));

        let msisdn = &self.msisdn;
        let subtitle = if let Some(err) = &self.storage_error {
            err.clone()
        } else if self.syncing && !self.sync_status_text.is_empty() {
            self.sync_status_text.clone()
        } else if msisdn.is_empty() {
            "Collega il tuo account MyTIM per iniziare".to_string()
        } else if !self.last_sync_at.is_empty() {
            format!(
                "{} · Aggiornato {}",
                format_msisdn(msisdn),
                self.last_sync_at
            )
        } else {
            format_msisdn(msisdn)
        };

        let brand_block = row![
            icon_box,
            column![
                text(AppMeta::DISPLAY_NAME)
                    .size(self.px(16.0))
                    .font(Palette::FONT_SEMIBOLD)
                    .color(Palette::TEXT_PRIMARY),
                text(subtitle)
                    .size(self.px(11.0))
                    .font(Palette::FONT_REGULAR)
                    .color(if self.storage_error.is_some() {
                        Palette::DANGER
                    } else if self.syncing {
                        Palette::ACCENT
                    } else if self.is_stale() {
                        Palette::GAUGE_WARN
                    } else {
                        Palette::TEXT_SECONDARY
                    }),
            ]
            .spacing(1)
            .width(Length::Fill),
        ]
        .spacing(12)
        .align_y(Alignment::Center)
        .width(Length::Fixed(if compact { 230.0 } else { 285.0 }));

        let preset_opts = |selected: bool| NeuButtonOpts {
            selected,
            text_size: self.px(12.0),
            height: 36.0,
            h_pad: 14.0,
            ..Default::default()
        };

        let mut presets_row = Row::new().spacing(7).align_y(Alignment::Center);
        presets_row = presets_row
            .push(neu_button(
                "Ciclo attivo",
                Some(Message::SelectPreset(PresetMode::Cycle, 0)),
                preset_opts(self.preset_mode == PresetMode::Cycle && self.cycle_offset == 0),
            ))
            .push(neu_button(
                "Ciclo prec.",
                Some(Message::SelectPreset(PresetMode::Cycle, -1)),
                preset_opts(self.preset_mode == PresetMode::Cycle && self.cycle_offset == -1),
            ))
            .push(neu_button(
                "Ultimi 30 gg",
                Some(Message::SelectPreset(PresetMode::Last30, 0)),
                preset_opts(self.preset_mode == PresetMode::Last30),
            ));

        if !compact {
            presets_row = presets_row
                .push(neu_button(
                    "Mese corr.",
                    Some(Message::SelectPreset(PresetMode::MonthCurr, 0)),
                    preset_opts(self.preset_mode == PresetMode::MonthCurr),
                ))
                .push(neu_button(
                    "Mese scorso",
                    Some(Message::SelectPreset(PresetMode::MonthPrev, 0)),
                    preset_opts(self.preset_mode == PresetMode::MonthPrev),
                ));
        }

        let primary_btn = if self.has_data && !self.syncing {
            neu_button_custom(
                row![
                    svg(self.icon_refresh_svg.clone())
                        .width(Length::Fixed(13.0))
                        .height(Length::Fixed(13.0)),
                    text("Aggiorna")
                        .size(self.px(12.0))
                        .font(Palette::FONT_SEMIBOLD),
                ]
                .spacing(6)
                .align_y(Alignment::Center),
                Some(Message::SyncNow),
                NeuButtonOpts {
                    accent: false,
                    enabled: true,
                    text_size: self.px(12.0),
                    width: Length::Fixed(116.0),
                    height: 40.0,
                    h_pad: 8.0,
                    ..Default::default()
                },
            )
        } else {
            let (label, message) = if self.syncing {
                ("Annulla", Message::CancelSync)
            } else {
                (self.login_label(), self.login_message())
            };
            neu_button(
                label,
                Some(message),
                NeuButtonOpts {
                    accent: !self.syncing,
                    text_size: self.px(12.0),
                    width: Length::Fixed(if self.has_data { 116.0 } else { 148.0 }),
                    height: 40.0,
                    h_pad: 8.0,
                    ..Default::default()
                },
            )
        };

        let csv_btn = neu_button(
            "CSV",
            Some(Message::ExportCsv),
            NeuButtonOpts {
                enabled: self.has_data,
                text_size: self.px(11.0),
                width: Length::Fixed(42.0),
                height: 40.0,
                h_pad: 4.0,
                ..Default::default()
            },
        );

        let settings_btn = neu_button_custom(
            svg(self.icon_gear_svg.clone())
                .width(Length::Fixed(17.0))
                .height(Length::Fixed(17.0)),
            Some(Message::OpenSettings),
            NeuButtonOpts {
                accent: true,
                text_size: self.px(16.0),
                width: Length::Fixed(42.0),
                height: 40.0,
                h_pad: 0.0,
                ..Default::default()
            },
        );

        let bar_row = row![
            brand_block,
            presets_row,
            Space::with_width(Length::Fill),
            primary_btn,
            csv_btn,
            settings_btn,
        ]
        .spacing(if compact { 10 } else { 14 })
        .align_y(Alignment::Center)
        .width(Length::Fill)
        .height(Length::Fill);

        let content: Element<'_, Message> = if self.syncing {
            column![
                container(bar_row)
                    .width(Length::Fill)
                    .height(Length::Fill)
                    .padding(Padding {
                        top: 0.0,
                        right: if compact { 14.0 } else { 18.0 },
                        bottom: 0.0,
                        left: if compact { 14.0 } else { 20.0 },
                    }),
                container(
                    container(Space::new(Length::Fill, Length::Fixed(3.0))).style(|_| {
                        container::Style {
                            background: Some(Background::Color(Palette::ACCENT)),
                            border: Border {
                                radius: 2.0.into(),
                                ..Default::default()
                            },
                            ..Default::default()
                        }
                    })
                )
                .width(Length::Fill)
                .padding(Padding {
                    top: 0.0,
                    right: 22.0,
                    bottom: 5.0,
                    left: 22.0,
                }),
            ]
            .into()
        } else {
            container(bar_row)
                .width(Length::Fill)
                .height(Length::Fill)
                .padding(Padding {
                    top: 0.0,
                    right: if compact { 14.0 } else { 18.0 },
                    bottom: 0.0,
                    left: if compact { 14.0 } else { 20.0 },
                })
                .into()
        };

        raised_strong(content)
            .radius(Palette::RADIUS_LG)
            .width(Length::Fill)
            .height(Length::Fixed(76.0))
            .into()
    }

    pub(super) fn view_range_bar(&self, compact: bool) -> Element<'_, Message> {
        let prev_btn = neu_button_custom(
            svg(self.icon_prev_svg.clone())
                .width(Length::Fixed(13.0))
                .height(Length::Fixed(13.0)),
            Some(Message::StepCycle(-1)),
            NeuButtonOpts {
                text_size: self.px(11.0),
                width: Length::Fixed(34.0),
                height: 34.0,
                h_pad: 0.0,
                ..Default::default()
            },
        );
        let next_btn = neu_button_custom(
            svg(self.icon_next_svg.clone())
                .width(Length::Fixed(13.0))
                .height(Length::Fixed(13.0)),
            Some(Message::StepCycle(1)),
            NeuButtonOpts {
                text_size: self.px(11.0),
                width: Length::Fixed(34.0),
                height: 34.0,
                h_pad: 0.0,
                ..Default::default()
            },
        );

        let range_label = format_range_label_it(self.start_date, self.end_date);
        let range_pill = inset_surface(
            container(
                text(range_label)
                    .size(self.px(13.0))
                    .font(Palette::FONT_SEMIBOLD)
                    .color(Palette::TEXT_PRIMARY),
            )
            .width(Length::Fill)
            .height(Length::Fill)
            .center_x(Length::Fill)
            .center_y(Length::Fill)
            .padding([0, 14]),
        )
        .radius(Palette::RADIUS_SM)
        .depth(4.5)
        .width(Length::Fixed(196.0))
        .height(Length::Fixed(34.0));

        let mut left_group = row![prev_btn, range_pill, next_btn]
            .spacing(10)
            .align_y(Alignment::Center);

        if !compact {
            let ren_badge = inset_surface(
                container(
                    text(format!("Rinnovo giorno {}", self.settings.renewal_day))
                        .size(self.px(11.0))
                        .font(Palette::FONT_REGULAR)
                        .color(Palette::TEXT_SECONDARY),
                )
                .height(Length::Fill)
                .center_y(Length::Fill)
                .padding([0, 12]),
            )
            .radius(15.0)
            .depth(4.0)
            .height(Length::Fixed(30.0));
            left_group = left_group.push(ren_badge);
        }

        let from_field = inset_surface(
            text_input("15/11/2026", &self.from_date_input)
                .on_input(Message::FromDateChanged)
                .on_submit(Message::ApplyCustomRange)
                .align_x(Alignment::Center)
                .size(self.px(13.0))
                .font(Palette::FONT_REGULAR)
                .padding([6, 10])
                .style(suite_ui::styles::neu_text_input),
        )
        .radius(Palette::RADIUS_MD)
        .depth(6.0)
        .width(Length::Fixed(112.0))
        .height(Length::Fixed(34.0));

        let to_field = inset_surface(
            text_input("14/12/2026", &self.to_date_input)
                .on_input(Message::ToDateChanged)
                .on_submit(Message::ApplyCustomRange)
                .align_x(Alignment::Center)
                .size(self.px(13.0))
                .font(Palette::FONT_REGULAR)
                .padding([6, 10])
                .style(suite_ui::styles::neu_text_input),
        )
        .radius(Palette::RADIUS_MD)
        .depth(6.0)
        .width(Length::Fixed(112.0))
        .height(Length::Fixed(34.0));

        let apply_btn = neu_button(
            "Applica",
            Some(Message::ApplyCustomRange),
            NeuButtonOpts {
                accent: self.preset_mode == PresetMode::Custom,
                text_size: self.px(12.0),
                width: Length::Fixed(78.0),
                height: 34.0,
                h_pad: 8.0,
                ..Default::default()
            },
        );

        let bar_row = row![
            left_group,
            Space::with_width(Length::Fill),
            text("DAL")
                .size(self.px(10.0))
                .font(Palette::FONT_BOLD)
                .color(Palette::TEXT_MUTED),
            from_field,
            text("AL")
                .size(self.px(10.0))
                .font(Palette::FONT_BOLD)
                .color(Palette::TEXT_MUTED),
            to_field,
            apply_btn,
        ]
        .spacing(10)
        .align_y(Alignment::Center)
        .width(Length::Fill)
        .height(Length::Fill);

        raised_soft(bar_row)
            .radius(Palette::RADIUS_MD)
            .padding(Padding {
                top: 0.0,
                right: 16.0,
                bottom: 0.0,
                left: 16.0,
            })
            .width(Length::Fill)
            .height(Length::Fixed(58.0))
            .into()
    }
}
