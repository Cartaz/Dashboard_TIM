package it.cartaz.dashboardtim.data

import android.content.Context
import it.cartaz.dashboardtim.core.AppSettings
import it.cartaz.dashboardtim.core.DashboardError
import it.cartaz.dashboardtim.core.DateRanges
import it.cartaz.dashboardtim.core.ParsedMovements
import it.cartaz.dashboardtim.core.RenewalDetection
import it.cartaz.dashboardtim.core.RenewalEvent
import it.cartaz.dashboardtim.core.SavedSession
import it.cartaz.dashboardtim.core.SimLine
import it.cartaz.dashboardtim.core.SyncResult
import it.cartaz.dashboardtim.core.TimDefaults
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

data class SyncRequest(
    /** Preferred line; empty or unknown falls back to the account's active line. */
    val msisdn: String = "",
    /** Whether historical months (PROF17/PROF18) should be included when history is missing or month rolled over. */
    val fullHistory: Boolean = true,
    /**
     * When `false` (periodic background syncs), skips `/consistenze` and `/ATTRINN` if they
     * already succeeded on the same calendar day for the active line.
     */
    val refreshAccountMetadata: Boolean = true,
)

sealed class SyncOutcome {
    data class Success(val result: SyncResult) : SyncOutcome()
    data object NeedsInteractiveLogin : SyncOutcome()
    data class Failure(val error: DashboardError) : SyncOutcome()
}

object SyncService {

    private val RENEW_LOCK = Mutex()
    private val activeSyncCount = AtomicInteger(0)

    fun isSyncInProgress(): Boolean = activeSyncCount.get() > 0

    private val ISO_DT_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
    private val LAST_SYNC_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")
    private val MONTH_YEAR_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("MM/yyyy")

    /**
     * Session renewal ladder, cheapest first:
     * 1. saved access token (skipped when known to be expired);
     * 2. OAuth refresh token — one HTTP call, no WebView;
     * 3. headless SSO renewal through an offscreen WebView;
     * 4. [SyncOutcome.NeedsInteractiveLogin] so the UI opens MyTIM (or the worker flags the widget).
     */
    suspend fun runAutoSync(
        context: Context,
        storage: StorageRepository,
        sessionStore: SessionRepository,
        request: SyncRequest,
        onProgress: (String) -> Unit = {},
    ): SyncOutcome {
        activeSyncCount.incrementAndGet()
        try {
            return runAutoSyncInternal(context, storage, sessionStore, request, onProgress)
        } finally {
            activeSyncCount.decrementAndGet()
        }
    }

