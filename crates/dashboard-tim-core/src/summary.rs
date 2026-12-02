//! Pure period summary builder, UI row/chart transformers, and CSV renderer.

use std::collections::HashMap;

use jiff::civil::Date;

use crate::date_ranges::{days_inclusive, format_date_iso, format_date_row_it};
use crate::models::{ChartPoint, DailyRowItem, DailyUsage, PeriodPhase, PeriodSummary, SortMode};
use crate::volume_parser::format_bytes_human;

/// Builds a complete `PeriodSummary` for `[start_date, end_date]` inclusive from
/// sparse per-day aggregates, filling missing days with zero usage. Without a `last_sync` no day
/// counts as downloaded.
pub fn build_period_summary_from_map(
    start_date: Date,
    end_date: Date,
    limit_gb: f64,
    by_date: &HashMap<Date, DailyUsage>,
    today: Date,
    last_sync: Option<Date>,
) -> PeriodSummary {
    let mut daily = Vec::new();
    if end_date >= start_date {
        let mut cursor = start_date;
        while cursor <= end_date {
            if let Some(existing) = by_date.get(&cursor) {
                daily.push(existing.clone());
            } else {
                daily.push(DailyUsage {
                    day: cursor,
                    total_bytes: 0,
                    block_count: 0,
                    first_event_time: String::new(),
                    last_event_time: String::new(),
                });
            }
            match cursor.tomorrow() {
                Ok(next) => cursor = next,
                Err(_) => break,
            }
        }
    }

    let total_bytes: u64 = daily.iter().map(|d| d.total_bytes).sum();
    let total_blocks: u64 = daily.iter().map(|d| d.block_count).sum();
    let total_days = days_inclusive(start_date, end_date).max(1);
    let data_through = match last_sync {
        Some(day) => day.min(today),
        None => start_date.yesterday().unwrap_or(start_date).min(today),
    };
    let elapsed_days = days_inclusive(start_date, data_through.min(end_date));
    let phase = if today < start_date {
        PeriodPhase::Future
    } else if today > end_date {
        PeriodPhase::Past
    } else {
        PeriodPhase::Current
    };
    let remaining_days = match phase {
        PeriodPhase::Past => 0,
        PeriodPhase::Current if elapsed_days == 0 => days_inclusive(today, end_date),
        PeriodPhase::Current => (total_days - elapsed_days).max(1),
        PeriodPhase::Future => total_days,
    };

    // Strict `>` keeps the earliest day on ties.
    let mut peak_day: Option<DailyUsage> = None;
    for item in &daily {
        if item.total_bytes > 0 {
            let replace = match &peak_day {
                None => true,
                Some(best) => item.total_bytes > best.total_bytes,
            };
            if replace {
                peak_day = Some(item.clone());
            }
        }
    }

    PeriodSummary {
        start_date,
        end_date,
        limit_gb,
        total_bytes,
        total_blocks,
        days: daily,
        phase,
        data_through,
        elapsed_days,
        total_days,
        remaining_days,
        peak_day,
    }
}

