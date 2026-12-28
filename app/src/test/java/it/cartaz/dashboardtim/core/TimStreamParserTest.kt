package it.cartaz.dashboardtim.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets

class TimStreamParserTest {

    private fun stream(s: String) = ByteArrayInputStream(s.toByteArray(StandardCharsets.UTF_8))

    @Test
    fun streamParsesSimLinesAndEscapes() {
        val json = """{"status":"OK","extra":{"nested":[1,2,{"a":"b"}]},"sim":[{"prefix":"333","msisdn":"0000000","stato":"ATTIVO","type":"PP","active":true},{"prefix":"333","msisdn":"3330000000","stato":"ATTIVO","type":"PP"},{"fullMsisdn":"3339999999","active":false}]}"""
        val lines = TimStreamParser.parseSimLines(stream(json))
        assertEquals(3, lines.size)
        assertEquals("3330000000", lines[0].msisdn)
        assertEquals(true, lines[0].active)
        assertEquals("3330000000", lines[1].msisdn)
        assertEquals(true, lines[1].active)
        assertEquals("3339999999", lines[2].msisdn)
        assertEquals(false, lines[2].active)

        assertThrows(DashboardError.Api::class.java) {
            TimStreamParser.parseSimLines(stream("""{"status":"KO"}"""))
        }
    }

    @Test
    fun streamParsesAggrAndRejectsKo() {
        val aggr = """{"status":"OK","finalCR":16.94,"movements":[{"reqCategory":"VOCE","numOfEvents":5},{"reqCategory":"DATI","numOfEvents":42,"totalUsage":"8.12 GB"}]}"""
        val info = TimStreamParser.parseAggrDatiInfo(stream(aggr))!!
        assertEquals(42, info.numOfEvents)
        assertEquals("16.94", info.boundaryCr)
        assertEquals("8.12 GB", info.totalUsage)

        assertNull(TimStreamParser.parseAggrDatiInfo(stream("""{"status":"OK","movements":[]}""")))
        assertThrows(DashboardError.Unavailable::class.java) {
            TimStreamParser.parseAggrDatiInfo(stream("""{"status":"KO"}"""))
        }
    }

    @Test
    fun streamParsesDatiWithDuplicatesAndSkipsInvalidRows() {
        val page = """{
            "status":"OK",
            "totalPages":2,
            "lastEventId":"evt1",
            "lastEventCdrKey":"cdr1",
            "movements":[
                {"reqCategory":"VOCE","movementsDetails":[{"dateTime":"2026-11-28T09:00:00","volume":"1 MB","desc":"Call"}]},
                {"reqCategory":"DATI","movementsDetails":[
                    {"dateTime":"2026-11-28T10:00:00","volume":"192.00 MB","desc":"Traff. \"dati\" \u00e0","amount":0},
                    {"dateTime":"2026-11-28T10:00:00","volume":"192.00 MB","desc":"Traff. \"dati\" \u00e0","amount":0},
                    {"dateTime":"2026-11-28T10:00:00","volume":"10.00 MB","desc":"Altro","amount":0},
                    {"dateTime":"2026-11-28T10:30:00","volume":"0 B","desc":"Zero","amount":0},
                    {"dateTime":"ieri","volume":"1 MB","desc":"bad"},
                    {"dateTime":"2026-11-28T11:00:00","volume":"1.234,56 MB","desc":"bad"}
                ]}
            ]
        }"""
        val acc = MovementAccumulator()
        val meta = TimStreamParser.parseDatiPageInto(stream(page), "3330000000", "PROF16", acc)
        assertEquals(2, meta.totalPages)
        assertEquals("evt1", meta.lastEventId)
        assertEquals("cdr1", meta.lastEventCdrKey)
        assertEquals(6, meta.rawDetailCount)
        assertEquals(4, acc.movements.size)
        assertEquals(2, acc.skipped)
        assertEquals(0, acc.movements[0].occurrenceIndex)
        assertEquals(1, acc.movements[1].occurrenceIndex)
        assertEquals(0, acc.movements[2].occurrenceIndex)
        assertEquals(192L * 1024L * 1024L, acc.movements[0].volumeBytes)
        assertEquals(0L, acc.movements[3].volumeBytes)
        assertEquals("Traff. \"dati\" à", acc.movements[0].description)

        assertThrows(DashboardError.Api::class.java) {
            TimStreamParser.parseDatiPageInto(stream("""{"status":"KO"}"""), "3330000000", "PROF16", MovementAccumulator())
        }
    }

