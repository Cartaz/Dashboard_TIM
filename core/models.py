"""Modelli di dominio tipizzati per i consumi dati MyTIM."""

from __future__ import annotations

from dataclasses import dataclass, field
from datetime import date


@dataclass(frozen=True)
class SimLine:
    """Linea mobile TIM rilevata dall'account."""

    msisdn: str
    status: str = "ATTIVO"
    line_type: str = "PP"
    active: bool = True


@dataclass(frozen=True)
class DataMovement:
    """Singolo evento di traffico dati (es. blocco da 192.00 MB) restituito da MyTIM."""

    msisdn: str
    event_datetime: str       # ISO-8601 locale es. "2026-11-28T12:51:01"
    event_date: str           # "YYYY-MM-DD"
    volume_raw: str           # es. "192.01 MB"
    volume_bytes: int
    description: str
    amount: float = 0.0
    occurrence_index: int = 0
    source_profile: str = "PROF16"


@dataclass(frozen=True)
class RenewalEvent:
    """Evento di rinnovo offerta (categoria ATTRINN) usato per rilevare il ciclo."""

    msisdn: str
    event_datetime: str
    event_date: str
    description: str
    amount: float = 0.0


@dataclass(frozen=True)
class DailyUsage:
    """Consumo dati aggregato per una singola giornata."""

    day: date
    total_bytes: int
    block_count: int
    first_event_time: str = ""
    last_event_time: str = ""

    @property
    def total_gb(self) -> float:
        return self.total_bytes / (1024 ** 3)

    @property
    def total_mb(self) -> float:
        return self.total_bytes / (1024 ** 2)


@dataclass(frozen=True)
class PeriodSummary:
    """Riepilogo completo dei consumi nell'intervallo [start_date, end_date]."""

    start_date: date
    end_date: date
    limit_gb: float
    total_bytes: int
    total_blocks: int
    days: tuple[DailyUsage, ...] = field(default_factory=tuple)
    elapsed_days: int = 1
    total_days: int = 30
    remaining_days: int = 0
    peak_day: DailyUsage | None = None

    @property
    def used_gb(self) -> float:
        return self.total_bytes / (1024 ** 3)

    @property
    def remaining_gb(self) -> float:
        return max(0.0, self.limit_gb - self.used_gb)

    @property
    def over_limit_gb(self) -> float:
        return max(0.0, self.used_gb - self.limit_gb)

    @property
    def is_over_limit(self) -> bool:
        return self.used_gb > self.limit_gb

    @property
    def usage_percent(self) -> float:
        if self.limit_gb <= 0:
            return 0.0
        return (self.used_gb / self.limit_gb) * 100.0

    @property
    def avg_daily_gb(self) -> float:
        if self.elapsed_days <= 0:
            return 0.0
        return self.used_gb / self.elapsed_days

    @property
    def daily_allowance_remaining_gb(self) -> float:
        if self.remaining_days <= 0:
            return 0.0
        return self.remaining_gb / self.remaining_days

    @property
    def ideal_daily_budget_gb(self) -> float:
        if self.total_days <= 0:
            return 0.0
        return self.limit_gb / self.total_days

    @property
    def projected_total_gb(self) -> float:
        if self.elapsed_days <= 0:
            return self.used_gb
        return self.avg_daily_gb * self.total_days


@dataclass(frozen=True)
class SyncResult:
    """Esito di una sincronizzazione con MyTIM."""

    msisdn: str
    profiles_synced: tuple[str, ...]
    events_fetched: int
    events_stored: int
    detected_renewal_day: int | None
    last_renewal_desc: str = ""
    synced_at: str = ""
