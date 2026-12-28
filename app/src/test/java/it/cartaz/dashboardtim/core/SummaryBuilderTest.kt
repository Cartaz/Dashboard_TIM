package it.cartaz.dashboardtim.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class SummaryBuilderTest {

    private fun d(y: Int, m: Int, day: Int) = LocalDate.of(y, m, day)

    @Test
    fun periodSummaryAndRowsParity() {
        val b192 = 192L * TimDefaults.BYTES_PER_MB
        val byDate = mapOf(
            d(2026, 11, 15) to DailyUsage(
                day = d(2026, 11, 15),
                totalBytes = 2L * b192,
                blockCount = 2L,
                firstEventTime = "08:00",
                lastEventTime = "08:20",
            ),
            d(2026, 11, 16) to DailyUsage(
                day = d(2026, 11, 16),
                totalBytes = TimDefaults.BYTES_PER_GB,
                blockCount = 1L,
                firstEventTime = "10:00",
                lastEventTime = "10:00",
            ),
        )

        val summary = SummaryBuilder.buildPeriodSummaryFromMap(
            startDate = d(2026, 11, 15),
            endDate = d(2026, 11, 17),
            limitGb = 600.0,
            byDate = byDate,
            today = d(2026, 11, 16),
            lastSync = d(2026, 11, 16),
        )
        assertEquals(3, summary.totalDays)
        assertEquals(2, summary.elapsedDays)
        assertEquals(2, summary.remainingDays) // today (still running) + tomorrow
        assertEquals(3L, summary.totalBlocks)
        assertEquals(3, summary.days.size)
        assertEquals(2L * b192, summary.days[0].totalBytes)
        assertEquals(TimDefaults.BYTES_PER_GB, summary.days[1].totalBytes)
        assertEquals(0L, summary.days[2].totalBytes)
        assertEquals(d(2026, 11, 16), summary.peakDay!!.day)
        assertTrue(summary.remainingGb() < 600.0)

        val rows = SummaryBuilder.buildDailyRowItems(summary, d(2026, 11, 16), SortMode.DATE_DESC, false)
        assertEquals(3, rows.size)
        assertEquals("In arrivo", rows[0].blocksLabel)
        assertEquals("1 blocco", rows[1].blocksLabel)
        assertEquals("2 blocchi", rows[2].blocksLabel)

        val csvOut = SummaryBuilder.renderPeriodCsv(summary.days)
        assertTrue(csvOut.startsWith("data,consumo_gb,consumo_mb,byte,blocchi_tim,prima_ora,ultima_ora\r\n"))
        assertTrue(csvOut.contains("2026-11-15,0.3750,384.00,402653184,2,08:00,08:20\r\n"))
        assertTrue(csvOut.contains("2026-11-16,1.0000,1024.00,1073741824,1,10:00,10:00\r\n"))
        assertTrue(csvOut.contains("2026-11-17,0.0000,0.00,0,0,,\r\n"))
    }

    private fun cycle(today: LocalDate, lastSync: LocalDate?): PeriodSummary {
        val usage = DailyUsage(
            day = d(2026, 11, 28),
            totalBytes = 140L * TimDefaults.BYTES_PER_GB,
            blockCount = 1L,
            firstEventTime = "10:00",
            lastEventTime = "10:00",
        )
        return SummaryBuilder.buildPeriodSummaryFromMap(
            startDate = d(2026, 11, 15),
            endDate = d(2026, 12, 14),
            limitGb = 600.0,
            byDate = mapOf(usage.day to usage),
            today = today,
            lastSync = lastSync,
        )
    }

    @Test
    fun staleDataDoesNotDiluteAverageOrHideUnsyncedDays() {
        val s = cycle(d(2026, 12, 2), d(2026, 11, 28))
        assertEquals(14, s.elapsedDays)
        assertEquals(16, s.remainingDays)
        assertEquals(10.0, s.avgDailyGb(), 1e-6)
        assertEquals(300.0, s.projectedTotalGb(), 1e-6)

        val rows = SummaryBuilder.buildDailyRowItems(s, d(2026, 12, 2), SortMode.DATE_ASC, false)
        fun label(iso: String) = rows.first { it.isoDate == iso }.blocksLabel
        assertEquals("Nessun traffico", label("2026-11-27"))
        assertEquals("Non sincronizzato", label("2026-11-29"))
        assertEquals("In arrivo", label("2026-12-03"))
    }

    @Test
    fun lastDayIsStillRunningAndNextDayIsPast() {
        val last = cycle(d(2026, 12, 14), d(2026, 12, 14))
        assertEquals(PeriodPhase.CURRENT, last.phase)
        assertEquals(1, last.remainingDays)
        assertEquals(460.0, last.dailyAllowanceRemainingGb(), 1e-6)

        val after = cycle(d(2026, 12, 15), d(2026, 12, 15))
        assertEquals(PeriodPhase.PAST, after.phase)
        assertEquals(0, after.remainingDays)
    }

    @Test
    fun syncedTodayCountsTodayAmongRemainingDays() {
        // Synced on 15 Dec: 460 GB left.
        fun at(end: LocalDate) = SummaryBuilder.buildPeriodSummaryFromMap(
            end.minusMonths(1).plusDays(1), end, 600.0,
            mapOf(d(2026, 11, 28) to DailyUsage(d(2026, 11, 28), 140L * TimDefaults.BYTES_PER_GB, 1L, "", "")),
            d(2026, 12, 15), d(2026, 12, 15),
        )
        assertEquals(1, at(d(2026, 12, 15)).remainingDays)
        assertEquals(2, at(d(2026, 12, 16)).remainingDays)
        assertEquals(3, at(d(2026, 12, 17)).remainingDays)
        assertEquals(230.0, at(d(2026, 12, 16)).dailyAllowanceRemainingGb(), 1e-6)
    }

    @Test
    fun cycleNeverSyncedHasNoElapsedDays() {
        val s = cycle(d(2026, 11, 20), d(2026, 11, 10))
        assertEquals(0, s.elapsedDays)
        assertEquals(25, s.remainingDays)
        assertEquals(0, cycle(d(2026, 11, 20), null).elapsedDays)
    }

    @Test
    fun remainingPercentDrainsFrom100ToZero() {
        val empty = SummaryBuilder.buildPeriodSummaryFromMap(
            d(2026, 11, 15), d(2026, 12, 14), 600.0, emptyMap(), d(2026, 11, 15), d(2026, 11, 15),
        )
        assertEquals(100.0, empty.remainingPercent(), 1e-6)

        val partial = cycle(d(2026, 11, 28), d(2026, 11, 28)) // 140 / 600 used => 460 / 600 remaining
        assertEquals(460.0 / 600.0 * 100.0, partial.remainingPercent(), 1e-6)

        val over = SummaryBuilder.buildPeriodSummaryFromMap(
            d(2026, 11, 15), d(2026, 12, 14), 100.0,
            mapOf(
                d(2026, 11, 28) to DailyUsage(
                    day = d(2026, 11, 28),
                    totalBytes = 140L * TimDefaults.BYTES_PER_GB,
                    blockCount = 1L,
                    firstEventTime = "10:00",
                    lastEventTime = "10:00",
                ),
            ),
            d(2026, 11, 28), d(2026, 11, 28),
        )
        assertEquals(0.0, over.remainingPercent(), 1e-6)
        assertTrue(over.isOverLimit())
    }

    @Test
    fun chartPointsUsageSortHideZeroFuturePhaseAndCsvEscaping() {
        val g = TimDefaults.BYTES_PER_GB
        val byDate = mapOf(
            d(2026, 11, 15) to DailyUsage(d(2026, 11, 15), 2L * g, 2L, "08:00", "09,00"),
            d(2026, 11, 17) to DailyUsage(d(2026, 11, 17), 2L * g, 1L, "10\"00", "11:00"),
        )
        val summary = SummaryBuilder.buildPeriodSummaryFromMap(
            startDate = d(2026, 11, 15),
            endDate = d(2026, 11, 17),
            limitGb = 600.0,
            byDate = byDate,
            today = d(2026, 11, 16),
            lastSync = d(2026, 11, 16),
        )
        // Tie-break on peakDay keeps earliest day; USAGE_DESC tie-breaks by date descending.
        assertEquals(d(2026, 11, 15), summary.peakDay?.day)

        val usageSorted = SummaryBuilder.buildDailyRowItems(summary, d(2026, 11, 16), SortMode.USAGE_DESC, hideZeroDays = true)
        assertEquals(listOf("2026-11-17", "2026-11-15"), usageSorted.map { it.isoDate })

        val points = SummaryBuilder.buildChartPoints(summary, d(2026, 11, 16))
        assertEquals(listOf("15", "16", "17"), points.map { it.dayNum })
        assertEquals(listOf(false, true, false), points.map { it.isToday })
        assertEquals(2.0, points[0].gb, 1e-6)
        assertEquals(0.0, points[1].gb, 1e-6)

        val csv = SummaryBuilder.renderPeriodCsv(summary.days)
        assertTrue(csv.contains(",08:00,\"09,00\"\r\n"))
        assertTrue(csv.contains(",\"10\"\"00\",11:00\r\n"))

        val future = SummaryBuilder.buildPeriodSummaryFromMap(
            d(2026, 12, 15), d(2027, 1, 14), 600.0, emptyMap(), d(2026, 11, 28), d(2026, 11, 28),
        )
        assertEquals(PeriodPhase.FUTURE, future.phase)
        assertEquals(0, future.elapsedDays)
        assertEquals(31, future.remainingDays)
    }
}