    @Test
    fun streamHandlesOutOfOrderDuplicateTimestamps() {
        val page = """{
            "status":"OK",
            "totalPages":1,
            "movements":[{
                "reqCategory":"DATI",
                "movementsDetails":[
                    {"dateTime":"2026-11-28T10:00:00","volume":"192.00 MB","desc":"x","amount":0},
                    {"dateTime":"2026-11-28T11:00:00","volume":"192.00 MB","desc":"x","amount":0},
                    {"dateTime":"2026-11-28T10:00:00","volume":"192.00 MB","desc":"x","amount":0}
                ]
            }]
        }"""
        val acc = MovementAccumulator()
        TimStreamParser.parseDatiPageInto(stream(page), "3330000000", "PROF16", acc)
        assertEquals(3, acc.movements.size)
        assertEquals(0, acc.movements[0].occurrenceIndex)
        assertEquals(0, acc.movements[1].occurrenceIndex)
        assertEquals(1, acc.movements[2].occurrenceIndex)
    }

    @Test
    fun streamParsesRenewalsAndValidatesDates() {
        val ren = """{"status":"OK","movements":[{"movementsDetails":[{"dateTime":"2026-11-15T00:00:08","desc":"Offerta","amount":-9.99}]}]}"""
        val list = TimStreamParser.parseRenewals("3330000000", stream(ren))
        assertEquals(1, list.size)
        assertEquals("2026-11-15", list[0].eventDate)
        assertEquals(-9.99, list[0].amount, 1e-6)
        assertEquals(true, TimStreamParser.isValidIsoDateAscii("2024-02-29"))
        assertEquals(false, TimStreamParser.isValidIsoDateAscii("2026-02-29"))
        assertThrows(DashboardError.Api::class.java) {
            TimStreamParser.parseRenewals("3330000000", stream("""{"status":"KO"}"""))
        }
    }

    @Test(timeout = 5_000)
    fun truncatedBodiesFailInsteadOfHanging() {
        val truncated = listOf(
            "{\"status\":\"OK\",\"sim\":[",
            "{\"status\":\"OK\",\"sim\":[{\"msisdn\":\"3330000000\",",
        )
        for (body in truncated) {
            assertThrows(DashboardError.Api::class.java) { TimStreamParser.parseSimLines(stream(body)) }
        }
        assertThrows(DashboardError.Api::class.java) {
            TimStreamParser.parseAggrDatiInfo(stream("{\"status\":\"OK\",\"movements\":["))
        }
        assertThrows(DashboardError.Api::class.java) {
            TimStreamParser.parseDatiPageInto(
                stream("{\"status\":\"OK\",\"movements\":[{\"reqCategory\":\"DATI\",\"movementsDetails\":["),
                "3330000000",
                "PROF16",
                MovementAccumulator(),
            )
        }
        assertThrows(DashboardError.Api::class.java) {
            TimStreamParser.parseRenewals("3330000000", stream("{\"status\":\"OK\",\"movements\":["))
        }
    }

    @Test
    fun streamCrosses16KbBufferBoundaryWithEscapesAndUtf8() {
        val prefix = """{"status":"OK","totalPages":1,"pad":""""
        val mid = """","movements":[{"reqCategory":"DATI","movementsDetails":[{"dateTime":"2026-11-28T10:00:00","volume":"192.00 MB","desc":""""
        // Position the target description so escapes and 2/3/4-byte UTF-8 straddle the 16 KB buffer boundary.
        val padLen = (16_378 - (prefix.length + mid.length)).coerceAtLeast(1)
        val expectedDesc = "xx_\\u00e0_é_€_📱_fine"
        val json = buildString {
            append(prefix)
            repeat(padLen) { append('a') }
            append(mid)
            append(expectedDesc)
            append("""","amount":0}]}]}""")
        }
        val bytes = json.toByteArray(StandardCharsets.UTF_8)
        assertEquals(true, bytes.size > 16_384)

        val acc = MovementAccumulator()
        val meta = TimStreamParser.parseDatiPageInto(ByteArrayInputStream(bytes), "3330000000", "PROF16", acc)
        assertEquals(1, meta.rawDetailCount)
        assertEquals(1, acc.movements.size)
        assertEquals("xx_à_é_€_📱_fine", acc.movements[0].description)
        assertEquals(192L * 1024L * 1024L, acc.movements[0].volumeBytes)
    }

