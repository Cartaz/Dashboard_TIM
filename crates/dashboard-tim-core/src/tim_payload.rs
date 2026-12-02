//! Pure JSON payload parsers for MyTIM API responses.

use std::collections::HashMap;

use jiff::civil::Date;
use serde_json::Value;

use crate::date_ranges::parse_iso_date;
use crate::models::{DashboardError, DataMovement, RenewalDetection, RenewalEvent, SimLine};
use crate::volume_parser::parse_volume_to_bytes;

/// Parses `/api/v6/consistenze` response into `SimLine` entries, preserving exact prefix deduplication.
pub fn parse_sim_lines_payload(payload: &Value) -> Result<Vec<SimLine>, DashboardError> {
    let Some(obj) = payload.as_object() else {
        return Err(DashboardError::Api(
            "Struttura risposta MyTIM non riconosciuta.".to_string(),
        ));
    };

    if let Some(status) = obj.get("status")
        && !status.is_null()
        && status.as_str() != Some("OK")
    {
        return Err(DashboardError::Api(format!(
            "Stato inatteso da consistenze: {status}"
        )));
    }

    let raw_sims = obj
        .get("sim")
        .and_then(Value::as_array)
        .map(Vec::as_slice)
        .unwrap_or(&[]);

    let mut lines = Vec::new();
    for entry in raw_sims {
        let Some(map) = entry.as_object() else {
            continue;
        };
        let mut msisdn = val_to_string(map.get("fullMsisdn")).trim().to_string();
        if msisdn.is_empty() {
            let prefix = val_to_string(map.get("prefix")).trim().to_string();
            let num = val_to_string(map.get("msisdn")).trim().to_string();
            if !num.is_empty() && !prefix.is_empty() && !num.starts_with(&prefix) {
                msisdn = format!("{prefix}{num}");
            } else if !num.is_empty() {
                msisdn = num;
            } else {
                msisdn = prefix;
            }
        }
        let msisdn = msisdn.trim().to_string();
        if msisdn.is_empty() {
            continue;
        }
        let status = non_empty_or(map.get("stato"), "ATTIVO");
        let line_type = non_empty_or(map.get("type"), "PP");
        let active = map.get("active").map(json_truthy).unwrap_or(true);
        lines.push(SimLine {
            msisdn,
            status,
            line_type,
            active,
        });
    }
    Ok(lines)
}

fn require_ok(payload: &Value) -> Result<&serde_json::Map<String, Value>, DashboardError> {
    let obj = payload.as_object().ok_or_else(|| {
        DashboardError::Api("Struttura risposta MyTIM non riconosciuta.".to_string())
    })?;
    match obj.get("status").and_then(Value::as_str) {
        Some("OK") => Ok(obj),
        other => Err(DashboardError::Api(format!(
            "MyTIM ha risposto con stato {}.",
            other.unwrap_or("assente")
        ))),
    }
}

/// Extracts `(dati_event_count, boundary_cr_str)` from an `AGGR` payload.
/// `Ok(None)` means there are no DATI events; a non-OK status is `Unavailable`.
pub fn extract_aggr_dati_info(aggr: &Value) -> Result<Option<(usize, String)>, DashboardError> {
    let obj = require_ok(aggr).map_err(|e| DashboardError::Unavailable(e.to_string()))?;

    let mut dati_events = 0usize;
    if let Some(movements) = obj.get("movements").and_then(Value::as_array) {
        for item in movements {
            if item.get("reqCategory").and_then(Value::as_str) == Some("DATI") {
                dati_events = val_to_usize(item.get("numOfEvents"));
                break;
            }
        }
    }
    if dati_events == 0 {
        return Ok(None);
    }

    let boundary_str = match obj.get("finalCR") {
        None | Some(Value::Null) => "null".to_string(),
        Some(Value::String(s)) => s.clone(),
        Some(other) => other.to_string(),
    };
    Ok(Some((dati_events, boundary_str)))
}

#[derive(Debug, Clone)]
pub struct DatiPage<'a> {
    pub details: Vec<&'a serde_json::Map<String, Value>>,
    pub total_pages: u32,
    pub last_event_id: String,
    pub last_event_cdr_key: String,
}

