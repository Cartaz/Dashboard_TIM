package it.cartaz.dashboardtim.data

import it.cartaz.dashboardtim.core.AggrDatiInfo
import it.cartaz.dashboardtim.core.DashboardError
import it.cartaz.dashboardtim.core.MovementAccumulator
import it.cartaz.dashboardtim.core.ParsedMovements
import it.cartaz.dashboardtim.core.RenewalEvent
import it.cartaz.dashboardtim.core.SimLine
import it.cartaz.dashboardtim.core.TimDefaults
import it.cartaz.dashboardtim.core.TimStreamParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InputStream
import java.security.SecureRandom
import java.time.LocalDateTime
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

    private fun buildHeaders(): Headers {
        val now = LocalDateTime.now()
        val dateStr = formatDateAscii(now)
        val timeStr = formatTimeMsAscii(now)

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
        path: String,
        params: List<Pair<String, String>>? = null,
        parser: (InputStream) -> T,
    ): T {
        val urlBuilder = "$baseUrl$path".toHttpUrl().newBuilder()
        params?.forEach { (k, v) -> urlBuilder.addQueryParameter(k, v) }

        val request = Request.Builder()
            .url(urlBuilder.build())
            .headers(buildHeaders())
            .get()
            .build()

        val call = http.newCall(request)
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isCancelled) { // a callTimeout also marks the call canceled: that is a network error
                        if (cont.isActive) cont.resumeWithException(DashboardError.Cancelled())
                        return
                    }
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
                            val endpoint = path.substringAfterLast('/')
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
                            if (cont.isCancelled) { // a callTimeout also marks the call canceled: that is a network error
                                if (cont.isActive) cont.resumeWithException(DashboardError.Cancelled())
                            } else if (cont.isActive) {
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
        getStreamed("/api/v6/consistenze", null, TimStreamParser::parseSimLines)

    suspend fun getAggregateDatiInfo(msisdn: String, prof: String): AggrDatiInfo? {
        val params = listOf(
            "prof" to prof,
            "order" to "1",
            "boundaryCR" to "null",
            "pageWidth" to "5",
            "commonAggrInfo" to "Y",
            "chargedTraffic" to "Y",
            "unchargedTraffic" to "Y",
            "next" to "null",
            "id" to "null",
            "cdrKey" to "null",
            "pageNumber" to "null",
            "totalEvents" to "null",
        )
        return getStreamed("/api/balanceMovements/$msisdn/AGGR", params, TimStreamParser::parseAggrDatiInfo)
    }

    /**
     * Streams every DATI movement of a profile directly into compact [DataMovement] objects
     * without retaining raw JSON DOM pages in memory.
     */
    suspend fun getDataMovements(msisdn: String, prof: String): ParsedMovements {
        val aggrInfo = getAggregateDatiInfo(msisdn, prof)
            ?: return ParsedMovements()
        return getDataMovementsWithAggr(msisdn, prof, aggrInfo)
    }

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
            val params = listOf(
                "prof" to prof,
                "order" to "1",
                "boundaryCR" to boundaryStr,
                "pageWidth" to totalEventsStr,
                "commonAggrInfo" to "Y",
                "chargedTraffic" to "Y",
                "unchargedTraffic" to "Y",
                "next" to nextFlag,
                "id" to lastId,
                "cdrKey" to lastCdrKey,
                "pageNumber" to pageNumber,
                "totalEvents" to totalEventsStr,
            )
            val page = getStreamed("/api/balanceMovements/$msisdn/DATI", params) { stream ->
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
        val params = listOf(
            "prof" to prof,
            "order" to "1",
            "boundaryCR" to "null",
            "pageWidth" to "20",
            "commonAggrInfo" to "Y",
            "chargedTraffic" to "Y",
            "unchargedTraffic" to "Y",
            "next" to "null",
            "id" to "null",
            "cdrKey" to "null",
            "pageNumber" to "null",
            "totalEvents" to "20",
        )
        return getStreamed("/api/balanceMovements/$msisdn/ATTRINN", params) { stream ->
            TimStreamParser.parseRenewals(msisdn, stream)
        }
    }

    companion object {
        private const val MAX_PAGES = 50
        private val RANDOM = SecureRandom()
        private val HEX_LOWER = "0123456789abcdef".toCharArray()
        private val HEX_UPPER = "0123456789ABCDEF".toCharArray()

        // Shared OkHttpClient: compact bounded connection pool + shared dispatcher + HTTP/2 & TLS reuse.
        internal val SHARED_HTTP_CLIENT: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectionPool(ConnectionPool(5, 90, TimeUnit.SECONDS))
                .connectTimeout(TimDefaults.CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(TimDefaults.REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .writeTimeout(TimDefaults.REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .callTimeout(TimDefaults.REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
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

        private fun formatDateAscii(now: LocalDateTime): String {
            val y = now.year
            val m = now.monthValue
            val d = now.dayOfMonth
            val c = CharArray(10)
            c[0] = ('0'.code + (y / 1000) % 10).toChar()
            c[1] = ('0'.code + (y / 100) % 10).toChar()
            c[2] = ('0'.code + (y / 10) % 10).toChar()
            c[3] = ('0'.code + y % 10).toChar()
            c[4] = '-'
            c[5] = ('0'.code + m / 10).toChar()
            c[6] = ('0'.code + m % 10).toChar()
            c[7] = '-'
            c[8] = ('0'.code + d / 10).toChar()
            c[9] = ('0'.code + d % 10).toChar()
            return String(c)
        }

        private fun formatTimeMsAscii(now: LocalDateTime): String {
            val h = now.hour
            val m = now.minute
            val s = now.second
            val ms = now.nano / 1_000_000
            val c = CharArray(12)
            c[0] = ('0'.code + h / 10).toChar()
            c[1] = ('0'.code + h % 10).toChar()
            c[2] = ':'
            c[3] = ('0'.code + m / 10).toChar()
            c[4] = ('0'.code + m % 10).toChar()
            c[5] = ':'
            c[6] = ('0'.code + s / 10).toChar()
            c[7] = ('0'.code + s % 10).toChar()
            c[8] = '.'
            c[9] = ('0'.code + (ms / 100) % 10).toChar()
            c[10] = ('0'.code + (ms / 10) % 10).toChar()
            c[11] = ('0'.code + ms % 10).toChar()
            return String(c)
        }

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
                        if (cont.isCancelled) { // a callTimeout also marks the call canceled: that is a network error
                            if (cont.isActive) cont.resumeWithException(CancellationException())
                            return
                        }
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
