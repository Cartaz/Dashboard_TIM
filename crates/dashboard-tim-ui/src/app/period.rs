//! Left column: gauge and KPI tiles.

use dashboard_tim_core::date_ranges::{format_date_it, format_date_short_it};
use dashboard_tim_core::models::{PeriodPhase, PresetMode};
use dashboard_tim_core::volume_parser::{format_gb, format_int_it, format_percent_it};
use iced::widget::{Space, column, container, row, stack, text};
use iced::{Alignment, Color, Element, Length, Padding};

use super::{DashboardTimApp, Message};
use crate::surfaces::{inset_surface, raised_strong};
use crate::theme_ext::Palette;
use crate::widgets::usage_gauge_canvas;

impl DashboardTimApp {
    pub(super) fn view_gauge_card(&self) -> Element<'_, Message> {
        let is_over = self.summary.is_over_limit();
        let is_cycle = self.preset_mode == PresetMode::Cycle;
        let used_label = format_gb(self.summary.used_gb(), 2);
        let limit_txt = format_gb(self.summary.limit_gb, 0);
        let (eyebrow, main_label, caption) = if !is_cycle {
            (
                "CONSUMO",
                used_label.clone(),
                format!("quota del periodo: {limit_txt}"),
            )
        } else if is_over {
            (
                "OLTRE SOGLIA",
                format!("+{}", format_gb(self.summary.over_limit_gb(), 2)),
                format!("oltre la soglia di {limit_txt}"),
            )
        } else {
            (
                "DISPONIBILI",
                format_gb(self.summary.remaining_gb(), 2),
                format!("rimasti su {limit_txt}"),
            )
        };
        let pct_text = format!(
            "{} {}",
            format_percent_it(self.summary.usage_percent()),
            if is_cycle { "usato" } else { "della quota" }
        );

        let header = row![
            column![
                text("SOGLIA GIGA")
                    .size(self.px(10.0))
                    .font(Palette::FONT_BOLD)
                    .color(Palette::TEXT_MUTED),
                text("Consumo periodo")
                    .size(self.px(16.0))
                    .font(Palette::FONT_SEMIBOLD)
                    .color(Palette::TEXT_PRIMARY),
            ]
            .spacing(1),
            Space::with_width(Length::Fill),
            text(used_label)
                .size(self.px(16.0))
                .font(Palette::FONT_BOLD)
                .color(if is_over {
                    Palette::DANGER
                } else {
                    Palette::ACCENT
                }),
        ]
        .align_y(Alignment::Center)
        .width(Length::Fill);

        let pct_pill = inset_surface(
            container(
                text(pct_text)
                    .size(self.px(11.0))
                    .font(Palette::FONT_SEMIBOLD)
                    .color(if is_over {
                        Palette::DANGER
                    } else {
                        Palette::ACCENT
                    }),
            )
            .height(Length::Fill)
            .center_y(Length::Fill)
            .padding([0, 11]),
        )
        .radius(12.0)
        .depth(4.5)
        .active(is_over)
        .height(Length::Fixed(24.0));

        let center_text = container(
            column![
                text(eyebrow)
                    .size(self.px(10.0))
                    .font(Palette::FONT_BOLD)
                    .color(if is_over {
                        Palette::DANGER
                    } else {
                        Palette::TEXT_MUTED
                    }),
                text(main_label)
                    .size(self.px(24.0))
                    .font(Palette::FONT_BOLD)
                    .color(if is_over {
                        Palette::DANGER
                    } else {
                        Palette::TEXT_PRIMARY
                    }),
                text(caption)
                    .size(self.px(12.0))
                    .font(Palette::FONT_REGULAR)
                    .color(Palette::TEXT_SECONDARY),
                Space::with_height(4),
                pct_pill,
            ]
            .spacing(3)
            .align_x(Alignment::Center),
        )
        .width(Length::Fill)
        .height(Length::Fill)
        .center_x(Length::Fill)
        .center_y(Length::Fill)
        .padding(Padding {
            top: 16.0,
            right: 0.0,
            bottom: 0.0,
            left: 0.0,
        });

        let gauge = stack![
            usage_gauge_canvas(self.summary.usage_percent() as f32, is_over),
            center_text,
        ]
        .width(Length::Fill)
        .height(Length::Fill);