/// Extracts a page of raw `DATI` movement detail objects and pagination metadata.
pub fn extract_dati_page(payload: &Value) -> Result<DatiPage<'_>, DashboardError> {
    let obj = require_ok(payload)?;
    let mut details = Vec::new();
    if let Some(movements) = obj.get("movements").and_then(Value::as_array) {
        for group in movements {
            if group.get("reqCategory").and_then(Value::as_str) == Some("DATI")
                && let Some(items) = group.get("movementsDetails").and_then(Value::as_array)
            {
                for item in items {
                    if let Some(map) = item.as_object() {
                        details.push(map);
                    }
                }
            }
        }
    }
    let total_pages = val_to_u32(obj.get("totalPages")).unwrap_or(1);
    let last_event_id = non_empty_or(obj.get("lastEventId"), "null");
    let last_event_cdr_key = non_empty_or(obj.get("lastEventCdrKey"), "null");

    Ok(DatiPage {
        details,
        total_pages,
        last_event_id,
        last_event_cdr_key,
    })
}

#[derive(Debug, Clone, Default)]
pub struct ParsedMovements {
    pub movements: Vec<DataMovement>,
    /// Rows dropped because their date or volume could not be read.
    pub skipped: usize,
    /// Rows MyTIM announced but never sent.
    pub missing: usize,
}

/// Normalizes raw DATI movement maps and assigns deterministic `occurrence_index`
/// to duplicate events falling in the same second with identical volume and description.
pub fn parse_data_movements_payload(
    msisdn: &str,
    raw_details: &[&serde_json::Map<String, Value>],
    source_profile: &str,
) -> ParsedMovements {
    use std::borrow::Cow;
    type MovementKey<'a> = (Cow<'a, str>, Cow<'a, str>, Cow<'a, str>);

    let mut seen_counts: HashMap<MovementKey<'_>, u32> = HashMap::with_capacity(raw_details.len());
    let mut parsed = Vec::with_capacity(raw_details.len());
    let mut skipped = 0usize;

    for item in raw_details {
        let dt_cow: Cow<'_, str> = match item.get("dateTime") {
            Some(Value::String(s)) => Cow::Borrowed(s.trim()),
            other => Cow::Owned(val_to_string(other).trim().to_string()),
        };
        let event_date: String = dt_cow.chars().take(10).collect();
        if parse_iso_date(&event_date).is_none() {
            skipped += 1;
            continue;
        }
        let vol_cow: Cow<'_, str> = match item.get("volume") {
            Some(Value::String(s)) => {
                let t = s.trim();
                if t.is_empty() {
                    Cow::Borrowed("0 B")
                } else {
                    Cow::Borrowed(t)
                }
            }
            other => {
                let s = val_to_string(other);
                let t = s.trim();
                if t.is_empty() {
                    Cow::Borrowed("0 B")
                } else {
                    Cow::Owned(t.to_string())
                }
            }
        };
        let desc_cow: Cow<'_, str> = match item.get("desc") {
            Some(Value::String(s)) => Cow::Borrowed(s.trim()),
            other => Cow::Owned(val_to_string(other).trim().to_string()),
        };

        let Some(volume_bytes) = parse_volume_to_bytes(&vol_cow) else {
            skipped += 1;
            continue;
        };
        let amount = safe_float(item.get("amount"));

        let dt_str = dt_cow.to_string();
        let vol_str = vol_cow.to_string();
        let desc_str = desc_cow.to_string();

        let entry = seen_counts.entry((dt_cow, vol_cow, desc_cow)).or_insert(0);
        let occ_idx = *entry;
        *entry += 1;

        parsed.push(DataMovement {
            msisdn: msisdn.to_string(),
            event_datetime: dt_str,
            event_date,
            volume_raw: vol_str,
            volume_bytes,
            description: desc_str,
            amount,
            occurrence_index: occ_idx,
            source_profile: source_profile.to_string(),
        });
    }
    ParsedMovements {
        movements: parsed,
        skipped,
        missing: 0,
    }
}

/// Parses `ATTRINN` renewal events payload.
pub fn parse_renewals_payload(
    msisdn: &str,
    payload: &Value,
) -> Result<Vec<RenewalEvent>, DashboardError> {
    let obj = require_ok(payload)?;
    let mut renewals = Vec::new();
    if let Some(groups) = obj.get("movements").and_then(Value::as_array) {
        for group in groups {
            if let Some(items) = group.get("movementsDetails").and_then(Value::as_array) {
                for item in items {
                    let Some(map) = item.as_object() else {
                        continue;
                    };
                    let dt = val_to_string(map.get("dateTime")).trim().to_string();
                    let event_date = dt.chars().take(10).collect::<String>();
                    if parse_iso_date(&event_date).is_none() {
                        continue;
                    }
                    let desc = val_to_string(map.get("desc")).trim().to_string();
                    let amount = safe_float(map.get("amount"));
                    renewals.push(RenewalEvent {
                        msisdn: msisdn.to_string(),
                        event_datetime: dt,
                        event_date,
                        description: desc,
                        amount,
                    });
                }
            }
        }
    }
    Ok(renewals)
}

