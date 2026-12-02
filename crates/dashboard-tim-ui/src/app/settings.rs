//! Settings modal.

use dashboard_tim_core::volume_parser::format_msisdn;
use iced::widget::{
    Column, Row, Space, column, container, mouse_area, row, scrollable, text, text_input,
};
use iced::{Alignment, Background, Color, Element, Length};

use super::{DashboardTimApp, Message};
use crate::surfaces::{NeuButtonOpts, inset_surface, neu_button, neu_toggle, raised_strong};
use crate::theme_ext::Palette;

impl DashboardTimApp {
    pub(super) fn view_settings_modal(&self) -> Element<'_, Message> {
        let modal_w = (self.window_width - 70.0).clamp(360.0, 590.0);
        let modal_h = (self.window_height - 70.0).clamp(400.0, 620.0);

        let header = row![
            column![
                text("PREFERENZE")
                    .size(self.px(10.0))
                    .font(Palette::FONT_BOLD)
                    .color(Palette::TEXT_MUTED),
                text("Impostazioni Dashboard TIM")
                    .size(self.px(20.0))
                    .font(Palette::FONT_SEMIBOLD)
                    .color(Palette::TEXT_PRIMARY),
            ]
            .spacing(2),
            Space::with_width(Length::Fill),
            neu_button(
                "×",
                Some(Message::CloseSettings),
                NeuButtonOpts {
                    text_size: self.px(17.0),
                    width: Length::Fixed(38.0),
                    height: 38.0,
                    h_pad: 0.0,
                    ..Default::default()
                },
            ),
        ]
        .align_y(Alignment::Center)
        .width(Length::Fill);

        // Card 1: Monthly limit + renewal day
        let limit_field = inset_surface(
            text_input("600", &self.draft.limit_text)
                .on_input(Message::DraftLimitChanged)
                .on_submit(Message::SaveSettingsModal)
                .size(self.px(13.0))
                .padding([8, 12])
                .style(suite_ui::styles::neu_text_input),
        )
        .radius(Palette::RADIUS_MD)
        .depth(6.0)
        .width(Length::Fill)
        .height(Length::Fixed(38.0));

        let renewal_field = inset_surface(
            text_input("15", &self.draft.renewal_text)
                .on_input(Message::DraftRenewalChanged)
                .on_submit(Message::SaveSettingsModal)
                .size(self.px(13.0))
                .padding([8, 12])
                .style(suite_ui::styles::neu_text_input),
        )
        .radius(Palette::RADIUS_MD)
        .depth(6.0)
        .width(Length::Fill)
        .height(Length::Fixed(38.0));

        let card_limits = inset_surface(
            row![
                column![
                    text("SOGLIA MENSILE (GB)")
                        .size(self.px(10.0))
                        .font(Palette::FONT_BOLD)
                        .color(Palette::TEXT_MUTED),
                    limit_field,
                ]
                .spacing(6)
                .width(Length::Fill),
                column![
                    text("GIORNO RINNOVO (1–31)")
                        .size(self.px(10.0))
                        .font(Palette::FONT_BOLD)
                        .color(Palette::TEXT_MUTED),
                    renewal_field,
                ]
                .spacing(6)
                .width(Length::Fill),
            ]
            .spacing(16)
            .width(Length::Fill),
        )
        .radius(Palette::RADIUS_MD)
        .depth(5.5)
        .padding(16)
        .width(Length::Fill);

        // Card 2: Toggles
        let divider =
            container(Space::new(Length::Fill, Length::Fixed(1.0))).style(|_| container::Style {
                background: Some(Background::Color(Palette::LINE)),
                ..Default::default()
            });