/// Transforms daily usage into sorted/filtered rows for the daily detail table.
pub fn build_daily_row_items(
    summary: &PeriodSummary,
    today: Date,
    sort_mode: SortMode,
    hide_zero_days: bool,
) -> Vec<DailyRowItem> {
    let days = &summary.days;
    let daily_budget_gb = summary.ideal_daily_budget_gb();
    let peak_day = summary.peak_day.as_ref().map(|p| p.day);
    let mut filtered: Vec<&DailyUsage> = days
        .iter()
        .filter(|d| !hide_zero_days || d.total_bytes > 0)
        .collect();

    let max_gb = days
        .iter()
        .map(DailyUsage::total_gb)
        .fold(0.0_f64, f64::max);
    let scale_max = max_gb.max(daily_budget_gb).max(1.0);

    match sort_mode {
        SortMode::DateAsc => filtered.sort_by_key(|d| d.day),
        SortMode::UsageDesc => filtered.sort_by_key(|a| std::cmp::Reverse((a.total_bytes, a.day))),
        SortMode::DateDesc => filtered.sort_by_key(|a| std::cmp::Reverse(a.day)),
    }

    filtered
        .into_iter()
        .map(|item| {
            let blocks_label = if item.block_count == 0 {
                if item.day > today {
                    "In arrivo".to_string()
                } else if item.day > summary.data_through {
                    "Non sincronizzato".to_string()
                } else {
                    "Nessun traffico".to_string()
                }
            } else if item.block_count == 1 {
                "1 blocco".to_string()
            } else {
                format!("{} blocchi", item.block_count)
            };

            let gb = item.total_gb();
            let ratio = if gb > 0.0 {
                (gb / scale_max).min(1.0) as f32
            } else {
                0.0
            };

            DailyRowItem {
                is_today: item.day == today,
                is_peak: Some(item.day) == peak_day,
                over_budget: daily_budget_gb > 0.0 && gb > daily_budget_gb,
                iso_date: format_date_iso(item.day),
                date_label: format_date_row_it(item.day),
                formatted_volume: format_bytes_human(item.total_bytes),
                block_count: item.block_count,
                blocks_label,
                ratio,
            }
        })
        .collect()
}

/// Builds chart points in chronological order.
pub fn build_chart_points(summary: &PeriodSummary, today: Date) -> Vec<ChartPoint> {
    let peak_day = summary.peak_day.as_ref().map(|p| p.day);
    summary
        .days
        .iter()
        .map(|item| {
            let gb = (item.total_gb() * 1000.0).round_ties_even() / 1000.0;
            ChartPoint {
                is_today: item.day == today,
                is_peak: Some(item.day) == peak_day,
                iso_date: format_date_iso(item.day),
                day_num: format!("{:02}", item.day.day()),
                full_label: format_date_row_it(item.day),
                gb,
                blocks: item.block_count,
            }
        })
        .collect()
}

