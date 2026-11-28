"""Test per il calcolo dei cicli mensili di rinnovo e il parsing date utente."""

from __future__ import annotations

from datetime import date

from core.date_ranges import (
    billing_cycle_for_date,
    calendar_month_range,
    last_n_days,
    parse_user_date,
)


def test_billing_cycle_mid_month_example() -> None:
    # Caso citato dall'utente: rinnovo il 15 -> 15 Nov - 14 Dic
    start, end = billing_cycle_for_date(date(2026, 11, 28), renewal_day=15, cycle_offset=0)
    assert start == date(2026, 11, 15)
    assert end == date(2026, 12, 14)

    prev_start, prev_end = billing_cycle_for_date(date(2026, 11, 28), renewal_day=15, cycle_offset=-1)
    assert prev_start == date(2026, 10, 15)
    assert prev_end == date(2026, 11, 14)


def test_billing_cycle_renewal_day_30_and_february_clamping() -> None:
    # Rinnovo il 30, data di riferimento 28 Nov -> 30 Ott - 29 Nov
    start, end = billing_cycle_for_date(date(2026, 11, 28), renewal_day=30, cycle_offset=0)
    assert start == date(2026, 10, 30)
    assert end == date(2026, 11, 29)

    # Passaggio su febbraio non bisestile (2026 -> 28 giorni)
    feb_start, feb_end = billing_cycle_for_date(date(2026, 2, 10), renewal_day=30, cycle_offset=0)
    assert feb_start == date(2026, 1, 30)
    assert feb_end == date(2026, 2, 27)


def test_last_n_days_and_calendar_month() -> None:
    start, end = last_n_days(date(2026, 11, 28), 30)
    assert start == date(2026, 10, 30)
    assert end == date(2026, 11, 28)

    m_start, m_end = calendar_month_range(date(2026, 11, 28), -1)
    assert m_start == date(2026, 10, 1)
    assert m_end == date(2026, 10, 31)


def test_parse_user_date() -> None:
    assert parse_user_date("15/11/2026") == date(2026, 11, 15)
    assert parse_user_date("2026-12-14") == date(2026, 12, 14)
    assert parse_user_date("14.12.2026") == date(2026, 12, 14)
    assert parse_user_date("31/02/2026") is None
    assert parse_user_date("non-una-data") is None
