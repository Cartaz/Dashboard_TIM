package it.cartaz.dashboardtim.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class TimPayloadParserTest {

    private fun json(raw: String) = Json.parseToJsonElement(raw)

    @Test
    fun parseDuplicateSecondEvents() {
        val raw = listOf(
            json("""{"dateTime":"2026-11-28T10:00:00","volume":"192.00 MB","desc":"Traff. dati a vol.","amount":0}""") as JsonObject,
            json("""{"dateTime":"2026-11-28T10:00:00","volume":"192.00 MB","desc":"Traff. dati a vol.","amount":0}""") as JsonObject,
        )
        val parsed = TimPayloadParser.parseDataMovementsPayload("3330000000", raw, "PROF16").movements
        assertEquals(2, parsed.size)
        assertEquals(0, parsed[0].occurrenceIndex)
        assertEquals(1, parsed[1].occurrenceIndex)
        assertEquals(192L * 1024L * 1024L, parsed[0].volumeBytes)
    }

    @Test
    fun simLinesDoesNotDuplicatePrefix() {
        val payload = json(
            """{"status":"OK","sim":[{"prefix":"333","msisdn":"3330000000","stato":"ATTIVO","type":"PP"}]}""",
        )
        val lines = TimPayloadParser.parseSimLinesPayload(payload)
        assertEquals(1, lines.size)
        assertEquals("3330000000", lines[0].msisdn)

        val payload2 = json(
            """{"status":"OK","sim":[{"prefix":"333","msisdn":"0000000","stato":"ATTIVO","type":"PP"}]}""",
        )
        val lines2 = TimPayloadParser.parseSimLinesPayload(payload2)
        assertEquals("3330000000", lines2[0].msisdn)
    }

    @Test
    fun aggrAndDatiPageParsing() {
        val aggr = json(
            """{"status":"OK","finalCR":16.94,"movements":[{"reqCategory":"DATI","numOfEvents":2,"totalUsage":"384.00 MB"}]}""",
        )
        val info = TimPayloadParser.extractAggrDatiInfo(aggr)!!
        assertEquals(2, info.first)
        assertEquals("16.94", info.second)

        val page1 = json(
            """{
                "status":"OK",
                "pageNumber":1,
                "totalPages":2,
                "lastEventId":"evt1",
                "lastEventCdrKey":"cdr1",
                "movements":[{
                    "reqCategory":"DATI",
                    "movementsDetails":[
                        {"dateTime":"2026-11-28T10:00:00","volume":"192.00 MB","desc":"Traff. dati a vol.","amount":0}
                    ]
                }]
            }""",
        )
        val parsed = TimPayloadParser.extractDatiPage(page1)
        assertEquals(1, parsed.details.size)
        assertEquals(2, parsed.totalPages)
        assertEquals("evt1", parsed.lastEventId)
        assertEquals("cdr1", parsed.lastEventCdrKey)
    }

    @Test
    fun nonOkStatusIsAnErrorNotEmptyData() {
        val ko = json("""{"status":"KO"}""")
        assertThrows(DashboardError.Unavailable::class.java) {
            TimPayloadParser.extractAggrDatiInfo(ko)
        }
        assertThrows(DashboardError.Api::class.java) {
            TimPayloadParser.extractDatiPage(ko)
        }
        assertThrows(DashboardError.Api::class.java) {
            TimPayloadParser.parseRenewalsPayload("1", ko)
        }
        val empty = json("""{"status":"OK","movements":[]}""")
        assertNull(TimPayloadParser.extractAggrDatiInfo(empty))
    }

    @Test
    fun unreadableRowsAreCountedNotStoredAsZero() {
        val raw = listOf(
            json("""{"dateTime":"2026-11-28T10:00:00","volume":"1.234,56 MB","desc":"x"}""") as JsonObject,
            json("""{"dateTime":"ieri mattina","volume":"1 MB","desc":"x"}""") as JsonObject,
            json("""{"dateTime":"2026-11-28T10:00:00","volume":"0 B","desc":"x"}""") as JsonObject,
        )
        val parsed = TimPayloadParser.parseDataMovementsPayload("1", raw, "PROF16")
        assertEquals(1, parsed.movements.size)
        assertEquals(2, parsed.skipped)
    }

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
