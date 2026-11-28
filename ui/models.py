"""Modelli Qt tipizzati per esporre i consumi giornalieri a QML."""

from __future__ import annotations

from dataclasses import dataclass

from PySide6.QtCore import QAbstractListModel, QModelIndex, QObject, Qt

from core.date_ranges import format_date_row_it, format_date_short_it
from core.models import DailyUsage
from core.volume_parser import format_bytes_human


@dataclass(frozen=True)
class DailyRowItem:
    iso_date: str
    date_label: str
    short_label: str
    day_number: str
    gb_value: float
    formatted_volume: str
    block_count: int
    blocks_label: str
    time_span: str
    ratio: float
    is_today: bool
    is_peak: bool
    over_budget: bool


_EMPTY_INDEX = QModelIndex()


class DailyUsageListModel(QAbstractListModel):
    """Modello QAbstractListModel per la tabella dei consumi giornalieri."""

    IsoDateRole = Qt.ItemDataRole.UserRole + 1
    DateLabelRole = Qt.ItemDataRole.UserRole + 2
    ShortLabelRole = Qt.ItemDataRole.UserRole + 3
    DayNumberRole = Qt.ItemDataRole.UserRole + 4
    GbValueRole = Qt.ItemDataRole.UserRole + 5
    FormattedVolumeRole = Qt.ItemDataRole.UserRole + 6
    BlockCountRole = Qt.ItemDataRole.UserRole + 7
    BlocksLabelRole = Qt.ItemDataRole.UserRole + 8
    TimeSpanRole = Qt.ItemDataRole.UserRole + 9
    RatioRole = Qt.ItemDataRole.UserRole + 10
    IsTodayRole = Qt.ItemDataRole.UserRole + 11
    IsPeakRole = Qt.ItemDataRole.UserRole + 12
    OverBudgetRole = Qt.ItemDataRole.UserRole + 13

    def __init__(self, parent: QObject | None = None) -> None:
        super().__init__(parent)
        self._rows: list[DailyRowItem] = []

    def rowCount(self, parent: QModelIndex = _EMPTY_INDEX) -> int:
        if parent.isValid():
            return 0
        return len(self._rows)

    def roleNames(self) -> dict[int, bytes]:
        return {
            self.IsoDateRole: b"isoDate",
            self.DateLabelRole: b"dateLabel",
            self.ShortLabelRole: b"shortLabel",
            self.DayNumberRole: b"dayNumber",
            self.GbValueRole: b"gbValue",
            self.FormattedVolumeRole: b"formattedVolume",
            self.BlockCountRole: b"blockCount",
            self.BlocksLabelRole: b"blocksLabel",
            self.TimeSpanRole: b"timeSpan",
            self.RatioRole: b"ratio",
            self.IsTodayRole: b"isToday",
            self.IsPeakRole: b"isPeak",
            self.OverBudgetRole: b"overBudget",
        }

    def data(self, index: QModelIndex, role: int = Qt.ItemDataRole.DisplayRole):
        if not index.isValid() or not (0 <= index.row() < len(self._rows)):
            return None
        row = self._rows[index.row()]
        mapping = {
            self.IsoDateRole: row.iso_date,
            self.DateLabelRole: row.date_label,
            self.ShortLabelRole: row.short_label,
            self.DayNumberRole: row.day_number,
            self.GbValueRole: row.gb_value,
            self.FormattedVolumeRole: row.formatted_volume,
            self.BlockCountRole: row.block_count,
            self.BlocksLabelRole: row.blocks_label,
            self.TimeSpanRole: row.time_span,
            self.RatioRole: row.ratio,
            self.IsTodayRole: row.is_today,
            self.IsPeakRole: row.is_peak,
            self.OverBudgetRole: row.over_budget,
        }
        return mapping.get(role)

    def set_items(self, items: list[DailyRowItem]) -> None:
        self.beginResetModel()
        self._rows = list(items)
        self.endResetModel()

    def index_of_date(self, iso_date: str) -> int:
        for idx, row in enumerate(self._rows):
            if row.iso_date == iso_date:
                return idx
        return -1


def build_daily_row_items(
    days: tuple[DailyUsage, ...],
    *,
    today_iso: str,
    peak_iso: str,
    daily_budget_gb: float,
    sort_mode: str = "date_desc",
    hide_zero_days: bool = False,
) -> list[DailyRowItem]:
    """Trasforma i consumi giornalieri in righe pronte per la lista QML."""
    filtered = [d for d in days if not hide_zero_days or d.total_bytes > 0]
    max_gb = max((d.total_gb for d in days), default=0.0)
    scale_max = max(max_gb, daily_budget_gb, 1.0)

    if sort_mode == "date_asc":
        ordered = sorted(filtered, key=lambda d: d.day)
    elif sort_mode == "usage_desc":
        ordered = sorted(filtered, key=lambda d: (d.total_bytes, d.day), reverse=True)
    else:
        ordered = sorted(filtered, key=lambda d: d.day, reverse=True)

    rows: list[DailyRowItem] = []
    for item in ordered:
        iso = item.day.isoformat()
        span = ""
        if item.first_event_time and item.last_event_time:
            span = (
                item.first_event_time
                if item.first_event_time == item.last_event_time
                else f"{item.first_event_time} – {item.last_event_time}"
            )
        if item.block_count == 0:
            blocks_label = "In arrivo" if iso > today_iso else "Nessun traffico"
        elif item.block_count == 1:
            blocks_label = "1 blocco"
        else:
            blocks_label = f"{item.block_count} blocchi"
        rows.append(
            DailyRowItem(
                iso_date=iso,
                date_label=format_date_row_it(item.day),
                short_label=format_date_short_it(item.day),
                day_number=f"{item.day.day:02d}",
                gb_value=round(item.total_gb, 3),
                formatted_volume=format_bytes_human(item.total_bytes),
                block_count=item.block_count,
                blocks_label=blocks_label,
                time_span=span,
                ratio=min(1.0, item.total_gb / scale_max) if item.total_gb > 0 else 0.0,
                is_today=(iso == today_iso),
                is_peak=(iso == peak_iso and item.total_bytes > 0),
                over_budget=(daily_budget_gb > 0 and item.total_gb > daily_budget_gb),
            )
        )
    return rows
