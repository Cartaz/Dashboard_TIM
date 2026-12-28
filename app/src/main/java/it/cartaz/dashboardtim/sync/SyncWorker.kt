package it.cartaz.dashboardtim.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import it.cartaz.dashboardtim.DashboardTimApplication
import it.cartaz.dashboardtim.data.SyncOutcome
import it.cartaz.dashboardtim.data.SyncRequest
import it.cartaz.dashboardtim.data.SyncService
import it.cartaz.dashboardtim.data.TimOAuth
import it.cartaz.dashboardtim.widget.MonthlyUsageWidgetProvider
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

class SyncWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val app = applicationContext as DashboardTimApplication
        val storage = app.storage
        val sessionStore = app.sessionStore
        val settingsStore = app.settingsStore
        val widgetStatus = app.widgetStatusStore

        // Check login state before touching KeyStore/SQLite/WebView.
        if (widgetStatus.needsLogin || !sessionStore.hasSavedSessionFile()) {
            if (!widgetStatus.needsLogin || widgetStatus.isSyncing || widgetStatus.lastError.isNotEmpty()) {
                widgetStatus.markNeedsLogin()
                MonthlyUsageWidgetProvider.refreshAll(applicationContext)
            }
            SyncScheduler.cancelPeriodicSync(applicationContext)
            return Result.success()
        }
        val session = sessionStore.loadSession()
        if (!session.hasToken() && !session.hasRefreshToken(TimOAuth.nowEpochSec())) {
            widgetStatus.markNeedsLogin()
            MonthlyUsageWidgetProvider.refreshAll(applicationContext)
            SyncScheduler.cancelPeriodicSync(applicationContext)
            return Result.success()
        }

        val settings = settingsStore.load()
        val msisdn = settings.activeMsisdn.ifEmpty {
            session.msisdn.ifEmpty {
                storage.listSimLines().firstOrNull()?.msisdn.orEmpty()
            }
        }

        val isManualRefresh = inputData.getBoolean(SyncScheduler.KEY_MANUAL_REFRESH, false)

        return try {
            val request = SyncRequest(
                msisdn = msisdn,
                fullHistory = settings.syncHistoryMonths,
                refreshAccountMetadata = isManualRefresh,
            )
            when (val outcome = SyncService.runAutoSync(applicationContext, storage, sessionStore, request)) {
                is SyncOutcome.Success -> {
                    // Reload: the user may have changed settings while this sync was running.
                    val latest = settingsStore.load()
                    val updated = SyncService.applySyncToSettings(latest, msisdn, outcome.result)
                    if (updated != latest) {
                        runCatching { settingsStore.save(updated) }
                    }
                    if (sessionStore.loadSession().hasToken()) {
                        widgetStatus.markSyncSuccess()
                    } else {
                        widgetStatus.markNeedsLogin() // disconnected while this sync was running
                        SyncScheduler.cancelPeriodicSync(applicationContext)
                    }
                    MonthlyUsageWidgetProvider.refreshAll(applicationContext)
                    Result.success()
                }

                is SyncOutcome.NeedsInteractiveLogin -> {
                    widgetStatus.markNeedsLogin()
                    MonthlyUsageWidgetProvider.refreshAll(applicationContext)
                    SyncScheduler.cancelPeriodicSync(applicationContext)
                    Result.success()
                }

                is SyncOutcome.Failure -> {
                    widgetStatus.markSyncError(outcome.error.message)
                    MonthlyUsageWidgetProvider.refreshAll(applicationContext)
                    retryOrFail()
                }
            }
        } catch (e: CancellationException) {
            // Stopped by WorkManager (constraints lost, work replaced): not a sync error.
            if (widgetStatus.isSyncing) {
                widgetStatus.isSyncing = false
                MonthlyUsageWidgetProvider.refreshAll(applicationContext)
            }
            throw e
        } catch (e: Exception) {
            widgetStatus.markSyncError(e.message ?: "Errore sincronizzazione.")
            MonthlyUsageWidgetProvider.refreshAll(applicationContext)
            retryOrFail()
        }
    }

    private fun retryOrFail(): Result =
        if (runAttemptCount < MAX_RETRY_ATTEMPTS) Result.retry() else Result.failure()

    companion object {
        internal const val MAX_RETRY_ATTEMPTS = 3
    }
}

