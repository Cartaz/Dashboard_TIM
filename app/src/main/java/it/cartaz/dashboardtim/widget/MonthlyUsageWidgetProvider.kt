package it.cartaz.dashboardtim.widget

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.toArgb
import it.cartaz.dashboardtim.DashboardTimApplication
import it.cartaz.dashboardtim.MainActivity
import it.cartaz.dashboardtim.R
import it.cartaz.dashboardtim.core.ChartPoint
import it.cartaz.dashboardtim.core.PeriodPhase
import it.cartaz.dashboardtim.core.VolumeParser
import it.cartaz.dashboardtim.data.SyncService
import it.cartaz.dashboardtim.sync.SyncScheduler
import it.cartaz.dashboardtim.ui.theme.TimPalette
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil

/**
 * Responsive Home Screen Widget showing monthly MyTIM usage (2x2 compact, 4x2 medium, 4x3+ large).
 * Designed for Pixel Launcher with Android 12+ responsive RemoteViews and one-tap refresh.
 */
class MonthlyUsageWidgetProvider : AppWidgetProvider() {

    internal data class GaugeRenderKey(
        val sizePx: Int,
        val remainingPercent: Float,
        val overLimit: Boolean,
    ) {
        companion object {
            fun of(sizePx: Int, remainingPercent: Float, overLimit: Boolean): GaugeRenderKey {
                val normPct = if (remainingPercent == 0f) 0f else remainingPercent
                return GaugeRenderKey(sizePx, normPct, overLimit)
            }
        }
    }

    internal data class ChartRenderKey(
        val widthPx: Int,
        val heightPx: Int,
        val dailyBudgetGb: Double,
        val density: Float,
        val points: List<ChartPoint>,
    )

