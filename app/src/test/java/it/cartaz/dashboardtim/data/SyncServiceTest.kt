package it.cartaz.dashboardtim.data

import it.cartaz.dashboardtim.core.AggrDatiInfo
import it.cartaz.dashboardtim.core.AppSettings
import it.cartaz.dashboardtim.core.DashboardError
import it.cartaz.dashboardtim.core.DataMovement
import it.cartaz.dashboardtim.core.RenewalDetection
import it.cartaz.dashboardtim.core.RenewalEvent
import it.cartaz.dashboardtim.core.SavedSession
import it.cartaz.dashboardtim.core.SimLine
import it.cartaz.dashboardtim.core.SyncResult
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ServerSocketFactory

class SyncServiceTest {

    private val line = "3330000000"

    private fun aggr(events: Int) = """{"status":"OK","movements":[{"reqCategory":"DATI","numOfEvents":$events}]}"""
    private fun page(totalPages: Int, time: String, volume: String) =
        """{"status":"OK","totalPages":$totalPages,"movements":[{"reqCategory":"DATI","movementsDetails":[{"dateTime":"2026-11-28T$time","volume":"$volume","desc":"Traff. dati"}]}]}"""
    private fun renewals(date: String) =
        """{"status":"OK","movements":[{"movementsDetails":[{"dateTime":"${date}T00:00:08","desc":"Rinnovo offerta","amount":-11.98}]}]}"""
    private fun empty() = """{"status":"OK","movements":[]}"""
    private fun ko() = """{"status":"KO"}"""

    companion object {
        private val FIXED_NOW: LocalDateTime = LocalDateTime.of(2026, 11, 28, 12, 0, 0)
        private val runCounter = AtomicInteger(0)
        private val runHandlers = ConcurrentHashMap<String, (RecordedRequest, String) -> MockResponse>()
        private lateinit var sharedServer: MockWebServer

        @JvmStatic
        @BeforeClass
        fun startSharedServer() {
            sharedServer = MockWebServer()
            // Disable Nagle's algorithm on loopback keep-alive sockets to avoid Linux 40ms delayed-ACK stalls.
            sharedServer.serverSocketFactory = object : ServerSocketFactory() {
                override fun createServerSocket(): ServerSocket = object : ServerSocket() {
                    override fun accept(): Socket = super.accept().apply { tcpNoDelay = true }
                }
                override fun createServerSocket(port: Int): ServerSocket = object : ServerSocket(port) {
                    override fun accept(): Socket = super.accept().apply { tcpNoDelay = true }
                }
                override fun createServerSocket(port: Int, backlog: Int): ServerSocket =
                    object : ServerSocket(port, backlog) {
                        override fun accept(): Socket = super.accept().apply { tcpNoDelay = true }
                    }
                override fun createServerSocket(port: Int, backlog: Int, ifAddress: InetAddress?): ServerSocket =
                    object : ServerSocket(port, backlog, ifAddress) {
                        override fun accept(): Socket = super.accept().apply { tcpNoDelay = true }
                    }
            }
            sharedServer.dispatcher = object : Dispatcher() {
                override fun dispatch(req: RecordedRequest): MockResponse {
                    val rawPath = req.requestUrl?.encodedPath.orEmpty()
                    val trimmed = rawPath.removePrefix("/")
                    val slashIdx = trimmed.indexOf('/')
                    val runKey = if (slashIdx > 0) trimmed.substring(0, slashIdx) else trimmed
                    val subPath = if (slashIdx > 0) trimmed.substring(slashIdx) else "/"
                    val handler = runHandlers[runKey] ?: return MockResponse().setResponseCode(404)
                    return handler(req, subPath)
                }
            }
            sharedServer.start()
        }

        @JvmStatic
        @AfterClass
        fun stopSharedServer() {
            TimApiClient.SHARED_HTTP_CLIENT.connectionPool.evictAll()
            sharedServer.shutdown()
        }
    }