/// Same day of the month, allowing for one of the two being clamped to a shorter month.
fn same_renewal_day(a: Date, b: Date) -> bool {
    let clamped_to = |day: i8, other: Date| day.min(other.days_in_month()) == other.day();
    clamped_to(a.day(), b) || clamped_to(b.day(), a)
}

/// Renewal day implied by the stored renewals, newest first.
///
/// A line can renew several offers (e.g. base plan and data add-on). When another offer renewed
/// on a different day in the two months before the latest event, the choice is the user's. A
/// renewal on the last day of a short month is clamped, so the highest recent day of that
/// offer wins.
pub fn detect_renewal_day(newest_first: &[RenewalEvent]) -> RenewalDetection {
    let Some((latest, latest_date)) = newest_first
        .first()
        .and_then(|event| Some((event, parse_iso_date(&event.event_date)?)))
    else {
        return RenewalDetection::Unknown;
    };
    let recent_from = latest_date
        .checked_sub(jiff::Span::new().days(62))
        .unwrap_or(latest_date);
    let mut same_offer_max = latest_date.day();
    for event in newest_first {
        let Some(date) = parse_iso_date(&event.event_date) else {
            continue;
        };
        if date < recent_from {
            continue;
        }
        if event.description == latest.description {
            same_offer_max = same_offer_max.max(date.day());
        } else if !same_renewal_day(date, latest_date) {
            return RenewalDetection::Ambiguous;
        }
    }
    let clamped = latest_date.day() == latest_date.days_in_month();
    RenewalDetection::Day(if clamped {
        same_offer_max
    } else {
        latest_date.day()
    } as u8)
}

fn val_to_string(v: Option<&Value>) -> String {
    match v {
        None | Some(Value::Null) => String::new(),
        Some(Value::String(s)) => s.clone(),
        Some(other) => other.to_string(),
    }
}

fn non_empty_or(v: Option<&Value>, fallback: &str) -> String {
    let s = val_to_string(v);
    if s.is_empty() {
        fallback.to_string()
    } else {
        s
    }
}

fn json_truthy(v: &Value) -> bool {
    match v {
        Value::Null => false,
        Value::Bool(b) => *b,
        Value::Number(n) => n.as_f64().unwrap_or(0.0) != 0.0,
        Value::String(s) => !s.is_empty(),
        Value::Array(a) => !a.is_empty(),
        Value::Object(m) => !m.is_empty(),
    }
}

fn val_to_usize(v: Option<&Value>) -> usize {
    match v {
        Some(Value::Number(n)) => n.as_u64().unwrap_or(0) as usize,
        Some(Value::String(s)) => s.trim().parse::<usize>().unwrap_or(0),
        _ => 0,
    }
}

fn val_to_u32(v: Option<&Value>) -> Option<u32> {
    match v {
        Some(Value::Number(n)) => n.as_u64().and_then(|x| u32::try_from(x).ok()),
        Some(Value::String(s)) => s.trim().parse::<u32>().ok(),
        _ => None,
    }
}

