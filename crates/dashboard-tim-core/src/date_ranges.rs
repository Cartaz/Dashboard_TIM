//! Monthly renewal billing cycle calculations, custom range parsing, and Italian date labels.

use jiff::civil::{Date, Weekday};

const MONTHS_IT: [&str; 13] = [
    "", "Gen", "Feb", "Mar", "Apr", "Mag", "Giu", "Lug", "Ago", "Set", "Ott", "Nov", "Dic",
];

fn weekday_it(wd: Weekday) -> &'static str {
    match wd {
        Weekday::Monday => "Lun",
        Weekday::Tuesday => "Mar",
        Weekday::Wednesday => "Mer",
        Weekday::Thursday => "Gio",
        Weekday::Friday => "Ven",
        Weekday::Saturday => "Sab",
        Weekday::Sunday => "Dom",
    }
}

/// Returns `Date(year, month, day)` clamped to the last valid day of that month.
pub fn clamp_day(year: i16, month: i8, day: u8) -> Date {
    let first = Date::new(year, month, 1).expect("valid year/month");
    let last_day = first.days_in_month();
    let clamped = (day as i8).clamp(1, last_day);
    Date::new(year, month, clamped).expect("clamped date valid")
}

/// Shifts `(year, month)` by `delta_months` months.
pub fn shift_month(year: i16, month: i8, delta_months: i32) -> (i16, i8) {
    let total = (year as i32) * 12 + ((month as i32) - 1) + delta_months;
    let new_year = total.div_euclid(12) as i16;
    let new_month = (total.rem_euclid(12) + 1) as i8;
    (new_year, new_month)
}

/// Calculates the monthly billing cycle `[start, end]` anchored to `reference` and `renewal_day`.
pub fn billing_cycle_for_date(reference: Date, renewal_day: u8, cycle_offset: i32) -> (Date, Date) {
    let day = renewal_day.clamp(1, 31);
    let this_month_anchor = clamp_day(reference.year(), reference.month(), day);
    let (base_year, base_month) = if reference >= this_month_anchor {
        (reference.year(), reference.month())
    } else {
        shift_month(reference.year(), reference.month(), -1)
    };

    let (start_year, start_month) = shift_month(base_year, base_month, cycle_offset);
    let (next_year, next_month) = shift_month(start_year, start_month, 1);

    let start_date = clamp_day(start_year, start_month, day);
    let next_start = clamp_day(next_year, next_month, day);
    let end_date = next_start.yesterday().expect("valid previous day");
    (start_date, end_date)
}

/// Inclusive range of the last `days` days ending on `reference`.
pub fn last_n_days(reference: Date, days: i32) -> (Date, Date) {
    let span = days.max(1);
    let start = reference
        .checked_sub(jiff::Span::new().days((span - 1) as i64))
        .expect("valid date subtraction");
    (start, reference)
}

/// Inclusive `[first_day, last_day]` of a calendar month offset from `reference`.
pub fn calendar_month_range(reference: Date, month_offset: i32) -> (Date, Date) {
    let (year, month) = shift_month(reference.year(), reference.month(), month_offset);
    let first = Date::new(year, month, 1).expect("valid first of month");
    let last = Date::new(year, month, first.days_in_month()).expect("valid end of month");
    (first, last)
}

/// Number of days in the inclusive range `[start, end]` (0 when inverted).
pub fn days_inclusive(start: Date, end: Date) -> i32 {
    let span = start.until(end).map(|s| s.get_days()).unwrap_or(0);
    if end < start { 0 } else { span + 1 }
}

/// Parses a user-typed date (four-digit year, 2000–2100) in `DD/MM/YYYY`, `YYYY-MM-DD`, or `DD.MM.YYYY`.
pub fn parse_user_date(text: &str) -> Option<Date> {
    let cleaned = text.trim();
    if cleaned.is_empty() {
        return None;
    }
    for sep in ['/', '-', '.'] {
        if cleaned.contains(sep) {
            let parts: Vec<&str> = cleaned.split(sep).map(str::trim).collect();
            if parts.len() != 3
                || !parts
                    .iter()
                    .all(|p| !p.is_empty() && p.bytes().all(|b| b.is_ascii_digit()))
            {
                return None;
            }
            let a: i32 = parts[0].parse().ok()?;
            let b: i32 = parts[1].parse().ok()?;
            let c: i32 = parts[2].parse().ok()?;
            let (year, month, day) = match (parts[0].len(), parts[2].len()) {
                (4, _) => (a, b, c),
                (_, 4) => (c, b, a),
                _ => return None,
            };
            if !(2000..=2100).contains(&year)
                || !(1..=12).contains(&month)
                || !(1..=31).contains(&day)
            {
                return None;
            }
            return Date::new(year as i16, month as i8, day as i8).ok();
        }
    }
    None
}