    private suspend fun runAutoSyncInternal(
        context: Context,
        storage: StorageRepository,
        sessionStore: SessionRepository,
        request: SyncRequest,
        onProgress: (String) -> Unit,
    ): SyncOutcome {
        suspend fun syncWith(token: String): SyncOutcome? = try {
            SyncOutcome.Success(syncWithClient(storage, sessionStore, request, TimApiClient(token), onProgress))
        } catch (_: DashboardError.Auth) {
            null
        } catch (e: DashboardError) {
            SyncOutcome.Failure(e)
        }

        var saved = sessionStore.loadSession()
        val hadSessionAtStart = saved.hasToken() || saved.refreshToken.isNotEmpty()
        val now = TimOAuth.nowEpochSec()
        if (saved.hasToken() && !saved.accessExpired(now)) {
            onProgress("Connessione rapida alle API MyTIM…")
            syncWith(saved.authToken)?.let { return it }
        }

        if (saved.hasRefreshToken(now)) {
            onProgress("Rinnovo sessione MyTIM…")
            val staleToken = saved.authToken
            try {
                // MyTIM rotates refresh tokens and rejects a used one: the widget worker and the
                // app must never spend the same token twice.
                // NonCancellable: once TIM has rotated the refresh token, the new one must be
                // saved even if this sync is cancelled meanwhile (the old one is already dead),
                // unless the user concurrently disconnected (updateIfPresent guards against resurrection).
                var disconnected = false
                val renewed = withContext(NonCancellable) {
                    RENEW_LOCK.withLock {
                        val current = sessionStore.loadSession()
                        when {
                            !current.hasToken() && current.refreshToken.isEmpty() -> {
                                disconnected = true
                                null
                            }
                            current.hasToken() && current.authToken != staleToken && !current.accessExpired(now) ->
                                current // renewed meanwhile by another sync
                            !current.hasRefreshToken(now) -> null // refresh token cleared by another sync: fall through to SSO
                            else -> {
                                val tokens = TimOAuth.refresh(current.refreshToken)
                                var updatedSession: SavedSession? = null
                                val kept = sessionStore.updateIfPresent { latest ->
                                    tokens.toSession(latest).also { updatedSession = it }
                                }
                                if (kept) {
                                    updatedSession
                                } else {
                                    disconnected = true
                                    null
                                }
                            }
                        }
                    }
                }
                if (disconnected) return SyncOutcome.NeedsInteractiveLogin
                if (renewed != null) {
                    saved = renewed
                    syncWith(saved.authToken)?.let { return it }
                }
            } catch (_: DashboardError.Auth) {
                var clearedSession = saved.copy(refreshToken = "", refreshExpiresAt = 0L)
                val kept = withContext(NonCancellable) {
                    sessionStore.updateIfPresent { latest ->
                        latest.copy(refreshToken = "", refreshExpiresAt = 0L).also { clearedSession = it }
                    }
                }
                if (!kept) return SyncOutcome.NeedsInteractiveLogin
                saved = clearedSession
            } catch (e: DashboardError) {
                return SyncOutcome.Failure(e)
            }
        }

        onProgress("Rinnovo sessione MyTIM in corso…")
        val refreshed = try {
            TimWebAuth.trySilentRefresh(context)
        } catch (e: DashboardError) {
            return SyncOutcome.Failure(e)
        } ?: return SyncOutcome.NeedsInteractiveLogin

        val persisted = withContext(NonCancellable) {
            if (hadSessionAtStart) {
                sessionStore.updateIfPresent { latest -> refreshed.toSession(latest) }
            } else {
                sessionStore.saveSession(refreshed.toSession(saved))
                true
            }
        }
        if (!persisted) return SyncOutcome.NeedsInteractiveLogin
        return syncWith(refreshed.accessToken) ?: SyncOutcome.NeedsInteractiveLogin
    }

    /**
     * Concurrent MyTIM synchronization preserving exact desktop safety invariants:
     * - When [SyncRequest.msisdn] is already known, speculatively launches profile + renewal
     *   downloads in parallel with `/api/v6/consistenze` to save a full network RTT.
     * - Routine refreshes within the same calendar month only download `PROF16` (+ `ATTRINN PROF16`),
     *   skipping closed historical months (`PROF17`/`PROF18`) already archived locally.
     * - Multiple profiles & renewals download concurrently, then commit to SQLite strictly
     *   oldest-first (`PROF18` -> `PROF17` -> `PROF16`) so an interrupted sync never leaves a hole
     *   behind the newest stored day.
     */
    private data class DownloadedProfile(
        val parsed: ParsedMovements,
        val prof16Signature: String? = null,
    )

    private suspend fun downloadProfile(
        client: TimApiClient,
        storage: StorageRepository,
        msisdn: String,
        prof: String,
        todayIso: String,
        allowAggrShortcut: Boolean,
    ): DownloadedProfile {
        val aggr = client.getAggregateDatiInfo(msisdn, prof)
            ?: return DownloadedProfile(ParsedMovements())
        val sig = if (prof == "PROF16" && aggr.totalUsage.isNotEmpty()) {
            "$todayIso|${aggr.numOfEvents}|${aggr.totalUsage}|${aggr.boundaryCr}"
        } else {
            null
        }
        if (allowAggrShortcut && sig != null && storage.getMetadata("prof16_sig:$msisdn") == sig) {
            // Same calendar day & identical AGGR event count + total usage + finalCR -> zero new blocks.
            // Signature is already stored identically: return null to avoid rewriting it.
            return DownloadedProfile(ParsedMovements(), null)
        }
        val parsed = client.getDataMovementsWithAggr(msisdn, prof, aggr)
        return DownloadedProfile(parsed, sig)
    }

