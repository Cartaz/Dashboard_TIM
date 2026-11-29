//! SQLite local storage for MyTIM data movements, renewals, SIM lines, and sync metadata.
//! 100% schema- and behavior-compatible with Python `core/storage.py`.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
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

#[derive(Clone)]
pub struct UsageStorage {
    path: PathBuf,
    conn: Arc<Mutex<Connection>>,
}

impl UsageStorage {
    pub fn open(db_path: impl Into<PathBuf>) -> Result<Self, DashboardError> {
        let path = db_path.into();
        if let Some(parent) = path.parent().filter(|p| !p.as_os_str().is_empty()) {
            std::fs::create_dir_all(parent).map_err(|e| DashboardError::Io(e.to_string()))?;
        }
        let conn = Connection::open(&path).map_err(|e| DashboardError::Storage(e.to_string()))?;
        conn.execute_batch("PRAGMA journal_mode=WAL; PRAGMA synchronous=NORMAL;")
            .map_err(|e| DashboardError::Storage(e.to_string()))?;
        conn.execute_batch(SCHEMA_SQL)
            .map_err(|e| DashboardError::Storage(e.to_string()))?;
        Ok(Self {
            path,
            conn: Arc::new(Mutex::new(conn)),
        })
    }

    pub fn path(&self) -> &Path {
        &self.path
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
        let tx = conn
            .transaction()
            .map_err(|e| DashboardError::Storage(e.to_string()))?;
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
                .map_err(|e| DashboardError::Storage(e.to_string()))?;
            for line in valid {
                stmt.execute(params![
                    line.msisdn,
                    line.status,
                    line.line_type,
                    if line.active { 1i64 } else { 0i64 },
                    now_iso
                ])
                .map_err(|e| DashboardError::Storage(e.to_string()))?;
            }
        }
        tx.commit()
            .map_err(|e| DashboardError::Storage(e.to_string()))
    }

    pub fn list_sim_lines(&self) -> Result<Vec<SimLine>, DashboardError> {
        let conn = self.lock_conn()?;
        let mut stmt = conn
            .prepare_cached(
                "SELECT msisdn, status, line_type, active
                 FROM sim_lines
                 ORDER BY active DESC, msisdn ASC",
            )
            .map_err(|e| DashboardError::Storage(e.to_string()))?;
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
            .map_err(|e| DashboardError::Storage(e.to_string()))?;
        let mut out = Vec::new();
        for item in rows {
            out.push(item.map_err(|e| DashboardError::Storage(e.to_string()))?);
        }
        Ok(out)
    }

    pub fn upsert_movements(&self, movements: &[DataMovement]) -> Result<usize, DashboardError> {
        if movements.is_empty() {
            return Ok(0);
        }
        let mut conn = self.lock_conn()?;
        let tx = conn
            .transaction()
            .map_err(|e| DashboardError::Storage(e.to_string()))?;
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
                .map_err(|e| DashboardError::Storage(e.to_string()))?;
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
                .map_err(|e| DashboardError::Storage(e.to_string()))?;
            }
        }
        tx.commit()
            .map_err(|e| DashboardError::Storage(e.to_string()))?;
        Ok(movements.len())
    }

    pub fn upsert_renewals(&self, renewals: &[RenewalEvent]) -> Result<usize, DashboardError> {
        if renewals.is_empty() {
            return Ok(0);
        }
        let mut conn = self.lock_conn()?;
        let tx = conn
            .transaction()
            .map_err(|e| DashboardError::Storage(e.to_string()))?;
        {
            let mut stmt = tx
                .prepare_cached(
                    "INSERT INTO renewals (msisdn, event_datetime, event_date, description, amount)
                     VALUES (?1, ?2, ?3, ?4, ?5)
                     ON CONFLICT(msisdn, event_datetime, description)
                     DO UPDATE SET amount = excluded.amount",
                )
                .map_err(|e| DashboardError::Storage(e.to_string()))?;
            for r in renewals {
                stmt.execute(params![
                    r.msisdn,
                    r.event_datetime,
                    r.event_date,
                    r.description,
                    r.amount
                ])
                .map_err(|e| DashboardError::Storage(e.to_string()))?;
            }
        }
        tx.commit()
            .map_err(|e| DashboardError::Storage(e.to_string()))?;
        Ok(renewals.len())
    }

    pub fn latest_renewal(&self, msisdn: &str) -> Result<Option<RenewalEvent>, DashboardError> {
        let conn = self.lock_conn()?;
        let mut stmt = conn
            .prepare_cached(
                "SELECT msisdn, event_datetime, event_date, description, amount
                 FROM renewals
                 WHERE msisdn = ?1
                 ORDER BY event_datetime DESC
                 LIMIT 1",
            )
            .map_err(|e| DashboardError::Storage(e.to_string()))?;
        stmt.query_row(params![msisdn], |row| {
            Ok(RenewalEvent {
                msisdn: row.get(0)?,
                event_datetime: row.get(1)?,
                event_date: row.get(2)?,
                description: row.get(3)?,
                amount: row.get(4)?,
            })
        })
        .optional()
        .map_err(|e| DashboardError::Storage(e.to_string()))
    }

    pub fn set_metadata(&self, key: &str, value: &str) -> Result<(), DashboardError> {
        let conn = self.lock_conn()?;
        conn.execute(
            "INSERT INTO sync_metadata (key, value) VALUES (?1, ?2)
             ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            params![key, value],
        )
        .map_err(|e| DashboardError::Storage(e.to_string()))?;
        Ok(())
    }

    pub fn get_metadata(&self, key: &str, default: &str) -> Result<String, DashboardError> {
        let conn = self.lock_conn()?;
        let val: Option<String> = conn
            .query_row(
                "SELECT value FROM sync_metadata WHERE key = ?1",
                params![key],
                |row| row.get(0),
            )
            .optional()
            .map_err(|e| DashboardError::Storage(e.to_string()))?;
        Ok(val.unwrap_or_else(|| default.to_string()))
    }

    pub fn count_movements(&self, msisdn: Option<&str>) -> Result<u64, DashboardError> {
        let conn = self.lock_conn()?;
        let count: i64 = match msisdn {
            Some(m) if !m.is_empty() => conn
                .query_row(
                    "SELECT COUNT(*) FROM data_movements WHERE msisdn = ?1",
                    params![m],
                    |row| row.get(0),
                )
                .map_err(|e| DashboardError::Storage(e.to_string()))?,
            _ => conn
                .query_row("SELECT COUNT(*) FROM data_movements", [], |row| row.get(0))
                .map_err(|e| DashboardError::Storage(e.to_string()))?,
        };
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
            .map_err(|e| DashboardError::Storage(e.to_string()))?;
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
            .map_err(|e| DashboardError::Storage(e.to_string()))?;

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
            .map_err(|e| DashboardError::Storage(e.to_string()))?;

        let mut by_date = HashMap::new();
        for item in rows {
            let (date_str, total_bytes, block_count, first_event_time, last_event_time) =
                item.map_err(|e| DashboardError::Storage(e.to_string()))?;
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
    ) -> Result<PeriodSummary, DashboardError> {
        let by_date = self.query_daily_usage_map(msisdn, start_date, end_date)?;
        Ok(build_period_summary_from_map(
            start_date, end_date, limit_gb, &by_date, today,
        ))
    }

    pub fn export_period_csv(
        &self,
        msisdn: &str,
        start_date: Date,
        end_date: Date,
        output_path: &Path,
    ) -> Result<usize, DashboardError> {
        let today = Zoned::now().date();
        let summary = self.build_period_summary(msisdn, start_date, end_date, 0.0, today)?;
        let csv_content =
            render_period_csv(&summary.days).map_err(|e| DashboardError::Io(e.to_string()))?;
        atomic_write_bytes(output_path, csv_content.as_bytes(), 0o644)
            .map_err(|e| DashboardError::Io(e.to_string()))?;
        Ok(summary.days.len())
    }

    pub fn clear_all_data(&self) -> Result<(), DashboardError> {
        let mut conn = self.lock_conn()?;
        let tx = conn
            .transaction()
            .map_err(|e| DashboardError::Storage(e.to_string()))?;
        tx.execute("DELETE FROM data_movements", [])
            .map_err(|e| DashboardError::Storage(e.to_string()))?;
        tx.execute("DELETE FROM renewals", [])
            .map_err(|e| DashboardError::Storage(e.to_string()))?;
        tx.execute("DELETE FROM sim_lines", [])
            .map_err(|e| DashboardError::Storage(e.to_string()))?;
        tx.execute("DELETE FROM sync_metadata", [])
            .map_err(|e| DashboardError::Storage(e.to_string()))?;
        tx.commit()
            .map_err(|e| DashboardError::Storage(e.to_string()))
    }

    pub fn load_raw_movements_for_bench(
        &self,
    ) -> Result<Vec<(String, String, String, f64)>, DashboardError> {
        let conn = self.lock_conn()?;
        let mut stmt = conn
            .prepare("SELECT event_datetime, volume_raw, description, amount FROM data_movements")
            .map_err(|e| DashboardError::Storage(e.to_string()))?;
        let rows = stmt
            .query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)))
            .map_err(|e| DashboardError::Storage(e.to_string()))?;
        let mut out = Vec::new();
        for item in rows {
            out.push(item.map_err(|e| DashboardError::Storage(e.to_string()))?);
        }
        Ok(out)
    }
}
