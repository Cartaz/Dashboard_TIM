"""Costanti globali dell'applicazione Dashboard TIM.

Definisce metadati dell'app, parametri predefiniti per le chiamate MyTIM,
vincoli UI e percorsi XDG calcolati dinamicamente.
"""

from __future__ import annotations

import os
from pathlib import Path


class AppMeta:
    """Metadati identificativi dell'applicazione."""

    NAME = "dashboard-tim"
    DISPLAY_NAME = "Dashboard TIM"
    VERSION = "1.0.0"
    LICENSE = "GPL-3.0-or-later"


class Paths:
    """Percorsi XDG calcolati dinamicamente."""

    HOME: Path = Path.home()

    @classmethod
    def config_home(cls) -> Path:
        return Path(os.environ.get("XDG_CONFIG_HOME", str(cls.HOME / ".config")))

    @classmethod
    def data_home(cls) -> Path:
        return Path(os.environ.get("XDG_DATA_HOME", str(cls.HOME / ".local" / "share")))

    @classmethod
    def state_home(cls) -> Path:
        return Path(os.environ.get("XDG_STATE_HOME", str(cls.HOME / ".local" / "state")))

    @classmethod
    def app_config_dir(cls) -> Path:
        return cls.config_home() / AppMeta.NAME

    @classmethod
    def app_data_dir(cls) -> Path:
        return cls.data_home() / AppMeta.NAME

    @classmethod
    def app_state_dir(cls) -> Path:
        return cls.state_home() / AppMeta.NAME

    @classmethod
    def settings_file(cls) -> Path:
        return cls.app_config_dir() / "settings.json"

    @classmethod
    def database_file(cls) -> Path:
        return cls.app_data_dir() / "usage.db"

    @classmethod
    def browser_profile_dir(cls) -> Path:
        return cls.app_data_dir() / "browser-profile"

    @classmethod
    def session_file(cls) -> Path:
        return cls.app_state_dir() / "session.json"

    @classmethod
    def log_file(cls) -> Path:
        return cls.app_state_dir() / "app.log"

    ASSETS_DIR: Path = Path(__file__).resolve().parent.parent / "assets"
    ICONS_DIR: Path = ASSETS_DIR / "icons"
    APP_ICON: Path = ICONS_DIR / f"{AppMeta.NAME}.svg"

    @classmethod
    def ensure_user_dirs(cls) -> None:
        """Crea le directory utente XDG se mancanti."""
        for path in (
            cls.app_config_dir(),
            cls.app_data_dir(),
            cls.app_state_dir(),
            cls.browser_profile_dir(),
        ):
            path.mkdir(parents=True, exist_ok=True)


class TimDefaults:
    """Costanti per il portale MyTIM e le soglie dati."""

    API_BASE_URL: str = "https://api.tim.it"
    MYTIM_TRAFFIC_URL: str = "https://mytim.tim.it/it/estratto-conto.html#/traffico"
    MYTIM_ORIGIN: str = "https://mytim.tim.it"
    REQUEST_TIMEOUT_SECONDS: int = 30
    LOGIN_TIMEOUT_SECONDS: int = 300
    SILENT_REFRESH_TIMEOUT_SECONDS: int = 20

    # Profili temporali esposti dalla sezione Movimenti > Traffico di MyTIM:
    # PROF16 = Ultimi 30 giorni, PROF17 = Mese precedente, PROF18 = Due mesi fa.
    DEFAULT_PROFILES: tuple[str, ...] = ("PROF16", "PROF17", "PROF18")
    QUICK_PROFILES: tuple[str, ...] = ("PROF16",)

    DEFAULT_MONTHLY_LIMIT_GB: float = 600.0
    MIN_MONTHLY_LIMIT_GB: float = 1.0
    MAX_MONTHLY_LIMIT_GB: float = 10000.0
    DEFAULT_RENEWAL_DAY: int = 1
    BYTES_PER_KB: int = 1024
    BYTES_PER_MB: int = 1024 * 1024
    BYTES_PER_GB: int = 1024 * 1024 * 1024

    USER_AGENT: str = (
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
        "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    )


class UIConstraints:
    """Vincoli dimensionali e di layout dell'interfaccia."""

    WINDOW_MIN_WIDTH: int = 980
    WINDOW_MIN_HEIGHT: int = 660
    WINDOW_DEFAULT_WIDTH: int = 1280
    WINDOW_DEFAULT_HEIGHT: int = 820
    WINDOW_MAX_DIMENSION: int = 32768
    MIN_FONT_SCALE: float = 0.85
    MAX_FONT_SCALE: float = 1.35