/// Renders the daily summary CSV.
pub fn render_period_csv(daily: &[DailyUsage]) -> Result<String, csv::Error> {
    let mut wtr = csv::WriterBuilder::new()
        .terminator(csv::Terminator::CRLF)
        .from_writer(Vec::new());
    wtr.write_record([
        "data",
        "consumo_gb",
        "consumo_mb",
        "byte",
        "blocchi_tim",
        "prima_ora",
        "ultima_ora",
    ])?;
    for item in daily {
        wtr.write_record([
            format_date_iso(item.day),
            format!("{:.4}", item.total_gb()),
            format!("{:.2}", item.total_mb()),
            item.total_bytes.to_string(),
            item.block_count.to_string(),
            item.first_event_time.clone(),
            item.last_event_time.clone(),
        ])?;
    }
    let bytes = wtr.into_inner().expect("in-memory Vec write cannot fail");
    Ok(String::from_utf8(bytes).expect("CSV is valid UTF-8"))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::constants::TimDefaults;

    fn d(y: i16, m: i8, day: i8) -> Date {
        Date::new(y, m, day).unwrap()
    }

    #[test]
    fn period_summary_and_rows_parity() {
        let mut by_date = HashMap::new();
        let b192 = 192 * TimDefaults::BYTES_PER_MB;
        by_date.insert(
            d(2026, 11, 15),
            DailyUsage {
                day: d(2026, 11, 15),
                total_bytes: 2 * b192,
                block_count: 2,
                first_event_time: "08:00".to_string(),
                last_event_time: "08:20".to_string(),
            },
        );
        by_date.insert(
            d(2026, 11, 16),
            DailyUsage {
                day: d(2026, 11, 16),
                total_bytes: TimDefaults::BYTES_PER_GB,
                block_count: 1,
                first_event_time: "10:00".to_string(),
                last_event_time: "10:00".to_string(),
            },
        );

        let summary = build_period_summary_from_map(
            d(2026, 11, 15),
            d(2026, 11, 17),
            600.0,
            &by_date,
            d(2026, 11, 16),
            Some(d(2026, 11, 16)),
        );
        assert_eq!(summary.total_days, 3);
        assert_eq!(summary.elapsed_days, 2);
        assert_eq!(summary.remaining_days, 1);
        assert_eq!(summary.total_blocks, 3);
        assert_eq!(summary.days.len(), 3);
        assert_eq!(summary.days[0].total_bytes, 2 * b192);
        assert_eq!(summary.days[1].total_bytes, TimDefaults::BYTES_PER_GB);
        assert_eq!(summary.days[2].total_bytes, 0);
        assert_eq!(summary.peak_day.as_ref().unwrap().day, d(2026, 11, 16));
        assert!(summary.remaining_gb() < 600.0);

        let rows = build_daily_row_items(&summary, d(2026, 11, 16), SortMode::DateDesc, false);
        assert_eq!(rows.len(), 3);
        assert_eq!(rows[0].blocks_label, "In arrivo");
        assert_eq!(rows[1].blocks_label, "1 blocco");
        assert_eq!(rows[2].blocks_label, "2 blocchi");

        let csv_out = render_period_csv(&summary.days).unwrap();
        assert!(
            csv_out.starts_with(
                "data,consumo_gb,consumo_mb,byte,blocchi_tim,prima_ora,ultima_ora\r\n"
            )
        );
        assert!(csv_out.contains("2026-11-15,0.3750,384.00,402653184,2,08:00,08:20\r\n"));
        assert!(csv_out.contains("2026-11-16,1.0000,1024.00,1073741824,1,10:00,10:00\r\n"));
        assert!(csv_out.contains("2026-11-17,0.0000,0.00,0,0,,\r\n"));
    }

    fn cycle(today: Date, last_sync: Option<Date>) -> PeriodSummary {
        let usage = DailyUsage {
            day: d(2026, 11, 28),
            total_bytes: 140 * TimDefaults::BYTES_PER_GB,
            block_count: 1,
            first_event_time: "10:00".to_string(),
            last_event_time: "10:00".to_string(),
        };
        build_period_summary_from_map(
            d(2026, 11, 15),
            d(2026, 12, 14),
            600.0,
            &HashMap::from([(usage.day, usage)]),
            today,
            last_sync,
        )
    }

    #[test]
    fn stale_data_does_not_dilute_average_or_hide_unsynced_days() {
        let s = cycle(d(2026, 12, 2), Some(d(2026, 11, 28)));
        assert_eq!((s.elapsed_days, s.remaining_days), (14, 16));
        assert_eq!(s.avg_daily_gb(), 10.0);
        assert_eq!(s.projected_total_gb(), 300.0);

        let rows = build_daily_row_items(&s, d(2026, 12, 2), SortMode::DateAsc, false);
        let label = |iso: &str| {
            let row = rows.iter().find(|r| r.iso_date == iso).unwrap();
            row.blocks_label.clone()
        };
        assert_eq!(label("2026-11-27"), "Nessun traffico");
        assert_eq!(label("2026-11-29"), "Non sincronizzato");
        assert_eq!(label("2026-12-03"), "In arrivo");
    }

    #[test]
    fn last_day_is_still_running_and_next_day_is_past() {
        let last = cycle(d(2026, 12, 14), Some(d(2026, 12, 14)));
        assert_eq!((last.phase, last.remaining_days), (PeriodPhase::Current, 1));
        assert_eq!(last.daily_allowance_remaining_gb(), 460.0);

        let after = cycle(d(2026, 12, 15), Some(d(2026, 12, 15)));
        assert_eq!((after.phase, after.remaining_days), (PeriodPhase::Past, 0));
    }

    #[test]
    fn cycle_never_synced_has_no_elapsed_days() {
        let s = cycle(d(2026, 11, 20), Some(d(2026, 11, 10)));
        assert_eq!((s.elapsed_days, s.remaining_days), (0, 25));
        assert_eq!(cycle(d(2026, 11, 20), None).elapsed_days, 0);
    }
}