fn safe_float(v: Option<&Value>) -> f64 {
    match v {
        Some(Value::Number(n)) => n.as_f64().unwrap_or(0.0),
        Some(Value::String(s)) => s.trim().parse::<f64>().unwrap_or(0.0),
        _ => 0.0,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn parse_duplicate_second_events() {
        let raw_vals = [
            json!({"dateTime": "2026-11-28T10:00:00", "volume": "192.00 MB", "desc": "Traff. dati a vol.", "amount": 0}),
            json!({"dateTime": "2026-11-28T10:00:00", "volume": "192.00 MB", "desc": "Traff. dati a vol.", "amount": 0}),
        ];
        let maps: Vec<&serde_json::Map<String, Value>> =
            raw_vals.iter().filter_map(Value::as_object).collect();
        let parsed = parse_data_movements_payload("3330000000", &maps, "PROF16").movements;
        assert_eq!(parsed.len(), 2);
        assert_eq!(parsed[0].occurrence_index, 0);
        assert_eq!(parsed[1].occurrence_index, 1);
        assert_eq!(parsed[0].volume_bytes, 192 * 1024 * 1024);
    }

    #[test]
    fn sim_lines_does_not_duplicate_prefix() {
        let payload = json!({
            "status": "OK",
            "sim": [
                {"prefix": "333", "msisdn": "3330000000", "stato": "ATTIVO", "type": "PP"}
            ]
        });
        let lines = parse_sim_lines_payload(&payload).unwrap();
        assert_eq!(lines.len(), 1);
        assert_eq!(lines[0].msisdn, "3330000000");

        let payload2 = json!({
            "status": "OK",
            "sim": [
                {"prefix": "333", "msisdn": "0000000", "stato": "ATTIVO", "type": "PP"}
            ]
        });
        let lines2 = parse_sim_lines_payload(&payload2).unwrap();
        assert_eq!(lines2[0].msisdn, "3330000000");
    }

    #[test]
    fn aggr_and_dati_page_parsing() {
        let aggr = json!({
            "status": "OK",
            "finalCR": 16.94,
            "movements": [{"reqCategory": "DATI", "numOfEvents": 2, "totalUsage": "384.00 MB"}]
        });
        let (count, cr) = extract_aggr_dati_info(&aggr).unwrap().unwrap();
        assert_eq!(count, 2);
        assert_eq!(cr, "16.94");

        let page1 = json!({
            "status": "OK",
            "pageNumber": 1,
            "totalPages": 2,
            "lastEventId": "evt1",
            "lastEventCdrKey": "cdr1",
            "movements": [{
                "reqCategory": "DATI",
                "movementsDetails": [
                    {"dateTime": "2026-11-28T10:00:00", "volume": "192.00 MB", "desc": "Traff. dati a vol.", "amount": 0}
                ]
            }]
        });
        let parsed = extract_dati_page(&page1).unwrap();
        assert_eq!(parsed.details.len(), 1);
        assert_eq!(parsed.total_pages, 2);
        assert_eq!(parsed.last_event_id, "evt1");
        assert_eq!(parsed.last_event_cdr_key, "cdr1");
    }

    #[test]
    fn non_ok_status_is_an_error_not_empty_data() {
        let ko = json!({"status": "KO"});
        assert!(extract_aggr_dati_info(&ko).is_err());
        assert!(extract_dati_page(&ko).is_err());
        assert!(parse_renewals_payload("1", &ko).is_err());
        let empty = json!({"status": "OK", "movements": []});
        assert_eq!(extract_aggr_dati_info(&empty).unwrap(), None);
    }

    #[test]
    fn unreadable_rows_are_counted_not_stored_as_zero() {
        let raw = [
            json!({"dateTime": "2026-11-28T10:00:00", "volume": "1.234,56 MB", "desc": "x"}),
            json!({"dateTime": "ieri mattina", "volume": "1 MB", "desc": "x"}),
            json!({"dateTime": "2026-11-28T10:00:00", "volume": "0 B", "desc": "x"}),
        ];
        let maps: Vec<_> = raw.iter().filter_map(Value::as_object).collect();
        let parsed = parse_data_movements_payload("1", &maps, "PROF16");
        assert_eq!((parsed.movements.len(), parsed.skipped), (1, 2));
    }

    fn renewal(date: &str, desc: &str) -> RenewalEvent {
        RenewalEvent {
            msisdn: "1".into(),
            event_datetime: format!("{date}T00:00:08"),
            event_date: date.into(),
            description: desc.into(),
            amount: 0.0,
        }
    }

    #[test]
    fn renewal_day_survives_february_and_stays_manual_with_two_offers() {
        let feb = [renewal("2027-02-28", "base"), renewal("2027-01-30", "base")];
        assert_eq!(detect_renewal_day(&feb), RenewalDetection::Day(30));

        let moved = [renewal("2027-03-15", "base"), renewal("2027-01-30", "base")];
        assert_eq!(detect_renewal_day(&moved), RenewalDetection::Day(15));

        let moved_to_30 = [
            renewal("2026-09-30", "base"),
            renewal("2026-08-30", "base"),
            renewal("2026-03-31", "base"),
        ];
        assert_eq!(detect_renewal_day(&moved_to_30), RenewalDetection::Day(30));

        let two = [renewal("2026-11-15", "giga"), renewal("2026-10-30", "base")];
        assert_eq!(detect_renewal_day(&two), RenewalDetection::Ambiguous);
        assert_eq!(detect_renewal_day(&[]), RenewalDetection::Unknown);

        let same_day = [renewal("2026-11-15", "giga"), renewal("2026-10-15", "base")];
        assert_eq!(detect_renewal_day(&same_day), RenewalDetection::Day(15));

        let same_day_feb = [
            renewal("2027-02-28", "base"),
            renewal("2027-02-28", "giga"),
            renewal("2027-01-30", "giga"),
            renewal("2027-01-30", "base"),
        ];
        assert_eq!(detect_renewal_day(&same_day_feb), RenewalDetection::Day(30));
    }
}
