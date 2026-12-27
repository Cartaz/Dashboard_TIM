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
        assertEquals(RenewalDetection.Day(30), TimPayloadParser.detectRenewalDay(feb))

        val moved = listOf(renewal("2027-03-15", "base"), renewal("2027-01-30", "base"))
        assertEquals(RenewalDetection.Day(15), TimPayloadParser.detectRenewalDay(moved))

        val movedTo30 = listOf(
            renewal("2026-09-30", "base"),
            renewal("2026-08-30", "base"),
            renewal("2026-03-31", "base"),
        )
        assertEquals(RenewalDetection.Day(30), TimPayloadParser.detectRenewalDay(movedTo30))

        val two = listOf(renewal("2026-11-15", "giga"), renewal("2026-10-30", "base"))
        assertEquals(RenewalDetection.Ambiguous, TimPayloadParser.detectRenewalDay(two))
        assertEquals(RenewalDetection.Unknown, TimPayloadParser.detectRenewalDay(emptyList()))

        val sameDay = listOf(renewal("2026-11-15", "giga"), renewal("2026-10-15", "base"))
        assertEquals(RenewalDetection.Day(15), TimPayloadParser.detectRenewalDay(sameDay))

        val sameDayFeb = listOf(
            renewal("2027-02-28", "base"),
            renewal("2027-02-28", "giga"),
            renewal("2027-01-30", "giga"),
            renewal("2027-01-30", "base"),
        )
        assertEquals(RenewalDetection.Day(30), TimPayloadParser.detectRenewalDay(sameDayFeb))
    }
}
