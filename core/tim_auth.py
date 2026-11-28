"""Gestione sessione MyTIM con Playwright (profilo persistente + token locale)."""

from __future__ import annotations

import json
import logging
import os
import shutil
import time
from dataclasses import asdict, dataclass
from datetime import datetime
from pathlib import Path

from config.constants import Paths, TimDefaults
from core.exceptions import TimAuthError

logger = logging.getLogger(__name__)


@dataclass
class SavedSession:
    """Stato leggero della sessione salvata localmente (senza password)."""

    auth_token: str = ""
    msisdn: str = ""
    updated_at: str = ""

    @property
    def has_token(self) -> bool:
        return bool(self.auth_token.strip())


def load_saved_session(path: Path | None = None) -> SavedSession:
    target = path or Paths.session_file()
    if not target.is_file():
        return SavedSession()
    try:
        data = json.loads(target.read_text(encoding="utf-8"))
        if not isinstance(data, dict):
            return SavedSession()
        return SavedSession(
            auth_token=str(data.get("auth_token") or "").strip(),
            msisdn=str(data.get("msisdn") or "").strip(),
            updated_at=str(data.get("updated_at") or "").strip(),
        )
    except (OSError, ValueError) as exc:
        logger.warning("Sessione salvata non leggibile (%s)", exc)
        return SavedSession()


