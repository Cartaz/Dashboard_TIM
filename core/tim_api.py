"""Client HTTP puro per le API MyTIM (consistenze, movimenti aggregati, dati e rinnovi)."""

from __future__ import annotations

import logging
import uuid
from collections import Counter
from datetime import datetime
from typing import Any

import requests

from config.constants import TimDefaults
from core.exceptions import TimApiError, TimAuthError
from core.models import DataMovement, RenewalEvent, SimLine
from core.volume_parser import parse_volume_to_bytes

logger = logging.getLogger(__name__)


def _hex24() -> str:
    return uuid.uuid4().hex[:24]


class TimApiClient:
    """Interroga `api.tim.it` con gli stessi header generati da MyTIM Web."""

    def __init__(
        self,
        auth_token: str,
        *,
        session: requests.Session | None = None,
        timeout: int = TimDefaults.REQUEST_TIMEOUT_SECONDS,
    ) -> None:
        self._auth_token = auth_token.strip()
        self._session = session or requests.Session()
        self._timeout = timeout
        self._session_id = _hex24()
        self._business_id = _hex24()

    def _build_headers(self, url: str) -> dict[str, str]:
        now = datetime.now()
        headers = {
            "Accept": "application/json",
            "Authorization": f"Bearer {self._auth_token}",
            "Channel": "MYTIMWEB",
            "SourceSystem": "WEB",
            "SessionID": self._session_id,
            "BusinessID": self._business_id,
            "TransactionID": _hex24().upper(),
            "MessageID": _hex24(),
            "InteractionDate-Date": now.strftime("%Y-%m-%d"),
            "InteractionDate-Time": now.strftime("%H:%M:%S.") + f"{now.microsecond // 1000:03d}",
            "Origin": TimDefaults.MYTIM_ORIGIN,
            "Referer": f"{TimDefaults.MYTIM_ORIGIN}/",
            "User-Agent": TimDefaults.USER_AGENT,
        }
        if "movements" in url or "api/linea" in url:
            headers["DeviceType"] = "ANDROID"
            headers["ClientVersion"] = "1"
        return headers

    def _get_json(self, path: str, params: dict[str, Any] | None = None) -> dict[str, Any]:
        url = f"{TimDefaults.API_BASE_URL}{path}"
        headers = self._build_headers(url)
        try:
            response = self._session.get(
                url,
                headers=headers,
                params=params,
                timeout=self._timeout,
            )
        except requests.RequestException as exc:
            raise TimApiError(f"Errore di rete verso TIM: {exc}") from exc

        if response.status_code in (401, 403):
            raise TimAuthError("Sessione MyTIM scaduta o non autorizzata.")
        if response.status_code >= 400:
            raise TimApiError(f"Risposta HTTP {response.status_code} da MyTIM ({path}).")

        try:
            payload = response.json()
        except ValueError as exc:
            raise TimApiError("Risposta MyTIM non in formato JSON valido.") from exc

        if not isinstance(payload, dict):
            raise TimApiError("Struttura risposta MyTIM non riconosciuta.")
        return payload

    def get_sim_lines(self) -> list[SimLine]:
        """Recupera l'elenco delle linee mobili associate all'account MyTIM."""
        payload = self._get_json("/api/v6/consistenze")
        if payload.get("status") not in (None, "OK"):
            raise TimApiError(f"Stato inatteso da consistenze: {payload.get('status')}")

        raw_sims = payload.get("sim") or []
        lines: list[SimLine] = []
        for entry in raw_sims:
            if not isinstance(entry, dict):
                continue
            msisdn = str(entry.get("fullMsisdn") or "").strip()
            if not msisdn:
                prefix = str(entry.get("prefix") or "").strip()
                num = str(entry.get("msisdn") or "").strip()
                if num and prefix and not num.startswith(prefix):
                    msisdn = f"{prefix}{num}"
                else:
                    msisdn = num or prefix
            msisdn = msisdn.strip()
            if not msisdn:
                continue
            lines.append(
                SimLine(
                    msisdn=msisdn,
                    status=str(entry.get("stato") or "ATTIVO"),
                    line_type=str(entry.get("type") or "PP"),
                    active=bool(entry.get("active", True)),
                )
            )
        return lines

    def get_aggregate_summary(self, msisdn: str, prof: str = "PROF16") -> dict[str, Any]:
        """Recupera il riepilogo aggregato (`AGGR`) per un profilo temporale."""
        params = {
            "prof": prof,
            "order": "1",
            "boundaryCR": "null",
            "pageWidth": "5",
            "commonAggrInfo": "Y",
            "chargedTraffic": "Y",
            "unchargedTraffic": "Y",
            "next": "null",
            "id": "null",
            "cdrKey": "null",
            "pageNumber": "null",
            "totalEvents": "null",
        }
        return self._get_json(f"/api/balanceMovements/{msisdn}/AGGR", params=params)

    def get_data_movements(
        self,
        msisdn: str,
        prof: str = "PROF16",
        *,
        aggr_payload: dict[str, Any] | None = None,
    ) -> list[DataMovement]:
        """Scarica tutti i movimenti DATI di un profilo (`PROF16`/`PROF17`/`PROF18`)."""
        aggr = aggr_payload or self.get_aggregate_summary(msisdn, prof=prof)
        if aggr.get("status") != "OK":
            logger.info("Profilo %s non disponibile per %s: %s", prof, msisdn, aggr.get("status"))
            return []

        dati_events = 0
        for item in aggr.get("movements") or []:
            if isinstance(item, dict) and item.get("reqCategory") == "DATI":
                dati_events = int(item.get("numOfEvents") or 0)
                break

        if dati_events <= 0:
            return []

        boundary_cr = aggr.get("finalCR")
        boundary_str = "null" if boundary_cr is None else str(boundary_cr)

        raw_details: list[dict[str, Any]] = []
        page_number = "null"
        next_flag = "null"
        last_id = "null"
        last_cdr_key = "null"

        for _ in range(50):  # guardrail anti-loop infinito
            params = {
                "prof": prof,
                "order": "1",
                "boundaryCR": boundary_str,
                "pageWidth": str(dati_events),
                "commonAggrInfo": "Y",
                "chargedTraffic": "Y",
                "unchargedTraffic": "Y",
                "next": next_flag,
                "id": last_id,
                "cdrKey": last_cdr_key,
                "pageNumber": page_number,
                "totalEvents": str(dati_events),
            }
            payload = self._get_json(f"/api/balanceMovements/{msisdn}/DATI", params=params)
            if payload.get("status") != "OK":
                break

            movements = payload.get("movements") or []
            page_items: list[dict[str, Any]] = []
            for group in movements:
                if isinstance(group, dict) and group.get("reqCategory") == "DATI":
                    details = group.get("movementsDetails") or []
                    if isinstance(details, list):
                        page_items.extend(d for d in details if isinstance(d, dict))

            raw_details.extend(page_items)

            current_page = int(payload.get("pageNumber") or 1)
            total_pages = int(payload.get("totalPages") or 1)
            if current_page >= total_pages or not page_items:
                break

            next_flag = "Y"
            last_id = str(payload.get("lastEventId") or "null")
            last_cdr_key = str(payload.get("lastEventCdrKey") or "null")
            page_number = str(current_page + 1)

        return parse_data_movements_payload(msisdn, raw_details, source_profile=prof)

    def get_renewals(self, msisdn: str, prof: str = "PROF16") -> list[RenewalEvent]:
        """Scarica gli eventi di rinnovo offerta (`ATTRINN`) per rilevare il giorno di rinnovo."""
        params = {
            "prof": prof,
            "order": "1",
            "boundaryCR": "null",
            "pageWidth": "20",
            "commonAggrInfo": "Y",
            "chargedTraffic": "Y",
            "unchargedTraffic": "Y",
            "next": "null",
            "id": "null",
            "cdrKey": "null",
            "pageNumber": "null",
            "totalEvents": "20",
        }
        try:
            payload = self._get_json(f"/api/balanceMovements/{msisdn}/ATTRINN", params=params)
        except TimApiError:
            return []

        if payload.get("status") != "OK":
            return []

        renewals: list[RenewalEvent] = []
        for group in payload.get("movements") or []:
            if not isinstance(group, dict):
                continue
            for item in group.get("movementsDetails") or []:
                if not isinstance(item, dict):
                    continue
                dt = str(item.get("dateTime") or "").strip()
                if len(dt) < 10:
                    continue
                desc = str(item.get("desc") or "").strip()
                amount = _safe_float(item.get("amount"))
                renewals.append(
                    RenewalEvent(
                        msisdn=msisdn,
                        event_datetime=dt,
                        event_date=dt[:10],
                        description=desc,
                        amount=amount,
                    )
                )
        return renewals