    suspend fun syncWithClient(
        storage: StorageRepository,
        sessionStore: SessionRepository,
        request: SyncRequest,
        client: TimApiClient,
        onProgress: (String) -> Unit = {},
    ): SyncResult = syncWithClient(
        storage = storage,
        sessionStore = sessionStore,
        request = request,
        client = client,
        now = LocalDateTime.now(),
        onProgress = onProgress,
    )

    internal suspend fun syncWithClient(
        storage: StorageRepository,
        sessionStore: SessionRepository,
        request: SyncRequest,
        client: TimApiClient,
        now: LocalDateTime,
        onProgress: (String) -> Unit = {},
    ): SyncResult {
        activeSyncCount.incrementAndGet()
        try {
            return syncWithClientInternal(storage, sessionStore, request, client, now, onProgress)
        } finally {
            activeSyncCount.decrementAndGet()
        }
    }

    private suspend fun syncWithClientInternal(
        storage: StorageRepository,
        sessionStore: SessionRepository,
        request: SyncRequest,
        client: TimApiClient,
        now: LocalDateTime,
        onProgress: (String) -> Unit,
    ): SyncResult {
        val todayIso = DateRanges.formatDateIso(now.toLocalDate())
        val thisMonth = now.format(MONTH_YEAR_FMT)

        fun selectProfiles(msisdn: String): Triple<List<String>, List<String>, Boolean> {
            val hasExisting = storage.hasMovements(msisdn)
            val lastSyncVal = storage.lastSync(msisdn)
            val syncedThisMonth = lastSyncVal.length >= 10 && lastSyncVal.substring(3, 10) == thisMonth
            // Closed months only need downloading once per month, and only once they really
            // committed (a skipped PROF17/PROF18 is retried on the next sync).
            val historyDone = storage.getMetadata(historyKey(msisdn)) == thisMonth
            val needHistory = !hasExisting || (request.fullHistory && !historyDone)
            val allowShortcut = hasExisting && syncedThisMonth
            return if (needHistory) {
                Triple(TimDefaults.DEFAULT_PROFILES, listOf("PROF16", "PROF17"), false)
            } else {
                Triple(TimDefaults.QUICK_PROFILES, listOf("PROF16"), allowShortcut)
            }
        }

        class SyncDownloads(
            val msisdn: String,
            val profiles: List<String>,
            val renewalProfiles: List<String>,
            val downloadsJob: CompletableJob,
            val fatalError: AtomicReference<Throwable?>,
            val profileJobs: MutableMap<String, Deferred<Result<DownloadedProfile>>>,
            val renewalJobs: MutableMap<String, Deferred<Result<List<RenewalEvent>>>>,
        ) {
            fun cancelAll() = downloadsJob.cancel()
            fun finish() {
                // Ensure the explicit SupervisorJob child always terminates so supervisorScope never hangs.
                downloadsJob.complete()
            }
        }

        fun recordFatalError(fatalError: AtomicReference<Throwable?>, e: Throwable) {
            fatalError.updateAndGet { cur ->
                when {
                    cur is DashboardError.Auth -> cur
                    e is DashboardError.Auth -> e
                    else -> cur ?: e
                }
            }
        }

        fun CoroutineScope.launchSyncJobs(
            msisdn: String,
            profiles: List<String>,
            renewalProfiles: List<String>,
            allowShortcut: Boolean,
        ): SyncDownloads {
            // Isolate download cancellation from sibling jobs like `/consistenze` during speculative sync.
            val downloadsJob = SupervisorJob(coroutineContext[Job])
            val fatalError = AtomicReference<Throwable?>(null)
            val profileJobs = LinkedHashMap<String, Deferred<Result<DownloadedProfile>>>(profiles.size * 2)
            for (prof in profiles) {
                profileJobs[prof] = async(downloadsJob) {
                    try {
                        Result.success(downloadProfile(client, storage, msisdn, prof, todayIso, allowShortcut))
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Throwable) {
                        val skippableHistory = e is DashboardError.Unavailable && prof != "PROF16"
                        if (!skippableHistory) {
                            // Fail fast: abort slow sibling downloads immediately instead of waiting up to 30s+.
                            recordFatalError(fatalError, e)
                            downloadsJob.cancel()
                        }
                        Result.failure(e)
                    }
                }
            }
            val renewalJobs = LinkedHashMap<String, Deferred<Result<List<RenewalEvent>>>>(renewalProfiles.size * 2)
            for (prof in renewalProfiles) {
                renewalJobs[prof] = async(downloadsJob) {
                    try {
                        Result.success(client.getRenewals(msisdn, prof))
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Throwable) {
                        if (e !is DashboardError.Api) {
                            recordFatalError(fatalError, e)
                            downloadsJob.cancel()
                        }
                        Result.failure(e)
                    }
                }
            }
            return SyncDownloads(msisdn, profiles, renewalProfiles, downloadsJob, fatalError, profileJobs, renewalJobs)
        }

        suspend fun awaitAndCommit(
            downloads: SyncDownloads,
            lineReplaced: Boolean,
            beforeCommit: suspend () -> Unit = {},
        ): SyncResult = try {
            beforeCommit()
            commitDownloadedData(
                storage = storage,
                msisdn = downloads.msisdn,
                lineReplaced = lineReplaced,
                profiles = downloads.profiles,
                profileJobs = downloads.profileJobs,
                renewalProfiles = downloads.renewalProfiles,
                renewalJobs = downloads.renewalJobs,
                fatalError = downloads.fatalError,
                now = now,
                todayIso = todayIso,
                accountMetadataRefreshed = true,
                onCancelOthers = { downloads.cancelAll() },
                onProgress = onProgress,
            )
        } catch (t: Throwable) {
            downloads.cancelAll()
            throw t
        } finally {
            downloads.finish()
        }

        suspend fun fetchDefaultLine(lines: List<SimLine>): SyncResult {
            val defaultLine = lines.firstOrNull { it.active } ?: lines.firstOrNull()
                ?: throw DashboardError.Api("Nessuna linea mobile attiva trovata sull'account MyTIM.")
            storage.upsertSimLines(lines)
            val msisdn = defaultLine.msisdn
            saveSessionNow(sessionStore, client.authToken, msisdn, now)
            val (profiles, renewalProfiles, shortcut) = selectProfiles(msisdn)
            return supervisorScope {
                onProgress(
                    if (profiles.size > 1) {
                        "Scarico consumi in parallelo (${profiles.size} periodi)…"
                    } else {
                        "Scarico consumi recenti da MyTIM…"
                    },
                )
                val downloads = launchSyncJobs(msisdn, profiles, renewalProfiles, shortcut)
                awaitAndCommit(downloads, lineReplaced = true)
            }
        }

        // Speculative parallel fetch when msisdn is already known (99% of routine refreshes).
        val speculativeMsisdn = request.msisdn.trim()
        if (speculativeMsisdn.isNotEmpty()) {
            val (specProfiles, specRenewalProfiles, allowShortcut) = selectProfiles(speculativeMsisdn)

            // Periodic background fast-path: once SIM lines and renewals already succeeded today,
            // skip /consistenze and /ATTRINN (1 HTTP call if AGGR unchanged, 2 if DATI changed).
            if (!request.refreshAccountMetadata &&
                specProfiles == TimDefaults.QUICK_PROFILES &&
                allowShortcut &&
                storage.getMetadata(metaSyncDayKey(speculativeMsisdn)) == todayIso
            ) {
                onProgress("Scarico consumi recenti da MyTIM…")
                val prof16 = try {
                    downloadProfile(client, storage, speculativeMsisdn, "PROF16", todayIso, allowAggrShortcut = true)
                } catch (unavailableErr: DashboardError.Unavailable) {
                    val lines = client.getSimLines()
                    if (lines.any { it.msisdn == speculativeMsisdn }) throw unavailableErr
                    return fetchDefaultLine(lines)
                }
                saveSessionNow(sessionStore, client.authToken, speculativeMsisdn, now)
                return commitDownloadedData(
                    storage = storage,
                    msisdn = speculativeMsisdn,
                    lineReplaced = false,
                    profiles = specProfiles,
                    profileJobs = mutableMapOf("PROF16" to CompletableDeferred(Result.success(prof16))),
                    renewalProfiles = emptyList(),
                    renewalJobs = mutableMapOf(),
                    fatalError = AtomicReference(null),
                    now = now,
                    todayIso = todayIso,
                    accountMetadataRefreshed = false,
                    onCancelOthers = {},
                    onProgress = onProgress,
                )
            }

            return supervisorScope {
                onProgress("Connessione e scarico consumi da MyTIM…")
                val linesJob = async { client.getSimLines() }
                val downloads = launchSyncJobs(
                    speculativeMsisdn, specProfiles, specRenewalProfiles, allowShortcut,
                )
                val lines: List<SimLine> = try {
                    linesJob.await()
                } catch (e: Throwable) {
                    downloads.cancelAll()
                    throw e
                }

                if (lines.any { it.msisdn == speculativeMsisdn }) {
                    return@supervisorScope awaitAndCommit(downloads, lineReplaced = false) {
                        storage.upsertSimLines(lines)
                        saveSessionNow(sessionStore, client.authToken, speculativeMsisdn, now)
                    }
                }

                // Line changed on account (or empty): cancel speculative jobs and fetch for defaultLine
                downloads.cancelAll()
                fetchDefaultLine(lines)
            }
        }

        // First-time sync (no preferred MSISDN yet): fetch lines first, then all profiles in parallel.
        onProgress("Lettura linea attiva da MyTIM…")
        return fetchDefaultLine(client.getSimLines())
    }

