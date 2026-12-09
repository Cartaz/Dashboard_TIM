package it.cartaz.dashboardtim.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import it.cartaz.dashboardtim.DashboardTimApplication
import it.cartaz.dashboardtim.core.AppSettings
import it.cartaz.dashboardtim.core.ChartPoint
import it.cartaz.dashboardtim.core.DailyRowItem
import it.cartaz.dashboardtim.core.DashboardError
import it.cartaz.dashboardtim.core.DateRanges
import it.cartaz.dashboardtim.core.PeriodPhase
import it.cartaz.dashboardtim.core.PeriodSummary
import it.cartaz.dashboardtim.core.PresetMode
import it.cartaz.dashboardtim.core.RenewalDetection
import it.cartaz.dashboardtim.core.SimLine
import it.cartaz.dashboardtim.core.SortMode
import it.cartaz.dashboardtim.core.SummaryBuilder
import it.cartaz.dashboardtim.core.SyncResult
import it.cartaz.dashboardtim.core.TimDefaults
import it.cartaz.dashboardtim.core.VolumeParser
import it.cartaz.dashboardtim.data.SyncOutcome
import it.cartaz.dashboardtim.data.SyncRequest
import it.cartaz.dashboardtim.data.SyncService
import it.cartaz.dashboardtim.data.TimApiClient
import it.cartaz.dashboardtim.data.TimOAuth
import it.cartaz.dashboardtim.data.UsageStorage
import it.cartaz.dashboardtim.sync.SyncScheduler
import it.cartaz.dashboardtim.widget.MonthlyUsageWidgetProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.time.LocalDate

data class ToastBanner(
    val id: Long,
    val title: String,
    val message: String,
    val isError: Boolean,
)

data class DashboardUiState(
    val settings: AppSettings = AppSettings(),
    val msisdn: String = "",
    val simLines: List<SimLine> = emptyList(),
    val hasSession: Boolean = false,
    val hasData: Boolean = false,
    val totalMovementsCount: Long = 0L,
    val dataBounds: Pair<LocalDate?, LocalDate?> = null to null,
    val lastSyncAt: String = "",
    val lastRenewalLabel: String = "",
    val storageError: String? = null,
    val presetMode: PresetMode = PresetMode.CYCLE,
    val cycleOffset: Int = 0,
    val startDate: LocalDate = LocalDate.now(),
    val endDate: LocalDate = LocalDate.now(),
    val sortMode: SortMode = SortMode.DATE_DESC,
    val hideZeroDays: Boolean = false,
    val selectedDayIso: String = "",
    val summary: PeriodSummary = SummaryBuilder.buildPeriodSummaryFromMap(
        LocalDate.now(),
        LocalDate.now(),
        TimDefaults.DEFAULT_MONTHLY_LIMIT_GB,
        emptyMap(),
        LocalDate.now(),
        null,
    ),
    val rows: List<DailyRowItem> = emptyList(),
    val chartPoints: List<ChartPoint> = emptyList(),
    val syncing: Boolean = false,
    val syncStatusText: String = "",
    val showLoginScreen: Boolean = false,
    val showSettings: Boolean = false,
    val showCustomRangeDialog: Boolean = false,
    val toast: ToastBanner? = null,
) {
    fun isStale(today: LocalDate = LocalDate.now()): Boolean =
        hasData && summary.phase == PeriodPhase.CURRENT && summary.dataThrough.isBefore(today)
}

class DashboardViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as DashboardTimApplication
    private val storage = app.storage
    private val sessionStore = app.sessionStore
    private val settingsStore = app.settingsStore
    private val widgetStatus = app.widgetStatusStore

    private val _state = MutableStateFlow(DashboardUiState())
    val state: StateFlow<DashboardUiState> = _state.asStateFlow()

    private var syncJob: Job? = null
    private var refreshJob: Job? = null
    private var toastSeq: Long = 0L
    private var pendingForceLoginFullHistory: Boolean = false

    init {
        val loadedSettings = settingsStore.load()
        val today = LocalDate.now()
        val (start, end) = DateRanges.billingCycleForDate(today, loadedSettings.renewalDay, 0)
        _state.update {
            it.copy(
                settings = loadedSettings,
                startDate = start,
                endDate = end,
            )
        }
        refreshFromStorage()
    }

    fun refreshFromStorage(updateWidgets: Boolean = true) {
        // Latest request wins: an older snapshot must never land after a newer one.
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            // The background worker may have saved settings (e.g. a detected renewal day).
            val diskSettings = withContext(Dispatchers.IO) { settingsStore.load() }
            if (diskSettings != _state.value.settings) applySettingsToState(diskSettings)

            val inputs = _state.value
            val snapshot = withContext(Dispatchers.IO) { readStorageSnapshot(inputs) }
            // Merge only storage-derived fields so sync/toast/login/filter changes made meanwhile survive.
            _state.update { cur ->
                cur.copy(
                    msisdn = snapshot.msisdn,
                    simLines = snapshot.simLines,
                    hasSession = snapshot.hasSession,
                    hasData = snapshot.hasData,
                    totalMovementsCount = snapshot.totalMovementsCount,
                    dataBounds = snapshot.dataBounds,
                    lastSyncAt = snapshot.lastSyncAt,
                    lastRenewalLabel = snapshot.lastRenewalLabel,
                    storageError = snapshot.storageError,
                    summary = snapshot.summary,
                    // Sort/filter may have changed while the snapshot was read: rebuild rows from them.
                    rows = if (cur.sortMode == inputs.sortMode && cur.hideZeroDays == inputs.hideZeroDays) {
                        snapshot.rows
                    } else {
                        SummaryBuilder.buildDailyRowItems(snapshot.summary, LocalDate.now(), cur.sortMode, cur.hideZeroDays)
                    },
                    chartPoints = snapshot.chartPoints,
                    selectedDayIso = cur.selectedDayIso.takeIf { iso -> snapshot.rows.any { it.isoDate == iso } }.orEmpty(),
                )
            }
            if (updateWidgets) {
                MonthlyUsageWidgetProvider.refreshAll(app)
            }
        }
    }

    private fun applySettingsToState(settings: AppSettings) {
        _state.update { cur ->
            val (start, end) = if (cur.presetMode == PresetMode.CYCLE) {
                DateRanges.billingCycleForDate(LocalDate.now(), settings.renewalDay, cur.cycleOffset)
            } else {
                cur.startDate to cur.endDate
            }
            cur.copy(settings = settings, startDate = start, endDate = end)
        }
    }

    private fun readStorageSnapshot(current: DashboardUiState): DashboardUiState {
        val today = LocalDate.now()
        val hasSession = sessionStore.loadSession().hasToken()
        return try {
            val simLines = storage.listSimLines()
            val msisdn = resolveMsisdn(current.settings, simLines)
            val lastSyncAt = if (msisdn.isNotEmpty()) storage.lastSync(msisdn) else ""
            val totalCount = if (msisdn.isNotEmpty()) storage.countMovements(msisdn) else 0L
            val hasData = totalCount > 0L
            val bounds = if (msisdn.isNotEmpty()) storage.dataDateBounds(msisdn) else (null to null)
            val lastRenewal = if (msisdn.isNotEmpty()) {
                storage.renewals(msisdn).firstOrNull()?.let { r ->
                    val d = DateRanges.parseIsoDate(r.eventDate)?.let(DateRanges::formatDateIt).orEmpty()
                    "$d · ${r.description}"
                }.orEmpty()
            } else {
                ""
            }
            val coveredTo = computeCoveredTo(lastSyncAt, bounds.second)
            val limitGb = periodLimitGb(current.settings, current.presetMode, current.startDate, current.endDate)
            val summary = if (msisdn.isNotEmpty()) {
                storage.buildPeriodSummary(msisdn, current.startDate, current.endDate, limitGb, today, coveredTo)
            } else {
                SummaryBuilder.buildPeriodSummaryFromMap(
                    current.startDate, current.endDate, limitGb, emptyMap(), today, null,
                )
            }
            val rows = SummaryBuilder.buildDailyRowItems(summary, today, current.sortMode, current.hideZeroDays)
            val chartPoints = SummaryBuilder.buildChartPoints(summary, today)
            val selectedIso = if (rows.any { it.isoDate == current.selectedDayIso }) {
                current.selectedDayIso
            } else {
                ""
            }
            current.copy(
                msisdn = msisdn,
                simLines = simLines,
                hasSession = hasSession,
                hasData = hasData,
                totalMovementsCount = totalCount,
                dataBounds = bounds,
                lastSyncAt = lastSyncAt,
                lastRenewalLabel = lastRenewal,
                storageError = null,
                summary = summary,
                rows = rows,
                chartPoints = chartPoints,
                selectedDayIso = selectedIso,
            )
        } catch (e: Exception) {
            val limitGb = periodLimitGb(current.settings, current.presetMode, current.startDate, current.endDate)
            val emptySummary = SummaryBuilder.buildPeriodSummaryFromMap(
                current.startDate, current.endDate, limitGb, emptyMap(), today, null,
            )
            current.copy(
                hasSession = hasSession,
                hasData = false,
                totalMovementsCount = 0L,
                dataBounds = null to null,
                lastSyncAt = "",
                lastRenewalLabel = "",
                storageError = "Errore archivio: ${e.message}",
                summary = emptySummary,
                rows = emptyList(),
                chartPoints = emptyList(),
                selectedDayIso = "",
            )
        }
    }

    private fun resolveMsisdn(settings: AppSettings, simLines: List<SimLine>): String {
        if (settings.activeMsisdn.isNotEmpty()) return settings.activeMsisdn
        val savedMsisdn = sessionStore.loadSession().msisdn
        if (savedMsisdn.isNotEmpty()) return savedMsisdn
        return simLines.firstOrNull()?.msisdn.orEmpty()
    }

    private fun computeCoveredTo(lastSyncAt: String, maxEventDate: LocalDate?): LocalDate? {
        val lastSyncDate = lastSyncAt.take(10).let(DateRanges::parseUserDate)
        return listOfNotNull(lastSyncDate, maxEventDate).maxOrNull()
    }

    private fun periodLimitGb(
        settings: AppSettings,
        mode: PresetMode,
        startDate: LocalDate,
        endDate: LocalDate,
    ): Double {
        val monthly = settings.monthlyLimitGb
        if (mode == PresetMode.CYCLE) return monthly
        val (cycleStart, cycleEnd) = DateRanges.billingCycleForDate(startDate, settings.renewalDay, 0)
        val days = DateRanges.daysInclusive(startDate, endDate).toDouble()
        val cycleDays = DateRanges.daysInclusive(cycleStart, cycleEnd).coerceAtLeast(1).toDouble()
        return monthly * days / cycleDays
    }

    fun selectPreset(mode: PresetMode, offset: Int = 0) {
        val today = LocalDate.now()
        val settings = _state.value.settings
        val (s, e) = when (mode) {
            PresetMode.CYCLE -> DateRanges.billingCycleForDate(today, settings.renewalDay, offset)
            PresetMode.LAST_30 -> DateRanges.lastNDays(today, 30)
            PresetMode.MONTH_CURR -> DateRanges.calendarMonthRange(today, 0)
            PresetMode.MONTH_PREV -> DateRanges.calendarMonthRange(today, -1)
            PresetMode.CUSTOM -> _state.value.startDate to _state.value.endDate
        }
        _state.update {
            it.copy(
                presetMode = mode,
                cycleOffset = offset,
                startDate = s,
                endDate = e,
            )
        }
        // Local preset navigation doesn't alter active-cycle widget data: skip Binder IPC/Bitmap work.
        refreshFromStorage(updateWidgets = false)
    }

    fun stepCycle(delta: Int) {
        val cur = _state.value
        val nextOffset = if (cur.presetMode == PresetMode.CYCLE) cur.cycleOffset + delta else delta
        selectPreset(PresetMode.CYCLE, nextOffset)
    }

    fun openCustomRangeDialog() {
        _state.update { it.copy(showCustomRangeDialog = true) }
    }

    fun dismissCustomRangeDialog() {
        _state.update { it.copy(showCustomRangeDialog = false) }
    }

    fun applyCustomRange(startText: String, endText: String) {
        val start = DateRanges.parseUserDate(startText)
        if (start == null) {
            showToast("Data non valida", "Usa il formato GG/MM/AAAA (es. 15/11/2026).", isError = true)
            return
        }
        val end = DateRanges.parseUserDate(endText)
        if (end == null) {
            showToast("Data non valida", "Usa il formato GG/MM/AAAA (es. 14/12/2026).", isError = true)
            return
        }
        if (end.isBefore(start)) {
            showToast(
                "Intervallo non valido",
                "La data finale deve essere uguale o successiva a quella iniziale.",
                isError = true,
            )
            return
        }
        if (DateRanges.daysInclusive(start, end) > TimDefaults.MAX_RANGE_DAYS) {
            showToast(
                "Intervallo troppo lungo",
                "Scegli al massimo ${TimDefaults.MAX_RANGE_DAYS} giorni.",
                isError = true,
            )
            return
        }
        _state.update {
            it.copy(
                presetMode = PresetMode.CUSTOM,
                startDate = start,
                endDate = end,
                showCustomRangeDialog = false,
            )
        }
        refreshFromStorage(updateWidgets = false)
    }

    fun setSortMode(mode: SortMode) {
        val cur = _state.value
        if (cur.sortMode == mode) return
        val today = LocalDate.now()
        val rows = SummaryBuilder.buildDailyRowItems(cur.summary, today, mode, cur.hideZeroDays)
        _state.update { it.copy(sortMode = mode, rows = rows) }
    }

    fun toggleHideZeroDays() {
        val cur = _state.value
        val next = !cur.hideZeroDays
        val today = LocalDate.now()
        val rows = SummaryBuilder.buildDailyRowItems(cur.summary, today, cur.sortMode, next)
        _state.update { it.copy(hideZeroDays = next, rows = rows) }
    }

    fun selectDay(iso: String) {
        _state.update {
            it.copy(selectedDayIso = if (it.selectedDayIso == iso) "" else iso)
        }
    }

    fun startSync(forceLogin: Boolean = false) {
        if (_state.value.syncing) {
            showToast("Operazione in corso", "Sincronizzazione già in corso.", isError = true)
            return
        }

        val currentSettings = _state.value.settings
        val currentMsisdn = _state.value.msisdn
        pendingForceLoginFullHistory = forceLogin || currentSettings.syncHistoryMonths

        if (forceLogin) {
            openInteractiveLoginFlow()
            return
        }

        syncJob = viewModelScope.launch {
            _state.update {
                it.copy(
                    syncing = true,
                    syncStatusText = "Connessione a MyTIM…",
                )
            }
            widgetStatus.isSyncing = true
            MonthlyUsageWidgetProvider.refreshAll(app)

            val request = SyncRequest(
                msisdn = currentMsisdn,
                fullHistory = pendingForceLoginFullHistory,
                forceLogin = false,
            )

            try {
                val outcome = withContext(Dispatchers.IO) {
                    SyncService.runAutoSync(
                        context = app,
                        storage = storage,
                        sessionStore = sessionStore,
                        request = request,
                    ) { progress ->
                        _state.update { it.copy(syncStatusText = progress) }
                    }
                }
                when (outcome) {
                    is SyncOutcome.Success -> finishSyncSuccess(currentMsisdn, outcome.result)
                    is SyncOutcome.NeedsInteractiveLogin -> {
                        _state.update {
                            it.copy(
                                syncing = false,
                                syncStatusText = "",
                                showLoginScreen = true,
                            )
                        }
                        widgetStatus.isSyncing = false
                        MonthlyUsageWidgetProvider.refreshAll(app)
                    }
                    is SyncOutcome.Failure -> finishSyncError(outcome.error)
                }
            } catch (_: CancellationException) {
                finishSyncCancelled()
            } catch (e: DashboardError) {
                finishSyncError(e)
            } catch (e: Exception) {
                finishSyncError(DashboardError.Api(e.message ?: "Errore imprevisto."))
            }
        }
    }

    fun openInteractiveLoginFlow() {
        if (_state.value.syncing) return
        pendingForceLoginFullHistory = true
        syncJob = viewModelScope.launch {
            _state.update {
                it.copy(
                    showSettings = false,
                    syncing = true,
                    syncStatusText = "Verifica connessione a MyTIM…",
                )
            }
            try {
                withContext(Dispatchers.IO) { TimApiClient.checkMyTimReachable() }
                _state.update {
                    it.copy(
                        syncing = false,
                        syncStatusText = "",
                        showLoginScreen = true,
                    )
                }
            } catch (_: CancellationException) {
                finishSyncCancelled()
            } catch (e: DashboardError) {
                finishSyncError(e)
            } catch (e: Exception) {
                finishSyncError(DashboardError.Api(e.message ?: "Errore connessione MyTIM."))
            }
        }
    }

    fun onWebLoginTokensCaptured(tokens: TimOAuth.Tokens) {
        val currentMsisdn = _state.value.msisdn
        val previous = sessionStore.loadSession()
        val session = tokens.toSession(previous.copy(msisdn = currentMsisdn.ifEmpty { previous.msisdn }))
        runCatching { sessionStore.saveSession(session) }
        val token = session.authToken

        _state.update {
            it.copy(
                showLoginScreen = false,
                hasSession = true,
                syncing = true,
                syncStatusText = "Accesso riuscito! Scarico i consumi…",
            )
        }
        widgetStatus.isSyncing = true
        MonthlyUsageWidgetProvider.refreshAll(app)

        syncJob = viewModelScope.launch {
            val request = SyncRequest(
                msisdn = currentMsisdn,
                fullHistory = _state.value.settings.syncHistoryMonths,
                forceLogin = false,
                forceFullHistory = pendingForceLoginFullHistory,
            )
            try {
                val client = TimApiClient(token)
                val result = withContext(Dispatchers.IO) {
                    SyncService.syncWithClient(storage, sessionStore, request, client) { progress ->
                        _state.update { it.copy(syncStatusText = progress) }
                    }
                }
                finishSyncSuccess(currentMsisdn, result)
            } catch (_: CancellationException) {
                finishSyncCancelled()
            } catch (e: DashboardError) {
                finishSyncError(e)
            } catch (e: Exception) {
                finishSyncError(DashboardError.Api(e.message ?: "Errore imprevisto."))
            }
        }
    }

    fun currentSavedToken(): String = sessionStore.loadSession().authToken

    fun onWebLoginDismissed() {
        _state.update { it.copy(showLoginScreen = false) }
        MonthlyUsageWidgetProvider.refreshAll(app)
    }

    fun cancelSync() {
        val job = syncJob
        syncJob = null
        if (job?.isActive == true) {
            job.cancel() // its catch (CancellationException) runs finishSyncCancelled() once
        } else if (_state.value.syncing) {
            finishSyncCancelled()
        }
    }

    private fun finishSyncSuccess(previousMsisdn: String, result: SyncResult) {
        // Start from the saved file: the background worker may have changed it since the app loaded it.
        val curSettings = runCatching { settingsStore.load() }.getOrDefault(_state.value.settings)
        val updatedSettings = SyncService.applySyncToSettings(curSettings, previousMsisdn, result)
        var settingsErr: String? = null
        if (updatedSettings != curSettings) {
            try {
                settingsStore.save(updatedSettings)
            } catch (e: Exception) {
                settingsErr = e.message
            }
        }
        widgetStatus.markSyncSuccess()

        val cur = _state.value
        val (nextStart, nextEnd) = if (cur.presetMode == PresetMode.CYCLE) {
            DateRanges.billingCycleForDate(LocalDate.now(), updatedSettings.renewalDay, cur.cycleOffset)
        } else {
            cur.startDate to cur.endDate
        }

        _state.update {
            it.copy(
                settings = updatedSettings,
                startDate = nextStart,
                endDate = nextEnd,
                syncing = false,
                syncStatusText = "",
            )
        }
        refreshFromStorage()

        if (settingsErr != null) {
            showToast("Impostazioni non salvate", settingsErr, isError = true)
            return
        }

        val partial = result.warnings.isNotEmpty()
        val title = if (partial) "Sincronizzazione parziale" else "Sincronizzazione completata"
        val baseMsg = when {
            partial -> result.warnings.joinToString(" ")
            result.eventsFetched == 0 ->
                "Consumi già aggiornati per ${VolumeParser.formatMsisdn(result.msisdn)}."
            else ->
                "${result.eventsFetched} blocchi TIM elaborati per ${VolumeParser.formatMsisdn(result.msisdn)}."
        }
        val extra = if (updatedSettings.autoDetectRenewalDay && result.renewal == RenewalDetection.Ambiguous) {
            " Più offerte con rinnovi diversi: imposta il giorno a mano."
        } else {
            ""
        }
        showToast(title, baseMsg + extra, isError = partial)
    }

    private fun finishSyncCancelled() {
        widgetStatus.isSyncing = false
        _state.update { it.copy(syncing = false, syncStatusText = "") }
        MonthlyUsageWidgetProvider.refreshAll(app)
        showToast("Sincronizzazione annullata", "Nessun errore.", isError = false)
    }

    private fun finishSyncError(err: DashboardError) {
        if (err is DashboardError.Auth) {
            widgetStatus.markNeedsLogin()
        } else {
            widgetStatus.markSyncError(err.message)
        }
        _state.update { it.copy(syncing = false, syncStatusText = "") }
        MonthlyUsageWidgetProvider.refreshAll(app)
        showToast("Sincronizzazione non riuscita", err.message, isError = true)
    }

    fun openSettings() {
        _state.update { it.copy(showSettings = true) }
    }

    fun closeSettings() {
        _state.update { it.copy(showSettings = false) }
    }

    fun saveSettings(updatedRaw: AppSettings) {
        val updated = updatedRaw.normalized()
        try {
            settingsStore.save(updated)
            SyncScheduler.schedulePeriodicSync(app, updated.autoSyncIntervalHours)
        } catch (e: Exception) {
            showToast("Errore salvataggio", e.message ?: "Impossibile salvare.", isError = true)
            return
        }

        val cur = _state.value
        val (s, e) = if (cur.presetMode == PresetMode.CYCLE) {
            DateRanges.billingCycleForDate(LocalDate.now(), updated.renewalDay, cur.cycleOffset)
        } else {
            cur.startDate to cur.endDate
        }
        _state.update {
            it.copy(
                settings = updated,
                startDate = s,
                endDate = e,
                showSettings = false,
            )
        }
        refreshFromStorage()
        showToast("Impostazioni salvate", "Le preferenze e il widget sono stati aggiornati.", isError = false)
    }

    fun disconnectAccount() {
        // A running sync would otherwise write its token back after the session is cleared.
        cancelSync()
        sessionStore.clearSession()
        widgetStatus.markNeedsLogin()
        _state.update { it.copy(hasSession = false) }
        MonthlyUsageWidgetProvider.refreshAll(app)
        showToast("Sessione scollegata", "Al prossimo aggiornamento verrà richiesto l'accesso.", isError = false)
    }

    fun clearArchive() {
        viewModelScope.launch {
            try {
                // Months older than what MyTIM still serves cannot be downloaded again: keep a copy.
                val backup = withContext(Dispatchers.IO) {
                    storage.backupToDir(UsageStorage.BACKUP_PREFIX_CLEAR).also { storage.clearAllData() }
                }
                refreshFromStorage()
                showToast(
                    "Archivio svuotato",
                    "Movimenti locali rimossi. Copia di sicurezza salvata (${backup.name}).",
                    isError = false,
                )
            } catch (e: Exception) {
                showToast("Errore archivio", e.message ?: "Impossibile svuotare l'archivio.", isError = true)
            }
        }
    }

    fun suggestedCsvFilename(): String {
        val cur = _state.value
        val line = cur.msisdn.ifEmpty { "linea" }
        return "tim_${line}_${DateRanges.formatDateIso(cur.startDate)}_${DateRanges.formatDateIso(cur.endDate)}.csv"
    }

    fun exportCsvTo(outputStream: OutputStream) {
        val cur = _state.value
        if (cur.msisdn.isEmpty() || !cur.hasData) {
            runCatching { outputStream.close() }
            showToast("Nessun dato", "Sincronizza prima il tuo account MyTIM.", isError = true)
            return
        }
        viewModelScope.launch {
            try {
                val count = withContext(Dispatchers.IO) {
                    val through = cur.summary.dataThrough
                    val downloadedDays = cur.summary.days.filter { !it.day.isAfter(through) }
                    val csv = SummaryBuilder.renderPeriodCsv(downloadedDays)
                    outputStream.use { it.write(csv.toByteArray(StandardCharsets.UTF_8)) }
                    downloadedDays.size
                }
                showToast("CSV esportato", "$count giorni esportati correttamente.", isError = false)
            } catch (e: Exception) {
                showToast("Esportazione fallita", e.message ?: "Errore scrittura CSV.", isError = true)
            }
        }
    }

    fun exportDatabaseBackupTo(outputStream: OutputStream) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val tmp = File(app.cacheDir, "dashboard-tim-export.db")
                    try {
                        storage.backupTo(tmp)
                        outputStream.use { out -> tmp.inputStream().use { it.copyTo(out) } }
                    } finally {
                        tmp.delete()
                    }
                }
                showToast(
                    "Archivio esportato",
                    "Database SQLite salvato (compatibile con Dashboard TIM desktop).",
                    isError = false,
                )
            } catch (e: Exception) {
                showToast("Backup fallito", e.message ?: "Impossibile esportare l'archivio.", isError = true)
            }
        }
    }

    fun importDatabaseBackupFrom(inputStream: InputStream) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val tmp = File(app.cacheDir, "dashboard-tim-import.db")
                    try {
                        tmp.outputStream().use { out -> inputStream.use { it.copyTo(out) } }
                        storage.importFrom(tmp)
                    } finally {
                        tmp.delete()
                    }
                }
                // Importing an archive does not log in: only clear the prompt if a session exists.
                if (sessionStore.loadSession().hasToken()) widgetStatus.needsLogin = false
                refreshFromStorage()
                showToast(
                    "Archivio importato",
                    "Lo storico SQLite è stato caricato correttamente.",
                    isError = false,
                )
            } catch (e: Exception) {
                showToast("Importazione fallita", e.message ?: "File database non valido.", isError = true)
            }
        }
    }

    fun showToast(title: String, message: String, isError: Boolean) {
        toastSeq++
        val banner = ToastBanner(toastSeq, title, message, isError)
        _state.update { it.copy(toast = banner) }
    }

    fun dismissToast(id: Long) {
        _state.update { if (it.toast?.id == id) it.copy(toast = null) else it }
    }
}
