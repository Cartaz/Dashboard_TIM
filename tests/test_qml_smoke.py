"""Smoke test offscreen per il caricamento di Main.qml e UiController."""

from __future__ import annotations

from datetime import date
from pathlib import Path

from core.app_controller import AppController
from core.models import DataMovement, SimLine
from core.storage import UsageStorage
from ui.controller import UiController
from ui.window import QmlMainWindow


def test_qml_main_window_loads_and_binds(tmp_path: Path, monkeypatch) -> None:
    monkeypatch.setenv("QT_QPA_PLATFORM", "offscreen")
    monkeypatch.setenv("XDG_CONFIG_HOME", str(tmp_path / "config"))
    monkeypatch.setenv("XDG_DATA_HOME", str(tmp_path / "data"))
    monkeypatch.setenv("XDG_STATE_HOME", str(tmp_path / "state"))

    from PySide6.QtWidgets import QApplication

    app = QApplication.instance() or QApplication([])
    assert app is not None

    storage = UsageStorage(tmp_path / "data" / "dashboard-tim" / "usage.db")
    storage.upsert_sim_lines([SimLine(msisdn="3330000000")])
    today_iso = date.today().isoformat()
    storage.upsert_movements([
        DataMovement(
            msisdn="3330000000",
            event_datetime=f"{today_iso}T11:30:00",
            event_date=today_iso,
            volume_raw="192.00 MB",
            volume_bytes=192 * 1024 * 1024,
            description="Traff. dati a vol.",
        )
    ])

    controller = AppController(storage=storage)
    ui = UiController(controller)
    window: QmlMainWindow | None = None
    try:
        assert ui.hasData is True
        assert ui.usedGb > 0
        assert ui.remainingGb < 600.0
        ui.applyCustomRange("15/11/2026", "14/12/2026")
        assert ui.presetMode == "custom"
        assert ui.startDateText == "15/11/2026"
        assert ui.endDateText == "14/12/2026"

        window = QmlMainWindow(controller, ui)
        assert window.window is not None
    finally:
        if window is not None:
            window.shutdown()
        else:
            ui.shutdown()
        controller.shutdown()
