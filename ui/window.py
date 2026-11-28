"""Shell Qt Quick nativa per Dashboard TIM."""

from __future__ import annotations

import logging
from pathlib import Path

from PySide6.QtCore import QEvent, QObject, QTimer, QUrl
from PySide6.QtGui import QCloseEvent, QIcon
from PySide6.QtQml import QQmlApplicationEngine
from PySide6.QtQuick import QQuickWindow
from PySide6.QtWidgets import QApplication
from shiboken6 import delete

from config.constants import AppMeta, Paths, UIConstraints
from core.app_controller import AppController
from ui.controller import UiController

logger = logging.getLogger(__name__)


class QmlMainWindow(QObject):
    """Gestisce il ciclo di vita del motore QML e la persistenza della finestra."""

    def __init__(
        self,
        controller: AppController,
        ui_controller: UiController,
        parent: QObject | None = None,
    ) -> None:
        super().__init__(parent)
        self._controller = controller
        self.ui = ui_controller
        self._shutdown = False

        qml_root = Path(__file__).resolve().parent / "qml"
        shader_package = qml_root / "shaders" / "neumorphic_inset.frag.qsb"
        if not shader_package.is_file():
            raise RuntimeError(
                "Shader QML non compilato. Esegui ./install.sh prima di avviare l'app."
            )

        self._engine = QQmlApplicationEngine(self)
        self._engine.rootContext().setContextProperty("backend", self.ui)
        self._engine.load(QUrl.fromLocalFile(str(qml_root / "Main.qml")))
        roots = self._engine.rootObjects()
        if not roots or not isinstance(roots[0], QQuickWindow):
            raise RuntimeError("Main.qml non ha creato una finestra Qt Quick valida")

        self._window: QQuickWindow = roots[0]
        self._window.setTitle(AppMeta.DISPLAY_NAME)
        self._window.setMinimumWidth(UIConstraints.WINDOW_MIN_WIDTH)
        self._window.setMinimumHeight(UIConstraints.WINDOW_MIN_HEIGHT)
        self._window.resize(
            controller.settings.window_width,
            controller.settings.window_height,
        )
        if Paths.APP_ICON.exists():
            self._window.setIcon(QIcon(str(Paths.APP_ICON)))

        self._geometry_timer = QTimer(self)
        self._geometry_timer.setSingleShot(True)
        self._geometry_timer.setInterval(350)
        self._geometry_timer.timeout.connect(self._persist_geometry)

        self._window.installEventFilter(self)
        self.ui.requestQuit.connect(self.force_quit)

    @property
    def window(self) -> QQuickWindow:
        return self._window

    def show(self) -> None:
        self._window.show()

    def force_quit(self) -> None:
        self._persist_geometry()
        QApplication.quit()

    def eventFilter(self, watched: QObject, event: QEvent) -> bool:
        if watched is not self._window:
            return super().eventFilter(watched, event)

        event_type = event.type()
        if event_type == QEvent.Type.Resize:
            self._geometry_timer.start()
        elif event_type == QEvent.Type.Close:
            self._persist_geometry()
            if isinstance(event, QCloseEvent):
                event.accept()
            QApplication.quit()
        return super().eventFilter(watched, event)

    def _persist_geometry(self) -> None:
        if not hasattr(self, "_window"):
            return
        self._geometry_timer.stop()
        self._controller.persist_window_geometry(
            self._window.width(),
            self._window.height(),
        )

    def shutdown(self) -> None:
        if self._shutdown:
            return
        self._shutdown = True
        self._geometry_timer.stop()
        self._window.removeEventFilter(self)
        self._window.hide()
        delete(self._window)
        delete(self._engine)
        self.ui.shutdown()
