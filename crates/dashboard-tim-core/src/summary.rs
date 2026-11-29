//! Pure period summary builder, UI row/chart transformers, and CSV renderer.

use std::collections::HashMap;

use jiff::civil::Date;

use crate::date_ranges::{format_date_iso, format_date_row_it, format_date_short_it};
use crate::models::{ChartPoint, DailyRowItem, DailyUsage, PeriodSummary, SortMode};
use crate::volume_parser::format_bytes_human;

/// Builds a complete `PeriodSummary` for `[start_date, end_date]` inclusive from
/// sparse per-day aggregates, filling missing days with zero usage.
pub fn build_period_summary_from_map(
    start_date: Date,
    end_date: Date,
    limit_gb: f64,
    by_date: &HashMap<Date, DailyUsage>,
    today: Date,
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
    let span_days = start_date
        .until(end_date)
        .map(|s| s.get_days())
        .unwrap_or(0);
    let total_days = (span_days + 1).max(1);

    let (elapsed_days, remaining_days) = if today < start_date {
        (0, total_days)
    } else if today > end_date {
        (total_days, 0)
    } else {
        let elapsed = start_date.until(today).map(|s| s.get_days()).unwrap_or(0) + 1;
        let remaining = today.until(end_date).map(|s| s.get_days()).unwrap_or(0);
        (elapsed, remaining)
    };

    // Strict `>` preserves Python `max()` first-element tie-breaking.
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
        elapsed_days,
        total_days,
        remaining_days,
        peak_day,
    }
}

/// Transforms daily usage into sorted/filtered rows for the daily detail table.
pub fn build_daily_row_items(
    days: &[DailyUsage],
    today_iso: &str,
    peak_iso: &str,
    daily_budget_gb: f64,
    sort_mode: SortMode,
    hide_zero_days: bool,
) -> Vec<DailyRowItem> {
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
            let iso = format_date_iso(item.day);
            let span = if !item.first_event_time.is_empty() && !item.last_event_time.is_empty() {
                if item.first_event_time == item.last_event_time {
                    item.first_event_time.clone()
                } else {
                    format!("{} – {}", item.first_event_time, item.last_event_time)
                }
            } else {
                String::new()
            };

            let blocks_label = if item.block_count == 0 {
                if iso.as_str() > today_iso {
                    "In arrivo".to_string()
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
                is_today: iso == today_iso,
                is_peak: iso == peak_iso && item.total_bytes > 0,
                over_budget: daily_budget_gb > 0.0 && gb > daily_budget_gb,
                iso_date: iso,
                date_label: format_date_row_it(item.day),
                short_label: format_date_short_it(item.day),
                day_number: format!("{:02}", item.day.day()),
                gb_value: (gb * 1000.0).round_ties_even() / 1000.0,
                formatted_volume: format_bytes_human(item.total_bytes),
                block_count: item.block_count,
                blocks_label,
                time_span: span,
                ratio,
            }
        })
        .collect()
}

/// Builds chart points in chronological order matching `UiController._chart_points`.
pub fn build_chart_points(days: &[DailyUsage], today_iso: &str, peak_iso: &str) -> Vec<ChartPoint> {
    days.iter()
        .map(|item| {
            let iso = format_date_iso(item.day);
            let gb = (item.total_gb() * 1000.0).round_ties_even() / 1000.0;
            ChartPoint {
                is_today: iso == today_iso,
                is_peak: iso == peak_iso && item.total_bytes > 0,
                iso_date: iso,
                day_num: format!("{:02}", item.day.day()),
                short_label: format_date_short_it(item.day),
                full_label: format_date_row_it(item.day),
                gb,
                blocks: item.block_count,
            }
        })
        .collect()
}

/// Renders the daily summary CSV matching Python `UsageStorage.export_period_csv` byte-for-byte.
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

        let rows = build_daily_row_items(
            &summary.days,
            "2026-11-16",
            "2026-11-16",
            summary.ideal_daily_budget_gb(),
            SortMode::DateDesc,
            false,
        );
        assert_eq!(rows.len(), 3);
        assert_eq!(rows[0].blocks_label, "In arrivo");
        assert_eq!(rows[1].blocks_label, "1 blocco");
        assert_eq!(rows[1].time_span, "10:00");
        assert_eq!(rows[2].blocks_label, "2 blocchi");
        assert_eq!(rows[2].time_span, "08:00 – 08:20");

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
}
