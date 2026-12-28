package it.cartaz.dashboardtim.widget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Non-exported receiver for internal-only widget intents (refresh button tap and midnight alarm),
 * preventing third-party apps from spoofing widget actions against the exported [MonthlyUsageWidgetProvider].
 */
class MonthlyUsageWidgetInternalReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val pending = goAsync()
        MonthlyUsageWidgetProvider.handleInternalActionAsync(context.applicationContext, action) {
            pending.finish()
        }
    }
}