    private fun launchAsync(block: () -> Unit) {
        val pending = goAsync()
        widgetScope.launch {
            try {
                block()
            } finally {
                pending.finish()
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_WIDGET_REFRESH -> launchAsync {
                val app = context.applicationContext as DashboardTimApplication
                val status = app.widgetStatusStore
                if (status.needsLogin || !app.sessionStore.hasSavedSessionFile()) {
                    if (!status.needsLogin || status.isSyncing || status.lastError.isNotEmpty()) {
                        status.markNeedsLogin()
                    }
                    refreshAllBlocking(app, force = false)
                    return@launchAsync
                }
                if (isNetworkConnected(app)) {
                    if (!status.tryBeginWidgetSync { SyncService.isSyncInProgress() }) return@launchAsync
                    SyncScheduler.enqueueImmediateWidgetSync(app)
                } else {
                    if (status.isSyncingInCurrentProcess || SyncService.isSyncInProgress()) return@launchAsync
                    status.markSyncError("Nessuna connessione")
                }
                refreshAllBlocking(app, force = false)
            }

            ACTION_DAY_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_BOOT_COMPLETED,
            -> launchAsync {
                refreshAllBlocking(context.applicationContext, force = true, forceRescheduleAlarm = true)
            }

            Intent.ACTION_MY_PACKAGE_REPLACED -> launchAsync {
                val app = context.applicationContext as DashboardTimApplication
                val interval = if (app.sessionStore.hasSavedSessionFile() && !app.widgetStatusStore.needsLogin) {
                    app.settingsStore.load().autoSyncIntervalHours
                } else {
                    0
                }
                SyncScheduler.schedulePeriodicSync(app, interval, replaceExisting = true)
                refreshAllBlocking(app, force = true, forceRescheduleAlarm = true)
            }
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) = launchAsync {
        updateWidgetsBlocking(context.applicationContext, appWidgetManager, appWidgetIds)
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Only re-push on API 31+ when a widget grows into the large bucket without a chart yet.
            if (!optionsNeedLarge(newOptions) || appWidgetId in widgetsWithLarge) return
            launchAsync {
                refreshAllBlocking(context.applicationContext, force = true, forceIncludeLarge = true)
            }
            return
        }
        launchAsync {
            updateSingleWidgetOptionsBlocking(
                context.applicationContext,
                appWidgetManager,
                appWidgetId,
                newOptions,
            )
        }
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        super.onDeleted(context, appWidgetIds)
        widgetsWithLarge.removeAll(appWidgetIds.toSet())
        if (widgetsWithLarge.isEmpty()) {
            synchronized(REFRESH_LOCK) {
                cachedChartKey = null
                cachedChartBmp = null
            }
        }
    }

    override fun onDisabled(context: Context) = launchAsync {
        cancelMidnightRefreshIfNoWidgets(context.applicationContext)
    }

    companion object {
        const val ACTION_WIDGET_REFRESH = "it.cartaz.dashboardtim.ACTION_WIDGET_REFRESH"

        /** Sent by our own midnight alarm: `DATE_CHANGED` never reaches manifest receivers on API 26+. */
        private const val ACTION_DAY_CHANGED = "it.cartaz.dashboardtim.ACTION_DAY_CHANGED"
        private val widgetScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        private val COLOR_ACCENT = TimPalette.Accent.toArgb()
        private val COLOR_DANGER = TimPalette.Danger.toArgb()
        private val COLOR_SUCCESS = TimPalette.Success.toArgb()
        private val COLOR_WARN = TimPalette.GaugeWarn.toArgb()
        private val COLOR_TEXT_PRIMARY = TimPalette.TextPrimary.toArgb()
        private val COLOR_TEXT_SECONDARY = TimPalette.TextSecondary.toArgb()
        private val COLOR_TEXT_MUTED = TimPalette.TextMuted.toArgb()

        private fun isNetworkConnected(context: Context): Boolean {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return true
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }

        private var lastSnapshot: WidgetSnapshot? = null
        private var scheduledMidnightEpochMs: Long = 0L
        private val widgetsWithLarge = ConcurrentHashMap.newKeySet<Int>()
        private var cachedGaugeKey: GaugeRenderKey? = null
        private var cachedGaugeBmp: Bitmap? = null
        private var cachedChartKey: ChartRenderKey? = null
        private var cachedChartBmp: Bitmap? = null

        private fun clearBitmapCachesLocked() {
            cachedGaugeKey = null
            cachedGaugeBmp = null
            cachedChartKey = null
            cachedChartBmp = null
        }

        /** Releases cached widget bitmaps under system memory pressure. */
        fun clearBitmapCaches() = synchronized(REFRESH_LOCK) {
            clearBitmapCachesLocked()
        }

        fun refreshAll(context: Context, force: Boolean = false) {
            val appContext = context.applicationContext
            widgetScope.launch {
                refreshAllBlocking(appContext, force)
            }
        }

        /**
         * Re-arms the midnight alarm if cleared by a Force Stop, without querying SQLite or
         * rendering bitmaps when the PendingIntent is already present.
         */
        fun ensureMidnightAlarmIfMissing(context: Context) {
            val appContext = context.applicationContext
            synchronized(REFRESH_LOCK) {
                val intent = Intent(appContext, MonthlyUsageWidgetProvider::class.java)
                    .setAction(ACTION_DAY_CHANGED)
                val existing = PendingIntent.getBroadcast(
                    appContext,
                    202,
                    intent,
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
                )
                if (existing != null) return
                val manager = AppWidgetManager.getInstance(appContext)
                val ids = manager.getAppWidgetIds(
                    ComponentName(appContext, MonthlyUsageWidgetProvider::class.java),
                )
                if (ids.isNotEmpty()) {
                    scheduleMidnightRefresh(appContext, forceReschedule = true)
                }
            }
        }

        private val REFRESH_LOCK = Any()

        /** Serialized: each refresh loads the snapshot inside the lock, so the last one shown is the newest. */
        private fun refreshAllBlocking(
            appContext: Context,
            force: Boolean,
            forceRescheduleAlarm: Boolean = false,
            forceIncludeLarge: Boolean = false,
        ) {
            synchronized(REFRESH_LOCK) {
                refreshAllLocked(appContext, force, forceRescheduleAlarm, forceIncludeLarge)
            }
        }

        private fun updateWidgetsBlocking(
            appContext: Context,
            manager: AppWidgetManager,
            targetIds: IntArray,
        ) {
            if (targetIds.isEmpty()) return
            synchronized(REFRESH_LOCK) {
                scheduleMidnightRefresh(appContext)
                val optionsById = targetIds.associateWith { manager.getAppWidgetOptions(it) }
                val includeLarge = anyWidgetNeedsLarge(optionsById.values)
                val snapshot = WidgetSnapshot.load(appContext, includeChart = includeLarge)
                pushViewsToWidgets(appContext, manager, targetIds, snapshot, includeLarge = includeLarge, optionsById = optionsById)
                val allIds = manager.getAppWidgetIds(
                    ComponentName(appContext, MonthlyUsageWidgetProvider::class.java),
                )
                if (allIds.isNotEmpty() && allIds.all { it in targetIds }) {
                    if (!includeLarge) {
                        cachedChartKey = null
                        cachedChartBmp = null
                    }
                    lastSnapshot = snapshot
                } else if (lastSnapshot != null && lastSnapshot != snapshot) {
                    lastSnapshot = null
                }
            }
        }

        private fun updateSingleWidgetOptionsBlocking(
            appContext: Context,
            manager: AppWidgetManager,
            appWidgetId: Int,
            newOptions: Bundle,
        ) {
            synchronized(REFRESH_LOCK) {
                scheduleMidnightRefresh(appContext)
                val needsChart = legacyNeedsLarge(newOptions)
                val snapshot = WidgetSnapshot.load(appContext, includeChart = needsChart)
                val cappedDensity = appContext.resources.displayMetrics.density.coerceAtMost(2.25f)
                val gaugeBmp = renderSharedGaugeLocked(snapshot, cappedDensity)
                val openIntent = openAppIntent(appContext, openLogin = !snapshot.hasData || snapshot.needsLogin)
                val refreshIntent = refreshBroadcastIntent(appContext)
                val views = buildLegacyRemoteViews(
                    context = appContext,
                    snapshot = snapshot,
                    options = newOptions,
                    gaugeBmp = gaugeBmp,
                    cappedDensity = cappedDensity,
                    openIntent = openIntent,
                    refreshIntent = refreshIntent,
                )
                manager.updateAppWidget(appWidgetId, views)
                // Partial update: never overwrite lastSnapshot with a single widget's render.
                if (lastSnapshot != null && lastSnapshot != snapshot) {
                    lastSnapshot = null
                }
            }
        }

        private fun cancelMidnightRefreshIfNoWidgets(appContext: Context) {
            synchronized(REFRESH_LOCK) {
                val manager = AppWidgetManager.getInstance(appContext)
                val ids = manager.getAppWidgetIds(
                    ComponentName(appContext, MonthlyUsageWidgetProvider::class.java),
                )
                if (ids.isNotEmpty()) return
                lastSnapshot = null
                scheduledMidnightEpochMs = 0L
                widgetsWithLarge.clear()
                clearBitmapCachesLocked()
                val alarms = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
                val intent = Intent(appContext, MonthlyUsageWidgetProvider::class.java)
                    .setAction(ACTION_DAY_CHANGED)
                val pending = PendingIntent.getBroadcast(
                    appContext,
                    202,
                    intent,
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
                )
                if (pending != null) {
                    alarms?.cancel(pending)
                    pending.cancel()
                }
            }
        }

        private fun refreshAllLocked(
            appContext: Context,
            force: Boolean,
            forceRescheduleAlarm: Boolean = false,
            forceIncludeLarge: Boolean = false,
        ) {
            val manager = AppWidgetManager.getInstance(appContext)
            val ids = manager.getAppWidgetIds(
                ComponentName(appContext, MonthlyUsageWidgetProvider::class.java),
            )
            if (ids.isEmpty()) {
                lastSnapshot = null
                scheduledMidnightEpochMs = 0L
                widgetsWithLarge.clear()
                clearBitmapCachesLocked()
                return
            }
            widgetsWithLarge.retainAll(ids.toSet())
            scheduleMidnightRefresh(appContext, forceReschedule = forceRescheduleAlarm)

            val optionsById = ids.associateWith { manager.getAppWidgetOptions(it) }
            val includeLarge = forceIncludeLarge || anyWidgetNeedsLarge(optionsById.values)
            if (!includeLarge) {
                // Release cached ~522 KB chart bitmap immediately if no placed widget fits large size.
                cachedChartKey = null
                cachedChartBmp = null
            }

            val snapshot = WidgetSnapshot.load(appContext, includeChart = includeLarge)
            if (!force && snapshot == lastSnapshot) return
            pushViewsToWidgets(appContext, manager, ids, snapshot, includeLarge = includeLarge, optionsById = optionsById)
            lastSnapshot = snapshot
        }

        private fun pushViewsToWidgets(
            appContext: Context,
            manager: AppWidgetManager,
            ids: IntArray,
            snapshot: WidgetSnapshot,
            includeLarge: Boolean,
            optionsById: Map<Int, Bundle>,
        ) {
            val cappedDensity = appContext.resources.displayMetrics.density.coerceAtMost(2.25f)
            val gaugeBmp = renderSharedGaugeLocked(snapshot, cappedDensity)
            val openIntent = openAppIntent(appContext, openLogin = !snapshot.hasData || snapshot.needsLogin)
            val refreshIntent = refreshBroadcastIntent(appContext)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val views = buildResponsiveRemoteViewsApi31(
                    context = appContext,
                    snapshot = snapshot,
                    gaugeBmp = gaugeBmp,
                    cappedDensity = cappedDensity,
                    openIntent = openIntent,
                    refreshIntent = refreshIntent,
                    includeLarge = includeLarge,
                )
                manager.updateAppWidget(ids, views)
                if (includeLarge) {
                    widgetsWithLarge.addAll(ids.asList())
                } else {
                    widgetsWithLarge.removeAll(ids.toSet())
                }
                return
            }

            for (id in ids) {
                val options = optionsById[id] ?: manager.getAppWidgetOptions(id)
                val views = buildLegacyRemoteViews(
                    context = appContext,
                    snapshot = snapshot,
                    options = options,
                    gaugeBmp = gaugeBmp,
                    cappedDensity = cappedDensity,
                    openIntent = openIntent,
                    refreshIntent = refreshIntent,
                )
                manager.updateAppWidget(id, views)
            }
        }

        private fun anyWidgetNeedsLarge(optionsList: Collection<Bundle>): Boolean =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                optionsList.any { optionsNeedLarge(it) }
            } else {
                optionsList.any { legacyNeedsLarge(it) }
            }

