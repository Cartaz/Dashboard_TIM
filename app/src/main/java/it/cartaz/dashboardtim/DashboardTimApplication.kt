package it.cartaz.dashboardtim

import android.app.Application
import it.cartaz.dashboardtim.data.AndroidSessionStore
import it.cartaz.dashboardtim.data.SettingsStore
import it.cartaz.dashboardtim.data.UsageStorage
import it.cartaz.dashboardtim.data.WidgetStatusStore
import it.cartaz.dashboardtim.sync.SyncScheduler
import it.cartaz.dashboardtim.widget.MonthlyUsageWidgetProvider

class DashboardTimApplication : Application() {

    lateinit var storage: UsageStorage
        private set
    lateinit var sessionStore: AndroidSessionStore
        private set
    lateinit var settingsStore: SettingsStore
        private set
    lateinit var widgetStatusStore: WidgetStatusStore
        private set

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
        SyncScheduler.schedulePeriodicSync(this, interval, replaceExisting = false)
    }
}