        let card_toggles = inset_surface(
            column![
                row![
                    column![
                        text("Rileva automaticamente il giorno di rinnovo")
                            .size(self.px(13.0))
                            .font(Palette::FONT_MEDIUM)
                            .color(Palette::TEXT_PRIMARY),
                        text("Lascialo spento se l'offerta dati si rinnova in un giorno diverso dalla linea.")
                            .size(self.px(11.0))
                            .font(Palette::FONT_REGULAR)
                            .color(Palette::TEXT_SECONDARY),
                    ]
                    .spacing(2)
                    .width(Length::Fill),
                    neu_toggle(
                        self.draft.auto_detect_renewal,
                        Message::ToggleDraftAutoRenewal,
                    ),
                ]
                .align_y(Alignment::Center)
                .width(Length::Fill),
                divider,
                row![
                    column![
                        text("Sincronizza anche i 2 mesi precedenti")
                            .size(self.px(13.0))
                            .font(Palette::FONT_MEDIUM)
                            .color(Palette::TEXT_PRIMARY),
                        text("Scarica PROF16, PROF17 e PROF18 per coprire cicli a cavallo di più mesi.")
                            .size(self.px(11.0))
                            .font(Palette::FONT_REGULAR)
                            .color(Palette::TEXT_SECONDARY),
                    ]
                    .spacing(2)
                    .width(Length::Fill),
                    neu_toggle(
                        self.draft.sync_history_months,
                        Message::ToggleDraftSyncHistory,
                    ),
                ]
                .align_y(Alignment::Center)
                .width(Length::Fill),
            ]
            .spacing(14)
            .width(Length::Fill),
        )
        .radius(Palette::RADIUS_MD)
        .depth(5.5)
        .padding(16)
        .width(Length::Fill);

        // Card 3: Font scale
        let card_font = inset_surface(
            row![
                column![
                    text("Dimensione testo interfaccia")
                        .size(self.px(13.0))
                        .font(Palette::FONT_MEDIUM)
                        .color(Palette::TEXT_PRIMARY),
                    text(format!(
                        "{}%",
                        (self.draft.font_scale * 100.0).round() as i32
                    ))
                    .size(self.px(11.0))
                    .font(Palette::FONT_BOLD)
                    .color(Palette::ACCENT),
                ]
                .spacing(2)
                .width(Length::Fill),
                neu_button(
                    "−",
                    Some(Message::AdjustDraftFontScale(-0.05)),
                    NeuButtonOpts {
                        width: Length::Fixed(36.0),
                        height: 34.0,
                        h_pad: 0.0,
                        ..Default::default()
                    },
                ),
                neu_button(
                    "100%",
                    Some(Message::ResetDraftFontScale),
                    NeuButtonOpts {
                        text_size: self.px(11.0),
                        width: Length::Fixed(56.0),
                        height: 34.0,
                        h_pad: 4.0,
                        ..Default::default()
                    },
                ),
                neu_button(
                    "+",
                    Some(Message::AdjustDraftFontScale(0.05)),
                    NeuButtonOpts {
                        width: Length::Fixed(36.0),
                        height: 34.0,
                        h_pad: 0.0,
                        ..Default::default()
                    },
                ),
            ]
            .spacing(10)
            .align_y(Alignment::Center)
            .width(Length::Fill),
        )
        .radius(Palette::RADIUS_MD)
        .depth(5.5)
        .padding([12, 16])
        .width(Length::Fill);

        let mut form_col = Column::new()
            .spacing(14)
            .width(Length::Fill)
            .push(card_limits)
            .push(card_toggles)
            .push(card_font);

        // Optional multi-SIM selector
        if self.sim_lines.len() > 1 {
            let mut sims_row = Row::new()
                .spacing(8)
                .align_y(Alignment::Center)
                .width(Length::Fill)
                .push(
                    text("LINEA ATTIVA")
                        .size(self.px(10.0))
                        .font(Palette::FONT_BOLD)
                        .color(Palette::TEXT_MUTED),
                )
                .push(Space::with_width(Length::Fill));

            for line in &self.sim_lines {
                sims_row = sims_row.push(neu_button(
                    format_msisdn(&line.msisdn),
                    Some(Message::SelectSimLine(line.msisdn.clone())),
                    NeuButtonOpts {
                        selected: line.msisdn == self.draft.active_msisdn,
                        text_size: self.px(12.0),
                        height: 34.0,
                        ..Default::default()
                    },
                ));
            }

            form_col = form_col.push(
                inset_surface(sims_row)
                    .radius(Palette::RADIUS_MD)
                    .depth(5.5)
                    .padding([14, 16])
                    .width(Length::Fill),
            );
        }