    @Test
    fun streamSkipsMissingNullAndBlankVolumeWhileAcceptingZeroBytes() {
        val page = """{
            "status":"OK",
            "totalPages":1,
            "movements":[{
                "reqCategory":"DATI",
                "movementsDetails":[
                    {"dateTime":"2026-11-28T10:00:00","desc":"missing volume","amount":0},
                    {"dateTime":"2026-11-28T10:01:00","volume":null,"desc":"null volume","amount":0},
                    {"dateTime":"2026-11-28T10:02:00","volume":"   ","desc":"blank volume","amount":0},
                    {"dateTime":"2026-11-28T10:03:00","volume":"0 B","desc":"explicit zero","amount":0}
                ]
            }]
        }"""
        val acc = MovementAccumulator()
        val meta = TimStreamParser.parseDatiPageInto(stream(page), "3330000000", "PROF16", acc)
        assertEquals(4, meta.rawDetailCount)
        assertEquals(1, acc.movements.size)
        assertEquals(3, acc.skipped)
        assertEquals(0L, acc.movements[0].volumeBytes)
        assertEquals("explicit zero", acc.movements[0].description)
    }

    @Test
    fun streamReplacesMalformedUtf8SafelyAndRejectsOversizedStringToken() {
        val prefix = """{"status":"OK","sim":[{"fullMsisdn":"3330000000","stato":"""".toByteArray(StandardCharsets.UTF_8)
        val suffix = """"}]}""".toByteArray(StandardCharsets.UTF_8)

        // Truncated 2-byte UTF-8 sequence (0xC3 followed by ASCII '"') must not swallow the closing quote
        val badCont = prefix + byteArrayOf(0xC3.toByte()) + suffix
        val linesCont = TimStreamParser.parseSimLines(ByteArrayInputStream(badCont))
        assertEquals(1, linesCont.size)
        assertEquals("\uFFFD", linesCont[0].status)

        // Invalid UTF-8 lead byte (0xFF) replaced cleanly with U+FFFD
        val badLead = prefix + byteArrayOf(0xFF.toByte()) + suffix
        val linesLead = TimStreamParser.parseSimLines(ByteArrayInputStream(badLead))
        assertEquals(1, linesLead.size)
        assertEquals("\uFFFD", linesLead[0].status)

        // Oversized string token exceeding MAX_TOKEN_CHARS (1_048_576)
        val oversized = buildString(1_050_000) {
            append("""{"status":"OK","sim":[{"fullMsisdn":"3330000000","stato":"""")
            repeat(1_048_600) { append('x') }
            append(""""}]}""")
        }
        assertThrows(DashboardError.Api::class.java) {
            TimStreamParser.parseSimLines(stream(oversized))
        }
    }

    @Test
    fun streamRollsBackDetailsWhenNonDatiCategoryFollowsDetails() {
        val page = """{
            "status":"OK",
            "totalPages":1,
            "movements":[
                {
                    "movementsDetails":[
                        {"dateTime":"2026-11-28T09:00:00","volume":"50.00 MB","desc":"Voce","amount":0},
                        {"dateTime":"2026-11-28T09:00:00","volume":"50.00 MB","desc":"Voce","amount":0}
                    ],
                    "reqCategory":"VOCE"
                },
                {
                    "movementsDetails":[
                        {"dateTime":"2026-11-28T10:00:00","volume":"10.00 MB","desc":"Dati","amount":0}
                    ],
                    "reqCategory":"DATI"
                }
            ]
        }"""
        val acc = MovementAccumulator()
        val meta = TimStreamParser.parseDatiPageInto(stream(page), "3330000000", "PROF16", acc)
        assertEquals(1, meta.rawDetailCount)
        assertEquals(1, acc.movements.size)
        assertEquals("Dati", acc.movements[0].description)
        assertEquals(0, acc.skipped)
    }

    @Test
    fun sameSecondBurstAssignsSequentialOccurrenceIndicesAndInternsRotatingDescriptions() {
        val sb = StringBuilder()
        sb.append("""{"status":"OK","totalPages":1,"movements":[{"reqCategory":"DATI","movementsDetails":[""")
        val descs = arrayOf("Traffico Dati", "Navigazione 5G", "Traffico Dati Estero")
        for (i in 0 until 24) {
            if (i > 0) sb.append(',')
            sb.append("""{"date\u0054ime":"2026-11-28T10:00:00","volume":"192.00 MB","desc":"${descs[i % 3]}","amount":"-0.00"}""")
        }
        sb.append("]}]}")
        val acc = MovementAccumulator(24)
        val meta = TimStreamParser.parseDatiPageInto(stream(sb.toString()), "3330000000", "PROF16", acc)
        assertEquals(24, meta.rawDetailCount)
        assertEquals(24, acc.movements.size)
        for (i in 0 until 24) {
            assertEquals(i / 3, acc.movements[i].occurrenceIndex)
            assertEquals(0.0, acc.movements[i].amount, 0.0)
            // Descriptions must be interned to the exact same String instance across rotations
            assertEquals(true, acc.movements[i].description === acc.movements[i % 3].description)
        }
    }
}
