"""Archiviazione SQLite locale per movimenti dati, rinnovi e metadati MyTIM."""

from __future__ import annotations

import csv
import sqlite3
import threading
from collections.abc import Iterable
from datetime import date, datetime, timedelta
from pathlib import Path

from config.constants import Paths
from core.models import (
    DailyUsage,
    DataMovement,
    PeriodSummary,
    RenewalEvent,
    SimLine,
)

_SCHEMA_SQL = """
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
"""


class UsageStorage:
    """Repository SQLite thread-safe per lo storico dei consumi TIM."""

    def __init__(self, db_path: Path | None = None) -> None:
        self._path = db_path or Paths.database_file()
        self._path.parent.mkdir(parents=True, exist_ok=True)
        self._lock = threading.RLock()
        self._conn = sqlite3.connect(
            str(self._path),
            check_same_thread=False,
            isolation_level=None,
        )
        self._conn.row_factory = sqlite3.Row
        with self._lock:
            self._conn.execute("PRAGMA journal_mode=WAL;")
            self._conn.execute("PRAGMA synchronous=NORMAL;")
            self._conn.executescript(_SCHEMA_SQL)

    @property
    def path(self) -> Path:
        return self._path

    def close(self) -> None:
        with self._lock:
            self._conn.close()

    def upsert_sim_lines(self, lines: Iterable[SimLine]) -> None:
        now_iso = datetime.now().isoformat(timespec="seconds")
        rows = [
            (line.msisdn, line.status, line.line_type, 1 if line.active else 0, now_iso)
            for line in lines
            if line.msisdn
        ]
        if not rows:
            return
        with self._lock:
            self._conn.execute("BEGIN")
            try:
                self._conn.executemany(
                    """
                    INSERT INTO sim_lines (msisdn, status, line_type, active, updated_at)
                    VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT(msisdn) DO UPDATE SET
                        status = excluded.status,
                        line_type = excluded.line_type,
                        active = excluded.active,
                        updated_at = excluded.updated_at
                    """,
                    rows,
                )
                self._conn.execute("COMMIT")
            except Exception:
                self._conn.execute("ROLLBACK")
                raise

    def list_sim_lines(self) -> list[SimLine]:
        with self._lock:
            cursor = self._conn.execute(
                "SELECT msisdn, status, line_type, active FROM sim_lines ORDER BY active DESC, msisdn ASC"
            )
            return [
                SimLine(
                    msisdn=row["msisdn"],
                    status=row["status"],
                    line_type=row["line_type"],
                    active=bool(row["active"]),
                )
                for row in cursor.fetchall()
            ]

    def upsert_movements(self, movements: Iterable[DataMovement]) -> int:
        """Inserisce o aggiorna i movimenti dati e restituisce il numero di righe processate."""
        rows = [
            (
                m.msisdn,
                m.event_datetime,
                m.event_date,
                m.volume_raw,
                int(m.volume_bytes),
                m.description,
                float(m.amount),
                int(m.occurrence_index),
                m.source_profile,
            )
            for m in movements
        ]
        if not rows:
            return 0
        with self._lock:
            self._conn.execute("BEGIN")
            try:
                self._conn.executemany(
                    """
                    INSERT INTO data_movements (
                        msisdn, event_datetime, event_date, volume_raw,
                        volume_bytes, description, amount, occurrence_index, source_profile
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(msisdn, event_datetime, volume_raw, description, occurrence_index)
                    DO UPDATE SET
                        volume_bytes = excluded.volume_bytes,
                        amount = excluded.amount,
                        source_profile = excluded.source_profile
                    """,
                    rows,
                )
                self._conn.execute("COMMIT")
            except Exception:
                self._conn.execute("ROLLBACK")
                raise
        return len(rows)

    def upsert_renewals(self, renewals: Iterable[RenewalEvent]) -> int:
        rows = [
            (r.msisdn, r.event_datetime, r.event_date, r.description, float(r.amount))
            for r in renewals
        ]
        if not rows:
            return 0
        with self._lock:
            self._conn.execute("BEGIN")
            try:
                self._conn.executemany(
                    """
                    INSERT INTO renewals (msisdn, event_datetime, event_date, description, amount)
                    VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT(msisdn, event_datetime, description)
                    DO UPDATE SET amount = excluded.amount
                    """,
                    rows,
                )
                self._conn.execute("COMMIT")
            except Exception:
                self._conn.execute("ROLLBACK")
                raise
        return len(rows)

    def latest_renewal(self, msisdn: str) -> RenewalEvent | None:
        with self._lock:
            row = self._conn.execute(
                """
                SELECT msisdn, event_datetime, event_date, description, amount
                FROM renewals
                WHERE msisdn = ?
                ORDER BY event_datetime DESC
                LIMIT 1
                """,
                (msisdn,),
            ).fetchone()
            if row is None:
                return None
            return RenewalEvent(
                msisdn=row["msisdn"],
                event_datetime=row["event_datetime"],
                event_date=row["event_date"],
                description=row["description"],
                amount=float(row["amount"]),
            )

    def set_metadata(self, key: str, value: str) -> None:
        with self._lock:
            self._conn.execute(
                """
                INSERT INTO sync_metadata (key, value) VALUES (?, ?)
                ON CONFLICT(key) DO UPDATE SET value = excluded.value
                """,
                (key, value),
            )

    def get_metadata(self, key: str, default: str = "") -> str:
        with self._lock:
            row = self._conn.execute(
                "SELECT value FROM sync_metadata WHERE key = ?",
                (key,),
            ).fetchone()
            return str(row["value"]) if row is not None else default

    def count_movements(self, msisdn: str | None = None) -> int:
        with self._lock:
            if msisdn:
                row = self._conn.execute(
                    "SELECT COUNT(*) AS cnt FROM data_movements WHERE msisdn = ?",
                    (msisdn,),
                ).fetchone()
            else:
                row = self._conn.execute("SELECT COUNT(*) AS cnt FROM data_movements").fetchone()
            return int(row["cnt"]) if row else 0

    def data_date_bounds(self, msisdn: str) -> tuple[date | None, date | None]:
        """Restituisce (prima_data, ultima_data) presenti in archivio per la linea."""
        with self._lock:
            row = self._conn.execute(
                """
                SELECT MIN(event_date) AS min_d, MAX(event_date) AS max_d
                FROM data_movements
                WHERE msisdn = ?
                """,
                (msisdn,),
            ).fetchone()
            if row is None or not row["min_d"] or not row["max_d"]:
                return None, None
            return date.fromisoformat(row["min_d"]), date.fromisoformat(row["max_d"])

    def query_daily_usage(
        self,
        msisdn: str,
        start_date: date,
        end_date: date,
        *,
        include_zero_days: bool = True,
    ) -> list[DailyUsage]:
        """Aggrega i blocchi dati per giorno nell'intervallo inclusivo [start_date, end_date]."""
        if end_date < start_date:
            return []
        with self._lock:
            rows = self._conn.execute(
                """
                SELECT
                    event_date,
                    SUM(volume_bytes) AS total_bytes,
                    COUNT(*) AS block_count,
                    MIN(substr(event_datetime, 12, 5)) AS first_time,
                    MAX(substr(event_datetime, 12, 5)) AS last_time
                FROM data_movements
                WHERE msisdn = ?
                  AND event_date >= ?
                  AND event_date <= ?
                GROUP BY event_date
                ORDER BY event_date ASC
                """,
                (msisdn, start_date.isoformat(), end_date.isoformat()),
            ).fetchall()

        by_date: dict[date, DailyUsage] = {}
        for row in rows:
            day = date.fromisoformat(row["event_date"])
            by_date[day] = DailyUsage(
                day=day,
                total_bytes=int(row["total_bytes"] or 0),
                block_count=int(row["block_count"] or 0),
                first_event_time=str(row["first_time"] or ""),
                last_event_time=str(row["last_time"] or ""),
            )

        if not include_zero_days:
            return [by_date[d] for d in sorted(by_date)]

        result: list[DailyUsage] = []
        cursor = start_date
        while cursor <= end_date:
            result.append(
                by_date.get(cursor, DailyUsage(day=cursor, total_bytes=0, block_count=0))
            )
            cursor += timedelta(days=1)
        return result

    def build_period_summary(
        self,
        msisdn: str,
        start_date: date,
        end_date: date,
        limit_gb: float,
        *,
        today: date | None = None,
    ) -> PeriodSummary:
        """Costruisce il riepilogo completo (KPI + giorni) per il periodo richiesto."""
        ref_today = today or date.today()
        daily = self.query_daily_usage(msisdn, start_date, end_date, include_zero_days=True)
        total_bytes = sum(item.total_bytes for item in daily)
        total_blocks = sum(item.block_count for item in daily)
        total_days = max(1, (end_date - start_date).days + 1)

        if ref_today < start_date:
            elapsed_days = 0
            remaining_days = total_days
        elif ref_today > end_date:
            elapsed_days = total_days
            remaining_days = 0
        else:
            elapsed_days = (ref_today - start_date).days + 1
            remaining_days = (end_date - ref_today).days

        non_zero_days = [d for d in daily if d.total_bytes > 0]
        peak_day = max(non_zero_days, key=lambda d: d.total_bytes) if non_zero_days else None

        return PeriodSummary(
            start_date=start_date,
            end_date=end_date,
            limit_gb=limit_gb,
            total_bytes=total_bytes,
            total_blocks=total_blocks,
            days=tuple(daily),
            elapsed_days=elapsed_days,
            total_days=total_days,
            remaining_days=remaining_days,
            peak_day=peak_day,
        )

    def export_period_csv(
        self,
        msisdn: str,
        start_date: date,
        end_date: date,
        output_path: Path,
    ) -> int:
        """Esporta il riepilogo giornaliero in CSV e restituisce le righe scritte."""
        daily = self.query_daily_usage(msisdn, start_date, end_date, include_zero_days=True)
        output_path.parent.mkdir(parents=True, exist_ok=True)
        with output_path.open("w", encoding="utf-8", newline="") as handle:
            writer = csv.writer(handle)
            writer.writerow(["data", "consumo_gb", "consumo_mb", "byte", "blocchi_tim", "prima_ora", "ultima_ora"])
            for item in daily:
                writer.writerow(
                    [
                        item.day.isoformat(),
                        f"{item.total_gb:.4f}",
                        f"{item.total_mb:.2f}",
                        item.total_bytes,
                        item.block_count,
                        item.first_event_time,
                        item.last_event_time,
                    ]
                )
        return len(daily)

    def clear_all_data(self) -> None:
        with self._lock:
            self._conn.execute("BEGIN")
            try:
                self._conn.execute("DELETE FROM data_movements")
                self._conn.execute("DELETE FROM renewals")
                self._conn.execute("DELETE FROM sim_lines")
                self._conn.execute("DELETE FROM sync_metadata")
                self._conn.execute("COMMIT")
            except Exception:
                self._conn.execute("ROLLBACK")
                raise
