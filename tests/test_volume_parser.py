"""Test per il parser dei volumi dati restituiti da MyTIM."""

from __future__ import annotations

from core.volume_parser import format_bytes_human, format_gb, parse_volume_to_bytes


def test_parse_units() -> None:
    assert parse_volume_to_bytes("260 B") == 260
    assert parse_volume_to_bytes("1 KB") == 1024
    assert parse_volume_to_bytes("192.00 MB") == 192 * 1024 * 1024
    assert parse_volume_to_bytes("192,01 MB") == round(192.01 * 1024 * 1024)
    assert parse_volume_to_bytes("1.50 GB") == round(1.5 * 1024 ** 3)
    assert parse_volume_to_bytes("") == 0
    assert parse_volume_to_bytes(None) == 0
    assert parse_volume_to_bytes("invalid") == 0


def test_format_helpers() -> None:
    assert format_bytes_human(0) == "0,00 GB"
    assert format_bytes_human(512) == "512 B"
    assert format_bytes_human(2048) == "2 KB"
    assert format_bytes_human(192 * 1024 * 1024) == "192,0 MB"
    assert format_bytes_human(round(12.34 * 1024 ** 3)) == "12,34 GB"
    assert format_gb(237.74) == "237,74 GB"
