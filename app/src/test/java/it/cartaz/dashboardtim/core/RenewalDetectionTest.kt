package it.cartaz.dashboardtim.core

import org.junit.Assert.assertEquals
import org.junit.Test

class RenewalDetectionTest {

    private fun renewal(date: String, desc: String) = RenewalEvent(
        msisdn = "1",
        eventDatetime = "${date}T00:00:08",
        eventDate = date,
        description = desc,
        amount = 0.0,
    )

    @Test
    fun renewalDaySurvivesFebruaryAndStaysManualWithTwoOffers() {
        val feb = listOf(renewal("2027-02-28", "base"), renewal("2027-01-30", "base"))
        assertEquals(RenewalDetection.Day(30), RenewalDetection.detectRenewalDay(feb))

        val moved = listOf(renewal("2027-03-15", "base"), renewal("2027-01-30", "base"))
        assertEquals(RenewalDetection.Day(15), RenewalDetection.detectRenewalDay(moved))

        val movedTo30 = listOf(
            renewal("2026-09-30", "base"),
            renewal("2026-08-30", "base"),
            renewal("2026-03-31", "base"),
        )
        assertEquals(RenewalDetection.Day(30), RenewalDetection.detectRenewalDay(movedTo30))

        val two = listOf(renewal("2026-11-15", "giga"), renewal("2026-10-30", "base"))
        assertEquals(RenewalDetection.Ambiguous, RenewalDetection.detectRenewalDay(two))
        assertEquals(RenewalDetection.Unknown, RenewalDetection.detectRenewalDay(emptyList()))

        val sameDay = listOf(renewal("2026-11-15", "giga"), renewal("2026-10-15", "base"))
        assertEquals(RenewalDetection.Day(15), RenewalDetection.detectRenewalDay(sameDay))

        val sameDayFeb = listOf(
            renewal("2027-02-28", "base"),
            renewal("2027-02-28", "giga"),
            renewal("2027-01-30", "giga"),
            renewal("2027-01-30", "base"),
        )
        assertEquals(RenewalDetection.Day(30), RenewalDetection.detectRenewalDay(sameDayFeb))
    }
}
