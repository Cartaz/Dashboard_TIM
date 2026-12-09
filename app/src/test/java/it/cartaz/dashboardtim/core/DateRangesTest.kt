package it.cartaz.dashboardtim.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

class DateRangesTest {

    private fun d(y: Int, m: Int, day: Int) = LocalDate.of(y, m, day)

    @Test
    fun billingCycleMidMonthExample() {
        val (start, end) = DateRanges.billingCycleForDate(d(2026, 11, 28), 15, 0)
        assertEquals(d(2026, 11, 15), start)
        assertEquals(d(2026, 12, 14), end)

        val (prevStart, prevEnd) = DateRanges.billingCycleForDate(d(2026, 11, 28), 15, -1)
        assertEquals(d(2026, 10, 15), prevStart)
        assertEquals(d(2026, 11, 14), prevEnd)
    }

    @Test
    fun billingCycleRenewalDay30AndFebruaryClamping() {
        val (start, end) = DateRanges.billingCycleForDate(d(2026, 11, 28), 30, 0)
        assertEquals(d(2026, 10, 30), start)
        assertEquals(d(2026, 11, 29), end)

        val (febStart, febEnd) = DateRanges.billingCycleForDate(d(2026, 2, 10), 30, 0)
        assertEquals(d(2026, 1, 30), febStart)
        assertEquals(d(2026, 2, 27), febEnd)
    }

    @Test
    fun lastNDaysAndCalendarMonth() {
        val (start, end) = DateRanges.lastNDays(d(2026, 11, 28), 30)
        assertEquals(d(2026, 10, 30), start)
        assertEquals(d(2026, 11, 28), end)

        val (mStart, mEnd) = DateRanges.calendarMonthRange(d(2026, 11, 28), -1)
        assertEquals(d(2026, 10, 1), mStart)
        assertEquals(d(2026, 10, 31), mEnd)
    }

    @Test
    fun parseUserDateParity() {
        assertEquals(d(2026, 11, 15), DateRanges.parseUserDate("15/11/2026"))
        assertEquals(d(2026, 12, 14), DateRanges.parseUserDate("2026-12-14"))
        assertEquals(d(2026, 12, 14), DateRanges.parseUserDate("14.12.2026"))
        assertNull(DateRanges.parseUserDate("31/02/2026"))
        assertNull(DateRanges.parseUserDate("non-una-data"))
        assertNull(DateRanges.parseUserDate("1/1/26"))
        assertNull(DateRanges.parseUserDate("01/01/0001"))
        assertNull(DateRanges.parseUserDate("31/12/9999"))
        assertNull(DateRanges.parseUserDate(""))
    }

    @Test
    fun italianFormattersParity() {
        assertEquals("28/11/2026", DateRanges.formatDateIt(d(2026, 11, 28)))
        assertEquals("28 Nov", DateRanges.formatDateShortIt(d(2026, 11, 28)))
        assertEquals("Sab 28 Nov 2026", DateRanges.formatDateRowIt(d(2026, 11, 28)))
        assertEquals(
            "15 Nov – 14 Dic 2026",
            DateRanges.formatRangeLabelIt(d(2026, 11, 15), d(2026, 12, 14)),
        )
        assertEquals(
            "15 Dic 2026 – 14 Gen 2027",
            DateRanges.formatRangeLabelIt(d(2026, 12, 15), d(2027, 1, 14)),
        )
    }
}