        raised_strong(
            column![header, gauge]
                .spacing(6)
                .width(Length::Fill)
                .height(Length::Fill),
        )
        .radius(Palette::RADIUS_XL)
        .padding(18)
        .width(Length::Fill)
        .height(Length::Fixed(300.0))
        .into()
    }

    pub(super) fn view_kpi_card(&self) -> Element<'_, Message> {
        let is_over = self.summary.is_over_limit();
        let is_cycle = self.preset_mode == PresetMode::Cycle;
        let proj_over = is_cycle
            && self.summary.elapsed_days > 0
            && self.summary.projected_total_gb() > self.summary.limit_gb;

        let avg_val = format!("{}/g", format_gb(self.summary.avg_daily_gb(), 2));
        let budget_sub = format!(
            "Budget: {}/g",
            format_gb(self.summary.ideal_daily_budget_gb(), 2)
        );

        let remaining_days = self.summary.remaining_days;
        let (allow_val, allow_sub) = if !is_cycle {
            ("—".to_string(), "Solo per i cicli".to_string())
        } else if self.summary.phase == PeriodPhase::Past {
            (
                "Periodo concluso".to_string(),
                format!("{} giorni totali", self.summary.total_days),
            )
        } else {
            let sub = if remaining_days == 1 {
                "per l'ultimo giorno".to_string()
            } else if self.is_stale() && self.summary.elapsed_days > 0 {
                format!(
                    "{remaining_days} giorni dopo il {}",
                    format_date_short_it(self.summary.data_through)
                )
            } else {
                format!("per i prossimi {remaining_days} giorni")
            };
            let value = if is_over {
                "Soglia superata".to_string()
            } else {
                format!(
                    "{}/g",
                    format_gb(self.summary.daily_allowance_remaining_gb(), 2)
                )
            };
            (value, sub)
        };

        let (proj_val, proj_sub) = if !is_cycle {
            ("—".to_string(), "Solo per i cicli".to_string())
        } else if self.summary.elapsed_days <= 0 {
            ("—".to_string(), "Nessun dato nel ciclo".to_string())
        } else {
            (
                format!("~{}", format_gb(self.summary.projected_total_gb(), 1)),
                if proj_over {
                    "Ritmo sopra soglia".to_string()
                } else {
                    format!("Entro i {}", format_gb(self.summary.limit_gb, 0))
                },
            )
        };

        let (peak_val, peak_sub) = match &self.summary.peak_day {
            Some(p) => (format_gb(p.total_gb(), 2), format_date_short_it(p.day)),
            None => ("—".to_string(), "Nessun dato nel periodo".to_string()),
        };

        let tile = |eyebrow: &'static str,
                    val: String,
                    val_col: Color,
                    sub: String,
                    sub_col: Color,
                    active: bool|
         -> Element<'_, Message> {
            inset_surface(
                column![
                    text(eyebrow)
                        .size(self.px(9.5))
                        .font(Palette::FONT_BOLD)
                        .color(Palette::TEXT_MUTED),
                    text(val)
                        .size(self.px(17.0))
                        .font(Palette::FONT_BOLD)
                        .color(val_col),
                    text(sub)
                        .size(self.px(10.5))
                        .font(Palette::FONT_REGULAR)
                        .color(sub_col),
                ]
                .spacing(4)
                .width(Length::Fill),
            )
            .radius(Palette::RADIUS_MD)
            .depth(5.5)
            .active(active)
            .padding(12)
            .width(Length::Fill)
            .height(Length::Fill)
            .into()
        };

        let grid_row1 = row![
            tile(
                "MEDIA / GIORNO",
                avg_val,
                Palette::TEXT_PRIMARY,
                budget_sub,
                Palette::TEXT_SECONDARY,
                false,
            ),
            tile(
                "MARGINE / GIORNO",
                allow_val,
                if is_over {
                    Palette::DANGER
                } else {
                    Palette::ACCENT
                },
                allow_sub,
                Palette::TEXT_SECONDARY,
                is_over,
            ),
        ]
        .spacing(10)
        .width(Length::Fill)
        .height(Length::Fill);

        let grid_row2 = row![
            tile(
                "PROIEZIONE CICLO",
                proj_val,
                if proj_over {
                    Palette::DANGER
                } else {
                    Palette::TEXT_PRIMARY
                },
                proj_sub,
                if proj_over {
                    Palette::DANGER
                } else if is_cycle && self.summary.elapsed_days > 0 {
                    Palette::SUCCESS
                } else {
                    Palette::TEXT_SECONDARY
                },
                proj_over,
            ),
            tile(
                "PICCO GIORNALIERO",
                peak_val,
                Palette::TEXT_PRIMARY,
                peak_sub,
                Palette::TEXT_SECONDARY,
                false,
            ),
        ]
        .spacing(10)
        .width(Length::Fill)
        .height(Length::Fill);

        let archive_text = match self.data_bounds {
            (Some(first), Some(last)) => format!(
                "Archivio locale: {} – {} · {} blocchi TIM",
                format_date_it(first),
                format_date_it(last),
                format_int_it(self.total_movements_count)
            ),
            _ => "Archivio locale vuoto".to_string(),
        };

        let mut footer = column![
            text(archive_text)
                .size(self.px(10.5))
                .font(Palette::FONT_REGULAR)
                .color(Palette::TEXT_MUTED)
                .wrapping(text::Wrapping::None),
        ]
        .spacing(2)
        .width(Length::Fill);

        if !self.last_renewal_label.is_empty() {
            let mut full = format!("Ultimo rinnovo su MyTIM: {}", self.last_renewal_label);
            if full.chars().count() > 54 {
                full = format!("{}…", full.chars().take(53).collect::<String>());
            }
            footer = footer.push(
                text(full)
                    .size(self.px(10.5))
                    .font(Palette::FONT_REGULAR)
                    .color(Palette::TEXT_MUTED)
                    .wrapping(text::Wrapping::None),
            );
        }

        raised_strong(
            column![
                column![grid_row1, grid_row2]
                    .spacing(10)
                    .width(Length::Fill)
                    .height(Length::Fill),
                footer,
            ]
            .spacing(12)
            .width(Length::Fill)
            .height(Length::Fill),
        )
        .radius(Palette::RADIUS_XL)
        .padding(16)
        .width(Length::Fill)
        .height(Length::Fill)
        .into()
    }
}
