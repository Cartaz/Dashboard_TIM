package it.cartaz.dashboardtim

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.os.Build
import androidx.work.Configuration
import androidx.work.WorkManager
import it.cartaz.dashboardtim.data.AndroidSessionStore
import it.cartaz.dashboardtim.data.SettingsStore
import it.cartaz.dashboardtim.data.UsageStorage
import it.cartaz.dashboardtim.data.WidgetStatusStore
import it.cartaz.dashboardtim.sync.SyncScheduler
import it.cartaz.dashboardtim.widget.MonthlyUsageWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class DashboardTimApplication : Application(), Configuration.Provider {

    lateinit var storage: UsageStorage
        private set
    lateinit var sessionStore: AndroidSessionStore
        private set
    lateinit var settingsStore: SettingsStore
        private set
    lateinit var widgetStatusStore: WidgetStatusStore
        private set

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().build()

    override fun onCreate() {
        super.onCreate()
        storage = UsageStorage(this)
        sessionStore = AndroidSessionStore(this)
        settingsStore = SettingsStore(this)
        widgetStatusStore = WidgetStatusStore(this)
        // A new process cannot have a sync running yet: clear a flag left by a killed process.
        if (widgetStatusStore.isSyncing) {
            widgetStatusStore.isSyncing = false
            MonthlyUsageWidgetProvider.refreshAll(this, force = true)
        }

        val settings = settingsStore.load()
        val interval = if (sessionStore.hasSavedSessionFile() && !widgetStatusStore.needsLogin) {
            settings.autoSyncIntervalHours
        } else {
            0
        }
        val alreadySynced = widgetStatusStore.scheduledSyncInterval == interval
        SyncScheduler.schedulePeriodicSync(this, interval, replaceExisting = false)

        // With on-demand WorkManager init, only wake WorkManager if recovery after Force Stop is needed.
        if (interval > 0 && alreadySynced) {
            appScope.launch {
                val needsRecovery = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val am = getSystemService(ActivityManager::class.java)
                    val lastReason = runCatching {
                        am?.getHistoricalProcessExitReasons(packageName, 0, 1)?.firstOrNull()?.reason
                    }.getOrNull()
                    lastReason == ApplicationExitInfo.REASON_USER_REQUESTED
                } else {
                    true
                }
                if (needsRecovery) {
                    WorkManager.getInstance(this@DashboardTimApplication)
                }
            }
        }
    }

    companion object {
        private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
