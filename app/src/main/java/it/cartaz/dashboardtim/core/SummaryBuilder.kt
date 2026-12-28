package it.cartaz.dashboardtim.core

import java.time.LocalDate
import kotlin.math.ceil
import kotlin.math.max

object SummaryBuilder {

    fun computeCoveredTo(lastSyncAt: String, maxEventDate: LocalDate?): LocalDate? {
        val lastSyncDate = lastSyncAt.take(10).let(DateRanges::parseUserDate)
        return listOfNotNull(lastSyncDate, maxEventDate).maxOrNull()
    }

    /**
     * Builds a complete [PeriodSummary] for [startDate]..[endDate] inclusive from
     * sparse per-day aggregates, filling missing days with zero usage.
     */
    fun buildPeriodSummaryFromMap(
        startDate: LocalDate,
        endDate: LocalDate,
        limitGb: Double,
        byDate: Map<LocalDate, DailyUsage>,
        today: LocalDate,
        lastSync: LocalDate?,
    ): PeriodSummary {
        val daily = mutableListOf<DailyUsage>()
        if (!endDate.isBefore(startDate)) {
            var cursor = startDate
            while (!cursor.isAfter(endDate)) {
                val existing = byDate[cursor]
                if (existing != null) {
                    daily.add(existing)
                } else {
                    daily.add(
                        DailyUsage(
                            day = cursor,
                            totalBytes = 0L,
                            blockCount = 0L,
                            firstEventTime = "",
                            lastEventTime = "",
                        ),
                    )
                }
                cursor = cursor.plusDays(1)
            }
        }

        val totalBytes = daily.sumOf { it.totalBytes }
        val totalBlocks = daily.sumOf { it.blockCount }
        val totalDays = DateRanges.daysInclusive(startDate, endDate).coerceAtLeast(1)
        val dataThrough = if (lastSync != null) {
            minDate(lastSync, today)
        } else {
            minDate(startDate.minusDays(1), today)
        }
        val elapsedDays = DateRanges.daysInclusive(startDate, minDate(dataThrough, endDate))
        val phase = when {
            today.isBefore(startDate) -> PeriodPhase.FUTURE
            today.isAfter(endDate) -> PeriodPhase.PAST
            else -> PeriodPhase.CURRENT
        }
        val remainingDays = when {
            phase == PeriodPhase.PAST -> 0
            phase == PeriodPhase.CURRENT && elapsedDays == 0 -> DateRanges.daysInclusive(today, endDate)
            // Today is still running even when already synced: count it among the remaining days.
            phase == PeriodPhase.CURRENT ->
                DateRanges.daysInclusive(minDate(dataThrough.plusDays(1), today), endDate).coerceAtLeast(1)
            else -> totalDays
        }

        // Strict `>` keeps the earliest day on ties.
        var peakDay: DailyUsage? = null
        for (item in daily) {
            if (item.totalBytes > 0L) {
                val best = peakDay
                if (best == null || item.totalBytes > best.totalBytes) {
                    peakDay = item
                }
            }
        }

        return PeriodSummary(
            startDate = startDate,
            endDate = endDate,
            limitGb = limitGb,
            totalBytes = totalBytes,
            totalBlocks = totalBlocks,
            days = daily,
            phase = phase,
            dataThrough = dataThrough,
            elapsedDays = elapsedDays,
            totalDays = totalDays,
            remainingDays = remainingDays,
            peakDay = peakDay,
        )
    }

