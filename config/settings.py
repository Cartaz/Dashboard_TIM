"""Impostazioni utente persistenti con scrittura atomica."""

from __future__ import annotations

import json
import logging
import os
import tempfile
from dataclasses import asdict, dataclass
from pathlib import Path

from config.constants import Paths, TimDefaults, UIConstraints

logger = logging.getLogger(__name__)


@dataclass
class AppSettings:
    """Preferenze persistenti di Dashboard TIM."""

    monthly_limit_gb: float = TimDefaults.DEFAULT_MONTHLY_LIMIT_GB
    renewal_day: int = TimDefaults.DEFAULT_RENEWAL_DAY
    auto_detect_renewal_day: bool = True
    sync_history_months: bool = True
    active_msisdn: str = ""
    font_scale: float = 1.0
    window_width: int = UIConstraints.WINDOW_DEFAULT_WIDTH
    window_height: int = UIConstraints.WINDOW_DEFAULT_HEIGHT

    def normalized(self) -> AppSettings:
        limit = float(self.monthly_limit_gb)
        limit = max(TimDefaults.MIN_MONTHLY_LIMIT_GB, min(TimDefaults.MAX_MONTHLY_LIMIT_GB, limit))
        renewal = max(1, min(31, int(self.renewal_day)))
        font = max(UIConstraints.MIN_FONT_SCALE, min(UIConstraints.MAX_FONT_SCALE, float(self.font_scale)))
        width = max(UIConstraints.WINDOW_MIN_WIDTH, min(UIConstraints.WINDOW_MAX_DIMENSION, int(self.window_width)))
        height = max(UIConstraints.WINDOW_MIN_HEIGHT, min(UIConstraints.WINDOW_MAX_DIMENSION, int(self.window_height)))
        return AppSettings(
            monthly_limit_gb=round(limit, 2),
            renewal_day=renewal,
            auto_detect_renewal_day=bool(self.auto_detect_renewal_day),
            sync_history_months=bool(self.sync_history_months),
            active_msisdn=str(self.active_msisdn or "").strip(),
            font_scale=round(font, 2),
            window_width=width,
            window_height=height,
        )


def load_settings(path: Path | None = None) -> AppSettings:
    """Carica le impostazioni da JSON con fallback sicuro ai valori predefiniti."""
    target = path or Paths.settings_file()
    if not target.is_file():
        return AppSettings()
    try:
        raw = json.loads(target.read_text(encoding="utf-8"))
        if not isinstance(raw, dict):
            return AppSettings()
        defaults = asdict(AppSettings())
        merged = {k: raw.get(k, defaults[k]) for k in defaults}
        return AppSettings(**merged).normalized()
    except (OSError, ValueError, TypeError) as exc:
        logger.warning("Impossibile leggere %s (%s), uso impostazioni predefinite", target, exc)
        return AppSettings()


def save_settings(settings: AppSettings, path: Path | None = None) -> None:
    """Salva le impostazioni in modo atomico."""
    target = path or Paths.settings_file()
    target.parent.mkdir(parents=True, exist_ok=True)
    payload = json.dumps(asdict(settings.normalized()), indent=2, ensure_ascii=False)
    fd, tmp_name = tempfile.mkstemp(prefix=".settings-", suffix=".tmp", dir=str(target.parent))
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as handle:
            handle.write(payload)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(tmp_name, target)
    except Exception:
        try:
            os.unlink(tmp_name)
        except OSError:
            pass
        raise