/// Parses an ISO date `YYYY-MM-DD` (fast zero-allocation ASCII path).
pub fn parse_iso_date(text: &str) -> Option<Date> {
    let b = text.trim().as_bytes();
    if b.len() == 10 && b[4] == b'-' && b[7] == b'-' {
        let d4 = |s: &[u8]| -> Option<i16> {
            let mut v = 0i16;
            for &c in s {
                if !c.is_ascii_digit() {
                    return None;
                }
                v = v * 10 + (c - b'0') as i16;
            }
            Some(v)
        };
        let d2 = |a: u8, b_: u8| -> Option<i8> {
            if !a.is_ascii_digit() || !b_.is_ascii_digit() {
                return None;
            }
            Some(((a - b'0') * 10 + (b_ - b'0')) as i8)
        };
        let year = d4(&b[0..4])?;
        let month = d2(b[5], b[6])?;
        let day = d2(b[8], b[9])?;
        return Date::new(year, month, day).ok();
    }
    text.trim().parse::<Date>().ok()
}

/// Formats a date as `DD/MM/YYYY`.
pub fn format_date_it(value: Date) -> String {
    format!(
        "{:02}/{:02}/{:04}",
        value.day(),
        value.month(),
        value.year()
    )
}

/// Formats a date as `YYYY-MM-DD`.
pub fn format_date_iso(value: Date) -> String {
    format!(
        "{:04}-{:02}-{:02}",
        value.year(),
        value.month(),
        value.day()
    )
}

/// Formats a date as `"28 Nov"`.
pub fn format_date_short_it(value: Date) -> String {
    format!("{} {}", value.day(), MONTHS_IT[value.month() as usize])
}

/// Formats a date as `"Sab 28 Nov 2026"`.
pub fn format_date_row_it(value: Date) -> String {
    format!(
        "{} {:02} {} {:04}",
        weekday_it(value.weekday()),
        value.day(),
        MONTHS_IT[value.month() as usize],
        value.year()
    )
}

/// Formats a range as `"15 Nov – 14 Dic 2026"` (or with both years if crossing a year boundary).
pub fn format_range_label_it(start_date: Date, end_date: Date) -> String {
    if start_date.year() == end_date.year() {
        format!(
            "{} – {} {}",
            format_date_short_it(start_date),
            format_date_short_it(end_date),
            end_date.year()
        )
    } else {
        format!(
            "{} {} – {} {}",
            format_date_short_it(start_date),
            start_date.year(),
            format_date_short_it(end_date),
            end_date.year()
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn d(y: i16, m: i8, day: i8) -> Date {
        Date::new(y, m, day).unwrap()
    }

    #[test]
    fn billing_cycle_mid_month_example() {
        let (start, end) = billing_cycle_for_date(d(2026, 11, 28), 15, 0);
        assert_eq!(start, d(2026, 11, 15));
        assert_eq!(end, d(2026, 12, 14));

        let (prev_start, prev_end) = billing_cycle_for_date(d(2026, 11, 28), 15, -1);
        assert_eq!(prev_start, d(2026, 10, 15));
        assert_eq!(prev_end, d(2026, 11, 14));
    }

    #[test]
    fn billing_cycle_renewal_day_30_and_february_clamping() {
        let (start, end) = billing_cycle_for_date(d(2026, 11, 28), 30, 0);
        assert_eq!(start, d(2026, 10, 30));
        assert_eq!(end, d(2026, 11, 29));

        let (feb_start, feb_end) = billing_cycle_for_date(d(2026, 2, 10), 30, 0);
        assert_eq!(feb_start, d(2026, 1, 30));
        assert_eq!(feb_end, d(2026, 2, 27));
    }

    #[test]
    fn last_n_days_and_calendar_month() {
        let (start, end) = last_n_days(d(2026, 11, 28), 30);
        assert_eq!(start, d(2026, 10, 30));
        assert_eq!(end, d(2026, 11, 28));

        let (m_start, m_end) = calendar_month_range(d(2026, 11, 28), -1);
        assert_eq!(m_start, d(2026, 10, 1));
        assert_eq!(m_end, d(2026, 10, 31));
    }

    #[test]
    fn parse_user_date_parity() {
        assert_eq!(parse_user_date("15/11/2026"), Some(d(2026, 11, 15)));
        assert_eq!(parse_user_date("2026-12-14"), Some(d(2026, 12, 14)));
        assert_eq!(parse_user_date("14.12.2026"), Some(d(2026, 12, 14)));
        assert_eq!(parse_user_date("31/02/2026"), None);
        assert_eq!(parse_user_date("non-una-data"), None);
        assert_eq!(parse_user_date("1/1/26"), None);
        assert_eq!(parse_user_date("01/01/0001"), None);
        assert_eq!(parse_user_date("31/12/9999"), None);
        assert_eq!(parse_user_date(""), None);
    }

    #[test]
    fn italian_formatters_parity() {
        assert_eq!(format_date_it(d(2026, 11, 28)), "28/11/2026");
        assert_eq!(format_date_short_it(d(2026, 11, 28)), "28 Nov");
        assert_eq!(format_date_row_it(d(2026, 11, 28)), "Sab 28 Nov 2026");
        assert_eq!(
            format_range_label_it(d(2026, 11, 15), d(2026, 12, 14)),
            "15 Nov – 14 Dic 2026"
        );
        assert_eq!(
            format_range_label_it(d(2026, 12, 15), d(2027, 1, 14)),
            "15 Dic 2026 – 14 Gen 2027"
        );
    }
}