    /** Transforms daily usage into sorted/filtered rows for the daily detail list. */
    fun buildDailyRowItems(
        summary: PeriodSummary,
        today: LocalDate,
        sortMode: SortMode,
        hideZeroDays: Boolean,
    ): List<DailyRowItem> {
        val days = summary.days
        val dailyBudgetGb = summary.idealDailyBudgetGb()
        val peakDate = summary.peakDay?.day
        val filtered = ArrayList<DailyUsage>(days.size)
        for (d in days) {
            if (!hideZeroDays || d.totalBytes > 0L) filtered.add(d)
        }

        val maxGb = summary.peakDay?.totalGb() ?: 0.0
        val scaleMax = maxOf(maxGb, dailyBudgetGb, 1.0)

        when (sortMode) {
            SortMode.DATE_ASC -> filtered.sortBy { it.day }
            SortMode.USAGE_DESC -> filtered.sortWith { a, b ->
                val cmp = b.totalBytes.compareTo(a.totalBytes)
                if (cmp != 0) cmp else b.day.compareTo(a.day)
            }
            SortMode.DATE_DESC -> filtered.sortByDescending { it.day }
        }

        val out = ArrayList<DailyRowItem>(filtered.size)
        for (item in filtered) {
            val blocksLabel = if (item.blockCount == 0L) {
                when {
                    item.day.isAfter(today) -> "In arrivo"
                    item.day.isAfter(summary.dataThrough) -> "Non sincronizzato"
                    else -> "Nessun traffico"
                }
            } else {
                VolumeParser.formatBlocksLabel(item.blockCount)
            }

            val gb = item.totalGb()
            val ratio = if (gb > 0.0) (gb / scaleMax).coerceAtMost(1.0).toFloat() else 0f

            out.add(
                DailyRowItem(
                    isoDate = DateRanges.formatDateIso(item.day),
                    dateLabel = DateRanges.formatDateRowIt(item.day),
                    formattedVolume = VolumeParser.formatBytesHuman(item.totalBytes),
                    blocksLabel = blocksLabel,
                    ratio = ratio,
                    isToday = item.day == today,
                    isPeak = item.day == peakDate,
                    overBudget = dailyBudgetGb > 0.0 && gb > dailyBudgetGb,
                ),
            )
        }
        return out
    }

    /** Builds chart points in chronological order. */
    fun buildChartPoints(summary: PeriodSummary, today: LocalDate): List<ChartPoint> {
        val out = ArrayList<ChartPoint>(summary.days.size)
        for (item in summary.days) {
            val gb = Math.rint(item.totalGb() * 1000.0) / 1000.0
            out.add(
                ChartPoint(
                    isoDate = DateRanges.formatDateIso(item.day),
                    dayNum = DateRanges.formatDayNum2(item.day.dayOfMonth),
                    fullLabel = DateRanges.formatDateRowIt(item.day),
                    gb = gb,
                    blocks = item.blockCount,
                    isToday = item.day == today,
                ),
            )
        }
        return out
    }

    fun computeChartMaxY(points: List<ChartPoint>, dailyBudgetGb: Double, ticks: Int = 4): Double {
        val highest = max(dailyBudgetGb * 1.15, points.maxOfOrNull { it.gb } ?: 0.0)
        var step = max(ceil(highest / ticks.toDouble()), 1.0)
        if (step > 10.0) {
            step = ceil(step / 5.0) * 5.0
        }
        return step * ticks.toDouble()
    }

    private val CSV_SPECIAL_CHARS = charArrayOf(',', '"', '\r', '\n')

    /** Renders the daily summary CSV (CRLF line endings matching desktop) with zero regex. */
    fun renderPeriodCsv(daily: List<DailyUsage>): String {
        val sb = StringBuilder(daily.size * 56 + 68)
        sb.append("data,consumo_gb,consumo_mb,byte,blocchi_tim,prima_ora,ultima_ora\r\n")
        for (item in daily) {
            DateRanges.appendDateIso(sb, item.day)
            sb.append(',')
            VolumeParser.appendFixedDecimal(sb, item.totalGb(), 4, '.')
            sb.append(',')
            VolumeParser.appendFixedDecimal(sb, item.totalMb(), 2, '.')
            sb.append(',')
            sb.append(item.totalBytes).append(',')
            sb.append(item.blockCount).append(',')
            appendCsvField(sb, item.firstEventTime)
            sb.append(',')
            appendCsvField(sb, item.lastEventTime)
            sb.append("\r\n")
        }
        return sb.toString()
    }

    private fun appendCsvField(sb: StringBuilder, field: String) {
        if (field.indexOfAny(CSV_SPECIAL_CHARS) < 0) {
            sb.append(field)
            return
        }
        sb.append('"')
        for (i in 0 until field.length) {
            val ch = field[i]
            if (ch == '"') sb.append("\"\"") else sb.append(ch)
        }
        sb.append('"')
    }

    private fun minDate(a: LocalDate, b: LocalDate): LocalDate = if (a.isBefore(b)) a else b
}
