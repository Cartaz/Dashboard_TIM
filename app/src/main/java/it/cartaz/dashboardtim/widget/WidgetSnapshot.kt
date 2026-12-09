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
    val msisdn: String,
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
    val remainingDays: Int,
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
        fun load(context: Context): WidgetSnapshot {
            val app = context.applicationContext as DashboardTimApplication
            val settings = app.settingsStore.load()
            val session = app.sessionStore.loadSession()
            val storage = app.storage
            val status = app.widgetStatusStore

            val today = LocalDate.now()
            val (startDate, endDate) = DateRanges.billingCycleForDate(today, settings.renewalDay, 0)
            val cycleLabel = DateRanges.formatRangeShortIt(startDate, endDate)

            val simLines = runCatching { storage.listSimLines() }.getOrDefault(emptyList())
            val msisdn = settings.activeMsisdn
                .ifEmpty { session.msisdn }
                .ifEmpty { simLines.firstOrNull()?.msisdn.orEmpty() }

            val totalCount = if (msisdn.isNotEmpty()) {
                runCatching { storage.countMovements(msisdn) }.getOrDefault(0L)
            } else {
                0L
            }
            val hasData = totalCount > 0L
            val lastSyncAt = if (msisdn.isNotEmpty()) {
                runCatching { storage.lastSync(msisdn) }.getOrDefault("")
            } else {
                ""
            }
            val bounds = if (msisdn.isNotEmpty()) {
                runCatching { storage.dataDateBounds(msisdn) }.getOrDefault(null to null)
            } else {
                null to null
            }

            val lastSyncDate = lastSyncAt.take(10).let(DateRanges::parseUserDate)
            val coveredTo = listOfNotNull(lastSyncDate, bounds.second).maxOrNull()

            val summary = if (msisdn.isNotEmpty()) {
                runCatching {
                    storage.buildPeriodSummary(
                        msisdn = msisdn,
                        startDate = startDate,
                        endDate = endDate,
                        limitGb = settings.monthlyLimitGb,
                        today = today,
                        lastSync = coveredTo,
                    )
                }.getOrElse {
                    SummaryBuilder.buildPeriodSummaryFromMap(
                        startDate, endDate, settings.monthlyLimitGb, emptyMap(), today, null,
                    )
                }
            } else {
                SummaryBuilder.buildPeriodSummaryFromMap(
                    startDate, endDate, settings.monthlyLimitGb, emptyMap(), today, null,
                )
            }

            val isStale = hasData &&
                summary.phase == PeriodPhase.CURRENT &&
                summary.dataThrough.isBefore(today)

            // Take up to last 14 days up to today (or end of cycle) for the large widget chart
            val allPoints = SummaryBuilder.buildChartPoints(summary, today)
            val todayIso = DateRanges.formatDateIso(today)
            val upToToday = allPoints.filter { it.isoDate <= todayIso }
            val recentPoints = when {
                upToToday.size >= 14 -> upToToday.takeLast(14)
                allPoints.size >= 14 -> allPoints.take(14)
                else -> allPoints
            }

            return WidgetSnapshot(
                hasData = hasData,
                msisdn = msisdn,
                cycleLabel = cycleLabel,
                remainingGb = summary.remainingGb(),
                overLimitGb = summary.overLimitGb(),
                limitGb = summary.limitGb,
                remainingPercent = summary.remainingPercent(),
                isOverLimit = summary.isOverLimit(),
                avgDailyGb = summary.avgDailyGb(),
                dailyAllowanceGb = summary.dailyAllowanceRemainingGb(),
                projectedTotalGb = summary.projectedTotalGb(),
                projectedOverLimit = summary.elapsedDays > 0 && summary.projectedTotalGb() > summary.limitGb,
                idealDailyBudgetGb = summary.idealDailyBudgetGb(),
                remainingDays = summary.remainingDays,
                elapsedDays = summary.elapsedDays,
                phase = summary.phase,
                lastSyncAt = lastSyncAt,
                isStale = isStale,
                isSyncing = status.isSyncing,
                needsLogin = status.needsLogin,
                lastError = status.lastError,
                recentPoints = recentPoints,
            )
        }
    }
}