def parse_data_movements_payload(
    msisdn: str,
    raw_details: list[dict[str, Any]],
    *,
    source_profile: str = "PROF16",
) -> list[DataMovement]:
    """Normalizza i blocchi dati grezzi e assegna un indice deterministico ai duplicati nello stesso secondo."""
    seen_counts: Counter[tuple[str, str, str]] = Counter()
    parsed: list[DataMovement] = []
    for item in raw_details:
        dt = str(item.get("dateTime") or "").strip()
        if len(dt) < 10:
            continue
        volume_raw = str(item.get("volume") or "0 B").strip()
        desc = str(item.get("desc") or "").strip()
        key = (dt, volume_raw, desc)
        occ_idx = seen_counts[key]
        seen_counts[key] += 1
        parsed.append(
            DataMovement(
                msisdn=msisdn,
                event_datetime=dt,
                event_date=dt[:10],
                volume_raw=volume_raw,
                volume_bytes=parse_volume_to_bytes(volume_raw),
                description=desc,
                amount=_safe_float(item.get("amount")),
                occurrence_index=occ_idx,
                source_profile=source_profile,
            )
        )
    return parsed


def _safe_float(value: Any) -> float:
    try:
        return float(value or 0.0)
    except (ValueError, TypeError):
        return 0.0
