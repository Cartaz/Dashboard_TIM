//! Parser and Italian human-readable formatters for MyTIM traffic volumes.

use crate::constants::TimDefaults;

/// Parses a MyTIM volume string (e.g. "192.01 MB", "536.78 KB", "260 B", "192,01 MB") into bytes.
/// Returns `None` when the text is not a volume, so callers never mistake it for zero traffic.
pub fn parse_volume_to_bytes(raw: &str) -> Option<u64> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }

    let bytes = trimmed.as_bytes();
    let mut i = 0;

    // Integer digits (at least one required)
    let int_start = i;
    while i < bytes.len() && bytes[i].is_ascii_digit() {
        i += 1;
    }
    if i == int_start {
        return None;
    }

    // Optional decimal separator ('.' or ',') followed by at least one digit
    let mut has_comma = false;
    if i < bytes.len() && (bytes[i] == b'.' || bytes[i] == b',') {
        has_comma = bytes[i] == b',';
        i += 1;
        let frac_start = i;
        while i < bytes.len() && bytes[i].is_ascii_digit() {
            i += 1;
        }
        if i == frac_start {
            return None;
        }
    }
    let num_end = i;

    // Optional whitespace between number and unit
    while i < bytes.len() && bytes[i].is_ascii_whitespace() {
        i += 1;
    }

    // Unit (must be purely ASCII alphabetic and consume the rest of trimmed)
    let unit_start = i;
    while i < bytes.len() && bytes[i].is_ascii_alphabetic() {
        i += 1;
    }
    if i == unit_start || i != bytes.len() {
        return None;
    }

    let unit = &trimmed[unit_start..];
    let multiplier: u64 = if unit.eq_ignore_ascii_case("B")
        || unit.eq_ignore_ascii_case("BYTE")
        || unit.eq_ignore_ascii_case("BYTES")
    {
        1
    } else if unit.eq_ignore_ascii_case("KB") || unit.eq_ignore_ascii_case("KIB") {
        TimDefaults::BYTES_PER_KB
    } else if unit.eq_ignore_ascii_case("MB") || unit.eq_ignore_ascii_case("MIB") {
        TimDefaults::BYTES_PER_MB
    } else if unit.eq_ignore_ascii_case("GB") || unit.eq_ignore_ascii_case("GIB") {
        TimDefaults::BYTES_PER_GB
    } else if unit.eq_ignore_ascii_case("TB") || unit.eq_ignore_ascii_case("TIB") {
        TimDefaults::BYTES_PER_TB
    } else {
        return None;
    };

    let num_slice = &trimmed[..num_end];
    let parsed: f64 = if has_comma {
        let normalized = num_slice.replace(',', ".");
        match normalized.parse::<f64>() {
            Ok(v) => v,
            Err(_) => return None,
        }
    } else {
        match num_slice.parse::<f64>() {
            Ok(v) => v,
            Err(_) => return None,
        }
    };

    if !parsed.is_finite() || parsed < 0.0 {
        return None;
    }

    let scaled = parsed * (multiplier as f64);
    if !scaled.is_finite() {
        return None;
    }
    Some(scaled.round_ties_even() as u64)
}

/// Formats a byte count into Italian human-readable units (GB/MB/KB/B).
pub fn format_bytes_human(num_bytes: u64) -> String {
    if num_bytes == 0 {
        return "0,00 GB".to_string();
    }
    if num_bytes >= TimDefaults::BYTES_PER_GB {
        let gb = num_bytes as f64 / (TimDefaults::BYTES_PER_GB as f64);
        return format!("{gb:.2} GB").replace('.', ",");
    }
    if num_bytes >= TimDefaults::BYTES_PER_MB {
        let mb = num_bytes as f64 / (TimDefaults::BYTES_PER_MB as f64);
        return format!("{mb:.1} MB").replace('.', ",");
    }
    if num_bytes >= TimDefaults::BYTES_PER_KB {
        let kb = num_bytes as f64 / (TimDefaults::BYTES_PER_KB as f64);
        return format!("{kb:.0} KB");
    }
    format!("{num_bytes} B")
}

/// Formats a GB value with Italian decimal comma.
pub fn format_gb(value_gb: f64, decimals: usize) -> String {
    format!("{value_gb:.decimals$} GB").replace('.', ",")
}

/// Formats a percentage with 1 decimal and Italian comma (e.g. "18,5%").
pub fn format_percent_it(value_pct: f64) -> String {
    format!("{value_pct:.1}%").replace('.', ",")
}

/// Formats a 10-digit Italian MSISDN as `XXX XXX XXXX`.
pub fn format_msisdn(msisdn: &str) -> String {
    let clean = msisdn.trim();
    if clean.len() == 10 && clean.bytes().all(|b| b.is_ascii_digit()) {
        return format!("{} {} {}", &clean[..3], &clean[3..6], &clean[6..]);
    }
    clean.to_string()
}

/// Formats a non-negative integer with Italian dot thousands separator (e.g. `9031` -> `"9.031"`).
pub fn format_int_it(value: u64) -> String {
    let s = value.to_string();
    let len = s.len();
    if len <= 3 {
        return s;
    }
    let mut out = String::with_capacity(len + len / 3);
    for (idx, ch) in s.chars().enumerate() {
        if idx > 0 && (len - idx).is_multiple_of(3) {
            out.push('.');
        }
        out.push(ch);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_units() {
        assert_eq!(parse_volume_to_bytes("260 B"), Some(260));
        assert_eq!(parse_volume_to_bytes("1 KB"), Some(1024));
        assert_eq!(parse_volume_to_bytes("192.00 MB"), Some(192 * 1024 * 1024));
        assert_eq!(
            parse_volume_to_bytes("192,01 MB"),
            Some((192.01_f64 * 1024.0 * 1024.0).round_ties_even() as u64)
        );
        assert_eq!(
            parse_volume_to_bytes("1.50 GB"),
            Some((1.5_f64 * 1024.0 * 1024.0 * 1024.0).round_ties_even() as u64)
        );
        assert_eq!(parse_volume_to_bytes(""), None);
        assert_eq!(parse_volume_to_bytes("invalid"), None);
        assert_eq!(parse_volume_to_bytes("1.234,56 MB"), None);
        assert_eq!(parse_volume_to_bytes("0 B"), Some(0));
        assert_eq!(parse_volume_to_bytes("-5 MB"), None);
        assert_eq!(parse_volume_to_bytes("1. TB"), None);
        assert_eq!(
            parse_volume_to_bytes("2.50 MiB"),
            Some((2.5_f64 * 1024.0 * 1024.0) as u64)
        );
    }

    #[test]
    fn format_helpers_parity() {
        assert_eq!(format_bytes_human(0), "0,00 GB");
        assert_eq!(format_bytes_human(512), "512 B");
        assert_eq!(format_bytes_human(2048), "2 KB");
        assert_eq!(format_bytes_human(192 * 1024 * 1024), "192,0 MB");
        assert_eq!(
            format_bytes_human((12.34_f64 * (1024_u64.pow(3) as f64)).round() as u64),
            "12,34 GB"
        );
        assert_eq!(format_gb(237.74, 2), "237,74 GB");
        assert_eq!(format_gb(600.0, 0), "600 GB");
        assert_eq!(format_msisdn("3330000000"), "333 000 0000");
        assert_eq!(format_msisdn("+393330000000"), "+393330000000");
        assert_eq!(format_int_it(9031), "9.031");
        assert_eq!(format_int_it(695), "695");
        assert_eq!(format_int_it(1_234_567), "1.234.567");
    }
}