        /** Matches [buildLegacyRemoteViews] breakpoint so API < 31 large widgets never miss chart points. */
        internal fun legacyNeedsLarge(minW: Int, minH: Int): Boolean =
            minW >= 210 && minH >= 200

        private fun legacyNeedsLarge(options: Bundle): Boolean {
            val minW = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 250)
            val minH = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 110)
            return legacyNeedsLarge(minW, minH)
        }

        /**
         * Matches AOSP `RemoteViews.fitsIn` (`ceil(dim) + 1 >= idealDim`) for the `230x200dp`
         * large breakpoint so 2x2 / 4x2 placements skip the ~522 KB chart bitmap and Binder bytes.
         */
        internal fun fitsLargeSize(widthDp: Float, heightDp: Float): Boolean =
            ceil(widthDp) + 1f >= 230f && ceil(heightDp) + 1f >= 200f

        private fun optionsNeedLarge(options: Bundle): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val sizes: List<SizeF>? = runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        options.getParcelableArrayList(
                            AppWidgetManager.OPTION_APPWIDGET_SIZES,
                            SizeF::class.java,
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        options.getParcelableArrayList<SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES)
                    }
                }.getOrNull()
                if (!sizes.isNullOrEmpty()) {
                    return sizes.any { fitsLargeSize(it.width, it.height) }
                }
            }
            val maxW = maxOf(
                options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0),
                options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0),
            )
            val maxH = maxOf(
                options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0),
                options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0),
            )
            // Fresh placement or unknown launcher options: include large to avoid missing the chart.
            if (maxW <= 0 || maxH <= 0) return true
            return fitsLargeSize(maxW.toFloat(), maxH.toFloat())
        }

        /**
         * Re-renders the widget just after midnight so the day count, daily budget and billing
         * cycle move on even when auto-sync is off. Inexact and non-waking: no special permission,
         * delivered at the first wake-up after midnight. Re-armed on every refresh.
         */
        private fun scheduleMidnightRefresh(context: Context, forceReschedule: Boolean = false) {
            val nextMidnight = LocalDate.now().plusDays(1).atStartOfDay(ZoneId.systemDefault())
                .toInstant().toEpochMilli() + 60_000L
            if (!forceReschedule && nextMidnight == scheduledMidnightEpochMs) return
            val alarms = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val intent = Intent(context, MonthlyUsageWidgetProvider::class.java).setAction(ACTION_DAY_CHANGED)
            val pending = PendingIntent.getBroadcast(
                context,
                202,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            alarms.set(AlarmManager.RTC, nextMidnight, pending)
            scheduledMidnightEpochMs = nextMidnight
        }

        private fun renderSharedGaugeLocked(snapshot: WidgetSnapshot, cappedDensity: Float): Bitmap {
            val sizePx = (106 * cappedDensity).toInt()
            val remPct = if (snapshot.hasData) snapshot.remainingPercent.toFloat() else 0f
            val overLimit = snapshot.hasData && snapshot.isOverLimit
            val key = GaugeRenderKey.of(sizePx, remPct, overLimit)
            val cached = cachedGaugeBmp
            if (cached != null && !cached.isRecycled && cachedGaugeKey == key) {
                return cached
            }
            return WidgetGraphicsRenderer.renderGaugeBitmap(
                sizePx = sizePx,
                remainingPercent = remPct,
                overLimit = overLimit,
            ).also { bmp ->
                cachedGaugeKey = key
                cachedGaugeBmp = bmp
            }
        }

        private fun renderSharedChartLocked(snapshot: WidgetSnapshot, cappedDensity: Float): Bitmap {
            val widthPx = (300 * cappedDensity).toInt()
            val heightPx = (88 * cappedDensity).toInt()
            val key = ChartRenderKey(
                widthPx = widthPx,
                heightPx = heightPx,
                dailyBudgetGb = snapshot.idealDailyBudgetGb,
                density = cappedDensity,
                points = snapshot.recentPoints,
            )
            val cached = cachedChartBmp
            if (cached != null && !cached.isRecycled && cachedChartKey == key) {
                return cached
            }
            return WidgetGraphicsRenderer.renderMiniBarChartBitmap(
                widthPx = widthPx,
                heightPx = heightPx,
                points = snapshot.recentPoints,
                dailyBudgetGb = snapshot.idealDailyBudgetGb,
                density = cappedDensity,
            ).also { bmp ->
                cachedChartKey = key
                cachedChartBmp = bmp
            }
        }

        @RequiresApi(Build.VERSION_CODES.S)
        private fun buildResponsiveRemoteViewsApi31(
            context: Context,
            snapshot: WidgetSnapshot,
            gaugeBmp: Bitmap,
            cappedDensity: Float,
            openIntent: PendingIntent,
            refreshIntent: PendingIntent,
            includeLarge: Boolean,
        ): RemoteViews {
            val compact = buildCompactViews(context, snapshot, gaugeBmp, openIntent, refreshIntent)
            val medium = buildMediumViews(context, snapshot, gaugeBmp, openIntent, refreshIntent)
            val mapping = LinkedHashMap<SizeF, RemoteViews>(if (includeLarge) 3 else 2)
            mapping[SizeF(110f, 100f)] = compact
            mapping[SizeF(230f, 100f)] = medium
            if (includeLarge) {
                mapping[SizeF(230f, 200f)] = buildLargeViews(
                    context,
                    snapshot,
                    gaugeBmp,
                    cappedDensity,
                    openIntent,
                    refreshIntent,
                )
            }
            return RemoteViews(mapping)
        }

        private fun buildLegacyRemoteViews(
            context: Context,
            snapshot: WidgetSnapshot,
            options: Bundle,
            gaugeBmp: Bitmap,
            cappedDensity: Float,
            openIntent: PendingIntent,
            refreshIntent: PendingIntent,
        ): RemoteViews {
            val minW = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 250)
            val minH = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 110)
            return when {
                minW < 210 -> buildCompactViews(context, snapshot, gaugeBmp, openIntent, refreshIntent)
                minH >= 200 -> buildLargeViews(context, snapshot, gaugeBmp, cappedDensity, openIntent, refreshIntent)
                else -> buildMediumViews(context, snapshot, gaugeBmp, openIntent, refreshIntent)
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

        private fun adaptiveDecimals(value: Double): Int = if (value >= 100.0) 1 else 2

        private fun formatCompactGb(value: Double): String =
            StringBuilder(8).also { VolumeParser.appendFixedDecimal(it, value, adaptiveDecimals(value), ',') }.toString()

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
            openIntent: PendingIntent,
            refreshIntent: PendingIntent,
        ): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_monthly_compact)
            views.setOnClickPendingIntent(R.id.widget_root, openIntent)
            views.setOnClickPendingIntent(
                R.id.widget_btn_refresh,
                if (snapshot.needsLogin) openIntent else refreshIntent,
            )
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
            views: RemoteViews,
            snapshot: WidgetSnapshot,
            gaugeBmp: Bitmap,
            openIntent: PendingIntent,
            refreshIntent: PendingIntent,
        ) {
            views.setOnClickPendingIntent(R.id.widget_root, openIntent)
            views.setOnClickPendingIntent(
                R.id.widget_btn_refresh,
                if (snapshot.needsLogin) openIntent else refreshIntent,
            )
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
                    "+${VolumeParser.formatGb(snapshot.overLimitGb, adaptiveDecimals(snapshot.overLimitGb))}",
                )
                views.setTextColor(R.id.widget_used_value, COLOR_DANGER)
                views.setTextViewText(
                    R.id.widget_limit_value,
                    " oltre ${VolumeParser.formatGb(snapshot.limitGb, 0)}",
                )
            } else {
                views.setTextViewText(
                    R.id.widget_used_value,
                    VolumeParser.formatGb(snapshot.remainingGb, adaptiveDecimals(snapshot.remainingGb)),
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
            openIntent: PendingIntent,
            refreshIntent: PendingIntent,
        ): RemoteViews = RemoteViews(context.packageName, R.layout.widget_monthly_medium).also {
            bindMediumDetails(it, snapshot, gaugeBmp, openIntent, refreshIntent)
        }

        private fun buildLargeViews(
            context: Context,
            snapshot: WidgetSnapshot,
            gaugeBmp: Bitmap,
            cappedDensity: Float,
            openIntent: PendingIntent,
            refreshIntent: PendingIntent,
        ): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_monthly_large)
            bindMediumDetails(views, snapshot, gaugeBmp, openIntent, refreshIntent)

            val budgetText = "Budget ${VolumeParser.formatGb(snapshot.idealDailyBudgetGb, 1)}/g"
            views.setTextViewText(R.id.widget_chart_budget, budgetText)

            if (snapshot.hasData && snapshot.recentPoints.isNotEmpty()) {
                val chartBmp = renderSharedChartLocked(snapshot, cappedDensity)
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
