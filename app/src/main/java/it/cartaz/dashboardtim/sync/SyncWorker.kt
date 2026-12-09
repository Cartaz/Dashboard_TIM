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
import it.cartaz.dashboardtim.DashboardTimApplication
import it.cartaz.dashboardtim.core.DashboardError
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

        val settings = settingsStore.load()
        val msisdn = settings.activeMsisdn.ifEmpty {
            sessionStore.loadSession().msisdn.ifEmpty {
                storage.listSimLines().firstOrNull()?.msisdn.orEmpty()
            }
        }

        // Never logged in, or disconnected: don't spin up the WebView SSO renewal in background.
        val session = sessionStore.loadSession()
        if (!session.hasToken() && !session.hasRefreshToken(TimOAuth.nowEpochSec())) {
            widgetStatus.markNeedsLogin()
            MonthlyUsageWidgetProvider.refreshAll(applicationContext)
            return Result.success()
        }

        widgetStatus.isSyncing = true
        MonthlyUsageWidgetProvider.refreshAll(applicationContext)

        return try {
            val request = SyncRequest(
                msisdn = msisdn,
                fullHistory = settings.syncHistoryMonths,
                forceLogin = false,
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
                    }
                    MonthlyUsageWidgetProvider.refreshAll(applicationContext)
                    Result.success()
                }

                is SyncOutcome.NeedsInteractiveLogin -> {
                    widgetStatus.markNeedsLogin()
                    MonthlyUsageWidgetProvider.refreshAll(applicationContext)
                    Result.success()
                }

                is SyncOutcome.Failure -> {
                    if (outcome.error is DashboardError.Auth) {
                        widgetStatus.markNeedsLogin()
                    } else {
                        widgetStatus.markSyncError(outcome.error.message)
                    }
                    MonthlyUsageWidgetProvider.refreshAll(applicationContext)
                    Result.retry()
                }
            }
        } catch (e: CancellationException) {
            // Stopped by WorkManager (constraints lost, work replaced): not a sync error.
            widgetStatus.isSyncing = false
            MonthlyUsageWidgetProvider.refreshAll(applicationContext)
            throw e
        } catch (e: Exception) {
            widgetStatus.markSyncError(e.message ?: "Errore sincronizzazione.")
            MonthlyUsageWidgetProvider.refreshAll(applicationContext)
            Result.retry()
        }
    }
}

object SyncScheduler {
    private const val PERIODIC_WORK_NAME = "dashboard_tim_periodic_sync"
    private const val WIDGET_REFRESH_WORK_NAME = "dashboard_tim_widget_refresh"

    fun schedulePeriodicSync(context: Context, intervalHours: Int) {
        val wm = WorkManager.getInstance(context.applicationContext)
        if (intervalHours <= 0) {
            wm.cancelUniqueWork(PERIODIC_WORK_NAME)
            return
        }
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = PeriodicWorkRequestBuilder<SyncWorker>(
            intervalHours.toLong(),
            TimeUnit.HOURS,
            30L,
            TimeUnit.MINUTES,
        )
            .setConstraints(constraints)
            .build()

        wm.enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }

    fun enqueueImmediateWidgetSync(context: Context) {
        val wm = WorkManager.getInstance(context.applicationContext)
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(constraints)
            .build()
        // REPLACE: a tap must run now, not wait behind a failed request in retry backoff.
        wm.enqueueUniqueWork(
            WIDGET_REFRESH_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request,
        )
    }
}
