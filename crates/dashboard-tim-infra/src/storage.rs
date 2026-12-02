//! SQLite local storage for MyTIM data movements, renewals, SIM lines, and sync metadata.

use std::collections::HashMap;
use std::fs::{self, Permissions};
use std::os::unix::fs::PermissionsExt;
use std::path::Path;
use std::sync::{Arc, Mutex};

use dashboard_tim_core::date_ranges::{format_date_iso, parse_iso_date};
use dashboard_tim_core::models::{
    DailyUsage, DashboardError, DataMovement, PeriodSummary, RenewalEvent, SimLine,
};
use dashboard_tim_core::summary::{build_period_summary_from_map, render_period_csv};
use jiff::Zoned;
use jiff::civil::Date;
use rusqlite::{Connection, OptionalExtension, params};
use suite_platform::atomic_write_bytes;

const SCHEMA_SQL: &str = r#"
CREATE TABLE IF NOT EXISTS data_movements (
    msisdn TEXT NOT NULL,
    event_datetime TEXT NOT NULL,
    event_date TEXT NOT NULL,
    volume_raw TEXT NOT NULL,
    volume_bytes INTEGER NOT NULL,
    description TEXT NOT NULL,
    amount REAL NOT NULL DEFAULT 0.0,
    occurrence_index INTEGER NOT NULL DEFAULT 0,
    source_profile TEXT NOT NULL DEFAULT 'PROF16',
    PRIMARY KEY (msisdn, event_datetime, volume_raw, description, occurrence_index)
);

CREATE INDEX IF NOT EXISTS idx_movements_msisdn_date
    ON data_movements (msisdn, event_date);

CREATE TABLE IF NOT EXISTS renewals (
    msisdn TEXT NOT NULL,
    event_datetime TEXT NOT NULL,
    event_date TEXT NOT NULL,
    description TEXT NOT NULL,
    amount REAL NOT NULL DEFAULT 0.0,
    PRIMARY KEY (msisdn, event_datetime, description)
);

