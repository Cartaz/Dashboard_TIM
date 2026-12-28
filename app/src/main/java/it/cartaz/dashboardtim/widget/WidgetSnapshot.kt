package it.cartaz.dashboardtim.widget

import android.content.Context
import it.cartaz.dashboardtim.DashboardTimApplication
import it.cartaz.dashboardtim.core.ChartPoint
import it.cartaz.dashboardtim.core.DateRanges
import it.cartaz.dashboardtim.core.PeriodPhase
import it.cartaz.dashboardtim.core.SummaryBuilder
import java.time.LocalDate

data class WidgetSnapshot(
    val hasData: Boolean,
    val cycleLabel: String,
    val remainingGb: Double,
    val overLimitGb: Double,
    val limitGb: Double,
    val remainingPercent: Double,
    val isOverLimit: Boolean,
    val avgDailyGb: Double,
    val dailyAllowanceGb: Double,
    val projectedTotalGb: Double,
    val projectedOverLimit: Boolean,
    val idealDailyBudgetGb: Double,
    val elapsedDays: Int,
    val phase: PeriodPhase,
    val lastSyncAt: String,
    val isStale: Boolean,
    val isSyncing: Boolean,
    val needsLogin: Boolean,
    val lastError: String,
    val recentPoints: List<ChartPoint>,
) {
    companion object {
        fun load(context: Context, includeChart: Boolean = true): WidgetSnapshot {
            val app = context.applicationContext as DashboardTimApplication
            val settings = app.settingsStore.load()
            val storage = app.storage
            val status = app.widgetStatusStore

            val today = LocalDate.now()
            val (startDate, endDate) = DateRanges.billingCycleForDate(today, settings.renewalDay, 0)
            val cycleLabel = DateRanges.formatRangeShortIt(startDate, endDate)

            var dbError = false
            // Lazy fallback avoids KeyStore/session lookup and sim_lines query when activeMsisdn is configured.
            val msisdn = settings.activeMsisdn
                .ifEmpty { app.sessionStore.loadSession().msisdn }
                .ifEmpty {
                    try {
                        storage.listSimLines().firstOrNull()?.msisdn.orEmpty()
                    } catch (_: Exception) {
                        dbError = true
                        ""
                    }
                }

            val dbSnap = msisdn.takeIf { it.isNotEmpty() }?.let {
                try {
                    storage.readWidgetCycleSnapshot(
                        msisdn = it,
                        startDate = startDate,
                        endDate = endDate,
                        limitGb = settings.monthlyLimitGb,
                        today = today,
                    )
                } catch (_: Exception) {
                    dbError = true
                    null
                }
            }

            val hasData = dbSnap?.hasData ?: false
            val lastSyncAt = dbSnap?.lastSyncAt.orEmpty()
            val summary = dbSnap?.summary ?: SummaryBuilder.buildPeriodSummaryFromMap(
                startDate, endDate, settings.monthlyLimitGb, emptyMap(), today, null,
            )

            val isStale = summary.isStale(hasData, today)
            val effectiveError = status.lastError.ifEmpty { if (dbError) "Errore archivio" else "" }

            // Skip formatting 30-day ChartPoints when no large widget needs the bar chart or archive is empty.
            val recentPoints = if (includeChart && hasData) {
                val allPoints = SummaryBuilder.buildChartPoints(summary, today)
                val todayIso = DateRanges.formatDateIso(today)
                val upToToday = allPoints.filter { it.isoDate <= todayIso }
                when {
                    upToToday.size >= 14 -> upToToday.takeLast(14)
                    allPoints.size >= 14 -> allPoints.take(14)
                    else -> allPoints
                }
            } else {
                emptyList()
            }

            return WidgetSnapshot(
                hasData = hasData,
                cycleLabel = cycleLabel,
                remainingGb = summary.remainingGb(),
                overLimitGb = summary.overLimitGb(),
                limitGb = summary.limitGb,
                remainingPercent = summary.remainingPercent(),
                isOverLimit = summary.isOverLimit(),
                avgDailyGb = summary.avgDailyGb(),
                dailyAllowanceGb = summary.dailyAllowanceRemainingGb(),
                projectedTotalGb = summary.projectedTotalGb(),
                projectedOverLimit = summary.isProjectedOverLimit(),
                idealDailyBudgetGb = summary.idealDailyBudgetGb(),
                elapsedDays = summary.elapsedDays,
                phase = summary.phase,
                lastSyncAt = lastSyncAt,
                isStale = isStale,
                isSyncing = status.isSyncing,
                needsLogin = status.needsLogin,
                lastError = effectiveError,
                recentPoints = recentPoints,
            )
        }
    }
}
