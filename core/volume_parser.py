"""Parser e formattazione dei volumi dati restituiti da MyTIM."""

from __future__ import annotations

import re

from config.constants import TimDefaults

_VOLUME_RE = re.compile(r"^\s*([0-9]+(?:[.,][0-9]+)?)\s*([a-zA-Z]+)\s*$")

_UNIT_MULTIPLIERS: dict[str, int] = {
    "B": 1,
    "BYTE": 1,
    "BYTES": 1,
    "KB": TimDefaults.BYTES_PER_KB,
    "KIB": TimDefaults.BYTES_PER_KB,
    "MB": TimDefaults.BYTES_PER_MB,
    "MIB": TimDefaults.BYTES_PER_MB,
    "GB": TimDefaults.BYTES_PER_GB,
    "GIB": TimDefaults.BYTES_PER_GB,
    "TB": TimDefaults.BYTES_PER_GB * 1024,
    "TIB": TimDefaults.BYTES_PER_GB * 1024,
}


def parse_volume_to_bytes(raw: str | None) -> int:
    """Converte una stringa volume MyTIM (es. '192.01 MB', '536.78 KB', '260 B') in byte."""
    if not raw:
        return 0
    match = _VOLUME_RE.match(str(raw))
    if not match:
        return 0
    value_str, unit_str = match.group(1), match.group(2).upper()
    multiplier = _UNIT_MULTIPLIERS.get(unit_str)
    if multiplier is None:
        return 0
    value = float(value_str.replace(",", "."))
    if value < 0:
        return 0
    return round(value * multiplier)


def format_bytes_human(num_bytes: int) -> str:
    """Formatta un conteggio in byte in formato leggibile (GB/MB/KB/B)."""
    if num_bytes <= 0:
        return "0,00 GB"
    if num_bytes >= TimDefaults.BYTES_PER_GB:
        return f"{num_bytes / TimDefaults.BYTES_PER_GB:.2f} GB".replace(".", ",")
    if num_bytes >= TimDefaults.BYTES_PER_MB:
        return f"{num_bytes / TimDefaults.BYTES_PER_MB:.1f} MB".replace(".", ",")
    if num_bytes >= TimDefaults.BYTES_PER_KB:
        return f"{num_bytes / TimDefaults.BYTES_PER_KB:.0f} KB"
    return f"{num_bytes} B"


def format_gb(value_gb: float, decimals: int = 2) -> str:
    """Formatta un valore in GB con virgola decimale italiana."""
    return f"{value_gb:.{decimals}f} GB".replace(".", ",")
