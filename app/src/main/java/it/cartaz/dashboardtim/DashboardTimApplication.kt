package it.cartaz.dashboardtim

import android.app.Application
import android.app.job.JobScheduler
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

        // Post-Force-Stop recovery off the Main Thread (Force Stop clears JobScheduler & AlarmManager
        // even when the process was already dead): 1 lightweight check, zero workdb/SQLite on normal starts.
        appScope.launch {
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

    companion object {
        private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
