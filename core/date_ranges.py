"""Calcolo dei cicli mensili di rinnovo e degli intervalli personalizzati."""

from __future__ import annotations

import calendar
from datetime import date, timedelta


def _clamp_day(year: int, month: int, day: int) -> date:
    """Restituisce `date(year, month, day)` limitando il giorno alla fine del mese."""
    last_day = calendar.monthrange(year, month)[1]
    return date(year, month, max(1, min(day, last_day)))


def shift_month(year: int, month: int, delta_months: int) -> tuple[int, int]:
    """Sposta (year, month) di `delta_months` mesi."""
    total = (year * 12 + (month - 1)) + delta_months
    new_year, new_month_zero = divmod(total, 12)
    return new_year, new_month_zero + 1


def billing_cycle_for_date(
    reference: date,
    renewal_day: int,
    cycle_offset: int = 0,
) -> tuple[date, date]:
    """Calcola il ciclo mensile [start, end] centrato su `reference`.

    Esempio: `renewal_day=15` e `reference=2026-11-28`:
    - `cycle_offset=0`  -> (2026-11-15, 2026-12-14)
    - `cycle_offset=-1` -> (2026-10-15, 2026-11-14)

    Esempio: `renewal_day=30` e `reference=2026-11-28`:
    - `cycle_offset=0`  -> (2026-10-30, 2026-11-29)
    - `cycle_offset=-1` -> (2026-09-30, 2026-10-29)
    """
    day = max(1, min(31, int(renewal_day)))
    this_month_anchor = _clamp_day(reference.year, reference.month, day)
    if reference >= this_month_anchor:
        base_year, base_month = reference.year, reference.month
    else:
        base_year, base_month = shift_month(reference.year, reference.month, -1)

    start_year, start_month = shift_month(base_year, base_month, cycle_offset)
    next_year, next_month = shift_month(start_year, start_month, 1)

    start_date = _clamp_day(start_year, start_month, day)
    next_start = _clamp_day(next_year, next_month, day)
    end_date = next_start - timedelta(days=1)
    return start_date, end_date


def last_n_days(reference: date, days: int = 30) -> tuple[date, date]:
    """Intervallo inclusivo degli ultimi `days` giorni fino a `reference`."""
    span = max(1, int(days))
    return reference - timedelta(days=span - 1), reference


def calendar_month_range(reference: date, month_offset: int = 0) -> tuple[date, date]:
    """Intervallo [primo giorno, ultimo giorno] di un mese solare."""
    year, month = shift_month(reference.year, reference.month, month_offset)
    last_day = calendar.monthrange(year, month)[1]
    return date(year, month, 1), date(year, month, last_day)


def parse_user_date(text: str) -> date | None:
    """Interpreta una data digitata dall'utente in formato GG/MM/AAAA o AAAA-MM-GG."""
    cleaned = (text or "").strip()
    if not cleaned:
        return None
    for sep in ("/", "-", "."):
        if sep in cleaned:
            parts = [p.strip() for p in cleaned.split(sep)]
            if len(parts) != 3 or not all(p.isdigit() for p in parts):
                return None
            a, b, c = (int(p) for p in parts)
            try:
                if len(parts[0]) == 4:
                    return date(a, b, c)
                return date(c, b, a)
            except ValueError:
                return None
    return None


def format_date_it(value: date) -> str:
    """Formatta una data come GG/MM/AAAA."""
    return value.strftime("%d/%m/%Y")


_MONTHS_IT = (
    "",
    "Gen",
    "Feb",
    "Mar",
    "Apr",
    "Mag",
    "Giu",
    "Lug",
    "Ago",
    "Set",
    "Ott",
    "Nov",
    "Dic",
)

_WEEKDAYS_IT = ("Lun", "Mar", "Mer", "Gio", "Ven", "Sab", "Dom")


def format_date_short_it(value: date) -> str:
    """Formatta una data come '28 Nov'."""
    return f"{value.day} {_MONTHS_IT[value.month]}"


def format_date_row_it(value: date) -> str:
    """Formatta una data come 'Sab 28 Nov 2026'."""
    return f"{_WEEKDAYS_IT[value.weekday()]} {value.day:02d} {_MONTHS_IT[value.month]} {value.year}"


def format_range_label_it(start_date: date, end_date: date) -> str:
    """Formatta un intervallo come '15 Nov – 14 Dic 2026'."""
    if start_date.year == end_date.year:
        return f"{format_date_short_it(start_date)} – {format_date_short_it(end_date)} {end_date.year}"
    return (
        f"{format_date_short_it(start_date)} {start_date.year} – "
        f"{format_date_short_it(end_date)} {end_date.year}"
    )