    private class InMemoryStorage : StorageRepository {
        val lines = LinkedHashMap<String, SimLine>()
        val movements = LinkedHashMap<String, DataMovement>()
        val renewals = LinkedHashMap<String, RenewalEvent>()
        val metadata = LinkedHashMap<String, String>()
        val hasMovementsCalls = AtomicInteger(0)
        val upsertSimLinesCalls = AtomicInteger(0)
        val upsertRenewalsCalls = AtomicInteger(0)
        val setMetadataBatchCalls = AtomicInteger(0)
        val lastMetadataBatchKeys = mutableListOf<Set<String>>()

        override fun upsertSimLines(lines: List<SimLine>) = synchronized(this) {
            upsertSimLinesCalls.incrementAndGet()
            lines.forEach { this.lines[it.msisdn] = it }
        }

        override fun upsertMovements(movements: List<DataMovement>) = synchronized(this) {
            for (m in movements) {
                val k = "${m.msisdn}|${m.eventDatetime}|${m.volumeRaw}|${m.description}|${m.occurrenceIndex}"
                this.movements[k] = m
            }
        }

        override fun upsertRenewals(renewals: List<RenewalEvent>) = synchronized(this) {
            upsertRenewalsCalls.incrementAndGet()
            for (r in renewals) {
                val k = "${r.msisdn}|${r.eventDatetime}|${r.description}"
                this.renewals[k] = r
            }
        }

        override fun renewals(msisdn: String): List<RenewalEvent> = synchronized(this) {
            renewals.values.filter { it.msisdn == msisdn }.sortedByDescending { it.eventDatetime }
        }

        fun setLastSync(msisdn: String, value: String) = synchronized(this) {
            metadata["last_sync_at:$msisdn"] = value
            Unit
        }

        override fun lastSync(msisdn: String): String = synchronized(this) {
            metadata["last_sync_at:$msisdn"].orEmpty()
        }

        override fun getMetadata(key: String): String = synchronized(this) {
            metadata[key].orEmpty()
        }

        fun setMetadata(key: String, value: String) = synchronized(this) {
            metadata[key] = value
            Unit
        }

        override fun setMetadataBatch(entries: Map<String, String>) = synchronized(this) {
            setMetadataBatchCalls.incrementAndGet()
            lastMetadataBatchKeys.add(entries.keys.toSet())
            metadata.putAll(entries)
        }

        fun countMovements(msisdn: String): Long = synchronized(this) {
            movements.values.count { it.msisdn == msisdn }.toLong()
        }

        override fun hasMovements(msisdn: String): Boolean = synchronized(this) {
            hasMovementsCalls.incrementAndGet()
            movements.values.any { it.msisdn == msisdn }
        }
    }

