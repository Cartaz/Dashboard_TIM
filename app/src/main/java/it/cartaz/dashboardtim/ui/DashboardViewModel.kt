package it.cartaz.dashboardtim.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import it.cartaz.dashboardtim.DashboardTimApplication
import it.cartaz.dashboardtim.core.AppSettings
import it.cartaz.dashboardtim.core.ChartPoint
import it.cartaz.dashboardtim.core.DailyRowItem
import it.cartaz.dashboardtim.core.DashboardError
import it.cartaz.dashboardtim.core.DateRanges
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.time.LocalDate

data class ToastBanner(
    val id: Long,
    val title: String,
    val message: String,
    val isError: Boolean,
)

data class DashboardUiState(
    val settings: AppSettings,
    val startDate: LocalDate,
    val endDate: LocalDate,
    val summary: PeriodSummary,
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
    val sortMode: SortMode = SortMode.DATE_DESC,
    val hideZeroDays: Boolean = false,
    val selectedDayIso: String = "",
    val rows: List<DailyRowItem> = emptyList(),
    val chartPoints: List<ChartPoint> = emptyList(),
    val syncing: Boolean = false,
    val syncStatusText: String = "",
    val showLoginScreen: Boolean = false,
    val previousLoginToken: String = "",
    val showSettings: Boolean = false,
    val showCustomRangeDialog: Boolean = false,
    val initialLoadDone: Boolean = false,
    val toast: ToastBanner? = null,
) {
    fun isStale(today: LocalDate = LocalDate.now()): Boolean = summary.isStale(hasData, today)
}

class DashboardViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as DashboardTimApplication
    private val storage = app.storage
    private val sessionStore = app.sessionStore
    private val settingsStore = app.settingsStore
    private val widgetStatus = app.widgetStatusStore

    // Zero synchronous disk I/O or JSON parsing on the Main Thread during Activity creation.
    private val _state = MutableStateFlow(initialUiState(AppSettings()))
    val state: StateFlow<DashboardUiState> = _state.asStateFlow()

    private data class LoadSignature(
        val dataVersion: Long,
        val settings: AppSettings,
        val hasSession: Boolean,
        val sessionMsisdn: String,
        val presetMode: PresetMode,
        val startDate: LocalDate,
        val endDate: LocalDate,
        val today: LocalDate,
    )

    private data class CachedFormattedRows(
        val summary: PeriodSummary,
        val today: LocalDate,
        val entries: List<FormattedRowEntry>,
    )

    private data class FormattedRowEntry(
        val day: LocalDate,
        val totalBytes: Long,
        val item: DailyRowItem,
    )

    private var syncJob: Job? = null
    private var refreshJob: Job? = null
    private var saveSettingsJob: Job? = null
    private var disconnectJob: Job? = null
    private var toastSeq: Long = 0L
    private var lastLoadedSignature: LoadSignature? = null
    private var lastRefreshStartedDataVersion: Long = -1L
    private var cachedFormattedRows: CachedFormattedRows? = null

    private fun buildRowsCached(
        summary: PeriodSummary,
        today: LocalDate,
        sortMode: SortMode,
        hideZeroDays: Boolean,
    ): List<DailyRowItem> {
        val cached = cachedFormattedRows?.takeIf { it.summary === summary && it.today == today }
            ?: run {
                val baseItems = SummaryBuilder.buildDailyRowItems(summary, today, SortMode.DATE_ASC, false)
                val days = summary.days
                val entries = ArrayList<FormattedRowEntry>(baseItems.size)
                for (i in baseItems.indices) {
                    val d = days[i]
                    entries.add(FormattedRowEntry(day = d.day, totalBytes = d.totalBytes, item = baseItems[i]))
                }
                CachedFormattedRows(summary, today, entries).also { cachedFormattedRows = it }
            }
        val filtered = ArrayList<FormattedRowEntry>(cached.entries.size)
        for (e in cached.entries) {
            if (!hideZeroDays || e.totalBytes > 0L) filtered.add(e)
        }
        when (sortMode) {
            SortMode.DATE_ASC -> Unit // summary.days is already chronological ascending
            SortMode.DATE_DESC -> filtered.reverse()
            SortMode.USAGE_DESC -> filtered.sortWith { a, b ->
                val cmp = b.totalBytes.compareTo(a.totalBytes)
                if (cmp != 0) cmp else b.day.compareTo(a.day)
            }
        }
        val out = ArrayList<DailyRowItem>(filtered.size)
        for (e in filtered) out.add(e.item)
        return out
    }

    init {
        refreshFromStorage(updateWidgets = false)
    }

    /** Called from Activity.onStart(): avoids cancelling an identical in-flight cold-start prefetch. */
    fun onForeground() {
        if (refreshJob?.isActive == true && storage.dataVersion() == lastRefreshStartedDataVersion) {
            return
        }
        refreshFromStorage(updateWidgets = false)
    }

    private fun initialUiState(settings: AppSettings): DashboardUiState {
        val today = LocalDate.now()
        val (start, end) = DateRanges.billingCycleForDate(today, settings.renewalDay, 0)
        return DashboardUiState(
            settings = settings,
            startDate = start,
            endDate = end,
            summary = SummaryBuilder.buildPeriodSummaryFromMap(
                start, end, settings.monthlyLimitGb, emptyMap(), today, null,
            ),
            initialLoadDone = false,
        )
    }

    fun refreshFromStorage(updateWidgets: Boolean = true) {
        // Latest request wins: an older snapshot must never land after a newer one.
        refreshJob?.cancel()
        val startDataVer = storage.dataVersion()
        lastRefreshStartedDataVersion = startDataVer
        val initialInputs = _state.value
        val prevSig = lastLoadedSignature

        refreshJob = viewModelScope.launch {
            disconnectJob?.join()
            val today = LocalDate.now()
            val outcome = withContext(Dispatchers.IO) {
                val diskSettings = settingsStore.load()
                val dataVer = storage.dataVersion()
                // Skip hardware AndroidKeyStore TEE IPC on cold start whenever activeMsisdn is configured.
                val hasSessionFile = sessionStore.hasSavedSessionFile()
                val (hasSession, sessionMsisdn) = if (diskSettings.activeMsisdn.isEmpty() && hasSessionFile) {
                    val s = sessionStore.loadSession()
                    (s.hasToken() && !widgetStatus.needsLogin) to s.msisdn
                } else {
                    (hasSessionFile && !widgetStatus.needsLogin) to ""
                }
                val (effectiveStart, effectiveEnd) = if (
                    initialInputs.presetMode == PresetMode.CYCLE &&
                    (!initialInputs.initialLoadDone || diskSettings != initialInputs.settings)
                ) {
                    DateRanges.billingCycleForDate(today, diskSettings.renewalDay, initialInputs.cycleOffset)
                } else {
                    initialInputs.startDate to initialInputs.endDate
                }
                val effectiveInputs = initialInputs.copy(
                    settings = diskSettings,
                    startDate = effectiveStart,
                    endDate = effectiveEnd,
                )
                val sig = LoadSignature(
                    dataVersion = dataVer,
                    settings = diskSettings,
                    hasSession = hasSession,
                    sessionMsisdn = sessionMsisdn,
                    presetMode = effectiveInputs.presetMode,
                    startDate = effectiveStart,
                    endDate = effectiveEnd,
                    today = today,
                )
                val dayRolledOver = prevSig != null && prevSig.today != today
                if (sig == prevSig && effectiveInputs.storageError == null && initialInputs.initialLoadDone) {
                    Triple(sig, null, dayRolledOver)
                } else {
                    val snap = readStorageSnapshot(effectiveInputs, hasSession, sessionMsisdn, today)
                    Triple(sig, snap, dayRolledOver)
                }
            }

            val (sig, snapshot, dayRolledOver) = outcome
            if (snapshot == null) {
                if (updateWidgets) {
                    MonthlyUsageWidgetProvider.refreshAll(app)
                }
                return@launch
            }

            // Drop any previous summary's formatted-row cache so old 365d summaries aren't retained.
            cachedFormattedRows = null
            // Merge only storage-derived fields so sync/toast/login/filter changes made meanwhile survive.
            _state.update { cur ->
                // Sort/filter may have changed while the snapshot was read: rebuild rows from them.
                val effectiveRows = if (
                    cur.sortMode == initialInputs.sortMode &&
                    cur.hideZeroDays == initialInputs.hideZeroDays
                ) {
                    snapshot.rows
                } else {
                    SummaryBuilder.buildDailyRowItems(snapshot.summary, today, cur.sortMode, cur.hideZeroDays)
                }
                cur.copy(
                    settings = snapshot.settings,
                    startDate = snapshot.startDate,
                    endDate = snapshot.endDate,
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
                    initialLoadDone = true,
                    rows = effectiveRows,
                    chartPoints = snapshot.chartPoints,
                    selectedDayIso = cur.selectedDayIso.takeIf { iso -> effectiveRows.any { it.isoDate == iso } }.orEmpty(),
                )
            }
            lastLoadedSignature = if (snapshot.storageError == null) sig else null
            if (updateWidgets || dayRolledOver) {
                MonthlyUsageWidgetProvider.refreshAll(app)
            }
        }
    }

    private fun cycleRangeOrCurrent(cur: DashboardUiState, renewalDay: Int): Pair<LocalDate, LocalDate> =
        if (cur.presetMode == PresetMode.CYCLE) {
            DateRanges.billingCycleForDate(LocalDate.now(), renewalDay, cur.cycleOffset)
        } else {
            cur.startDate to cur.endDate
        }

    private fun readStorageSnapshot(
        current: DashboardUiState,
        hasSession: Boolean,
        sessionMsisdn: String,
        today: LocalDate,
    ): DashboardUiState {
        val limitGb = periodLimitGb(current.settings, current.presetMode, current.startDate, current.endDate)
        return try {
            val dbSnap = storage.readDashboardSnapshot(
                preferredMsisdn = current.settings.activeMsisdn,
                sessionMsisdn = sessionMsisdn,
                startDate = current.startDate,
                endDate = current.endDate,
                limitGb = limitGb,
                today = today,
            )
            val lastRenewal = dbSnap.latestRenewal?.let { r ->
                val d = DateRanges.parseIsoDate(r.eventDate)?.let(DateRanges::formatDateIt).orEmpty()
                "$d · ${r.description}"
            }.orEmpty()
            val rows = SummaryBuilder.buildDailyRowItems(dbSnap.summary, today, current.sortMode, current.hideZeroDays)
            val chartPoints = SummaryBuilder.buildChartPoints(dbSnap.summary, today)
            val selectedIso = if (rows.any { it.isoDate == current.selectedDayIso }) {
                current.selectedDayIso
            } else {
                ""
            }
            current.copy(
                msisdn = dbSnap.msisdn,
                simLines = dbSnap.simLines,
                hasSession = hasSession,
                hasData = dbSnap.totalMovementsCount > 0L,
                totalMovementsCount = dbSnap.totalMovementsCount,
                dataBounds = dbSnap.dataBounds,
                lastSyncAt = dbSnap.lastSyncAt,
                lastRenewalLabel = lastRenewal,
                storageError = null,
                summary = dbSnap.summary,
                rows = rows,
                chartPoints = chartPoints,
                selectedDayIso = selectedIso,
            )
        } catch (e: Exception) {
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

    fun applyCustomRange(startText: String, endText: String): String? {
        val start = DateRanges.parseUserDate(startText)
            ?: return "Data iniziale non valida. Usa il formato GG/MM/AAAA (es. 15/11/2026)."
        val end = DateRanges.parseUserDate(endText)
            ?: return "Data finale non valida. Usa il formato GG/MM/AAAA (es. 14/12/2026)."
        if (end.isBefore(start)) {
            return "La data finale deve essere uguale o successiva a quella iniziale."
        }
        if (DateRanges.daysInclusive(start, end) > TimDefaults.MAX_RANGE_DAYS) {
            return "Scegli al massimo ${TimDefaults.MAX_RANGE_DAYS} giorni."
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
        return null
    }

    fun setSortMode(mode: SortMode) {
        val cur = _state.value
        if (cur.sortMode == mode) return
        val today = LocalDate.now()
        val rows = buildRowsCached(cur.summary, today, mode, cur.hideZeroDays)
        _state.update { it.copy(sortMode = mode, rows = rows) }
    }

    fun toggleHideZeroDays() {
        val cur = _state.value
        val next = !cur.hideZeroDays
        val today = LocalDate.now()
        val rows = buildRowsCached(cur.summary, today, cur.sortMode, next)
        _state.update { it.copy(hideZeroDays = next, rows = rows) }
    }

    fun selectDay(iso: String) {
        _state.update {
            it.copy(selectedDayIso = if (it.selectedDayIso == iso) "" else iso)
        }
    }

    private fun launchSyncJob(fallbackError: String, block: suspend () -> Unit) {
        syncJob?.cancel()
        syncJob = viewModelScope.launch {
            try {
                block()
            } catch (ce: CancellationException) {
                finishSyncCancelled()
                throw ce
            } catch (e: DashboardError) {
                finishSyncError(e)
            } catch (e: Exception) {
                finishSyncError(DashboardError.Api(e.message ?: fallbackError))
            }
        }
    }

    fun startSync(forceLogin: Boolean = false) {
        if (_state.value.syncing || syncJob?.isActive == true) {
            showToast("Operazione in corso", "Sincronizzazione già in corso.", isError = true)
            return
        }

        if (forceLogin) {
            openInteractiveLoginFlow()
            return
        }

        launchSyncJob("Errore imprevisto.") {
            disconnectJob?.join()
            saveSettingsJob?.join()

            _state.update {
                it.copy(
                    syncing = true,
                    syncStatusText = "Connessione a MyTIM…",
                )
            }

            val (needsLogin, freshSettings) = withContext(Dispatchers.IO) {
                widgetStatus.needsLogin to settingsStore.load()
            }
            if (needsLogin) {
                _state.update { it.copy(syncStatusText = "Verifica connessione a MyTIM…") }
                val prevToken = withContext(Dispatchers.IO) {
                    TimApiClient.checkMyTimReachable()
                    sessionStore.loadSession().authToken
                }
                _state.update {
                    it.copy(
                        syncing = false,
                        syncStatusText = "",
                        previousLoginToken = prevToken,
                        showLoginScreen = true,
                    )
                }
                return@launchSyncJob
            }

            val currentMsisdn = _state.value.msisdn.ifEmpty { freshSettings.activeMsisdn }
            val request = SyncRequest(
                msisdn = currentMsisdn,
                fullHistory = freshSettings.syncHistoryMonths,
            )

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
                    val prevToken = withContext(Dispatchers.IO + NonCancellable) {
                        val token = sessionStore.loadSession().authToken
                        widgetStatus.markNeedsLogin()
                        SyncScheduler.cancelPeriodicSync(app)
                        MonthlyUsageWidgetProvider.refreshAll(app)
                        token
                    }
                    _state.update {
                        it.copy(
                            syncing = false,
                            syncStatusText = "",
                            previousLoginToken = prevToken,
                            showLoginScreen = true,
                        )
                    }
                }
                is SyncOutcome.Failure -> finishSyncError(outcome.error)
            }
        }
    }

    fun openInteractiveLoginFlow() {
        if (_state.value.syncing || syncJob?.isActive == true) return
        launchSyncJob("Errore connessione MyTIM.") {
            disconnectJob?.join()
            saveSettingsJob?.join()
            _state.update {
                it.copy(
                    showSettings = false,
                    syncing = true,
                    syncStatusText = "Verifica connessione a MyTIM…",
                )
            }
            val prevToken = withContext(Dispatchers.IO) {
                TimApiClient.checkMyTimReachable()
                sessionStore.loadSession().authToken
            }
            _state.update {
                it.copy(
                    syncing = false,
                    syncStatusText = "",
                    previousLoginToken = prevToken,
                    showLoginScreen = true,
                )
            }
        }
    }

    fun onWebLoginTokensCaptured(tokens: TimOAuth.Tokens) {
        val token = tokens.accessToken.trim()

        _state.update {
            it.copy(
                showLoginScreen = false,
                previousLoginToken = "",
                syncing = true,
                syncStatusText = "Accesso riuscito! Scarico i consumi…",
            )
        }

        launchSyncJob("Errore imprevisto.") {
            disconnectJob?.join()
            saveSettingsJob?.join()
            val (savedOk, freshSettings) = withContext(Dispatchers.IO + NonCancellable) {
                val diskSettings = settingsStore.load()
                val preferredMsisdn = _state.value.msisdn.ifEmpty { diskSettings.activeMsisdn }
                val previous = sessionStore.loadSession()
                val session = tokens.toSession(previous.copy(msisdn = preferredMsisdn.ifEmpty { previous.msisdn }))
                val persisted = try {
                    sessionStore.saveSession(session)
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                if (persisted) {
                    widgetStatus.needsLogin = false
                    SyncScheduler.schedulePeriodicSync(
                        app,
                        diskSettings.autoSyncIntervalHours,
                        replaceExisting = false,
                    )
                }
                persisted to diskSettings
            }
            _state.update { it.copy(hasSession = savedOk) }

            val currentMsisdn = _state.value.msisdn.ifEmpty { freshSettings.activeMsisdn }
            val request = SyncRequest(
                msisdn = currentMsisdn,
                fullHistory = freshSettings.syncHistoryMonths,
            )
            val client = TimApiClient(token)
            val result = withContext(Dispatchers.IO) {
                SyncService.syncWithClient(storage, sessionStore, request, client) { progress ->
                    _state.update { it.copy(syncStatusText = progress) }
                }
            }
            finishSyncSuccess(currentMsisdn, result)
        }
    }

    fun onWebLoginDismissed() {
        _state.update { it.copy(showLoginScreen = false, previousLoginToken = "") }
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

    private suspend fun finishSyncSuccess(previousMsisdn: String, result: SyncResult) {
        val fallbackSettings = _state.value.settings
        val (updatedSettings, settingsErr) = withContext(Dispatchers.IO + NonCancellable) {
            // Start from the saved file: the background worker may have changed it since the app loaded it.
            val curSettings = try {
                settingsStore.load()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                fallbackSettings
            }
            val updated = SyncService.applySyncToSettings(curSettings, previousMsisdn, result)
            var err: String? = null
            if (updated != curSettings) {
                try {
                    settingsStore.save(updated)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    err = e.message
                }
            }
            widgetStatus.markSyncSuccess()
            if (sessionStore.hasSavedSessionFile()) {
                SyncScheduler.schedulePeriodicSync(
                    app,
                    updated.autoSyncIntervalHours,
                    replaceExisting = false,
                )
            }
            updated to err
        }

        val (nextStart, nextEnd) = cycleRangeOrCurrent(_state.value, updatedSettings.renewalDay)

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
        _state.update { it.copy(syncing = false, syncStatusText = "") }
        showToast("Sincronizzazione annullata", "Nessun errore.", isError = false)
        viewModelScope.launch(Dispatchers.IO + NonCancellable) {
            if (widgetStatus.isSyncing && !SyncService.isSyncInProgress()) {
                widgetStatus.isSyncing = false
                MonthlyUsageWidgetProvider.refreshAll(app)
            }
        }
    }

    private suspend fun finishSyncError(err: DashboardError) {
        _state.update { it.copy(syncing = false, syncStatusText = "") }
        showToast("Sincronizzazione non riuscita", err.message, isError = true)
        withContext(Dispatchers.IO + NonCancellable) {
            if (err is DashboardError.Auth) {
                widgetStatus.markNeedsLogin()
                SyncScheduler.cancelPeriodicSync(app)
            } else {
                widgetStatus.markSyncError(err.message)
            }
            MonthlyUsageWidgetProvider.refreshAll(app)
        }
    }

    fun openSettings() {
        _state.update { it.copy(showSettings = true) }
    }

    fun closeSettings() {
        _state.update { it.copy(showSettings = false) }
    }

    fun saveSettings(updatedRaw: AppSettings) {
        val updated = updatedRaw.normalized()
        val prevSave = saveSettingsJob
        saveSettingsJob = viewModelScope.launch {
            prevSave?.join()
            disconnectJob?.join()
            val saveErr = withContext(Dispatchers.IO + NonCancellable) {
                try {
                    val prevInterval = settingsStore.load().autoSyncIntervalHours
                    settingsStore.save(updated)
                    if (updated.autoSyncIntervalHours != prevInterval) {
                        val interval = if (sessionStore.hasSavedSessionFile() && !widgetStatus.needsLogin) {
                            updated.autoSyncIntervalHours
                        } else {
                            0
                        }
                        SyncScheduler.schedulePeriodicSync(app, interval, replaceExisting = true)
                    }
                    null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e.message ?: "Impossibile salvare."
                }
            }
            if (saveErr != null) {
                showToast("Errore salvataggio", saveErr, isError = true)
                return@launch
            }

            val (s, e) = cycleRangeOrCurrent(_state.value, updated.renewalDay)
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
    }

    fun disconnectAccount() {
        // A running sync would otherwise write its token back after the session is cleared.
        cancelSync()
        _state.update { it.copy(hasSession = false) }
        val prevDisconnect = disconnectJob
        disconnectJob = viewModelScope.launch {
            prevDisconnect?.join()
            withContext(Dispatchers.IO + NonCancellable) {
                // Clear session file & mark needsLogin BEFORE WorkManager cancel so concurrent
                // refreshes or periodic-sync checks immediately observe logged-out state.
                sessionStore.clearSessionFileOnly()
                widgetStatus.markNeedsLogin()
                SyncScheduler.cancelAllSyncWork(app)
                sessionStore.clearWebCookiesOnly()
            }
            withContext(Dispatchers.Main.immediate + NonCancellable) {
                sessionStore.clearWebStorageOnly()
            }
            MonthlyUsageWidgetProvider.refreshAll(app)
        }
        showToast("Sessione scollegata", "Al prossimo aggiornamento verrà richiesto l'accesso.", isError = false)
    }

    fun clearArchive() {
        cancelSync()
        viewModelScope.launch {
            try {
                disconnectJob?.join()
                withContext(Dispatchers.IO) {
                    SyncScheduler.cancelAllSyncWork(app)
                    try {
                        storage.clearAllData()
                    } finally {
                        withContext(NonCancellable) {
                            if (widgetStatus.isSyncing && !SyncService.isSyncInProgress()) {
                                widgetStatus.isSyncing = false
                                MonthlyUsageWidgetProvider.refreshAll(app)
                            }
                            SyncScheduler.syncStartupPeriodicSchedule(app)
                        }
                    }
                }
                refreshFromStorage()
                showToast(
                    "Archivio svuotato",
                    "Movimenti locali rimossi.",
                    isError = false,
                )
            } catch (ce: CancellationException) {
                throw ce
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

    fun exportCsvTo(uri: Uri) {
        val cur = _state.value
        if (cur.msisdn.isEmpty() || !cur.hasData) {
            showToast("Nessun dato", "Sincronizza prima il tuo account MyTIM.", isError = true)
            return
        }
        viewModelScope.launch {
            try {
                val count = withContext(Dispatchers.IO) {
                    val through = cur.summary.dataThrough
                    val downloadedDays = cur.summary.days.filter { !it.day.isAfter(through) }
                    val csv = SummaryBuilder.renderPeriodCsv(downloadedDays)
                    val out = app.contentResolver.openOutputStream(uri)
                        ?: throw IOException("Impossibile aprire il file di destinazione.")
                    out.use { it.write(csv.toByteArray(StandardCharsets.UTF_8)) }
                    downloadedDays.size
                }
                showToast("CSV esportato", "$count giorni esportati correttamente.", isError = false)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                showToast("Esportazione fallita", e.message ?: "Errore scrittura CSV.", isError = true)
            }
        }
    }

    fun exportDatabaseBackupTo(uri: Uri) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val tmp = File.createTempFile("dashboard-tim-export-", ".db", app.cacheDir)
                    try {
                        storage.backupTo(tmp)
                        val out = app.contentResolver.openOutputStream(uri)
                            ?: throw IOException("Impossibile aprire il file di destinazione.")
                        out.use { dest -> tmp.inputStream().use { it.copyTo(dest) } }
                    } finally {
                        tmp.delete()
                    }
                }
                showToast(
                    "Archivio esportato",
                    "Database SQLite salvato (compatibile con Dashboard TIM desktop).",
                    isError = false,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                showToast("Backup fallito", e.message ?: "Impossibile esportare l'archivio.", isError = true)
            }
        }
    }

    fun importDatabaseBackupFrom(uri: Uri) {
        cancelSync()
        viewModelScope.launch {
            try {
                disconnectJob?.join()
                withContext(Dispatchers.IO) {
                    SyncScheduler.cancelAllSyncWork(app)
                    val tmp = File.createTempFile("dashboard-tim-import-", ".db", app.cacheDir)
                    try {
                        val input = app.contentResolver.openInputStream(uri)
                            ?: throw IOException("Impossibile leggere il file selezionato.")
                        tmp.outputStream().use { out -> input.use { it.copyTo(out) } }
                        storage.importFrom(tmp)
                        // Importing an archive does not log in: only clear the prompt if a session exists.
                        if (sessionStore.hasSavedSessionFile() && sessionStore.loadSession().hasToken()) {
                            widgetStatus.needsLogin = false
                        }
                    } finally {
                        tmp.delete()
                        withContext(NonCancellable) {
                            if (widgetStatus.isSyncing && !SyncService.isSyncInProgress()) {
                                widgetStatus.isSyncing = false
                                MonthlyUsageWidgetProvider.refreshAll(app)
                            }
                            SyncScheduler.syncStartupPeriodicSchedule(app)
                        }
                    }
                }
                refreshFromStorage()
                showToast(
                    "Archivio importato",
                    "Lo storico SQLite è stato caricato correttamente.",
                    isError = false,
                )
            } catch (ce: CancellationException) {
                throw ce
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
