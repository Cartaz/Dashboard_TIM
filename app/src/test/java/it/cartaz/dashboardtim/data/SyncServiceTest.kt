package it.cartaz.dashboardtim.data

import it.cartaz.dashboardtim.core.DailyUsage
import it.cartaz.dashboardtim.core.DashboardError
import it.cartaz.dashboardtim.core.DataMovement
import it.cartaz.dashboardtim.core.DateRanges
import it.cartaz.dashboardtim.core.PeriodSummary
import it.cartaz.dashboardtim.core.RenewalDetection
import it.cartaz.dashboardtim.core.RenewalEvent
import it.cartaz.dashboardtim.core.SavedSession
import it.cartaz.dashboardtim.core.SimLine
import it.cartaz.dashboardtim.core.SummaryBuilder
import it.cartaz.dashboardtim.core.SyncResult
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class SyncServiceTest {

    private val line = "3330000000"

    private fun lines() = """{"status":"OK","sim":[{"fullMsisdn":"$line","active":true}]}"""
    private fun aggr(events: Int) = """{"status":"OK","movements":[{"reqCategory":"DATI","numOfEvents":$events}]}"""
    private fun page(totalPages: Int, time: String, volume: String) =
        """{"status":"OK","totalPages":$totalPages,"movements":[{"reqCategory":"DATI","movementsDetails":[{"dateTime":"2026-11-28T$time","volume":"$volume","desc":"Traff. dati"}]}]}"""
    private fun renewals(date: String) =
        """{"status":"OK","movements":[{"movementsDetails":[{"dateTime":"${date}T00:00:08","desc":"Rinnovo offerta","amount":-11.98}]}]}"""
    private fun empty() = """{"status":"OK","movements":[]}"""
    private fun ko() = """{"status":"KO"}"""

    private class InMemoryStorage : StorageRepository {
        val lines = LinkedHashMap<String, SimLine>()
        val movements = LinkedHashMap<String, DataMovement>()
        val renewals = LinkedHashMap<String, RenewalEvent>()
        val metadata = LinkedHashMap<String, String>()

        override fun upsertSimLines(lines: List<SimLine>) = synchronized(this) {
            lines.forEach { this.lines[it.msisdn] = it }
        }

        override fun listSimLines(): List<SimLine> = synchronized(this) { lines.values.toList() }

        override fun upsertMovements(movements: List<DataMovement>) = synchronized(this) {
            for (m in movements) {
                val k = "${m.msisdn}|${m.eventDatetime}|${m.volumeRaw}|${m.description}|${m.occurrenceIndex}"
                this.movements[k] = m
            }
        }

        override fun upsertRenewals(renewals: List<RenewalEvent>) = synchronized(this) {
            for (r in renewals) {
                val k = "${r.msisdn}|${r.eventDatetime}|${r.description}"
                this.renewals[k] = r
            }
        }

        override fun renewals(msisdn: String): List<RenewalEvent> = synchronized(this) {
            renewals.values.filter { it.msisdn == msisdn }.sortedByDescending { it.eventDatetime }
        }

        override fun setLastSync(msisdn: String, value: String) = synchronized(this) {
            metadata["last_sync_at:$msisdn"] = value
            Unit
        }

        override fun lastSync(msisdn: String): String = synchronized(this) {
            metadata["last_sync_at:$msisdn"].orEmpty()
        }

        override fun getMetadata(key: String): String = synchronized(this) {
            metadata[key].orEmpty()
        }

        override fun setMetadata(key: String, value: String) = synchronized(this) {
            metadata[key] = value
            Unit
        }

        override fun countMovements(msisdn: String): Long = synchronized(this) {
            movements.values.count { it.msisdn == msisdn }.toLong()
        }

        override fun dataDateBounds(msisdn: String): Pair<LocalDate?, LocalDate?> = synchronized(this) {
            val dates = movements.values
                .filter { it.msisdn == msisdn }
                .mapNotNull { DateRanges.parseIsoDate(it.eventDate) }
            dates.minOrNull() to dates.maxOrNull()
        }

        override fun queryDailyUsageMap(
            msisdn: String,
            startDate: LocalDate,
            endDate: LocalDate,
        ): Map<LocalDate, DailyUsage> = emptyMap()

        override fun buildPeriodSummary(
            msisdn: String,
            startDate: LocalDate,
            endDate: LocalDate,
            limitGb: Double,
            today: LocalDate,
            lastSync: LocalDate?,
        ): PeriodSummary = SummaryBuilder.buildPeriodSummaryFromMap(
            startDate, endDate, limitGb, emptyMap(), today, lastSync,
        )

        override fun clearAllData() = synchronized(this) {
            lines.clear(); movements.clear(); renewals.clear(); metadata.clear()
        }
    }

    private class InMemorySession : SessionRepository {
        @Volatile var session = SavedSession()
        override fun loadSession(): SavedSession = session
        override fun saveSession(session: SavedSession) { this.session = session }
        override fun clearSession() { session = SavedSession() }
    }

    private data class RouteSpec(
        val consistenze: String = """{"status":"OK","sim":[{"fullMsisdn":"3330000000","active":true}]}""",
        val aggrByProf: Map<String, String> = mapOf("PROF16" to """{"status":"OK","movements":[]}""", "PROF17" to """{"status":"OK","movements":[]}""", "PROF18" to """{"status":"OK","movements":[]}"""),
        val datiByProf: Map<String, List<String>> = emptyMap(),
        val renewalsByProf: Map<String, String> = mapOf("PROF16" to """{"status":"OK","movements":[]}""", "PROF17" to """{"status":"OK","movements":[]}"""),
    )

    private suspend fun runRoutedSync(
        spec: RouteSpec,
        request: SyncRequest = SyncRequest(msisdn = "", fullHistory = true),
        storage: InMemoryStorage = InMemoryStorage(),
    ): Triple<Result<SyncResult>, InMemoryStorage, Pair<InMemorySession, List<String>>> {
        val requestedPaths = mutableListOf<String>()
        val pageCounters = ConcurrentHashMap<String, AtomicInteger>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(req: RecordedRequest): MockResponse {
                val url = req.requestUrl!!
                val path = url.encodedPath
                val prof = url.queryParameter("prof") ?: "PROF16"
                synchronized(requestedPaths) { requestedPaths.add("$path?prof=$prof") }
                val body = when {
                    path.endsWith("/consistenze") -> spec.consistenze
                    path.endsWith("/AGGR") -> spec.aggrByProf[prof] ?: empty()
                    path.endsWith("/DATI") -> {
                        val pages = spec.datiByProf[prof].orEmpty()
                        val idx = pageCounters.computeIfAbsent(prof) { AtomicInteger(0) }.getAndIncrement()
                        pages.getOrElse(idx) { empty() }
                    }
                    path.endsWith("/ATTRINN") -> spec.renewalsByProf[prof] ?: empty()
                    else -> empty()
                }
                return MockResponse().setResponseCode(200).setBody(body)
            }
        }
        server.start()
        // Like the app: the session holding the token is saved before the sync starts.
        val session = InMemorySession().apply { session = SavedSession(authToken = "tok") }
        return try {
            val client = TimApiClient(
                authToken = "tok",
                baseUrl = server.url("/").toString(),
                timeoutSeconds = 5,
            )
            val result = runCatching {
                SyncService.syncWithClient(
                    storage = storage,
                    sessionStore = session,
                    request = request,
                    client = client,
                )
            }
            Triple(result, storage, session to requestedPaths.toList())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun completeSyncStoresDataAndSession() = runTest {
        val (res, storage, sessAndReq) = runRoutedSync(
            RouteSpec(
                aggrByProf = mapOf("PROF16" to aggr(2), "PROF17" to empty(), "PROF18" to empty()),
                datiByProf = mapOf(
                    "PROF16" to listOf(
                        page(2, "10:00:00", "192.00 MB"),
                        page(2, "10:20:00", "192.00 MB"),
                    ),
                ),
                renewalsByProf = mapOf("PROF16" to renewals("2026-11-15"), "PROF17" to empty()),
            ),
        )
        val syncResult = res.getOrThrow()
        assertEquals(line, syncResult.msisdn)
        assertTrue(syncResult.lineReplaced)
        assertEquals(2, syncResult.eventsFetched)
        assertEquals(RenewalDetection.Day(15), syncResult.renewal)
        assertTrue(syncResult.warnings.isEmpty())
        assertEquals(2L, storage.countMovements(line))
        assertTrue(storage.lastSync(line).isNotEmpty())
        assertEquals("tok", sessAndReq.first.loadSession().authToken)
    }

    @Test
    fun errorStatusOnCurrentProfileFailsTheSync() = runTest {
        val (res, storage, _) = runRoutedSync(
            RouteSpec(aggrByProf = mapOf("PROF16" to ko(), "PROF17" to empty(), "PROF18" to empty())),
        )
        assertTrue(res.exceptionOrNull() is DashboardError.Unavailable)
        assertEquals("", storage.lastSync(line))
    }

    @Test
    fun errorOnSecondPageStoresNothingOfThatProfile() = runTest {
        val (res, storage, _) = runRoutedSync(
            RouteSpec(
                aggrByProf = mapOf("PROF16" to aggr(2), "PROF17" to empty(), "PROF18" to empty()),
                datiByProf = mapOf("PROF16" to listOf(page(2, "10:00:00", "1 MB"), ko())),
            ),
        )
        assertTrue(res.exceptionOrNull() is DashboardError.Api)
        assertEquals(0L, storage.countMovements(line))
    }

    @Test
    fun repeatedPageIsNotStoredAsNewTraffic() = runTest {
        val same = page(2, "10:00:00", "1 MB")
        val (res, storage, _) = runRoutedSync(
            RouteSpec(
                aggrByProf = mapOf("PROF16" to aggr(2), "PROF17" to empty(), "PROF18" to empty()),
                datiByProf = mapOf("PROF16" to listOf(same, same)),
            ),
        )
        assertTrue(res.exceptionOrNull() is DashboardError.Api)
        assertEquals(0L, storage.countMovements(line))
    }

    @Test
    fun missingHistoryIsNormalAndUnreadableRowsAreReported() = runTest {
        val (res, _, _) = runRoutedSync(
            RouteSpec(
                aggrByProf = mapOf("PROF18" to ko(), "PROF17" to empty(), "PROF16" to aggr(2)),
                datiByProf = mapOf(
                    "PROF16" to listOf(
                        page(2, "10:00:00", "192.00 MB"),
                        page(2, "10:20:00", "mezzo giga"),
                    ),
                ),
            ),
        )
        val syncResult = res.getOrThrow()
        assertEquals(1, syncResult.eventsFetched)
        assertEquals(1, syncResult.warnings.size)
    }

    @Test
    fun announcedMovementsThatNeverArriveAreReported() = runTest {
        val (res, _, _) = runRoutedSync(
            RouteSpec(
                aggrByProf = mapOf("PROF16" to aggr(500), "PROF17" to empty(), "PROF18" to empty()),
                datiByProf = mapOf("PROF16" to listOf(page(1, "10:00:00", "1 MB"))),
            ),
        )
        assertEquals(1, res.getOrThrow().warnings.size)
    }

    @Test
    fun interruptedHistoryDoesNotStoreNewerProfileOrMarkSynced() = runTest {
        val (res, storage, _) = runRoutedSync(
            RouteSpec(
                aggrByProf = mapOf("PROF18" to aggr(1), "PROF17" to empty(), "PROF16" to aggr(1)),
                datiByProf = mapOf(
                    "PROF18" to listOf(ko()),
                    "PROF16" to listOf(page(1, "10:00:00", "192.00 MB")),
                ),
            ),
        )
        assertTrue(res.exceptionOrNull() is DashboardError.Api)
        assertEquals(0L, storage.countMovements(line))
        assertEquals("", storage.lastSync(line))
    }

    @Test
    fun routineSyncSameMonthSkipsClosedHistoricalProfiles() = runTest {
        val storage = InMemoryStorage().apply {
            upsertSimLines(listOf(SimLine(line)))
            upsertMovements(
                listOf(
                    DataMovement(line, "2026-11-28T10:00:00", "2026-11-28", "192.00 MB", 192L * 1024 * 1024, "d", 0.0, 0, "PROF16"),
                ),
            )
            setLastSync(line, DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").format(LocalDateTime.now()))
            setMetadata("history_month:$line", DateTimeFormatter.ofPattern("MM/yyyy").format(LocalDateTime.now()))
        }
        val (res, _, sessAndPaths) = runRoutedSync(
            spec = RouteSpec(
                aggrByProf = mapOf("PROF16" to aggr(1)),
                datiByProf = mapOf("PROF16" to listOf(page(1, "10:20:00", "192.00 MB"))),
                renewalsByProf = mapOf("PROF16" to renewals("2026-11-15")),
            ),
            request = SyncRequest(msisdn = line, fullHistory = true, forceFullHistory = false),
            storage = storage,
        )
        val syncResult = res.getOrThrow()
        assertFalse(syncResult.lineReplaced)
        assertEquals(1, syncResult.eventsFetched)
        val paths = sessAndPaths.second
        assertTrue("Expected no PROF17 request, got $paths", paths.none { it.contains("PROF17") })
        assertTrue("Expected no PROF18 request, got $paths", paths.none { it.contains("PROF18") })
    }

    @Test
    fun sameDayUnchangedAggrSkipsDatiDownload() = runTest {
        val storage = InMemoryStorage()
        val aggrWithUsage = """{"status":"OK","finalCR":14.50,"movements":[{"reqCategory":"DATI","numOfEvents":1,"totalUsage":"192.00 MB"}]}"""
        val spec = RouteSpec(
            aggrByProf = mapOf("PROF16" to aggrWithUsage, "PROF17" to empty(), "PROF18" to empty()),
            datiByProf = mapOf("PROF16" to listOf(page(1, "10:00:00", "192.00 MB"))),
            renewalsByProf = mapOf("PROF16" to renewals("2026-11-15"), "PROF17" to empty()),
        )
        // First sync stores PROF16 signature
        val (r1, _, _) = runRoutedSync(spec, SyncRequest(msisdn = line, fullHistory = true), storage)
        assertEquals(1, r1.getOrThrow().eventsFetched)

        // Second sync on the same day with identical AGGR skips /DATI completely
        val (r2, _, sessAndPaths2) = runRoutedSync(spec, SyncRequest(msisdn = line, fullHistory = true), storage)
        assertEquals(0, r2.getOrThrow().eventsFetched)
        assertTrue(
            "Expected /DATI to be skipped when AGGR unchanged, got ${sessAndPaths2.second}",
            sessAndPaths2.second.none { it.contains("/DATI") },
        )

        // When totalUsage increases, /DATI IS fetched again
        val changedSpec = spec.copy(
            aggrByProf = mapOf("PROF16" to """{"status":"OK","finalCR":14.50,"movements":[{"reqCategory":"DATI","numOfEvents":2,"totalUsage":"384.00 MB"}]}"""),
            datiByProf = mapOf("PROF16" to listOf(page(1, "10:20:00", "192.00 MB"))),
        )
        val (r3, _, sessAndPaths3) = runRoutedSync(changedSpec, SyncRequest(msisdn = line, fullHistory = true), storage)
        assertEquals(1, r3.getOrThrow().eventsFetched)
        assertTrue(sessAndPaths3.second.any { it.contains("/DATI") })
    }

    @Test
    fun accountWithoutLinesFailsWithApiError() = runTest {
        val (res, _, _) = runRoutedSync(RouteSpec(consistenze = """{"status":"OK","sim":[]}"""))
        assertTrue(res.exceptionOrNull() is DashboardError.Api)
    }

    @Test
    fun extractCookieValueParsesAuthToken() {
        val header = "foo=bar; authToken=eyJhbGciOiJIUzI1NiJ9.abc; other=1"
        assertEquals("eyJhbGciOiJIUzI1NiJ9.abc", TimWebAuth.extractCookieValue(header, "authToken"))
        assertEquals(null, TimWebAuth.extractCookieValue("foo=bar; authToken= ; x=1", "authToken"))
    }

    @Test
    fun skippedHistoryProfileIsRetriedOnTheNextSync() = runTest {
        val storage = InMemoryStorage()
        val firstSpec = RouteSpec(
            aggrByProf = mapOf("PROF18" to ko(), "PROF17" to empty(), "PROF16" to aggr(1)),
            datiByProf = mapOf("PROF16" to listOf(page(1, "10:00:00", "192.00 MB"))),
        )
        runRoutedSync(firstSpec, SyncRequest(msisdn = line, fullHistory = true), storage).first.getOrThrow()

        val secondSpec = RouteSpec(
            aggrByProf = mapOf("PROF18" to empty(), "PROF17" to empty(), "PROF16" to aggr(1)),
            datiByProf = mapOf("PROF16" to listOf(page(1, "10:00:00", "192.00 MB"))),
        )
        val (_, _, second) = runRoutedSync(secondSpec, SyncRequest(msisdn = line, fullHistory = true), storage)
        assertTrue("PROF18 must be retried, got ${second.second}", second.second.any { it.contains("PROF18") })

        // Once every history profile committed, routine syncs in the same month skip them.
        val (_, _, third) = runRoutedSync(secondSpec, SyncRequest(msisdn = line, fullHistory = true), storage)
        assertTrue("Expected no PROF18 request, got ${third.second}", third.second.none { it.contains("PROF18") })
    }

    @Test
    fun nonJsonHistoryResponseFailsTheSyncInsteadOfBeingSkipped() = runTest {
        val (res, _, _) = runRoutedSync(
            RouteSpec(
                aggrByProf = mapOf("PROF18" to "<html>Manutenzione</html>", "PROF17" to empty(), "PROF16" to aggr(1)),
                datiByProf = mapOf("PROF16" to listOf(page(1, "10:00:00", "192.00 MB"))),
            ),
        )
        assertTrue("Expected an API error, got $res", res.exceptionOrNull() is DashboardError.Api)
    }

    @Test
    fun storageRepositoryDefaultHelpersStayConsistent() {
        val storage = InMemoryStorage()
        assertFalse(storage.hasMovements(line))
        assertEquals(null, storage.latestEventDate(line))
        assertEquals(null, storage.latestRenewal(line))

        storage.upsertMovements(
            listOf(
                DataMovement(line, "2026-10-01T08:00:00", "2026-10-01", "1 MB", 1048576L, "d", 0.0, 0, "PROF17"),
                DataMovement(line, "2026-11-28T10:00:00", "2026-11-28", "1 MB", 1048576L, "d", 0.0, 0, "PROF16"),
            ),
        )
        storage.upsertRenewals(
            listOf(
                RenewalEvent(line, "2026-10-15T00:00:08", "2026-10-15", "Rinnovo", -9.99),
                RenewalEvent(line, "2026-11-15T00:00:08", "2026-11-15", "Rinnovo", -9.99),
            ),
        )
        assertTrue(storage.hasMovements(line))
        assertEquals(LocalDate.of(2026, 11, 28), storage.latestEventDate(line))
        assertEquals("2026-11-15", storage.latestRenewal(line)?.eventDate)
    }
}