def save_session(session: SavedSession, path: Path | None = None) -> None:
    target = path or Paths.session_file()
    target.parent.mkdir(parents=True, exist_ok=True)
    payload = json.dumps(asdict(session), indent=2, ensure_ascii=False)
    fd = os.open(str(target), os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as handle:
        handle.write(payload)


def clear_saved_session(
    session_path: Path | None = None,
    profile_dir: Path | None = None,
    *,
    wipe_browser_profile: bool = False,
) -> None:
    target = session_path or Paths.session_file()
    try:
        target.unlink(missing_ok=True)
    except OSError as exc:
        logger.warning("Impossibile rimuovere %s: %s", target, exc)

    if wipe_browser_profile:
        prof = profile_dir or Paths.browser_profile_dir()
        if prof.exists():
            shutil.rmtree(prof, ignore_errors=True)
            prof.mkdir(parents=True, exist_ok=True)


def _find_system_chromium() -> str | None:
    for candidate in ("chromium", "chromium-browser", "google-chrome", "google-chrome-stable"):
        found = shutil.which(candidate)
        if found:
            return found
    return None


def _extract_auth_token_from_context(context) -> str:
    """Legge il cookie `authToken` dal contesto Playwright."""
    try:
        cookies = context.cookies(["https://mytim.tim.it", "https://api.tim.it"])
    except (RuntimeError, ValueError, OSError):
        cookies = context.cookies()
    for cookie in cookies:
        if cookie.get("name") == "authToken":
            value = str(cookie.get("value") or "").strip()
            if value:
                return value
    return ""


class TimBrowserAuth:
    """Autenticazione MyTIM tramite Playwright con profilo persistente."""

    def __init__(
        self,
        *,
        profile_dir: Path | None = None,
        session_path: Path | None = None,
    ) -> None:
        self._profile_dir = profile_dir or Paths.browser_profile_dir()
        self._session_path = session_path or Paths.session_file()

    def _launch_persistent(self, playwright, *, headless: bool):
        self._profile_dir.mkdir(parents=True, exist_ok=True)
        kwargs: dict = {
            "user_data_dir": str(self._profile_dir),
            "headless": headless,
            "viewport": {"width": 1200, "height": 820},
            "locale": "it-IT",
            "args": [
                "--disable-blink-features=AutomationControlled",
                "--no-first-run",
                "--no-default-browser-check",
            ],
        }
        try:
            return playwright.chromium.launch_persistent_context(**kwargs)
        except Exception as first_err:
            system_chrome = _find_system_chromium()
            if not system_chrome:
                raise TimAuthError(
                    "Browser Chromium non trovato. Esegui ./install.sh per configurare Playwright."
                ) from first_err
            logger.info("Uso Chromium di sistema (%s) per Playwright", system_chrome)
            kwargs["executable_path"] = system_chrome
            return playwright.chromium.launch_persistent_context(**kwargs)

    def try_silent_refresh(
        self,
        timeout_seconds: int = TimDefaults.SILENT_REFRESH_TIMEOUT_SECONDS,
    ) -> SavedSession | None:
        """Prova a rinnovare `authToken` in background usando i cookie SSO salvati."""
        try:
            from playwright.sync_api import sync_playwright
        except ImportError:
            return None

        if not self._profile_dir.exists() or not any(self._profile_dir.iterdir()):
            return None

        logger.info("Tentativo rinnovo silenzioso sessione MyTIM via profilo salvato")
        try:
            with sync_playwright() as p:
                context = self._launch_persistent(p, headless=True)
                try:
                    page = context.pages[0] if context.pages else context.new_page()
                    page.goto(
                        TimDefaults.MYTIM_TRAFFIC_URL,
                        wait_until="domcontentloaded",
                        timeout=timeout_seconds * 1000,
                    )
                    deadline = time.monotonic() + timeout_seconds
                    while time.monotonic() < deadline:
                        current_url = page.url or ""
                        if "authorize/login" in current_url:
                            logger.info("Sessione SSO MyTIM scaduta: serve accesso manuale")
                            return None
                        token = _extract_auth_token_from_context(context)
                        if token and "mytim.tim.it" in current_url and "login-token" not in current_url:
                            session = SavedSession(
                                auth_token=token,
                                msisdn=load_saved_session(self._session_path).msisdn,
                                updated_at=datetime.now().isoformat(timespec="seconds"),
                            )
                            save_session(session, self._session_path)
                            logger.info("Token MyTIM rinnovato silenziosamente")
                            return session
                        page.wait_for_timeout(400)
                finally:
                    context.close()
        except (RuntimeError, OSError, TimeoutError) as exc:
            logger.warning("Rinnovo silenzioso non riuscito: %s", exc)
        return None

    def interactive_login(
        self,
        timeout_seconds: int = TimDefaults.LOGIN_TIMEOUT_SECONDS,
    ) -> SavedSession:
        """Apre il browser Chromium visibile su MyTIM e cattura `authToken` appena accedi."""
        try:
            from playwright.sync_api import sync_playwright
        except ImportError as exc:
            raise TimAuthError(
                "Playwright non è installato nella .venv. Esegui ./install.sh."
            ) from exc

        logger.info("Avvio login interattivo MyTIM nel browser")
        with sync_playwright() as p:
            context = self._launch_persistent(p, headless=False)
            try:
                page = context.pages[0] if context.pages else context.new_page()
                page.goto(
                    TimDefaults.MYTIM_TRAFFIC_URL,
                    wait_until="domcontentloaded",
                    timeout=45_000,
                )
                deadline = time.monotonic() + timeout_seconds
                while time.monotonic() < deadline:
                    if page.is_closed():
                        raise TimAuthError("Finestra di accesso MyTIM chiusa prima del completamento.")
                    current_url = page.url or ""
                    token = _extract_auth_token_from_context(context)
                    if (
                        token
                        and "mytim.tim.it" in current_url
                        and "authorize/login" not in current_url
                        and "login-token" not in current_url
                    ):
                        # Attendi un istante per permettere la scrittura completa dei cookie SSO
                        page.wait_for_timeout(800)
                        token = _extract_auth_token_from_context(context) or token
                        session = SavedSession(
                            auth_token=token,
                            msisdn=load_saved_session(self._session_path).msisdn,
                            updated_at=datetime.now().isoformat(timespec="seconds"),
                        )
                        save_session(session, self._session_path)
                        logger.info("Accesso MyTIM completato e sessione salvata")
                        return session
                    page.wait_for_timeout(450)
                raise TimAuthError("Tempo scaduto in attesa del login su MyTIM.")
            finally:
                try:
                    context.close()
                except (RuntimeError, OSError) as close_exc:
                    logger.debug("Chiusura contesto browser ignorata: %s", close_exc)
