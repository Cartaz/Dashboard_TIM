package it.cartaz.dashboardtim.data

import it.cartaz.dashboardtim.core.AggrDatiInfo
import it.cartaz.dashboardtim.core.DashboardError
import it.cartaz.dashboardtim.core.DateRanges
import it.cartaz.dashboardtim.core.MovementAccumulator
import it.cartaz.dashboardtim.core.ParsedMovements
import it.cartaz.dashboardtim.core.RenewalEvent
import it.cartaz.dashboardtim.core.SimLine
import it.cartaz.dashboardtim.core.TimDefaults
import it.cartaz.dashboardtim.core.TimStreamParser
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InputStream
import java.security.SecureRandom
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Async HTTP client for MyTIM API (`api.tim.it`), using a shared OkHttp connection pool
 * and single-pass streaming JSON parsing directly off the response InputStream (zero DOM).
 */
class TimApiClient(
    authToken: String,
    baseUrl: String = TimDefaults.API_BASE_URL,
    timeoutSeconds: Long = TimDefaults.REQUEST_TIMEOUT_SECONDS,
) {
    val authToken: String = authToken.trim()
    private val baseUrl: String = baseUrl.trimEnd('/')
    private val sessionId: String = hex24()
    private val businessId: String = hex24()

    private val http: OkHttpClient = if (timeoutSeconds == TimDefaults.REQUEST_TIMEOUT_SECONDS) {
        SHARED_HTTP_CLIENT
    } else {
        // Shares the singleton ConnectionPool, Dispatcher and TLS context (zero new threads/sockets).
        SHARED_HTTP_CLIENT.newBuilder()
            .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .writeTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .callTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .build()
    }

    // Allows multi-MB /DATI streams to finish on slow 3G/LTE links while readTimeout(30s) still
    // catches stalled/dropped connections and callTimeout(180s) bounds slow-drip servers.
    private val streamingHttp: OkHttpClient = if (timeoutSeconds == TimDefaults.REQUEST_TIMEOUT_SECONDS) {
        STREAMING_HTTP_CLIENT
    } else {
        http
    }

    private fun buildHeaders(): Headers {
        val now = LocalDateTime.now()
        val dateStr = DateRanges.formatDateIso(now.toLocalDate())
        val timeStr = now.format(TIME_MS_FMT)

        return try {
            Headers.Builder()
                .add("Accept", "application/json")
                .add("Authorization", "Bearer $authToken")
                .add("channel", "MYTIMWEB")
                .add("sourcesystem", "WEB")
                .add("sessionid", sessionId)
                .add("businessid", businessId)
                .add("transactionid", hex24Upper())
                .add("messageid", hex24())
                .add("interactiondate-date", dateStr)
                .add("interactiondate-time", timeStr)
                .add("Origin", TimDefaults.MYTIM_ORIGIN)
                .add("Referer", "${TimDefaults.MYTIM_ORIGIN}/")
                .add("User-Agent", TimDefaults.USER_AGENT)
                .build()
        } catch (_: IllegalArgumentException) {
            throw DashboardError.Auth("Token MyTIM contiene caratteri non validi.")
        }
    }

    private suspend fun <T> getStreamed(
        pathSegments: List<String>,
        params: List<Pair<String, String>>? = null,
        client: OkHttpClient = http,
        parser: (InputStream) -> T,
    ): T {
        val urlBuilder = baseUrl.toHttpUrl().newBuilder()
        pathSegments.forEach { urlBuilder.addPathSegment(it) }
        params?.forEach { (k, v) -> urlBuilder.addQueryParameter(k, v) }

        val request = Request.Builder()
            .url(urlBuilder.build())
            .headers(buildHeaders())
            .get()
            .build()

        val call = client.newCall(request)
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isCancelled) return // a callTimeout also marks the call canceled: that is a network error
                    if (cont.isActive) {
                        val reason = e.message ?: e.javaClass.simpleName
                        cont.resumeWithException(
                            DashboardError.Api("Errore di rete verso TIM: $reason"),
                        )
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { resp ->
                        val statusCode = resp.code
                        if (statusCode == 401 || statusCode == 403) {
                            if (cont.isActive) {
                                cont.resumeWithException(
                                    DashboardError.Auth("Sessione MyTIM scaduta o non autorizzata."),
                                )
                            }
                            return
                        }
                        if (statusCode >= 400) {
                            // The path contains the phone number: only its last segment is safe to show and log.
                            val endpoint = pathSegments.lastOrNull().orEmpty()
                            if (cont.isActive) {
                                cont.resumeWithException(
                                    DashboardError.Api("Risposta HTTP $statusCode da MyTIM ($endpoint)."),
                                )
                            }
                            return
                        }
                        val body = resp.body
                        if (body == null) {
                            if (cont.isActive) {
                                cont.resumeWithException(
                                    DashboardError.Api("Risposta MyTIM vuota."),
                                )
                            }
                            return
                        }
                        try {
                            val result = parser(body.byteStream())
                            if (cont.isActive) cont.resume(result)
                        } catch (e: DashboardError) {
                            if (cont.isActive) cont.resumeWithException(e)
                        } catch (e: IOException) {
                            if (cont.isCancelled) return // a callTimeout also marks the call canceled: that is a network error
                            if (cont.isActive) {
                                cont.resumeWithException(
                                    DashboardError.Api("Errore lettura risposta TIM: ${e.message}"),
                                )
                            }
                        } catch (_: Exception) {
                            if (cont.isActive) {
                                cont.resumeWithException(
                                    DashboardError.Api("Risposta MyTIM non in formato JSON valido."),
                                )
                            }
                        }
                    }
                }
            })
        }
    }

    suspend fun getSimLines(): List<SimLine> =
        getStreamed(listOf("api", "v6", "consistenze"), null, parser = TimStreamParser::parseSimLines)

    suspend fun getAggregateDatiInfo(msisdn: String, prof: String): AggrDatiInfo? {
        val params = balanceMovementParams(prof = prof, pageWidth = "5")
        return getStreamed(listOf("api", "balanceMovements", msisdn, "AGGR"), params, parser = TimStreamParser::parseAggrDatiInfo)
    }

    /**
     * Streams every DATI movement of a profile directly into compact [DataMovement] objects
     * without retaining raw JSON DOM pages in memory.
     */
    suspend fun getDataMovementsWithAggr(
        msisdn: String,
        prof: String,
        aggrInfo: AggrDatiInfo,
    ): ParsedMovements {
        val datiEvents = aggrInfo.numOfEvents
        val boundaryStr = aggrInfo.boundaryCr
        val totalEventsStr = datiEvents.toString()

        val accumulator = MovementAccumulator(expectedCapacity = datiEvents)
        var pageNumber = "null"
        var nextFlag = "null"
        var lastId = "null"
        var lastCdrKey = "null"
        var totalRawDetails = 0
        var prevCount = -1
        var prevFpA = 0L
        var prevFpB = 0L

        for (currentPage in 1..MAX_PAGES) {
            val params = balanceMovementParams(
                prof = prof,
                pageWidth = totalEventsStr,
                totalEvents = totalEventsStr,
                boundaryCr = boundaryStr,
                next = nextFlag,
                id = lastId,
                cdrKey = lastCdrKey,
                pageNumber = pageNumber,
            )
            val page = getStreamed(
                listOf("api", "balanceMovements", msisdn, "DATI"),
                params,
                client = streamingHttp,
            ) { stream ->
                TimStreamParser.parseDatiPageInto(stream, msisdn, prof, accumulator)
            }

            if (prevCount > 0 && page.rawDetailCount == prevCount &&
                page.fingerprintA == prevFpA && page.fingerprintB == prevFpB
            ) {
                throw DashboardError.Api("MyTIM ha ripetuto la stessa pagina di movimenti.")
            }

            val finished = currentPage >= page.totalPages
            if (page.rawDetailCount == 0 && !finished) {
                throw DashboardError.Api("MyTIM ha interrotto l'elenco dei movimenti.")
            }

            totalRawDetails += page.rawDetailCount
            prevCount = page.rawDetailCount
            prevFpA = page.fingerprintA
            prevFpB = page.fingerprintB

            nextFlag = "Y"
            lastId = page.lastEventId
            lastCdrKey = page.lastEventCdrKey
            pageNumber = (currentPage + 1).toString()

            if (finished) break
            if (currentPage == MAX_PAGES) {
                throw DashboardError.Api("MyTIM ha più di $MAX_PAGES pagine di movimenti.")
            }
        }

        return ParsedMovements(
            movements = accumulator.movements,
            skipped = accumulator.skipped,
            missing = (datiEvents - totalRawDetails).coerceAtLeast(0),
        )
    }

    suspend fun getRenewals(msisdn: String, prof: String): List<RenewalEvent> {
        val params = balanceMovementParams(prof = prof, pageWidth = "20", totalEvents = "20")
        return getStreamed(listOf("api", "balanceMovements", msisdn, "ATTRINN"), params) { stream ->
            TimStreamParser.parseRenewals(msisdn, stream)
        }
    }

    private fun balanceMovementParams(
        prof: String,
        pageWidth: String,
        totalEvents: String = "null",
        boundaryCr: String = "null",
        next: String = "null",
        id: String = "null",
        cdrKey: String = "null",
        pageNumber: String = "null",
    ): List<Pair<String, String>> = listOf(
        "prof" to prof,
        "order" to "1",
        "boundaryCR" to boundaryCr,
        "pageWidth" to pageWidth,
        "commonAggrInfo" to "Y",
        "chargedTraffic" to "Y",
        "unchargedTraffic" to "Y",
        "next" to next,
        "id" to id,
        "cdrKey" to cdrKey,
        "pageNumber" to pageNumber,
        "totalEvents" to totalEvents,
    )

    companion object {
        private const val MAX_PAGES = 250
        private val RANDOM = SecureRandom()
        private val HEX_LOWER = "0123456789abcdef".toCharArray()
        private val HEX_UPPER = "0123456789ABCDEF".toCharArray()
        private val TIME_MS_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.ROOT)

        // Shared OkHttpClient: raised per-host concurrency (8) & pool (8) so 6 concurrent sync
        // requests never queue behind OkHttp's default 5-per-host cap; keeps 30s callTimeout for
        // short calls & TimOAuth token POSTs.
        internal val SHARED_HTTP_CLIENT: OkHttpClient by lazy {
            val dispatcher = Dispatcher().apply {
                maxRequestsPerHost = 8
            }
            OkHttpClient.Builder()
                .dispatcher(dispatcher)
                .connectionPool(ConnectionPool(8, 90, TimeUnit.SECONDS))
                .connectTimeout(TimDefaults.CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(TimDefaults.REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .writeTimeout(TimDefaults.REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .callTimeout(TimDefaults.REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build()
        }

        private val STREAMING_HTTP_CLIENT: OkHttpClient by lazy {
            SHARED_HTTP_CLIENT.newBuilder()
                .callTimeout(TimDefaults.STREAMING_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build()
        }

        private val PROBE_HTTP_CLIENT: OkHttpClient by lazy {
            SHARED_HTTP_CLIENT.newBuilder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .callTimeout(15, TimeUnit.SECONDS)
                .build()
        }

        private fun hex24(alphabet: CharArray = HEX_LOWER): String {
            val bytes = ByteArray(12)
            RANDOM.nextBytes(bytes)
            val chars = CharArray(24)
            for (i in 0 until 12) {
                val v = bytes[i].toInt() and 0xFF
                chars[i * 2] = alphabet[v ushr 4]
                chars[i * 2 + 1] = alphabet[v and 0x0F]
            }
            return String(chars)
        }

        private fun hex24Upper(): String = hex24(HEX_UPPER)

        /** Quick reachability probe matching desktop commit `a5e8e41`. */
        suspend fun checkMyTimReachable(
            url: String = TimDefaults.MYTIM_TRAFFIC_URL,
            host: String = TimDefaults.MYTIM_HOST,
        ) {
            val req = Request.Builder().url(url).get().build()
            val call = PROBE_HTTP_CLIENT.newCall(req)
            suspendCancellableCoroutine<Unit> { cont ->
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isCancelled) return // a callTimeout also marks the call canceled: that is a network error
                        if (cont.isActive) {
                            cont.resumeWithException(
                                DashboardError.Api(
                                    "Il sito $host non risponde da questa connessione: riprova più tardi o cambia rete.",
                                ),
                            )
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        response.close()
                        if (cont.isActive) cont.resume(Unit)
                    }
                })
            }
        }
    }
}
