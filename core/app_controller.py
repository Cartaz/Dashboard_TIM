"""Controller applicativo Python: coordina storage, impostazioni e sync MyTIM."""

from __future__ import annotations

import logging
import threading
from collections.abc import Callable
from dataclasses import replace
from datetime import date, datetime
from pathlib import Path

from config.constants import Paths, TimDefaults
from config.settings import AppSettings, load_settings, save_settings
from core.exceptions import DashboardTimError, SyncInProgressError, TimAuthError
from core.models import PeriodSummary, SimLine, SyncResult
from core.storage import UsageStorage
from core.tim_api import TimApiClient
from core.tim_auth import (
    SavedSession,
    TimBrowserAuth,
    clear_saved_session,
    load_saved_session,
    save_session,
)

logger = logging.getLogger(__name__)

EventCallback = Callable[[str, object], None]


class AppController:
    """Facciata centrale priva di dipendenze Qt."""

    def __init__(
        self,
        *,
        storage: UsageStorage | None = None,
        auth: TimBrowserAuth | None = None,
        settings_path: Path | None = None,
        session_path: Path | None = None,
    ) -> None:
        Paths.ensure_user_dirs()
        self._settings_path = settings_path or Paths.settings_file()
        self._session_path = session_path or Paths.session_file()
        self._settings: AppSettings = load_settings(self._settings_path)
        self._storage: UsageStorage = storage or UsageStorage()
        self._auth: TimBrowserAuth = auth or TimBrowserAuth(session_path=self._session_path)
        self._listeners: list[EventCallback] = []
        self._listener_lock = threading.Lock()
        self._sync_lock = threading.Lock()
        self._busy = False
        self._active_thread: threading.Thread | None = None

    @property
    def settings(self) -> AppSettings:
        return self._settings

    @property
    def storage(self) -> UsageStorage:
        return self._storage

    @property
    def is_busy(self) -> bool:
        with self._sync_lock:
            return self._busy

    def register_listener(self, callback: EventCallback) -> None:
        with self._listener_lock:
            if callback not in self._listeners:
                self._listeners.append(callback)

    def unregister_listener(self, callback: EventCallback) -> None:
        with self._listener_lock:
            if callback in self._listeners:
                self._listeners.remove(callback)

    def _emit(self, event_name: str, payload: object = None) -> None:
        with self._listener_lock:
            listeners = list(self._listeners)
        for listener in listeners:
            try:
                listener(event_name, payload)
            except Exception:
                logger.exception("Errore in listener evento %s", event_name)

    def get_active_msisdn(self) -> str:
        if self._settings.active_msisdn:
            return self._settings.active_msisdn
        saved = load_saved_session(self._session_path)
        if saved.msisdn:
            return saved.msisdn
        lines = self._storage.list_sim_lines()
        if lines:
            return lines[0].msisdn
        return ""

    def list_sim_lines(self) -> list[SimLine]:
        return self._storage.list_sim_lines()

    def has_saved_session(self) -> bool:
        return load_saved_session(self._session_path).has_token

    def get_last_sync_at(self) -> str:
        return self._storage.get_metadata("last_sync_at", "")

    def get_last_renewal_label(self) -> str:
        msisdn = self.get_active_msisdn()
        if not msisdn:
            return ""
        renewal = self._storage.latest_renewal(msisdn)
        if renewal is None:
            return ""
        return f"{renewal.event_date[8:10]}/{renewal.event_date[5:7]}/{renewal.event_date[0:4]} · {renewal.description}"

    def get_data_bounds(self) -> tuple[date | None, date | None]:
        msisdn = self.get_active_msisdn()
        if not msisdn:
            return None, None
        return self._storage.data_date_bounds(msisdn)

    def get_period_summary(
        self,
        start_date: date,
        end_date: date,
        *,
        today: date | None = None,
    ) -> PeriodSummary:
        msisdn = self.get_active_msisdn()
        if not msisdn:
            return self._storage.build_period_summary(
                "",
                start_date,
                end_date,
                self._settings.monthly_limit_gb,
                today=today,
            )
        return self._storage.build_period_summary(
            msisdn,
            start_date,
            end_date,
            self._settings.monthly_limit_gb,
            today=today,
        )

    def update_settings(self, **changes) -> AppSettings:
        updated = replace(self._settings, **changes).normalized()
        save_settings(updated, self._settings_path)
        self._settings = updated
        self._emit("settings_changed", updated)
        return updated

    def persist_window_geometry(self, width: int, height: int) -> None:
        try:
            self.update_settings(window_width=width, window_height=height)
        except OSError as exc:
            logger.debug("Persistenza geometria fallita: %s", exc)

    def export_period_csv(self, start_date: date, end_date: date, output_path: Path) -> int:
        msisdn = self.get_active_msisdn()
        return self._storage.export_period_csv(msisdn, start_date, end_date, output_path)

    def disconnect_account(self, *, clear_data: bool = False) -> None:
        clear_saved_session(
            session_path=self._session_path,
            wipe_browser_profile=True,
        )
        if clear_data:
            self._storage.clear_all_data()
            self.update_settings(active_msisdn="")
        self._emit("session_changed", False)
        self._emit("data_changed", None)

    def start_login_and_sync(self, *, full_history: bool = True) -> None:
        """Apre il browser MyTIM in background, salva il token e sincronizza subito i dati."""
        self._launch_worker(
            "login",
            lambda: self._run_login_and_sync(full_history=full_history),
        )

    def start_sync(self, *, full_history: bool | None = None, allow_interactive: bool = True) -> None:
        """Sincronizza i dati MyTIM: usa prima HTTP diretto, poi refresh silenzioso, infine login."""
        use_full = self._settings.sync_history_months if full_history is None else full_history
        self._launch_worker(
            "sync",
            lambda: self._run_sync(full_history=use_full, allow_interactive=allow_interactive),
        )

    def _launch_worker(self, kind: str, fn: Callable[[], SyncResult]) -> None:
        with self._sync_lock:
            if self._busy:
                raise SyncInProgressError("Sincronizzazione già in corso.")
            self._busy = True

        self._emit("sync_started", kind)

        def runner() -> None:
            try:
                result = fn()
                self._emit("sync_succeeded", result)
            except DashboardTimError as exc:
                logger.warning("Operazione %s non riuscita: %s", kind, exc)
                self._emit("sync_failed", str(exc))
            except Exception as exc:
                logger.exception("Errore imprevisto durante %s", kind)
                self._emit("sync_failed", f"Errore imprevisto: {exc}")
            finally:
                with self._sync_lock:
                    self._busy = False
                self._emit("sync_finished", kind)

        thread = threading.Thread(target=runner, name=f"tim-{kind}", daemon=True)
        self._active_thread = thread
        thread.start()

    def _run_login_and_sync(self, *, full_history: bool) -> SyncResult:
        self._emit("sync_progress", "Apro il browser su MyTIM per l'accesso…")
        session = self._auth.interactive_login()
        self._emit("session_changed", True)
        return self._sync_with_token(session.auth_token, full_history=full_history)

    def _run_sync(self, *, full_history: bool, allow_interactive: bool) -> SyncResult:
        saved = load_saved_session(self._session_path)
        if saved.has_token:
            try:
                self._emit("sync_progress", "Connessione rapida alle API MyTIM…")
                return self._sync_with_token(saved.auth_token, full_history=full_history)
            except TimAuthError:
                logger.info("Token salvato scaduto, provo rinnovo silenzioso")

        self._emit("sync_progress", "Rinnovo sessione MyTIM in corso…")
        refreshed = self._auth.try_silent_refresh()
        if refreshed and refreshed.has_token:
            try:
                self._emit("session_changed", True)
                return self._sync_with_token(refreshed.auth_token, full_history=full_history)
            except TimAuthError:
                logger.info("Token rinnovato non accettato, richiesto accesso interattivo")

        if not allow_interactive:
            raise TimAuthError("Sessione MyTIM scaduta. Clicca «Accedi a MyTIM» per riconnetterti.")

        self._emit("sync_progress", "Sessione scaduta: apro MyTIM per accedere…")
        session = self._auth.interactive_login()
        self._emit("session_changed", True)
        return self._sync_with_token(session.auth_token, full_history=full_history)

    def _sync_with_token(self, auth_token: str, *, full_history: bool) -> SyncResult:
        client = TimApiClient(auth_token)
        self._emit("sync_progress", "Lettura linea attiva da MyTIM…")
        lines = client.get_sim_lines()
        if not lines:
            raise TimAuthError("Nessuna linea mobile attiva trovata sull'account MyTIM.")
        self._storage.upsert_sim_lines(lines)

        msisdn = self._settings.active_msisdn
        available_msisdns = {line.msisdn for line in lines}
        if not msisdn or msisdn not in available_msisdns:
            active_line = next((line for line in lines if line.active), lines[0])
            msisdn = active_line.msisdn
            self.update_settings(active_msisdn=msisdn)

        save_session(
            SavedSession(
                auth_token=auth_token,
                msisdn=msisdn,
                updated_at=datetime.now().isoformat(timespec="seconds"),
            ),
            self._session_path,
        )

        # Se è la prima sincronizzazione, scarica sempre anche PROF17 e PROF18
        has_existing = self._storage.count_movements(msisdn) > 0
        profiles = (
            TimDefaults.DEFAULT_PROFILES
            if (full_history or not has_existing)
            else TimDefaults.QUICK_PROFILES
        )

        total_fetched = 0
        total_stored = 0
        synced_profiles: list[str] = []

        for idx, prof in enumerate(profiles, start=1):
            label = {
                "PROF16": "Ultimi 30 giorni",
                "PROF17": "Mese precedente",
                "PROF18": "Due mesi fa",
            }.get(prof, prof)
            self._emit("sync_progress", f"Scarico consumi ({idx}/{len(profiles)}): {label}…")
            aggr = client.get_aggregate_summary(msisdn, prof=prof)
            movements = client.get_data_movements(msisdn, prof=prof, aggr_payload=aggr)
            total_fetched += len(movements)
            if movements:
                total_stored += self._storage.upsert_movements(movements)
                synced_profiles.append(prof)

        self._emit("sync_progress", "Rilevamento data rinnovo offerta…")
        detected_renewal_day: int | None = None
        last_renewal_desc = ""
        renewals = client.get_renewals(msisdn, prof="PROF16")
        if not renewals:
            renewals = client.get_renewals(msisdn, prof="PROF17")
        if renewals:
            self._storage.upsert_renewals(renewals)
            latest = self._storage.latest_renewal(msisdn)
            if latest:
                detected_renewal_day = date.fromisoformat(latest.event_date).day
                last_renewal_desc = latest.description
                if self._settings.auto_detect_renewal_day and detected_renewal_day != self._settings.renewal_day:
                    self.update_settings(renewal_day=detected_renewal_day)

        synced_at = datetime.now().strftime("%d/%m/%Y %H:%M")
        self._storage.set_metadata("last_sync_at", synced_at)
        self._emit("data_changed", None)

        return SyncResult(
            msisdn=msisdn,
            profiles_synced=tuple(synced_profiles),
            events_fetched=total_fetched,
            events_stored=total_stored,
            detected_renewal_day=detected_renewal_day,
            last_renewal_desc=last_renewal_desc,
            synced_at=synced_at,
        )

    def shutdown(self) -> None:
        self._storage.close()
