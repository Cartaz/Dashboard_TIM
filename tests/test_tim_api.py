"""Test per il client HTTP MyTIM e il parsing dei payload JSON reali."""

from __future__ import annotations

from typing import Any

import pytest

from core.exceptions import TimAuthError
from core.tim_api import TimApiClient, parse_data_movements_payload


class _FakeResponse:
    def __init__(self, status_code: int, payload: Any) -> None:
        self.status_code = status_code
        self._payload = payload

    def json(self) -> Any:
        return self._payload


class _FakeSession:
    def __init__(self, responses: list[_FakeResponse]) -> None:
        self._responses = list(responses)
        self.calls: list[tuple[str, dict[str, str], dict[str, Any] | None]] = []

    def get(self, url: str, headers: dict[str, str], params: dict[str, Any] | None = None, timeout: int = 30):
        self.calls.append((url, headers, params))
        return self._responses.pop(0)


def test_parse_duplicate_second_events() -> None:
    raw = [
        {"dateTime": "2026-11-28T10:00:00", "volume": "192.00 MB", "desc": "Traff. dati a vol.", "amount": 0},
        {"dateTime": "2026-11-28T10:00:00", "volume": "192.00 MB", "desc": "Traff. dati a vol.", "amount": 0},
    ]
    parsed = parse_data_movements_payload("3330000000", raw)
    assert len(parsed) == 2
    assert parsed[0].occurrence_index == 0
    assert parsed[1].occurrence_index == 1


def test_tim_client_fetches_lines_and_paginated_dati() -> None:
    session = _FakeSession([
        _FakeResponse(200, {
            "status": "OK",
            "sim": [{"fullMsisdn": "3330000000", "stato": "ATTIVO", "type": "PP", "active": True}],
        }),
        _FakeResponse(200, {
            "status": "OK",
            "finalCR": 16.94,
            "movements": [{"reqCategory": "DATI", "numOfEvents": 2, "totalUsage": "384.00 MB"}],
        }),
        _FakeResponse(200, {
            "status": "OK",
            "pageNumber": 1,
            "totalPages": 2,
            "lastEventId": "evt1",
            "lastEventCdrKey": "cdr1",
            "movements": [{
                "reqCategory": "DATI",
                "movementsDetails": [
                    {"dateTime": "2026-11-28T10:00:00", "volume": "192.00 MB", "desc": "Traff. dati a vol.", "amount": 0},
                ],
            }],
        }),
        _FakeResponse(200, {
            "status": "OK",
            "pageNumber": 2,
            "totalPages": 2,
            "movements": [{
                "reqCategory": "DATI",
                "movementsDetails": [
                    {"dateTime": "2026-11-28T10:25:00", "volume": "192.00 MB", "desc": "Traff. dati a vol.", "amount": 0},
                ],
            }],
        }),
    ])
    client = TimApiClient("test-token", session=session)  # type: ignore[arg-type]
    lines = client.get_sim_lines()
    assert len(lines) == 1
    assert lines[0].msisdn == "3330000000"

    movements = client.get_data_movements("3330000000", prof="PROF16")
    assert len(movements) == 2
    assert session.calls[0][1]["Authorization"] == "Bearer test-token"
    assert session.calls[0][1]["Channel"] == "MYTIMWEB"
    assert session.calls[3][2]["next"] == "Y"
    assert session.calls[3][2]["pageNumber"] == "2"


def test_tim_client_does_not_duplicate_prefix() -> None:
    session = _FakeSession([
        _FakeResponse(200, {
            "status": "OK",
            "sim": [{"prefix": "333", "msisdn": "3330000000", "stato": "ATTIVO", "type": "PP"}],
        }),
    ])
    client = TimApiClient("test-token", session=session)  # type: ignore[arg-type]
    lines = client.get_sim_lines()
    assert len(lines) == 1
    assert lines[0].msisdn == "3330000000"


def test_tim_client_raises_auth_error_on_401() -> None:
    session = _FakeSession([_FakeResponse(401, {"error": "unauthorized"})])
    client = TimApiClient("expired", session=session)  # type: ignore[arg-type]
    with pytest.raises(TimAuthError):
        client.get_sim_lines()