CREATE TABLE IF NOT EXISTS sim_lines (
    msisdn TEXT PRIMARY KEY,
    status TEXT NOT NULL DEFAULT 'ATTIVO',
    line_type TEXT NOT NULL DEFAULT 'PP',
    active INTEGER NOT NULL DEFAULT 1,
    updated_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS sync_metadata (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);
"#;

trait DbResult<T> {
    fn db(self) -> Result<T, DashboardError>;
}

impl<T> DbResult<T> for rusqlite::Result<T> {
    fn db(self) -> Result<T, DashboardError> {
        self.map_err(|e| DashboardError::Storage(e.to_string()))
    }
}

#[derive(Clone)]
pub struct UsageStorage {
    conn: Arc<Mutex<Connection>>,
}

impl UsageStorage {
    pub fn open(path: &Path) -> Result<Self, DashboardError> {
        let conn = Connection::open(path).db()?;
        conn.execute_batch("PRAGMA journal_mode=WAL; PRAGMA synchronous=NORMAL;")
            .db()?;
        conn.execute_batch(SCHEMA_SQL).db()?;
        fs::set_permissions(path, Permissions::from_mode(0o600))
            .map_err(|e| DashboardError::Io(e.to_string()))?;
        Ok(Self {
            conn: Arc::new(Mutex::new(conn)),
        })
    }

    fn lock_conn(&self) -> Result<std::sync::MutexGuard<'_, Connection>, DashboardError> {
        self.conn
            .lock()
            .map_err(|_| DashboardError::Storage("Lock SQLite corrotto".to_string()))
    }

    pub fn upsert_sim_lines(&self, lines: &[SimLine]) -> Result<(), DashboardError> {
        let valid: Vec<&SimLine> = lines.iter().filter(|l| !l.msisdn.is_empty()).collect();
        if valid.is_empty() {
            return Ok(());
        }
        let now_iso = Zoned::now().strftime("%Y-%m-%dT%H:%M:%S").to_string();
        let mut conn = self.lock_conn()?;
        let tx = conn.transaction().db()?;
        {
            let mut stmt = tx
                .prepare_cached(
                    "INSERT INTO sim_lines (msisdn, status, line_type, active, updated_at)
                     VALUES (?1, ?2, ?3, ?4, ?5)
                     ON CONFLICT(msisdn) DO UPDATE SET
                         status = excluded.status,
                         line_type = excluded.line_type,
                         active = excluded.active,
                         updated_at = excluded.updated_at",
                )
                .db()?;
            for line in valid {
                stmt.execute(params![
                    line.msisdn,
                    line.status,
                    line.line_type,
                    if line.active { 1i64 } else { 0i64 },
                    now_iso
                ])
                .db()?;
            }
        }
        tx.commit().db()
    }

    pub fn list_sim_lines(&self) -> Result<Vec<SimLine>, DashboardError> {
        let conn = self.lock_conn()?;
        let mut stmt = conn
            .prepare_cached(
                "SELECT msisdn, status, line_type, active
                 FROM sim_lines
                 ORDER BY active DESC, msisdn ASC",
            )
            .db()?;
        let rows = stmt
            .query_map([], |row| {
                let active_int: i64 = row.get(3)?;
                Ok(SimLine {
                    msisdn: row.get(0)?,
                    status: row.get(1)?,
                    line_type: row.get(2)?,
                    active: active_int != 0,
                })
            })
            .db()?;
        rows.collect::<rusqlite::Result<_>>().db()
    }

    pub fn upsert_movements(&self, movements: &[DataMovement]) -> Result<(), DashboardError> {
        if movements.is_empty() {
            return Ok(());
        }
        let mut conn = self.lock_conn()?;
        let tx = conn.transaction().db()?;
        {
            let mut stmt = tx
                .prepare_cached(
                    "INSERT INTO data_movements (
                        msisdn, event_datetime, event_date, volume_raw,
                        volume_bytes, description, amount, occurrence_index, source_profile
                    )
                    VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)
                    ON CONFLICT(msisdn, event_datetime, volume_raw, description, occurrence_index)
                    DO UPDATE SET
                        volume_bytes = excluded.volume_bytes,
                        amount = excluded.amount,
                        source_profile = excluded.source_profile",
                )
                .db()?;
            for m in movements {
                stmt.execute(params![
                    m.msisdn,
                    m.event_datetime,
                    m.event_date,
                    m.volume_raw,
                    m.volume_bytes as i64,
                    m.description,
                    m.amount,
                    m.occurrence_index as i64,
                    m.source_profile
                ])
                .db()?;
            }
        }
        tx.commit().db()
    }

    pub fn upsert_renewals(&self, renewals: &[RenewalEvent]) -> Result<(), DashboardError> {
        if renewals.is_empty() {
            return Ok(());
        }
        let mut conn = self.lock_conn()?;
        let tx = conn.transaction().db()?;
        {
            let mut stmt = tx
                .prepare_cached(
                    "INSERT INTO renewals (msisdn, event_datetime, event_date, description, amount)
                     VALUES (?1, ?2, ?3, ?4, ?5)
                     ON CONFLICT(msisdn, event_datetime, description)
                     DO UPDATE SET amount = excluded.amount",
                )
                .db()?;
            for r in renewals {
                stmt.execute(params![
                    r.msisdn,
                    r.event_datetime,
                    r.event_date,
                    r.description,
                    r.amount
                ])
                .db()?;
            }
        }
        tx.commit().db()
    }

    /// All stored renewals of a line, newest first.
    pub fn renewals(&self, msisdn: &str) -> Result<Vec<RenewalEvent>, DashboardError> {
        let conn = self.lock_conn()?;
        let mut stmt = conn
            .prepare_cached(
                "SELECT msisdn, event_datetime, event_date, description, amount
                 FROM renewals
                 WHERE msisdn = ?1
                 ORDER BY event_datetime DESC",
            )
            .db()?;
        stmt.query_map(params![msisdn], |row| {
            Ok(RenewalEvent {
                msisdn: row.get(0)?,
                event_datetime: row.get(1)?,
                event_date: row.get(2)?,
                description: row.get(3)?,
                amount: row.get(4)?,
            })
        })
        .db()?
        .collect::<rusqlite::Result<_>>()
        .db()
    }

    pub fn set_last_sync(&self, msisdn: &str, value: &str) -> Result<(), DashboardError> {
        self.set_metadata(&format!("last_sync_at:{msisdn}"), value)
    }

    /// Last completed sync of a line (`DD/MM/YYYY HH:MM`), or the single value shared by all
    /// lines that versions up to 2.0.0 stored, until any line has its own.
    pub fn last_sync(&self, msisdn: &str) -> Result<String, DashboardError> {
        let conn = self.lock_conn()?;
        let value: Option<String> = conn
            .query_row(
                "SELECT value FROM sync_metadata
                 WHERE key = 'last_sync_at:' || ?1
                    OR (key = 'last_sync_at' AND NOT EXISTS (
                        SELECT 1 FROM sync_metadata WHERE key LIKE 'last_sync_at:%'))",
                params![msisdn],
                |row| row.get(0),
            )
            .optional()
            .db()?;
        Ok(value.unwrap_or_default())
    }

    fn set_metadata(&self, key: &str, value: &str) -> Result<(), DashboardError> {
        let conn = self.lock_conn()?;
        conn.execute(
            "INSERT INTO sync_metadata (key, value) VALUES (?1, ?2)
             ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            params![key, value],
        )
        .db()?;
        Ok(())
    }

    pub fn count_movements(&self, msisdn: &str) -> Result<u64, DashboardError> {
        let conn = self.lock_conn()?;
        let count: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM data_movements WHERE msisdn = ?1",
                params![msisdn],
                |row| row.get(0),
            )
            .db()?;
        Ok(count.max(0) as u64)
    }

    pub fn data_date_bounds(
        &self,
        msisdn: &str,
    ) -> Result<(Option<Date>, Option<Date>), DashboardError> {
        let conn = self.lock_conn()?;
        let row: Option<(Option<String>, Option<String>)> = conn
            .query_row(
                "SELECT MIN(event_date), MAX(event_date)
                 FROM data_movements
                 WHERE msisdn = ?1",
                params![msisdn],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()
            .db()?;
        match row {
            Some((Some(min_s), Some(max_s))) => {
                Ok((parse_iso_date(&min_s), parse_iso_date(&max_s)))
            }
            _ => Ok((None, None)),
        }
    }

    pub fn query_daily_usage_map(
        &self,
        msisdn: &str,
        start_date: Date,
        end_date: Date,
    ) -> Result<HashMap<Date, DailyUsage>, DashboardError> {
        if end_date < start_date || msisdn.is_empty() {
            return Ok(HashMap::new());
        }
        let start_iso = format_date_iso(start_date);
        let end_iso = format_date_iso(end_date);
        let conn = self.lock_conn()?;
        let mut stmt = conn
            .prepare_cached(
                "SELECT
                    event_date,
                    SUM(volume_bytes) AS total_bytes,
                    COUNT(*) AS block_count,
                    MIN(substr(event_datetime, 12, 5)) AS first_time,
                    MAX(substr(event_datetime, 12, 5)) AS last_time
                 FROM data_movements
                 WHERE msisdn = ?1
                   AND event_date >= ?2
                   AND event_date <= ?3
                 GROUP BY event_date
                 ORDER BY event_date ASC",
            )
            .db()?;

        let rows = stmt
            .query_map(params![msisdn, start_iso, end_iso], |row| {
                let date_str: String = row.get(0)?;
                let total_bytes: Option<i64> = row.get(1)?;
                let block_count: Option<i64> = row.get(2)?;
                let first_time: Option<String> = row.get(3)?;
                let last_time: Option<String> = row.get(4)?;
                Ok((
                    date_str,
                    total_bytes.unwrap_or(0).max(0) as u64,
                    block_count.unwrap_or(0).max(0) as u64,
                    first_time.unwrap_or_default(),
                    last_time.unwrap_or_default(),
                ))
            })
            .db()?;

        let mut by_date = HashMap::new();
        for item in rows {
            let (date_str, total_bytes, block_count, first_event_time, last_event_time) =
                item.db()?;
            if let Some(day) = parse_iso_date(&date_str) {
                by_date.insert(
                    day,
                    DailyUsage {
                        day,
                        total_bytes,
                        block_count,
                        first_event_time,
                        last_event_time,
                    },
                );
            }
        }
        Ok(by_date)
    }

    pub fn build_period_summary(
        &self,
        msisdn: &str,
        start_date: Date,
        end_date: Date,
        limit_gb: f64,
        today: Date,
        last_sync: Option<Date>,
    ) -> Result<PeriodSummary, DashboardError> {
        let by_date = self.query_daily_usage_map(msisdn, start_date, end_date)?;
        Ok(build_period_summary_from_map(
            start_date, end_date, limit_gb, &by_date, today, last_sync,
        ))
    }

    /// Exports the downloaded days of the period; returns how many.
    pub fn export_period_csv(
        &self,
        msisdn: &str,
        start_date: Date,
        end_date: Date,
        last_sync: Option<Date>,
        output_path: &Path,
    ) -> Result<usize, DashboardError> {
        let today = Zoned::now().date();
        let mut summary =
            self.build_period_summary(msisdn, start_date, end_date, 0.0, today, last_sync)?;
        let through = summary.data_through;
        summary.days.retain(|usage| usage.day <= through);
        let csv_content =
            render_period_csv(&summary.days).map_err(|e| DashboardError::Io(e.to_string()))?;
        atomic_write_bytes(output_path, csv_content.as_bytes(), 0o644)
            .map_err(|e| DashboardError::Io(e.to_string()))?;
        Ok(summary.days.len())
    }

    /// Writes a consistent copy of the database to `path`, which must not exist yet.
    pub fn backup_to(&self, path: &Path) -> Result<(), DashboardError> {
        let conn = self.lock_conn()?;
        conn.execute("VACUUM INTO ?1", params![path.to_string_lossy()])
            .db()?;
        fs::set_permissions(path, Permissions::from_mode(0o600))
            .map_err(|e| DashboardError::Io(e.to_string()))
    }

    pub fn clear_all_data(&self) -> Result<(), DashboardError> {
        let mut conn = self.lock_conn()?;
        let tx = conn.transaction().db()?;
        tx.execute("DELETE FROM data_movements", []).db()?;
        tx.execute("DELETE FROM renewals", []).db()?;
        tx.execute("DELETE FROM sim_lines", []).db()?;
        tx.execute("DELETE FROM sync_metadata", []).db()?;
        tx.commit().db()
    }
}