    private suspend fun commitDownloadedData(
        storage: StorageRepository,
        msisdn: String,
        lineReplaced: Boolean,
        profiles: List<String>,
        profileJobs: MutableMap<String, Deferred<Result<DownloadedProfile>>>,
        renewalProfiles: List<String>,
        renewalJobs: MutableMap<String, Deferred<Result<List<RenewalEvent>>>>,
        fatalError: AtomicReference<Throwable?>,
        now: LocalDateTime,
        todayIso: String,
        accountMetadataRefreshed: Boolean,
        onCancelOthers: () -> Unit,
        onProgress: (String) -> Unit,
    ): SyncResult {
        var eventsFetched = 0
        var skipped = 0
        val warnings = mutableListOf<String>()
        var savedProf16Sig: String? = null
        var historySkipped = false

        // Commit strictly oldest-first so an interrupted sync never leaves a hole behind the newest day.
        // Removing each Deferred as soon as it is consumed lets GC reclaim committed movement lists immediately.
        val orderedProfiles = profiles.reversed()
        for ((idx, prof) in orderedProfiles.withIndex()) {
            fatalError.get()?.let {
                onCancelOthers()
                throw it
            }
            val label = when (prof) {
                "PROF16" -> "Ultimi 30 giorni"
                "PROF17" -> "Mese precedente"
                "PROF18" -> "Due mesi fa"
                else -> prof
            }
            onProgress("Salvataggio consumi (${idx + 1}/${orderedProfiles.size}): $label…")
            val job = profileJobs.remove(prof)!!
            val outcome = try {
                job.await()
            } catch (ce: CancellationException) {
                coroutineContext.ensureActive() // outer scope cancelled by caller: propagate cancel
                throw fatalError.get() ?: ce
            }
            val err = outcome.exceptionOrNull()
            if (err != null) {
                if (err is DashboardError.Unavailable && prof != "PROF16") {
                    // Young line has no older months; current profile must always answer.
                    historySkipped = true
                    continue
                }
                onCancelOthers()
                val preferred = fatalError.get()
                throw if (preferred is DashboardError.Auth) preferred else err
            }
            fatalError.get()?.let {
                onCancelOthers()
                throw it
            }
            val downloaded = outcome.getOrThrow()
            val parsed = downloaded.parsed
            storage.upsertMovements(parsed.movements)
            eventsFetched += parsed.movements.size
            skipped += parsed.skipped
            if (parsed.missing > 0) {
                warnings.add("$label: ${parsed.missing} movimenti annunciati da TIM non ricevuti.")
                if (prof != "PROF16") {
                    // Partial historical month: retry on the next sync instead of marking history done.
                    historySkipped = true
                }
            }
            if (prof == "PROF16" && parsed.missing == 0 && parsed.skipped == 0 && downloaded.prof16Signature != null) {
                savedProf16Sig = downloaded.prof16Signature
            }
        }

        if (skipped > 0) {
            warnings.add("$skipped movimenti non riconosciuti, esclusi.")
        }

        var renewalsSucceeded = true
        val renewal = if (accountMetadataRefreshed) {
            onProgress("Rilevamento data rinnovo offerta…")
            for (prof in renewalProfiles) {
                val job = renewalJobs.remove(prof)!!
                val outcome = try {
                    job.await()
                } catch (ce: CancellationException) {
                    coroutineContext.ensureActive()
                    throw fatalError.get() ?: ce
                }
                val err = outcome.exceptionOrNull()
                if (err != null) {
                    if (err is DashboardError.Api) {
                        renewalsSucceeded = false
                        continue
                    }
                    onCancelOthers()
                    throw err
                }
                storage.upsertRenewals(outcome.getOrThrow())
            }
            RenewalDetection.detectRenewalDay(storage.renewals(msisdn))
        } else {
            RenewalDetection.Unknown
        }

        val metadataUpdates = LinkedHashMap<String, String>(4)
        if (savedProf16Sig != null) {
            metadataUpdates["prof16_sig:$msisdn"] = savedProf16Sig
        }
        if (!historySkipped && profiles.containsAll(listOf("PROF17", "PROF18"))) {
            metadataUpdates[historyKey(msisdn)] = now.format(MONTH_YEAR_FMT)
        }
        if (accountMetadataRefreshed &&
            renewalsSucceeded &&
            storage.getMetadata(metaSyncDayKey(msisdn)) != todayIso
        ) {
            metadataUpdates[metaSyncDayKey(msisdn)] = todayIso
        }
        metadataUpdates["last_sync_at:$msisdn"] = now.format(LAST_SYNC_FMT)
        storage.setMetadataBatch(metadataUpdates)

        return SyncResult(
            msisdn = msisdn,
            lineReplaced = lineReplaced,
            eventsFetched = eventsFetched,
            renewal = renewal,
            warnings = warnings,
        )
    }