        // Card 4: Account MyTIM
        let msisdn_fmt = if self.msisdn.is_empty() {
            "Nessuna linea collegata".to_string()
        } else {
            format_msisdn(&self.msisdn)
        };
        let sess_suffix = if self.has_session {
            " · Sessione salvata"
        } else {
            " · Accesso richiesto"
        };

        let card_account = inset_surface(
            column![
                column![
                    text("ACCOUNT MYTIM")
                        .size(self.px(10.0))
                        .font(Palette::FONT_BOLD)
                        .color(Palette::TEXT_MUTED),
                    text(format!("{msisdn_fmt}{sess_suffix}"))
                        .size(self.px(12.0))
                        .font(Palette::FONT_REGULAR)
                        .color(Palette::TEXT_SECONDARY),
                ]
                .spacing(2),
                row![
                    neu_button(
                        "Riconnetti MyTIM",
                        Some(Message::ReconnectFromSettings),
                        NeuButtonOpts {
                            accent: true,
                            enabled: !self.syncing,
                            text_size: self.px(12.0),
                            width: Length::Fill,
                            height: 36.0,
                            h_pad: 8.0,
                            ..Default::default()
                        },
                    ),
                    neu_button(
                        "Scollega sessione",
                        Some(Message::DisconnectAccount),
                        NeuButtonOpts {
                            enabled: !self.syncing,
                            text_size: self.px(12.0),
                            width: Length::Fill,
                            height: 36.0,
                            h_pad: 8.0,
                            ..Default::default()
                        },
                    ),
                    neu_button(
                        if self.confirm_clear.is_some() {
                            "Conferma"
                        } else {
                            "Svuota archivio"
                        },
                        Some(Message::ClearArchive),
                        NeuButtonOpts {
                            danger: true,
                            enabled: !self.syncing,
                            text_size: self.px(12.0),
                            width: Length::Fill,
                            height: 36.0,
                            h_pad: 8.0,
                            ..Default::default()
                        },
                    ),
                ]
                .spacing(10)
                .width(Length::Fill),
            ]
            .spacing(10)
            .width(Length::Fill),
        )
        .radius(Palette::RADIUS_MD)
        .depth(5.5)
        .padding(16)
        .width(Length::Fill);

        form_col = form_col.push(card_account);

        let footer_btns = row![
            Space::with_width(Length::Fill),
            neu_button(
                "Annulla",
                Some(Message::CloseSettings),
                NeuButtonOpts {
                    width: Length::Fixed(112.0),
                    height: 40.0,
                    ..Default::default()
                },
            ),
            neu_button(
                "Salva",
                Some(Message::SaveSettingsModal),
                NeuButtonOpts {
                    accent: true,
                    width: Length::Fixed(132.0),
                    height: 40.0,
                    ..Default::default()
                },
            ),
        ]
        .spacing(12)
        .width(Length::Fill);

        let panel = mouse_area(
            raised_strong(
                column![
                    header,
                    scrollable(form_col)
                        .width(Length::Fill)
                        .height(Length::Fill)
                        .style(suite_ui::styles::neu_scrollbar),
                    footer_btns,
                ]
                .spacing(16)
                .width(Length::Fill)
                .height(Length::Fill),
            )
            .radius(Palette::RADIUS_XL)
            .padding(26)
            .width(Length::Fixed(modal_w))
            .height(Length::Fixed(modal_h)),
        )
        .on_press(Message::NoOp);

        mouse_area(
            container(panel)
                .width(Length::Fill)
                .height(Length::Fill)
                .center_x(Length::Fill)
                .center_y(Length::Fill)
                .style(|_| container::Style {
                    background: Some(Background::Color(Color::from_rgba(0.0, 0.0, 0.0, 0.58))),
                    ..Default::default()
                }),
        )
        .on_press(Message::CloseSettings)
        .into()
    }
}
