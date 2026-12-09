package it.cartaz.dashboardtim.widget

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import it.cartaz.dashboardtim.DashboardTimApplication
import it.cartaz.dashboardtim.MainActivity
import it.cartaz.dashboardtim.R
import it.cartaz.dashboardtim.core.PeriodPhase
import it.cartaz.dashboardtim.core.VolumeParser
import it.cartaz.dashboardtim.sync.SyncScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId

/**
 * Responsive Home Screen Widget showing monthly MyTIM usage (2x2 compact, 4x2 medium, 4x3+ large).
 * Designed for Pixel Launcher with Android 12+ responsive RemoteViews and one-tap refresh.
 */
class MonthlyUsageWidgetProvider : AppWidgetProvider() {

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_WIDGET_REFRESH -> {
                val app = context.applicationContext as DashboardTimApplication
                if (isNetworkConnected(app)) {
                    app.widgetStatusStore.isSyncing = true
                    SyncScheduler.enqueueImmediateWidgetSync(app)
                } else {
                    app.widgetStatusStore.markSyncError("Nessuna connessione")
                }
                val pending = goAsync()
                widgetScope.launch {
                    try {
                        refreshAllBlocking(app, force = true)
                    } finally {
                        pending.finish()
                    }
                }
            }

            ACTION_DAY_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            -> {
                val pending = goAsync()
                widgetScope.launch {
                    try {
                        refreshAllBlocking(context.applicationContext, force = true)
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        val pending = goAsync()
        widgetScope.launch {
            try {
                val snapshot = WidgetSnapshot.load(context)
                for (id in appWidgetIds) {
                    val options = appWidgetManager.getAppWidgetOptions(id)
                    val views = buildResponsiveRemoteViews(context, snapshot, options)
                    appWidgetManager.updateAppWidget(id, views)
                }
            } finally {
                pending.finish()
            }
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        val pending = goAsync()
        widgetScope.launch {
            try {
                val snapshot = WidgetSnapshot.load(context)
                val views = buildResponsiveRemoteViews(context, snapshot, newOptions)
                appWidgetManager.updateAppWidget(appWidgetId, views)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_WIDGET_REFRESH = "it.cartaz.dashboardtim.ACTION_WIDGET_REFRESH"

        /** Sent by our own midnight alarm: `DATE_CHANGED` never reaches manifest receivers on API 26+. */
        private const val ACTION_DAY_CHANGED = "it.cartaz.dashboardtim.ACTION_DAY_CHANGED"
        private val widgetScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        private val COLOR_ACCENT = Color.rgb(255, 102, 0)
        private val COLOR_DANGER = Color.rgb(255, 77, 61)
        private val COLOR_SUCCESS = Color.rgb(76, 195, 138)
        private val COLOR_WARN = Color.rgb(255, 136, 38)
        private val COLOR_TEXT_PRIMARY = Color.rgb(225, 225, 225)
        private val COLOR_TEXT_SECONDARY = Color.rgb(135, 135, 135)
        private val COLOR_TEXT_MUTED = Color.rgb(106, 106, 106)

        private fun isNetworkConnected(context: Context): Boolean {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return true
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }

        @Volatile private var lastSnapshotHash: Int = 0

        fun refreshAll(context: Context, force: Boolean = false) {
            val appContext = context.applicationContext
            widgetScope.launch {
                refreshAllBlocking(appContext, force)
            }
        }

        private val REFRESH_LOCK = Any()

        /** Serialized: each refresh loads the snapshot inside the lock, so the last one shown is the newest. */
        private fun refreshAllBlocking(appContext: Context, force: Boolean) {
            synchronized(REFRESH_LOCK) { refreshAllLocked(appContext, force) }
        }

        private fun refreshAllLocked(appContext: Context, force: Boolean) {
            val manager = AppWidgetManager.getInstance(appContext)
            val ids = manager.getAppWidgetIds(
                ComponentName(appContext, MonthlyUsageWidgetProvider::class.java),
            )
            if (ids.isEmpty()) return
            scheduleMidnightRefresh(appContext)

            val snapshot = WidgetSnapshot.load(appContext)
            val snapHash = snapshot.hashCode()
            if (!force && snapHash == lastSnapshotHash) return
            lastSnapshotHash = snapHash
            for (id in ids) {
                val options = manager.getAppWidgetOptions(id)
                val views = buildResponsiveRemoteViews(appContext, snapshot, options)
                manager.updateAppWidget(id, views)
            }
        }

        /**
         * Re-renders the widget just after midnight so the day count, daily budget and billing
         * cycle move on even when auto-sync is off. Inexact and non-waking: no special permission,
         * delivered at the first wake-up after midnight. Re-armed on every refresh.
         */
        private fun scheduleMidnightRefresh(context: Context) {
            val alarms = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val intent = Intent(context, MonthlyUsageWidgetProvider::class.java).setAction(ACTION_DAY_CHANGED)
            val pending = PendingIntent.getBroadcast(
                context,
                202,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val nextMidnight = LocalDate.now().plusDays(1).atStartOfDay(ZoneId.systemDefault())
                .toInstant().toEpochMilli() + 60_000L
            alarms.set(AlarmManager.RTC, nextMidnight, pending)
        }

        private fun buildResponsiveRemoteViews(
            context: Context,
            snapshot: WidgetSnapshot,
            options: Bundle,
        ): RemoteViews {
            // Render ONE shared gauge bitmap (capped at 2.25x DPI) instead of 3 separate bitmaps (-66% RAM/IPC).
            val cappedDensity = context.resources.displayMetrics.density.coerceAtMost(2.25f)
            val gaugeBmp = WidgetGraphicsRenderer.renderGaugeBitmap(
                sizePx = (106 * cappedDensity).toInt(),
                remainingPercent = if (snapshot.hasData) snapshot.remainingPercent.toFloat() else 0f,
                overLimit = snapshot.hasData && snapshot.isOverLimit,
            )

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val compact = buildCompactViews(context, snapshot, gaugeBmp)
                val medium = buildMediumViews(context, snapshot, gaugeBmp)
                val large = buildLargeViews(context, snapshot, gaugeBmp, cappedDensity)
                return RemoteViews(
                    mapOf(
                        SizeF(110f, 100f) to compact,
                        SizeF(230f, 100f) to medium,
                        SizeF(230f, 200f) to large,
                    ),
                )
            }

            val minW = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 250)
            val minH = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 110)
            return when {
                minW < 210 -> buildCompactViews(context, snapshot, gaugeBmp)
                minH >= 200 -> buildLargeViews(context, snapshot, gaugeBmp, cappedDensity)
                else -> buildMediumViews(context, snapshot, gaugeBmp)
            }
        }

        private fun openAppIntent(context: Context, openLogin: Boolean): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_OPEN_LOGIN, openLogin)
            }
            val requestCode = if (openLogin) 102 else 101
            return PendingIntent.getActivity(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        private fun refreshBroadcastIntent(context: Context): PendingIntent {
            val intent = Intent(context, MonthlyUsageWidgetProvider::class.java).apply {
                action = ACTION_WIDGET_REFRESH
            }
            return PendingIntent.getBroadcast(
                context,
                201,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        private fun gaugeHeadline(snapshot: WidgetSnapshot): Triple<String, String, Int> {
            if (!snapshot.hasData) {
                return Triple("MYTIM", "—", COLOR_TEXT_SECONDARY)
            }
            return if (snapshot.isOverLimit) {
                Triple(
                    "OLTRE",
                    "+${formatCompactGb(snapshot.overLimitGb)}",
                    COLOR_DANGER,
                )
            } else {
                Triple(
                    "RIMASTI",
                    formatCompactGb(snapshot.remainingGb),
                    COLOR_TEXT_PRIMARY,
                )
            }
        }

        private fun formatCompactGb(value: Double): String {
            val decimals = if (value >= 100.0) 1 else 2
            return VolumeParser.formatGb(value, decimals).removeSuffix(" GB")
        }

        private fun shortSyncStamp(lastSyncAt: String): String {
            // "28/11/2026 14:35" -> "28/11 14:35"
            if (lastSyncAt.length >= 16) {
                return "${lastSyncAt.substring(0, 5)} ${lastSyncAt.substring(11, 16)}"
            }
            return lastSyncAt
        }

        private fun bindCommonGauge(
            views: RemoteViews,
            snapshot: WidgetSnapshot,
            gaugeBmp: Bitmap,
        ) {
            views.setImageViewBitmap(R.id.widget_gauge_image, gaugeBmp)

            val (eyebrow, value, valueColor) = gaugeHeadline(snapshot)
            views.setTextViewText(R.id.widget_gauge_eyebrow, eyebrow)
            views.setTextColor(
                R.id.widget_gauge_eyebrow,
                if (snapshot.isOverLimit) COLOR_DANGER else COLOR_TEXT_MUTED,
            )
            views.setTextViewText(R.id.widget_gauge_value, value)
            views.setTextColor(R.id.widget_gauge_value, valueColor)
            views.setTextViewText(
                R.id.widget_gauge_unit,
                if (snapshot.hasData) "GB" else "",
            )
            views.setTextViewText(
                R.id.widget_gauge_pct,
                if (snapshot.hasData) VolumeParser.formatPercentIt(snapshot.remainingPercent) else "Collega",
            )
            views.setTextColor(
                R.id.widget_gauge_pct,
                if (snapshot.isOverLimit) COLOR_DANGER else COLOR_ACCENT,
            )
        }

        private fun buildCompactViews(
            context: Context,
            snapshot: WidgetSnapshot,
            gaugeBmp: Bitmap,
        ): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_monthly_compact)
            views.setOnClickPendingIntent(
                R.id.widget_root,
                openAppIntent(context, openLogin = !snapshot.hasData || snapshot.needsLogin),
            )
            views.setOnClickPendingIntent(R.id.widget_btn_refresh, refreshBroadcastIntent(context))
            bindCommonGauge(views, snapshot, gaugeBmp)

            val footer = when {
                snapshot.isSyncing -> "Aggiorno…"
                snapshot.needsLogin -> "Accedi MyTIM"
                !snapshot.hasData -> "Tocca per accedere"
                else -> snapshot.cycleLabel
            }
            views.setTextViewText(R.id.widget_cycle_label, footer)
            views.setTextColor(
                R.id.widget_cycle_label,
                when {
                    snapshot.isSyncing || snapshot.needsLogin -> COLOR_ACCENT
                    snapshot.isStale -> COLOR_WARN
                    else -> COLOR_TEXT_SECONDARY
                },
            )
            return views
        }

        private fun bindMediumDetails(
            context: Context,
            views: RemoteViews,
            snapshot: WidgetSnapshot,
            gaugeBmp: Bitmap,
        ) {
            views.setOnClickPendingIntent(
                R.id.widget_root,
                openAppIntent(context, openLogin = !snapshot.hasData || snapshot.needsLogin),
            )
            views.setOnClickPendingIntent(R.id.widget_btn_refresh, refreshBroadcastIntent(context))
            bindCommonGauge(views, snapshot, gaugeBmp)

            views.setTextViewText(R.id.widget_cycle_label, snapshot.cycleLabel)

            if (!snapshot.hasData) {
                views.setTextViewText(R.id.widget_used_value, "Collega MyTIM")
                views.setTextColor(R.id.widget_used_value, COLOR_TEXT_PRIMARY)
                views.setTextViewText(R.id.widget_limit_value, "")
                views.setTextViewText(R.id.widget_kpi1_val, "—")
                views.setTextColor(R.id.widget_kpi1_val, COLOR_TEXT_SECONDARY)
                views.setTextViewText(R.id.widget_kpi2_val, "—")
                views.setTextColor(R.id.widget_kpi2_val, COLOR_TEXT_SECONDARY)
                views.setTextViewText(
                    R.id.widget_footer_status,
                    if (snapshot.isSyncing) "Sincronizzazione in corso…" else "Tocca per accedere e scaricare i consumi",
                )
                views.setTextColor(R.id.widget_footer_status, COLOR_ACCENT)
                return
            }

            if (snapshot.isOverLimit) {
                views.setTextViewText(
                    R.id.widget_used_value,
                    "+${VolumeParser.formatGb(snapshot.overLimitGb, if (snapshot.overLimitGb >= 100.0) 1 else 2)}",
                )
                views.setTextColor(R.id.widget_used_value, COLOR_DANGER)
                views.setTextViewText(
                    R.id.widget_limit_value,
                    " oltre ${VolumeParser.formatGb(snapshot.limitGb, 0)}",
                )
            } else {
                views.setTextViewText(
                    R.id.widget_used_value,
                    VolumeParser.formatGb(snapshot.remainingGb, if (snapshot.remainingGb >= 100.0) 1 else 2),
                )
                views.setTextColor(
                    R.id.widget_used_value,
                    if (snapshot.remainingPercent <= 15.0) COLOR_WARN else COLOR_ACCENT,
                )
                views.setTextViewText(
                    R.id.widget_limit_value,
                    " / ${VolumeParser.formatGb(snapshot.limitGb, 0)} rimasti",
                )
            }

            // KPI 1: Margine / giorno
            val allowanceVal = when {
                snapshot.phase == PeriodPhase.PAST -> "Concluso"
                snapshot.isOverLimit -> "Oltre soglia"
                else -> "${VolumeParser.formatGb(snapshot.dailyAllowanceGb, 1)}/g"
            }
            views.setTextViewText(R.id.widget_kpi1_val, allowanceVal)
            views.setTextColor(
                R.id.widget_kpi1_val,
                if (snapshot.isOverLimit) COLOR_DANGER else COLOR_ACCENT,
            )

            // KPI 2: Proiezione fine ciclo
            val projVal = if (snapshot.elapsedDays <= 0) {
                "—"
            } else {
                "~${VolumeParser.formatGb(snapshot.projectedTotalGb, 0)}"
            }
            views.setTextViewText(R.id.widget_kpi2_val, projVal)
            views.setTextColor(
                R.id.widget_kpi2_val,
                when {
                    snapshot.elapsedDays <= 0 -> COLOR_TEXT_SECONDARY
                    snapshot.projectedOverLimit -> COLOR_DANGER
                    else -> COLOR_SUCCESS
                },
            )

            // Footer status
            val avgStr = "${VolumeParser.formatGb(snapshot.avgDailyGb, 1)}/g"
            val (footerText, footerColor) = when {
                snapshot.isSyncing -> "Aggiornamento in corso…" to COLOR_ACCENT
                snapshot.needsLogin -> "Sessione scaduta · Tocca per accedere" to COLOR_ACCENT
                snapshot.lastError.isNotEmpty() -> "Errore sync · Media $avgStr" to COLOR_WARN
                snapshot.lastSyncAt.isNotEmpty() -> {
                    val stamp = shortSyncStamp(snapshot.lastSyncAt)
                    "Media $avgStr · Agg. $stamp" to if (snapshot.isStale) COLOR_WARN else COLOR_TEXT_MUTED
                }
                else -> "Media $avgStr" to COLOR_TEXT_MUTED
            }
            views.setTextViewText(R.id.widget_footer_status, footerText)
            views.setTextColor(R.id.widget_footer_status, footerColor)
        }

        private fun buildMediumViews(
            context: Context,
            snapshot: WidgetSnapshot,
            gaugeBmp: Bitmap,
        ): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_monthly_medium)
            bindMediumDetails(context, views, snapshot, gaugeBmp)
            return views
        }

        private fun buildLargeViews(
            context: Context,
            snapshot: WidgetSnapshot,
            gaugeBmp: Bitmap,
            cappedDensity: Float,
        ): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_monthly_large)
            bindMediumDetails(context, views, snapshot, gaugeBmp)

            val budgetText = "Budget ${VolumeParser.formatGb(snapshot.idealDailyBudgetGb, 1)}/g"
            views.setTextViewText(R.id.widget_chart_budget, budgetText)

            if (snapshot.hasData && snapshot.recentPoints.isNotEmpty()) {
                val chartBmp = WidgetGraphicsRenderer.renderMiniBarChartBitmap(
                    widthPx = (300 * cappedDensity).toInt(),
                    heightPx = (88 * cappedDensity).toInt(),
                    points = snapshot.recentPoints,
                    dailyBudgetGb = snapshot.idealDailyBudgetGb,
                    density = cappedDensity,
                )
                views.setImageViewBitmap(R.id.widget_chart_image, chartBmp)
                views.setViewVisibility(R.id.widget_chart_image, View.VISIBLE)
                views.setViewVisibility(R.id.widget_chart_empty, View.GONE)
            } else {
                views.setViewVisibility(R.id.widget_chart_image, View.GONE)
                views.setViewVisibility(R.id.widget_chart_empty, View.VISIBLE)
            }
            return views
        }
    }
}
