"""Test per lo storage SQLite, deduplicazione e aggregazione giornaliera."""

from __future__ import annotations

from datetime import date
from pathlib import Path

from core.models import DataMovement, RenewalEvent, SimLine
from core.storage import UsageStorage


def test_deduplication_and_daily_aggregation(tmp_path: Path) -> None:
    storage = UsageStorage(tmp_path / "usage.db")
    try:
        storage.upsert_sim_lines([SimLine(msisdn="3330000000")])
        block_192 = 192 * 1024 * 1024
        batch = [
            DataMovement("3330000000", "2026-11-15T08:00:00", "2026-11-15", "192.00 MB", block_192, "Traff. dati a vol.", 0.0, 0, "PROF16"),
            DataMovement("3330000000", "2026-11-15T08:20:00", "2026-11-15", "192.00 MB", block_192, "Traff. dati a vol.", 0.0, 0, "PROF16"),
            DataMovement("3330000000", "2026-11-16T10:00:00", "2026-11-16", "1.00 GB", 1024 ** 3, "Traff. dati a vol.", 0.0, 0, "PROF16"),
        ]
        storage.upsert_movements(batch)
        # Re-inserimento sovrapposto (es. PROF16 + PROF17): nessun doppio conteggio
        storage.upsert_movements(batch)
        assert storage.count_movements("3330000000") == 3

        summary = storage.build_period_summary(
            "3330000000",
            date(2026, 11, 15),
            date(2026, 11, 17),
            limit_gb=600.0,
            today=date(2026, 11, 16),
        )
        assert summary.total_days == 3
        assert summary.elapsed_days == 2
        assert summary.remaining_days == 1
        assert summary.total_blocks == 3
        assert len(summary.days) == 3
        assert summary.days[0].total_bytes == 2 * block_192
        assert summary.days[1].total_bytes == 1024 ** 3
        assert summary.days[2].total_bytes == 0
        assert summary.peak_day is not None
        assert summary.peak_day.day == date(2026, 11, 16)
        assert summary.remaining_gb < 600.0

        csv_path = tmp_path / "export.csv"
        written = storage.export_period_csv("3330000000", date(2026, 11, 15), date(2026, 11, 17), csv_path)
        assert written == 3
        assert csv_path.is_file()
        assert "2026-11-15" in csv_path.read_text(encoding="utf-8")

        storage.upsert_renewals([
            RenewalEvent("3330000000", "2026-10-30T00:00:08", "2026-10-30", "Rinnovo offerta TIM", -11.98)
        ])
        latest = storage.latest_renewal("3330000000")
        assert latest is not None
        assert latest.event_date == "2026-10-30"
    finally:
        storage.close()
