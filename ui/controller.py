"""Adapter QObject tra QML e AppController Python."""

from __future__ import annotations

import logging
from datetime import date

from PySide6.QtCore import Property, QObject, Qt, Signal, Slot

from config.constants import AppMeta, Paths
from core.app_controller import AppController
from core.date_ranges import (
    billing_cycle_for_date,
    calendar_month_range,
    format_date_it,
    format_date_row_it,
    format_date_short_it,
    format_range_label_it,
    last_n_days,
    parse_user_date,
)
from core.exceptions import SyncInProgressError
from core.models import PeriodSummary, SyncResult
from core.volume_parser import format_gb
from ui.models import DailyUsageListModel, build_daily_row_items

logger = logging.getLogger(__name__)


def _format_msisdn(msisdn: str) -> str:
    clean = (msisdn or "").strip()
    if len(clean) == 10 and clean.isdigit():
        return f"{clean[:3]} {clean[3:6]} {clean[6:]}"
    return clean


class UiController(QObject):
    """Espone proprietà tipizzate, segnali e slot consumati da Main.qml."""

    requestQuit = Signal()
    toastRequested = Signal(str, str, bool)

    summaryChanged = Signal()
    settingsChanged = Signal()
    syncStateChanged = Signal()
    selectionChanged = Signal()

    _eventRelay = Signal(str, object)

    def __init__(
        self,
        controller: AppController,
        parent: QObject | None = None,
    ) -> None:
        super().__init__(parent)
        self._controller = controller
        self._daily_model = DailyUsageListModel(self)
        self._shutdown = False

        self._preset_mode = "cycle"
        self._cycle_offset = 0
        self._sort_mode = "date_desc"
        self._hide_zero_days = False
        self._selected_day_iso = ""

        self._syncing = False
        self._sync_status_text = ""

        today = date.today()
        self._start_date, self._end_date = billing_cycle_for_date(
            today,
            self._controller.settings.renewal_day,
            0,
        )
        self._summary: PeriodSummary = self._controller.get_period_summary(
            self._start_date,
            self._end_date,
        )
        self._chart_points: list[dict] = []

        self._eventRelay.connect(self._handle_core_event, Qt.ConnectionType.QueuedConnection)
        self._controller.register_listener(self._relay_core_event)
        self._recompute_summary()

    def _relay_core_event(self, event_name: str, payload: object) -> None:
        if not self._shutdown:
            self._eventRelay.emit(event_name, payload)

    @Slot(str, object)
    def _handle_core_event(self, event_name: str, payload: object) -> None:
        if self._shutdown:
            return
        if event_name == "sync_started":
            self._syncing = True
            self._sync_status_text = "Connessione a MyTIM…"
            self.syncStateChanged.emit()
        elif event_name == "sync_progress":
            self._sync_status_text = str(payload or "")
            self.syncStateChanged.emit()
        elif event_name == "sync_succeeded":
            result = payload if isinstance(payload, SyncResult) else None
            if self._preset_mode == "cycle":
                self._apply_preset_range("cycle", self._cycle_offset)
            self._recompute_summary()
            self.settingsChanged.emit()
            if result is not None:
                self.toastRequested.emit(
                    "Sincronizzazione completata",
                    f"{result.events_fetched} blocchi TIM elaborati per {_format_msisdn(result.msisdn)}.",
                    False,
                )
        elif event_name == "sync_failed":
            self.toastRequested.emit("Sincronizzazione non riuscita", str(payload or "Errore"), True)
        elif event_name == "sync_finished":
            self._syncing = False
            self._sync_status_text = ""
            self.syncStateChanged.emit()
        elif event_name == "settings_changed":
            if self._preset_mode == "cycle":
                self._apply_preset_range("cycle", self._cycle_offset)
            self._recompute_summary()
            self.settingsChanged.emit()
        elif event_name in ("data_changed", "session_changed"):
            self._recompute_summary()
            self.syncStateChanged.emit()
            self.settingsChanged.emit()

    def _apply_preset_range(self, mode: str, offset: int = 0) -> None:
        today = date.today()
        self._preset_mode = mode
        self._cycle_offset = offset
        if mode == "cycle":
            self._start_date, self._end_date = billing_cycle_for_date(
                today,
                self._controller.settings.renewal_day,
                offset,
            )
        elif mode == "last30":
            self._start_date, self._end_date = last_n_days(today, 30)
        elif mode == "month_curr":
            self._start_date, self._end_date = calendar_month_range(today, 0)
        elif mode == "month_prev":
            self._start_date, self._end_date = calendar_month_range(today, -1)

    def _recompute_summary(self) -> None:
        today = date.today()
        self._summary = self._controller.get_period_summary(
            self._start_date,
            self._end_date,
            today=today,
        )
        today_iso = today.isoformat()
        peak_iso = self._summary.peak_day.day.isoformat() if self._summary.peak_day else ""
        budget = self._summary.ideal_daily_budget_gb

        rows = build_daily_row_items(
            self._summary.days,
            today_iso=today_iso,
            peak_iso=peak_iso,
            daily_budget_gb=budget,
            sort_mode=self._sort_mode,
            hide_zero_days=self._hide_zero_days,
        )
        self._daily_model.set_items(rows)

        self._chart_points = [
            {
                "isoDate": item.day.isoformat(),
                "dayNum": f"{item.day.day:02d}",
                "shortLabel": format_date_short_it(item.day),
                "fullLabel": format_date_row_it(item.day),
                "gb": round(item.total_gb, 3),
                "blocks": item.block_count,
                "isToday": item.day.isoformat() == today_iso,
                "isPeak": item.day.isoformat() == peak_iso and item.total_bytes > 0,
            }
            for item in self._summary.days
        ]
        if self._selected_day_iso and self._daily_model.index_of_date(self._selected_day_iso) < 0:
            self._selected_day_iso = ""
            self.selectionChanged.emit()
        self.summaryChanged.emit()

    # --- Proprietà generali ---

    @Property(str, constant=True)
    def appName(self) -> str:
        return AppMeta.DISPLAY_NAME

    @Property(str, constant=True)
    def appVersion(self) -> str:
        return AppMeta.VERSION

    @Property(QObject, constant=True)
    def dailyModel(self) -> DailyUsageListModel:
        return self._daily_model

    # --- Stato sessione e sync ---

    @Property(bool, notify=syncStateChanged)
    def syncing(self) -> bool:
        return self._syncing

    @Property(str, notify=syncStateChanged)
    def syncStatusText(self) -> str:
        return self._sync_status_text

    @Property(bool, notify=syncStateChanged)
    def hasSession(self) -> bool:
        return self._controller.has_saved_session()

    @Property(bool, notify=summaryChanged)
    def hasData(self) -> bool:
        msisdn = self._controller.get_active_msisdn()
        return self._controller.storage.count_movements(msisdn) > 0 if msisdn else False

    @Property(str, notify=settingsChanged)
    def activeMsisdn(self) -> str:
        return self._controller.get_active_msisdn()

    @Property(str, notify=settingsChanged)
    def activeMsisdnFormatted(self) -> str:
        msisdn = self._controller.get_active_msisdn()
        return _format_msisdn(msisdn) if msisdn else "Nessuna linea collegata"

    @Property("QVariantList", notify=settingsChanged)
    def simLines(self) -> list[dict]:
        return [
            {
                "msisdn": line.msisdn,
                "label": _format_msisdn(line.msisdn),
                "status": line.status,
            }
            for line in self._controller.list_sim_lines()
        ]

    @Property(str, notify=summaryChanged)
    def headerSubtitle(self) -> str:
        msisdn = self._controller.get_active_msisdn()
        last_sync = self._controller.get_last_sync_at()
        if not msisdn:
            return "Collega il tuo account MyTIM per iniziare"
        if last_sync:
            return f"{_format_msisdn(msisdn)} · Aggiornato {last_sync}"
        return _format_msisdn(msisdn)

    @Property(str, notify=summaryChanged)
    def archiveInfoText(self) -> str:
        msisdn = self._controller.get_active_msisdn()
        if not msisdn:
            return "Archivio locale vuoto"
        count = self._controller.storage.count_movements(msisdn)
        first_d, last_d = self._controller.get_data_bounds()
        if not first_d or not last_d:
            return "Archivio locale vuoto"
        return f"Archivio locale: {format_date_it(first_d)} – {format_date_it(last_d)} · {count:,} blocchi TIM".replace(",", ".")

    @Property(str, notify=summaryChanged)
    def lastRenewalText(self) -> str:
        return self._controller.get_last_renewal_label()

    # --- Impostazioni ---

    @Property(float, notify=settingsChanged)
    def monthlyLimitGb(self) -> float:
        return self._controller.settings.monthly_limit_gb

    @Property(int, notify=settingsChanged)
    def renewalDay(self) -> int:
        return self._controller.settings.renewal_day

    @Property(bool, notify=settingsChanged)
    def autoDetectRenewalDay(self) -> bool:
        return self._controller.settings.auto_detect_renewal_day

    @Property(bool, notify=settingsChanged)
    def syncHistoryMonths(self) -> bool:
        return self._controller.settings.sync_history_months

    @Property(float, notify=settingsChanged)
    def fontScaleFactor(self) -> float:
        return self._controller.settings.font_scale

    # --- Periodo e filtri ---

    @Property(str, notify=summaryChanged)
    def presetMode(self) -> str:
        return self._preset_mode

    @Property(int, notify=summaryChanged)
    def cycleOffset(self) -> int:
        return self._cycle_offset

    @Property(str, notify=summaryChanged)
    def startDateText(self) -> str:
        return format_date_it(self._start_date)

    @Property(str, notify=summaryChanged)
    def endDateText(self) -> str:
        return format_date_it(self._end_date)

    @Property(str, notify=summaryChanged)
    def periodRangeLabel(self) -> str:
        return format_range_label_it(self._start_date, self._end_date)

    @Property(str, notify=summaryChanged)
    def sortMode(self) -> str:
        return self._sort_mode

    @Property(bool, notify=summaryChanged)
    def hideZeroDays(self) -> bool:
        return self._hide_zero_days

    @Property(str, notify=selectionChanged)
    def selectedDayIso(self) -> str:
        return self._selected_day_iso

    # --- Metriche KPI del periodo ---

    @Property(float, notify=summaryChanged)
    def usedGb(self) -> float:
        return round(self._summary.used_gb, 2)

    @Property(float, notify=summaryChanged)
    def remainingGb(self) -> float:
        return round(self._summary.remaining_gb, 2)

    @Property(float, notify=summaryChanged)
    def overLimitGb(self) -> float:
        return round(self._summary.over_limit_gb, 2)

    @Property(bool, notify=summaryChanged)
    def isOverLimit(self) -> bool:
        return self._summary.is_over_limit

    @Property(float, notify=summaryChanged)
    def usagePercent(self) -> float:
        return round(self._summary.usage_percent, 1)

    @Property(str, notify=summaryChanged)
    def usedGbLabel(self) -> str:
        return format_gb(self._summary.used_gb)

    @Property(str, notify=summaryChanged)
    def remainingGbLabel(self) -> str:
        if self._summary.is_over_limit:
            return f"+{format_gb(self._summary.over_limit_gb)}"
        return format_gb(self._summary.remaining_gb)

    @Property(str, notify=summaryChanged)
    def remainingCaption(self) -> str:
        limit_txt = format_gb(self._summary.limit_gb, decimals=0)
        if self._summary.is_over_limit:
            return f"oltre la soglia di {limit_txt}"
        return f"rimasti su {limit_txt}"

    @Property(str, notify=summaryChanged)
    def limitGbLabel(self) -> str:
        return format_gb(self._summary.limit_gb, decimals=0)

    @Property(str, notify=summaryChanged)
    def avgDailyLabel(self) -> str:
        return f"{format_gb(self._summary.avg_daily_gb)}/g"

    @Property(float, notify=summaryChanged)
    def dailyBudgetGb(self) -> float:
        return round(self._summary.ideal_daily_budget_gb, 2)

    @Property(str, notify=summaryChanged)
    def dailyBudgetLabel(self) -> str:
        return f"{format_gb(self._summary.ideal_daily_budget_gb)}/g"

    @Property(str, notify=summaryChanged)
    def dailyAllowanceLabel(self) -> str:
        if self._summary.remaining_days <= 0:
            return "Periodo concluso"
        if self._summary.is_over_limit:
            return "Soglia superata"
        return f"{format_gb(self._summary.daily_allowance_remaining_gb)}/g"

    @Property(str, notify=summaryChanged)
    def dailyAllowanceSubtext(self) -> str:
        if self._summary.remaining_days <= 0:
            return f"{self._summary.total_days} giorni totali"
        if self._summary.remaining_days == 1:
            return "per l'ultimo giorno"
        return f"per i prossimi {self._summary.remaining_days} giorni"

    @Property(str, notify=summaryChanged)
    def projectedTotalLabel(self) -> str:
        if self._summary.elapsed_days <= 0:
            return "—"
        return f"~{format_gb(self._summary.projected_total_gb, decimals=1)}"

    @Property(bool, notify=summaryChanged)
    def projectionOverLimit(self) -> bool:
        return self._summary.elapsed_days > 0 and self._summary.projected_total_gb > self._summary.limit_gb

    @Property(str, notify=summaryChanged)
    def peakDayLabel(self) -> str:
        if not self._summary.peak_day:
            return "—"
        return format_gb(self._summary.peak_day.total_gb)

    @Property(str, notify=summaryChanged)
    def peakDaySubtext(self) -> str:
        if not self._summary.peak_day:
            return "Nessun dato nel periodo"
        return format_date_short_it(self._summary.peak_day.day)

    @Property(str, notify=summaryChanged)
    def periodMetaText(self) -> str:
        blocks = f"{self._summary.total_blocks:,}".replace(",", ".")
        return f"{self._summary.total_days} giorni · {blocks} blocchi TIM raggruppati"

    @Property("QVariantList", notify=summaryChanged)
    def chartPoints(self) -> list[dict]:
        return self._chart_points

    # --- Azioni (Slots) ---

    @Slot()
    def loginAndSync(self) -> None:
        try:
            self._controller.start_login_and_sync(full_history=True)
        except SyncInProgressError as exc:
            self.toastRequested.emit("Operazione in corso", str(exc), True)

    @Slot()
    def syncNow(self) -> None:
        try:
            self._controller.start_sync(allow_interactive=True)
        except SyncInProgressError as exc:
            self.toastRequested.emit("Operazione in corso", str(exc), True)

    @Slot()
    def syncFullHistory(self) -> None:
        try:
            self._controller.start_sync(full_history=True, allow_interactive=True)
        except SyncInProgressError as exc:
            self.toastRequested.emit("Operazione in corso", str(exc), True)

    @Slot(str)
    def selectPreset(self, mode: str) -> None:
        if mode == "cycle_prev":
            self._apply_preset_range("cycle", -1)
        elif mode in ("cycle", "last30", "month_curr", "month_prev"):
            self._apply_preset_range(mode, 0)
        else:
            return
        self._recompute_summary()

    @Slot(int)
    def stepCycle(self, delta: int) -> None:
        if self._preset_mode != "cycle":
            self._apply_preset_range("cycle", delta)
        else:
            self._apply_preset_range("cycle", self._cycle_offset + delta)
        self._recompute_summary()

    @Slot(str, str)
    def applyCustomRange(self, start_str: str, end_str: str) -> None:
        start = parse_user_date(start_str)
        end = parse_user_date(end_str)
        if start is None or end is None:
            self.toastRequested.emit(
                "Data non valida",
                "Usa il formato GG/MM/AAAA (es. 15/11/2026) oppure AAAA-MM-GG.",
                True,
            )
            return
        if end < start:
            self.toastRequested.emit(
                "Intervallo non valido",
                "La data finale deve essere uguale o successiva a quella iniziale.",
                True,
            )
            return
        self._preset_mode = "custom"
        self._start_date = start
        self._end_date = end
        self._recompute_summary()

    @Slot(str)
    def setSortMode(self, mode: str) -> None:
        if mode not in ("date_desc", "date_asc", "usage_desc"):
            return
        if self._sort_mode != mode:
            self._sort_mode = mode
            self._recompute_summary()

    @Slot(bool)
    def setHideZeroDays(self, hide: bool) -> None:
        value = bool(hide)
        if self._hide_zero_days != value:
            self._hide_zero_days = value
            self._recompute_summary()

    @Slot(str)
    def selectDay(self, iso_date: str) -> None:
        target = iso_date if self._selected_day_iso != iso_date else ""
        self._selected_day_iso = target
        self.selectionChanged.emit()

    @Slot(str, result=int)
    def rowForDate(self, iso_date: str) -> int:
        return self._daily_model.index_of_date(iso_date)

    @Slot(float, int, bool, bool, float)
    def savePreferences(
        self,
        monthly_limit_gb: float,
        renewal_day: int,
        auto_detect_renewal: bool,
        sync_history_months: bool,
        font_scale: float,
    ) -> None:
        self._controller.update_settings(
            monthly_limit_gb=monthly_limit_gb,
            renewal_day=renewal_day,
            auto_detect_renewal_day=auto_detect_renewal,
            sync_history_months=sync_history_months,
            font_scale=font_scale,
        )
        self.toastRequested.emit("Impostazioni salvate", "Preferenze aggiornate correttamente.", False)

    @Slot(str)
    def selectSimLine(self, msisdn: str) -> None:
        clean = (msisdn or "").strip()
        if clean and clean != self._controller.settings.active_msisdn:
            self._controller.update_settings(active_msisdn=clean)
            self.toastRequested.emit("Linea selezionata", _format_msisdn(clean), False)

    @Slot()
    def exportCsv(self) -> None:
        msisdn = self._controller.get_active_msisdn()
        if not msisdn:
            self.toastRequested.emit("Nessun dato", "Sincronizza prima il tuo account MyTIM.", True)
            return
        export_dir = Paths.app_data_dir() / "exports"
        filename = f"tim_{msisdn}_{self._start_date.isoformat()}_{self._end_date.isoformat()}.csv"
        output_path = export_dir / filename
        try:
            count = self._controller.export_period_csv(self._start_date, self._end_date, output_path)
            self.toastRequested.emit(
                "CSV esportato",
                f"{count} giorni salvati in {output_path}",
                False,
            )
        except OSError as exc:
            self.toastRequested.emit("Esportazione fallita", str(exc), True)

    @Slot(bool)
    def disconnectAccount(self, clear_data: bool) -> None:
        self._controller.disconnect_account(clear_data=clear_data)
        msg = "Sessione rimossa e archivio locale svuotato." if clear_data else "Sessione MyTIM scollegata."
        self.toastRequested.emit("Account scollegato", msg, False)

    @Slot()
    def quitApp(self) -> None:
        self.requestQuit.emit()

    def shutdown(self) -> None:
        if self._shutdown:
            return
        self._shutdown = True
        self._controller.unregister_listener(self._relay_core_event)