    private fun historyKey(msisdn: String) = "history_month:$msisdn"
    private fun metaSyncDayKey(msisdn: String) = "meta_sync_day:$msisdn"

    private fun saveSessionNow(
        sessionStore: SessionRepository,
        authToken: String,
        msisdn: String,
        now: LocalDateTime,
    ) {
        val normalizedToken = authToken.trim()
        val normalizedMsisdn = msisdn.trim()
        // Keep refresh token and expiry times; skip KeyStore encrypt + disk rewrite if unchanged
        // and never resurrect a session cleared concurrently by disconnect.
        sessionStore.updateIfPresent { current ->
            if (current.authToken == normalizedToken && current.msisdn == normalizedMsisdn) {
                current
            } else {
                current.copy(
                    authToken = normalizedToken,
                    msisdn = normalizedMsisdn,
                    updatedAt = now.format(ISO_DT_FMT),
                )
            }
        }
    }

    /**
     * Helper to apply discovered MSISDN / renewal day to [AppSettings] cleanly.
     */
    fun applySyncToSettings(
        current: AppSettings,
        previousMsisdn: String,
        result: SyncResult,
    ): AppSettings {
        var updated = current
        if (result.lineReplaced && (current.activeMsisdn.isEmpty() || current.activeMsisdn == previousMsisdn)) {
            updated = updated.copy(activeMsisdn = result.msisdn)
        }
        if (result.renewal is RenewalDetection.Day &&
            updated.autoDetectRenewalDay &&
            (updated.activeMsisdn == result.msisdn || previousMsisdn == result.msisdn)
        ) {
            updated = updated.copy(renewalDay = result.renewal.day)
        }
        return updated
    }
}
