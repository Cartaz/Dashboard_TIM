package it.cartaz.dashboardtim

import android.app.Application
import android.app.job.JobScheduler
import android.content.ComponentCallbacks2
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
        // Keep Application.onCreate() free of disk I/O, JSON parsing, SharedPreferences blocking,
        // and WorkManager SQLite initialization so Activity creation & first frame start immediately.
        appScope.launch {
            if (widgetStatusStore.clearStaleSyncingFlagFromPreviousProcess()) {
                MonthlyUsageWidgetProvider.refreshAll(this@DashboardTimApplication, force = true)
            }

            val (interval, alreadySynced) = SyncScheduler.syncStartupPeriodicSchedule(
                this@DashboardTimApplication,
            )

            // Post-Force-Stop recovery (Force Stop clears JobScheduler & AlarmManager
            // even when the process was already dead): 1 lightweight check, zero workdb/SQLite on normal starts.
            if (interval > 0 && alreadySynced) {
                val jobsMissing = runCatching {
                    val js = getSystemService(JobScheduler::class.java)
                    js?.allPendingJobs?.isEmpty() ?: true
                }.getOrDefault(true)
                if (jobsMissing) {
                    WorkManager.getInstance(this@DashboardTimApplication)
                }
            }
            MonthlyUsageWidgetProvider.ensureMidnightAlarmIfMissing(this@DashboardTimApplication)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            MonthlyUsageWidgetProvider.clearBitmapCaches()
        }
    }

    companion object {
        private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