    private class InMemorySession : SessionRepository {
        @Volatile var session = SavedSession()
        val saveCount = AtomicInteger(0)
        override fun loadSession(): SavedSession = session
        override fun saveSession(session: SavedSession) {
            saveCount.incrementAndGet()
            this.session = session
        }
        fun clearSession() { session = SavedSession() }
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
        session: InMemorySession = InMemorySession().apply { this.session = SavedSession(authToken = "tok") },
        now: LocalDateTime = FIXED_NOW,
        onConsistenze: (() -> Unit)? = null,
    ): Triple<Result<SyncResult>, InMemoryStorage, Pair<InMemorySession, List<String>>> {
        val requestedPaths = ConcurrentLinkedQueue<String>()
        val pageCounters = ConcurrentHashMap<String, AtomicInteger>()
        val runKey = "r${runCounter.incrementAndGet()}"
        runHandlers[runKey] = { req, path ->
            val url = req.requestUrl!!
            val prof = url.queryParameter("prof") ?: "PROF16"
            requestedPaths.add("$path?prof=$prof")
            val body = when {
                path.endsWith("/consistenze") -> {
                    onConsistenze?.invoke()
                    spec.consistenze
                }
                path.endsWith("/AGGR") -> spec.aggrByProf[prof] ?: empty()
                path.endsWith("/DATI") -> {
                    val pages = spec.datiByProf[prof].orEmpty()
                    val idx = pageCounters.computeIfAbsent("$path|$prof") { AtomicInteger(0) }.getAndIncrement()
                    pages.getOrElse(idx) { empty() }
                }
                path.endsWith("/ATTRINN") -> spec.renewalsByProf[prof] ?: empty()
                else -> empty()
            }
            MockResponse().setResponseCode(200).setBody(body)
        }
        return try {
            val client = TimApiClient(
                authToken = "tok",
                baseUrl = sharedServer.url("/$runKey").toString(),
                timeoutSeconds = 5,
            )
            val result = runCatching {
                SyncService.syncWithClient(
                    storage = storage,
                    sessionStore = session,
                    request = request,
                    client = client,
                    now = now,
                )
            }
            Triple(result, storage, session to requestedPaths.toList())
        } finally {
            runHandlers.remove(runKey)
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
    fun unreadableRowsAreReportedAsWarnings() = runTest {
        val (res, _, _) = runRoutedSync(
            RouteSpec(
                aggrByProf = mapOf("PROF18" to empty(), "PROF17" to empty(), "PROF16" to aggr(2)),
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
            setLastSync(line, DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").format(FIXED_NOW))
            setMetadata("history_month:$line", DateTimeFormatter.ofPattern("MM/yyyy").format(FIXED_NOW))
        }
        val (res, _, sessAndPaths) = runRoutedSync(
            spec = RouteSpec(
                aggrByProf = mapOf("PROF16" to aggr(1)),
                datiByProf = mapOf("PROF16" to listOf(page(1, "10:20:00", "192.00 MB"))),
                renewalsByProf = mapOf("PROF16" to renewals("2026-11-15")),
            ),
            request = SyncRequest(msisdn = line, fullHistory = true),
            storage = storage,
        )
        val syncResult = res.getOrThrow()
        assertFalse(syncResult.lineReplaced)
        assertEquals(1, syncResult.eventsFetched)
        val paths = sessAndPaths.second
        assertTrue("Expected no PROF17 request, got $paths", paths.none { it.contains("PROF17") })
        assertTrue("Expected no PROF18 request, got $paths", paths.none { it.contains("PROF18") })
        assertEquals(1, storage.hasMovementsCalls.get())
        assertEquals(1, storage.setMetadataBatchCalls.get())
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
        assertEquals(setOf("last_sync_at:$line"), storage.lastMetadataBatchKeys.last())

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
    fun skippedHistoryProfileIsRetriedOnTheNextSync() = runTest {
        val storage = InMemoryStorage()
        val firstSpec = RouteSpec(
            aggrByProf = mapOf("PROF18" to ko(), "PROF17" to empty(), "PROF16" to aggr(1)),
            datiByProf = mapOf("PROF16" to listOf(page(1, "10:00:00", "192.00 MB"))),
        )
        val firstResult = runRoutedSync(firstSpec, SyncRequest(msisdn = line, fullHistory = true), storage).first.getOrThrow()
        assertTrue(firstResult.warnings.isEmpty())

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
    fun partialHistoryProfileWithMissingMovementsIsRetriedOnNextSync() = runTest {
        val storage = InMemoryStorage()
        val partialSpec = RouteSpec(
            aggrByProf = mapOf("PROF18" to aggr(5), "PROF17" to empty(), "PROF16" to aggr(1)),
            datiByProf = mapOf(
                "PROF18" to listOf(page(1, "09:00:00", "10 MB")),
                "PROF16" to listOf(page(1, "10:00:00", "192.00 MB")),
            ),
        )
        val firstResult = runRoutedSync(partialSpec, SyncRequest(msisdn = line, fullHistory = true), storage).first.getOrThrow()
        assertEquals(1, firstResult.warnings.size)

        val completeSpec = RouteSpec(
            aggrByProf = mapOf("PROF18" to aggr(1), "PROF17" to empty(), "PROF16" to aggr(1)),
            datiByProf = mapOf(
                "PROF18" to listOf(page(1, "09:00:00", "10 MB")),
                "PROF16" to listOf(page(1, "10:00:00", "192.00 MB")),
            ),
        )
        val (_, _, second) = runRoutedSync(completeSpec, SyncRequest(msisdn = line, fullHistory = true), storage)
        assertTrue("Expected partial PROF18 to be retried, got ${second.second}", second.second.any { it.contains("PROF18") })

        val (_, _, third) = runRoutedSync(completeSpec, SyncRequest(msisdn = line, fullHistory = true), storage)
        assertTrue("Expected completed PROF18 to be skipped, got ${third.second}", third.second.none { it.contains("PROF18") })
    }

    @Test
    fun backgroundPeriodicSyncSameDaySkipsConsistenzeAndRenewals() = runTest {
        val storage = InMemoryStorage()
        val aggrWithUsage = """{"status":"OK","finalCR":14.50,"movements":[{"reqCategory":"DATI","numOfEvents":1,"totalUsage":"192.00 MB"}]}"""
        val spec = RouteSpec(
            aggrByProf = mapOf("PROF16" to aggrWithUsage, "PROF17" to empty(), "PROF18" to empty()),
            datiByProf = mapOf("PROF16" to listOf(page(1, "10:00:00", "192.00 MB"))),
            renewalsByProf = mapOf("PROF16" to renewals("2026-11-15"), "PROF17" to empty()),
        )
        // First sync of the day refreshes lines + renewals and records meta_sync_day.
        runRoutedSync(spec, SyncRequest(msisdn = line, fullHistory = true, refreshAccountMetadata = true), storage).first.getOrThrow()
        val simUpsertsAfterFirst = storage.upsertSimLinesCalls.get()
        val renUpsertsAfterFirst = storage.upsertRenewalsCalls.get()

        // Periodic background sync on the same day with unchanged AGGR sends ONLY 1 HTTP call (/AGGR).
        val (r2, _, sessAndPaths2) = runRoutedSync(
            spec,
            SyncRequest(msisdn = line, fullHistory = true, refreshAccountMetadata = false),
            storage,
        )
        val res2 = r2.getOrThrow()
        assertEquals(0, res2.eventsFetched)
        assertEquals(RenewalDetection.Unknown, res2.renewal)
        assertEquals(listOf("/api/balanceMovements/$line/AGGR?prof=PROF16"), sessAndPaths2.second)
        assertEquals(simUpsertsAfterFirst, storage.upsertSimLinesCalls.get())
        assertEquals(renUpsertsAfterFirst, storage.upsertRenewalsCalls.get())

        // Periodic sync on the same day with new traffic sends ONLY /AGGR + /DATI (2 HTTP calls).
        val changedSpec = spec.copy(
            aggrByProf = mapOf("PROF16" to """{"status":"OK","finalCR":14.50,"movements":[{"reqCategory":"DATI","numOfEvents":2,"totalUsage":"384.00 MB"}]}"""),
            datiByProf = mapOf("PROF16" to listOf(page(1, "10:20:00", "192.00 MB"))),
        )
        val (r3, _, sessAndPaths3) = runRoutedSync(
            changedSpec,
            SyncRequest(msisdn = line, fullHistory = true, refreshAccountMetadata = false),
            storage,
        )
        assertEquals(1, r3.getOrThrow().eventsFetched)
        assertEquals(
            listOf(
                "/api/balanceMovements/$line/AGGR?prof=PROF16",
                "/api/balanceMovements/$line/DATI?prof=PROF16",
            ),
            sessAndPaths3.second,
        )

        // Next calendar day refreshes /consistenze and /ATTRINN again.
        val (_, _, sessAndPaths4) = runRoutedSync(
            changedSpec,
            SyncRequest(msisdn = line, fullHistory = true, refreshAccountMetadata = false),
            storage,
            now = FIXED_NOW.plusDays(1),
        )
        assertTrue(sessAndPaths4.second.any { it.contains("/consistenze") })
        assertTrue(sessAndPaths4.second.any { it.contains("/ATTRINN") })
    }

    @Test
    fun failedRenewalsApiDoesNotMarkMetadataSyncedForDay() = runTest {
        val storage = InMemoryStorage()
        val spec = RouteSpec(
            aggrByProf = mapOf("PROF16" to aggr(1), "PROF17" to empty(), "PROF18" to empty()),
            datiByProf = mapOf("PROF16" to listOf(page(1, "10:00:00", "192.00 MB"))),
            renewalsByProf = mapOf("PROF16" to "<html>503</html>", "PROF17" to empty()),
        )
        runRoutedSync(spec, SyncRequest(msisdn = line, fullHistory = true, refreshAccountMetadata = true), storage).first.getOrThrow()
        assertEquals("", storage.getMetadata("meta_sync_day:$line"))

        val (_, _, sessAndPaths2) = runRoutedSync(
            spec.copy(renewalsByProf = mapOf("PROF16" to renewals("2026-11-15"))),
            SyncRequest(msisdn = line, fullHistory = true, refreshAccountMetadata = false),
            storage,
        )
        assertTrue("Expected /ATTRINN retry after previous API error", sessAndPaths2.second.any { it.contains("/ATTRINN") })
        assertEquals("2026-11-28", storage.getMetadata("meta_sync_day:$line"))
    }

    @Test
    fun backgroundFastPathUnavailablePreservesActiveLineAndReplacesRemovedLine() = runTest {
        val storage = InMemoryStorage().apply {
            upsertSimLines(listOf(SimLine("3331111111"), SimLine(line)))
            upsertMovements(
                listOf(
                    DataMovement(line, "2026-11-28T10:00:00", "2026-11-28", "192.00 MB", 192L * 1024 * 1024, "d", 0.0, 0, "PROF16"),
                ),
            )
            setLastSync(line, DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").format(FIXED_NOW))
            setMetadata("history_month:$line", DateTimeFormatter.ofPattern("MM/yyyy").format(FIXED_NOW))
            setMetadata("meta_sync_day:$line", "2026-11-28")
        }
        // Line is still present on the account: PROF16 KO must fail with Unavailable without switching line.
        val (stillPresentRes, _, sessAndPaths) = runRoutedSync(
            spec = RouteSpec(
                consistenze = """{"status":"OK","sim":[{"fullMsisdn":"3331111111","active":true},{"fullMsisdn":"$line","active":true}]}""",
                aggrByProf = mapOf("PROF16" to ko()),
            ),
            request = SyncRequest(msisdn = line, fullHistory = true, refreshAccountMetadata = false),
            storage = storage,
        )
        assertTrue(stillPresentRes.exceptionOrNull() is DashboardError.Unavailable)
        assertTrue(sessAndPaths.second.none { it.contains("3331111111") })

        // Line was removed from the account: fallback switches to the remaining active line.
        val storage2 = InMemoryStorage().apply {
            upsertSimLines(listOf(SimLine(line)))
            upsertMovements(
                listOf(
                    DataMovement(line, "2026-11-28T10:00:00", "2026-11-28", "192.00 MB", 192L * 1024 * 1024, "d", 0.0, 0, "PROF16"),
                ),
            )
            setLastSync(line, DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").format(FIXED_NOW))
            setMetadata("history_month:$line", DateTimeFormatter.ofPattern("MM/yyyy").format(FIXED_NOW))
            setMetadata("meta_sync_day:$line", "2026-11-28")
        }
        val switchedLine = "3331111111"
        val runKey = "r${runCounter.incrementAndGet()}"
        runHandlers[runKey] = { req, path ->
            val prof = req.requestUrl!!.queryParameter("prof") ?: "PROF16"
            val body = when {
                path.endsWith("/consistenze") -> """{"status":"OK","sim":[{"fullMsisdn":"$switchedLine","active":true}]}"""
                path.contains("/$line/AGGR") -> ko()
                path.contains("/$switchedLine/AGGR") && prof == "PROF16" -> aggr(1)
                path.contains("/$switchedLine/DATI") -> page(1, "11:00:00", "64 MB")
                else -> empty()
            }
            MockResponse().setResponseCode(200).setBody(body)
        }
        try {
            val client = TimApiClient(authToken = "tok", baseUrl = sharedServer.url("/$runKey").toString(), timeoutSeconds = 5)
            val switched = SyncService.syncWithClient(
                storage = storage2,
                sessionStore = InMemorySession().apply { session = SavedSession(authToken = "tok", msisdn = line) },
                request = SyncRequest(msisdn = line, fullHistory = true, refreshAccountMetadata = false),
                client = client,
                now = FIXED_NOW,
            )
            assertTrue(switched.lineReplaced)
            assertEquals(switchedLine, switched.msisdn)
            assertEquals(1, switched.eventsFetched)
        } finally {
            runHandlers.remove(runKey)
        }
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
    fun speculativeSyncReplacesMissingLineAndStoresNewLineOnly() = runTest {
        val oldLine = "3339999999"
        val (res, storage, sessAndReq) = runRoutedSync(
            spec = RouteSpec(
                aggrByProf = mapOf("PROF16" to aggr(1), "PROF17" to empty(), "PROF18" to empty()),
                datiByProf = mapOf("PROF16" to listOf(page(1, "10:00:00", "192.00 MB"))),
                renewalsByProf = mapOf("PROF16" to renewals("2026-11-15"), "PROF17" to empty()),
            ),
            request = SyncRequest(msisdn = oldLine, fullHistory = true),
        )
        val syncResult = res.getOrThrow()
        assertTrue(syncResult.lineReplaced)
        assertEquals(line, syncResult.msisdn)
        assertEquals(1, syncResult.eventsFetched)
        assertEquals(0L, storage.countMovements(oldLine))
        assertEquals(1L, storage.countMovements(line))
        assertEquals(line, sessAndReq.first.loadSession().msisdn)
    }

    @Test
    fun saveSessionPreservesOAuthTokensAndNeverResurrectsClearedSession() = runTest {
        val oauthSession = InMemorySession().apply {
            this.session = SavedSession(
                authToken = "tok",
                refreshToken = "refresh-1",
                accessExpiresAt = 1_800_000_000L,
                refreshExpiresAt = 1_900_000_000L,
            )
        }
        val (res1, _, _) = runRoutedSync(
            spec = RouteSpec(
                aggrByProf = mapOf("PROF16" to empty(), "PROF17" to empty(), "PROF18" to empty()),
            ),
            session = oauthSession,
        )
        res1.getOrThrow()
        assertEquals(line, oauthSession.loadSession().msisdn)
        assertEquals("refresh-1", oauthSession.loadSession().refreshToken)
        assertEquals(1_800_000_000L, oauthSession.loadSession().accessExpiresAt)
        assertEquals(1_900_000_000L, oauthSession.loadSession().refreshExpiresAt)
        assertEquals(1, oauthSession.saveCount.get())

        // Routine sync with unchanged token and line skips re-encrypting & rewriting session.enc.
        val (resRepeat, _, _) = runRoutedSync(
            spec = RouteSpec(
                aggrByProf = mapOf("PROF16" to empty(), "PROF17" to empty(), "PROF18" to empty()),
            ),
            request = SyncRequest(msisdn = line, fullHistory = false),
            session = oauthSession,
        )
        resRepeat.getOrThrow()
        assertEquals(1, oauthSession.saveCount.get())

        val clearedMidSync = InMemorySession().apply {
            this.session = SavedSession(authToken = "tok", refreshToken = "refresh-2")
        }
        val (res2, _, _) = runRoutedSync(
            spec = RouteSpec(
                aggrByProf = mapOf("PROF16" to empty(), "PROF17" to empty(), "PROF18" to empty()),
            ),
            session = clearedMidSync,
            onConsistenze = { clearedMidSync.clearSession() },
        )
        res2.getOrThrow()
        assertEquals("", clearedMidSync.loadSession().authToken)
        assertEquals("", clearedMidSync.loadSession().refreshToken)
    }

    @Test
    fun applySyncToSettingsUpdatesLineAndRenewalRespectingFlags() {
        val base = AppSettings(renewalDay = 1, autoDetectRenewalDay = true, activeMsisdn = "")
        val syncResult = SyncResult(
            msisdn = line,
            lineReplaced = true,
            eventsFetched = 2,
            renewal = RenewalDetection.Day(15),
            warnings = emptyList(),
        )
        val updated = SyncService.applySyncToSettings(base, previousMsisdn = "", result = syncResult)
        assertEquals(line, updated.activeMsisdn)
        assertEquals(15, updated.renewalDay)

        val manual = SyncService.applySyncToSettings(
            base.copy(autoDetectRenewalDay = false, activeMsisdn = line),
            previousMsisdn = line,
            result = syncResult.copy(lineReplaced = false),
        )
        assertEquals(1, manual.renewalDay)

        val ambiguous = SyncService.applySyncToSettings(
            base.copy(renewalDay = 10, activeMsisdn = line),
            previousMsisdn = line,
            result = syncResult.copy(lineReplaced = false, renewal = RenewalDetection.Ambiguous),
        )
        assertEquals(10, ambiguous.renewalDay)
    }

    @Test
    fun apiClientHandlesHttpErrorsInvalidTokenAndPaginationCursors() = runTest {
        val runKey = "r${runCounter.incrementAndGet()}"
        val seenQueries = ConcurrentLinkedQueue<Map<String, String?>>()
        val nextStatus = AtomicInteger(401)
        val pageResponses = ConcurrentLinkedQueue<String>()
        runHandlers[runKey] = { req, path ->
            val url = req.requestUrl!!
            if (path.endsWith("/DATI")) {
                seenQueries.add(
                    mapOf(
                        "next" to url.queryParameter("next"),
                        "id" to url.queryParameter("id"),
                        "cdrKey" to url.queryParameter("cdrKey"),
                        "pageNumber" to url.queryParameter("pageNumber"),
                    ),
                )
                MockResponse().setResponseCode(200).setBody(pageResponses.poll() ?: empty())
            } else {
                MockResponse().setResponseCode(nextStatus.get()).setBody("""{"error":"err"}""")
            }
        }
        try {
            val baseUrl = sharedServer.url("/$runKey").toString()
            val client = TimApiClient(authToken = "tok", baseUrl = baseUrl, timeoutSeconds = 5)

            // 401 and 403 map to DashboardError.Auth
            nextStatus.set(401)
            assertTrue(runCatching { client.getSimLines() }.exceptionOrNull() is DashboardError.Auth)
            nextStatus.set(403)
            assertTrue(runCatching { client.getSimLines() }.exceptionOrNull() is DashboardError.Auth)

            // 500 maps to DashboardError.Api and never leaks MSISDN in the message
            nextStatus.set(500)
            val err500 = runCatching { client.getAggregateDatiInfo(line, "PROF16") }.exceptionOrNull()
            assertTrue(err500 is DashboardError.Api)
            assertTrue(err500!!.message!!.contains("(AGGR)"))
            assertFalse("Error message leaked MSISDN: ${err500.message}", err500.message!!.contains(line))

            // Invalid internal header character maps to DashboardError.Auth
            val badClient = TimApiClient(authToken = "bad\ntoken", baseUrl = baseUrl, timeoutSeconds = 5)
            assertTrue(runCatching { badClient.getSimLines() }.exceptionOrNull() is DashboardError.Auth)

            // Pagination cursors propagate from page 1 to page 2
            pageResponses.add(
                """{"status":"OK","totalPages":2,"lastEventId":"evt1","lastEventCdrKey":"cdr1","movements":[{"reqCategory":"DATI","movementsDetails":[{"dateTime":"2026-11-28T10:00:00","volume":"1 MB","desc":"a"}]}]}""",
            )
            pageResponses.add(
                """{"status":"OK","totalPages":2,"lastEventId":"evt2","lastEventCdrKey":"cdr2","movements":[{"reqCategory":"DATI","movementsDetails":[{"dateTime":"2026-11-28T10:05:00","volume":"2 MB","desc":"b"}]}]}""",
            )
            val parsed = client.getDataMovementsWithAggr(line, "PROF16", AggrDatiInfo(2, "10.00", "3 MB"))
            assertEquals(2, parsed.movements.size)
            val queries = seenQueries.toList()
            assertEquals(2, queries.size)
            assertEquals(mapOf("next" to "null", "id" to "null", "cdrKey" to "null", "pageNumber" to "null"), queries[0])
            assertEquals(mapOf("next" to "Y", "id" to "evt1", "cdrKey" to "cdr1", "pageNumber" to "2"), queries[1])

            // Empty page before totalPages fails instead of stopping silently
            pageResponses.add("""{"status":"OK","totalPages":2,"movements":[{"reqCategory":"DATI","movementsDetails":[]}]}""")
            val emptyErr = runCatching {
                client.getDataMovementsWithAggr(line, "PROF16", AggrDatiInfo(2, "10.00", "3 MB"))
            }.exceptionOrNull()
            assertTrue(emptyErr is DashboardError.Api)
        } finally {
            runHandlers.remove(runKey)
        }
    }

    @Test
    fun prof16AuthFailureFailsFastWhileOlderProfilesStall() = runTest {
        val runKey = "r${runCounter.incrementAndGet()}"
        runHandlers[runKey] = { req, path ->
            val prof = req.requestUrl!!.queryParameter("prof") ?: "PROF16"
            when {
                path.endsWith("/consistenze") ->
                    MockResponse().setResponseCode(200).setBody("""{"status":"OK","sim":[{"fullMsisdn":"$line","active":true}]}""")
                path.endsWith("/AGGR") && prof == "PROF16" ->
                    MockResponse().setResponseCode(401).setBody("""{"error":"expired"}""")
                path.endsWith("/AGGR") ->
                    MockResponse().setResponseCode(200)
                        .setHeadersDelay(4, java.util.concurrent.TimeUnit.SECONDS)
                        .setBody(empty())
                else ->
                    MockResponse().setResponseCode(200)
                        .setHeadersDelay(4, java.util.concurrent.TimeUnit.SECONDS)
                        .setBody(empty())
            }
        }
        try {
            val client = TimApiClient(
                authToken = "tok",
                baseUrl = sharedServer.url("/$runKey").toString(),
                timeoutSeconds = 6,
            )
            val t0 = System.nanoTime()
            val res = runCatching {
                SyncService.syncWithClient(
                    storage = InMemoryStorage(),
                    sessionStore = InMemorySession().apply { session = SavedSession(authToken = "tok") },
                    request = SyncRequest(msisdn = line, fullHistory = true),
                    client = client,
                    now = FIXED_NOW,
                )
            }
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            assertTrue("Expected Auth error, got $res", res.exceptionOrNull() is DashboardError.Auth)
            assertTrue("Expected fail-fast < 1500ms while PROF18/PROF17 stalled 4s, took ${elapsedMs}ms", elapsedMs < 1500L)
        } finally {
            runHandlers.remove(runKey)
        }
    }

    @Test
    fun apiClientEncodesMsisdnPathSegmentSafely() = runTest {
        val runKey = "r${runCounter.incrementAndGet()}"
        var capturedEncodedPath: String? = null
        var capturedQueryKeys: Set<String> = emptySet()
        runHandlers[runKey] = { req, path ->
            capturedEncodedPath = path
            capturedQueryKeys = req.requestUrl?.queryParameterNames.orEmpty()
            MockResponse().setResponseCode(200).setBody(empty())
        }
        try {
            val client = TimApiClient(
                authToken = "tok",
                baseUrl = sharedServer.url("/$runKey").toString(),
                timeoutSeconds = 5,
            )
            client.getAggregateDatiInfo("333/../../evil?injected=1", "PROF16")
            assertEquals("/api/balanceMovements/333%2F..%2F..%2Fevil%3Finjected=1/AGGR", capturedEncodedPath)
            assertFalse(capturedQueryKeys.contains("injected"))
        } finally {
            runHandlers.remove(runKey)
        }
    }

    @Test
    fun sessionUpdateIfPresentDoesNotResurrectClearedSession() {
        val store = InMemorySession()
        assertFalse(store.updateIfPresent { it.copy(authToken = "resurrected") })
        assertFalse(store.loadSession().hasToken())
        assertEquals(0, store.saveCount.get())

        store.saveSession(SavedSession(authToken = "active", msisdn = line))
        assertTrue(store.updateIfPresent { it.copy(authToken = "rotated") })
        assertEquals("rotated", store.loadSession().authToken)
        assertEquals(2, store.saveCount.get())
    }
}
