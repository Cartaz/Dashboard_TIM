"""Composition root dell'applicazione desktop Dashboard TIM."""

from __future__ import annotations

import logging
import os
import signal
import sys
from logging.handlers import RotatingFileHandler


def setup_logging() -> None:
    from config.constants import Paths

    Paths.ensure_user_dirs()
    level_name = os.environ.get("DASHBOARD_TIM_LOG_LEVEL", "INFO").upper()
    level = getattr(logging, level_name, logging.INFO)
    formatter = logging.Formatter(
        "%(asctime)s [%(levelname)s] %(name)s: %(message)s",
        datefmt="%Y-%m-%d %H:%M:%S",
    )
    file_handler = RotatingFileHandler(
        Paths.log_file(),
        maxBytes=5 * 1024 * 1024,
        backupCount=3,
        encoding="utf-8",
    )
    file_handler.setFormatter(formatter)
    file_handler.setLevel(level)
    console_handler = logging.StreamHandler(sys.stderr)
    console_handler.setFormatter(formatter)
    console_handler.setLevel(logging.WARNING)
    root = logging.getLogger()
    root.setLevel(level)
    if not root.handlers:
        root.addHandler(file_handler)
        root.addHandler(console_handler)


def main() -> int:
    from PySide6.QtCore import QTimer
    from PySide6.QtGui import QFont, QIcon
    from PySide6.QtWidgets import QApplication

    from config.constants import AppMeta, Paths
    from core.app_controller import AppController
    from ui.controller import UiController
    from ui.window import QmlMainWindow

    setup_logging()
    logger = logging.getLogger(__name__)
    logger.info("Avvio %s v%s", AppMeta.NAME, AppMeta.VERSION)

    app = QApplication(sys.argv)
    app.setApplicationName(AppMeta.NAME)
    app.setApplicationDisplayName(AppMeta.DISPLAY_NAME)
    app.setApplicationVersion(AppMeta.VERSION)
    app.setFont(QFont("Noto Sans"))
    if Paths.APP_ICON.exists():
        app.setWindowIcon(QIcon(str(Paths.APP_ICON)))

    for handled in (signal.SIGINT, signal.SIGTERM):
        signal.signal(handled, lambda *_: app.quit())
    signal_wakeup = QTimer()
    signal_wakeup.timeout.connect(lambda: None)
    signal_wakeup.start(500)

    controller = AppController()
    ui_controller = UiController(controller)

    window: QmlMainWindow | None = None
    exit_code: int | None = None
    try:
        window = QmlMainWindow(controller, ui_controller)
        window.show()
        exit_code = app.exec()
        return exit_code
    finally:
        if window is not None:
            window.shutdown()
        else:
            ui_controller.shutdown()
        controller.shutdown()
        if exit_code is None:
            logger.info("Shutdown completato durante avvio o event loop interrotto")
        else:
            logger.info("Uscita con codice %d", exit_code)


if __name__ == "__main__":
    sys.exit(main())