object SyncScheduler {
    private const val PERIODIC_WORK_NAME = "dashboard_tim_periodic_sync"
    private const val WIDGET_REFRESH_WORK_NAME = "dashboard_tim_widget_refresh"
    internal const val KEY_MANUAL_REFRESH = "manual_refresh"
    private val scheduleLock = Any()

    /**
     * Atomically evaluates settings/session state under [scheduleLock] and reconciles periodic sync
     * on cold start so a delayed startup coroutine cannot race with disconnect or settings saves.
     * Returns `(targetInterval, alreadySynced)`.
     */
    fun syncStartupPeriodicSchedule(app: DashboardTimApplication): Pair<Int, Boolean> = synchronized(scheduleLock) {
        val settings = app.settingsStore.load()
        val interval = if (app.sessionStore.hasSavedSessionFile() && !app.widgetStatusStore.needsLogin) {
            settings.autoSyncIntervalHours.coerceAtLeast(0)
        } else {
            0
        }
        val alreadySynced = app.widgetStatusStore.scheduledSyncInterval == interval
        schedulePeriodicSyncLocked(app, interval, replaceExisting = false)
        interval to alreadySynced
    }

    fun schedulePeriodicSync(
        context: Context,
        intervalHours: Int,
        replaceExisting: Boolean = true,
    ) = synchronized(scheduleLock) {
        schedulePeriodicSyncLocked(context, intervalHours, replaceExisting)
    }

    private fun schedulePeriodicSyncLocked(
        context: Context,
        intervalHours: Int,
        replaceExisting: Boolean,
    ) {
        val app = context.applicationContext as? DashboardTimApplication
        val status = app?.widgetStatusStore
        val targetInterval = intervalHours.coerceAtLeast(0)
        if (!replaceExisting && status != null && status.scheduledSyncInterval == targetInterval) {
            return
        }
        if (targetInterval <= 0) {
            if (status == null || status.scheduledSyncInterval != 0) {
                WorkManager.getInstance(context.applicationContext).cancelUniqueWork(PERIODIC_WORK_NAME)
                status?.scheduledSyncInterval = 0
            }
            return
        }
        val wm = WorkManager.getInstance(context.applicationContext)
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = PeriodicWorkRequestBuilder<SyncWorker>(
            targetInterval.toLong(),
            TimeUnit.HOURS,
            30L,
            TimeUnit.MINUTES,
        )
            .setConstraints(constraints)
            .build()

        val policy = if (replaceExisting) {
            ExistingPeriodicWorkPolicy.UPDATE
        } else {
            ExistingPeriodicWorkPolicy.KEEP
        }
        wm.enqueueUniquePeriodicWork(PERIODIC_WORK_NAME, policy, request)
        status?.scheduledSyncInterval = targetInterval
    }

    fun cancelPeriodicSync(context: Context) = synchronized(scheduleLock) {
        val status = (context.applicationContext as? DashboardTimApplication)?.widgetStatusStore
        if (status != null && status.scheduledSyncInterval == 0) return
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(PERIODIC_WORK_NAME)
        status?.scheduledSyncInterval = 0
    }

    fun cancelAllSyncWork(context: Context) = synchronized(scheduleLock) {
        val wm = WorkManager.getInstance(context.applicationContext)
        wm.cancelUniqueWork(PERIODIC_WORK_NAME)
        wm.cancelUniqueWork(WIDGET_REFRESH_WORK_NAME)
        (context.applicationContext as? DashboardTimApplication)?.widgetStatusStore?.scheduledSyncInterval = 0
    }

    fun enqueueImmediateWidgetSync(context: Context) {
        val wm = WorkManager.getInstance(context.applicationContext)
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(constraints)
            .setInputData(workDataOf(KEY_MANUAL_REFRESH to true))
            .build()
        // REPLACE: a tap must run now, not wait behind a failed request in retry backoff.
        wm.enqueueUniqueWork(
            WIDGET_REFRESH_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request,
        )
    }
}
