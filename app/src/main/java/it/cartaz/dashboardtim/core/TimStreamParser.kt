package it.cartaz.dashboardtim.core

import java.io.InputStream
import java.nio.charset.StandardCharsets

data class AggrDatiInfo(
    val numOfEvents: Int,
    val boundaryCr: String,
    val totalUsage: String = "",
)

data class StreamedDatiPage(
    val totalPages: Int,
    val lastEventId: String,
    val lastEventCdrKey: String,
    val rawDetailCount: Int,
    val fingerprintA: Long,
    val fingerprintB: Long,
)

/**
 * Single-pass streaming UTF-8 JSON parser for MyTIM API responses.
 * Reads directly from an [InputStream] using a fixed 8 KB byte buffer — zero response String
 * allocation, zero JsonObject/LinkedHashMap DOM tree, zero regex, and bounded string canonicalization.
 */
object TimStreamParser {

    fun parseSimLines(input: InputStream): List<SimLine> {
        val r = JsonStreamReader(input)
        r.skipWs()
        if (r.peek() != '{'.code) {
            throw DashboardError.Api("Struttura risposta MyTIM non riconosciuta.")
        }
        r.consume('{'.code)

        var statusSeen = false
        var statusValue: String? = null
        val lines = ArrayList<SimLine>(4)

        while (true) {
            r.skipWs()
            if (r.peek() == '}'.code) {
                r.advance()
                break
            }
            val key = r.readString()
            r.expectColon()
            when (key) {
                "status" -> {
                    statusSeen = true
                    statusValue = r.readScalarAsStringOrNull()
                }
                "sim" -> {
                    r.skipWs()
                    if (r.peek() == '['.code) {
                        r.advance()
                        while (true) {
                            r.skipWs()
                            if (r.peek() == ']'.code) {
                                r.advance()
                                break
                            }
                            parseSimEntry(r)?.let(lines::add)
                            r.skipWs()
                            if (r.peek() == ','.code) r.advance()
                        }
                    } else {
                        r.skipValue()
                    }
                }
                else -> r.skipValue()
            }
            r.skipWs()
            if (r.peek() == ','.code) r.advance()
        }

        if (statusSeen && statusValue != null && statusValue != "OK") {
            throw DashboardError.Api("Stato inatteso da consistenze: $statusValue")
        }
        return lines
    }

    private fun parseSimEntry(r: JsonStreamReader): SimLine? {
        r.skipWs()
        if (r.peek() != '{'.code) {
            r.skipValue()
            return null
        }
        r.advance()
        var fullMsisdn = ""
        var prefix = ""
        var num = ""
        var status = ""
        var lineType = ""
        var active = true

        while (true) {
            r.skipWs()
            if (r.peek() == '}'.code) {
                r.advance()
                break
            }
            val k = r.readString()
            r.expectColon()
            when (k) {
                "fullMsisdn" -> fullMsisdn = r.readScalarAsStringOrNull().orEmpty().trim()
                "prefix" -> prefix = r.readScalarAsStringOrNull().orEmpty().trim()
                "msisdn" -> num = r.readScalarAsStringOrNull().orEmpty().trim()
                "stato" -> status = r.readScalarAsStringOrNull().orEmpty()
                "type" -> lineType = r.readScalarAsStringOrNull().orEmpty()
                "active" -> active = r.readTruthy()
                else -> r.skipValue()
            }
            r.skipWs()
            if (r.peek() == ','.code) r.advance()
        }

        var msisdn = fullMsisdn
        if (msisdn.isEmpty()) {
            msisdn = when {
                num.isNotEmpty() && prefix.isNotEmpty() && !num.startsWith(prefix) -> "$prefix$num"
                num.isNotEmpty() -> num
                else -> prefix
            }
        }
        msisdn = msisdn.trim()
        if (msisdn.isEmpty()) return null
        return SimLine(
            msisdn = msisdn,
            status = status.ifEmpty { "ATTIVO" },
            lineType = lineType.ifEmpty { "PP" },
            active = active,
        )
    }

    fun parseAggrDatiInfo(input: InputStream): AggrDatiInfo? {
        val r = JsonStreamReader(input)
        r.skipWs()
        if (r.peek() != '{'.code) {
            // Not JSON (e.g. an HTML maintenance page): an error, not "no older months".
            throw DashboardError.Api("Risposta MyTIM non in formato JSON valido.")
        }
        r.advance()

        var status: String? = null
        var boundaryCr = "null"
        var datiEvents = 0
        var totalUsage = ""

        while (true) {
            r.skipWs()
            if (r.peek() == '}'.code) {
                r.advance()
                break
            }
            val key = r.readString()
            r.expectColon()
            when (key) {
                "status" -> status = r.readScalarAsStringOrNull()
                "finalCR" -> boundaryCr = r.readScalarAsStringOrNull() ?: "null"
                "movements" -> {
                    r.skipWs()
                    if (r.peek() == '['.code) {
                        r.advance()
                        while (true) {
                            r.skipWs()
                            if (r.peek() == ']'.code) {
                                r.advance()
                                break
                            }
                            if (r.peek() == '{'.code) {
                                r.advance()
                                var cat = ""
                                var events = 0
                                var usage = ""
                                while (true) {
                                    r.skipWs()
                                    if (r.peek() == '}'.code) {
                                        r.advance()
                                        break
                                    }
                                    val mk = r.readString()
                                    r.expectColon()
                                    when (mk) {
                                        "reqCategory" -> cat = r.readScalarAsStringOrNull().orEmpty()
                                        "numOfEvents" -> events = r.readScalarAsStringOrNull()?.trim()?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                                        "totalUsage" -> usage = r.readScalarAsStringOrNull().orEmpty().trim()
                                        else -> r.skipValue()
                                    }
                                    r.skipWs()
                                    if (r.peek() == ','.code) r.advance()
                                }
                                if (cat == "DATI" && datiEvents == 0) {
                                    datiEvents = events
                                    totalUsage = usage
                                }
                            } else {
                                r.skipValue()
                            }
                            r.skipWs()
                            if (r.peek() == ','.code) r.advance()
                        }
                    } else {
                        r.skipValue()
                    }
                }
                else -> r.skipValue()
            }
            r.skipWs()
            if (r.peek() == ','.code) r.advance()
        }

        if (status != "OK") {
            throw DashboardError.Unavailable("MyTIM ha risposto con stato ${status ?: "assente"}.")
        }
        if (datiEvents == 0) return null
        return AggrDatiInfo(numOfEvents = datiEvents, boundaryCr = boundaryCr, totalUsage = totalUsage)
    }

    /**
     * Streams a single `DATI` page directly into [accumulator], producing zero DOM objects
     * and computing a compact 128-bit fingerprint for O(1) duplicate-page detection.
     */
    fun parseDatiPageInto(
        input: InputStream,
        msisdn: String,
        sourceProfile: String,
        accumulator: MovementAccumulator,
    ): StreamedDatiPage {
        val r = JsonStreamReader(input)
        r.skipWs()
        if (r.peek() != '{'.code) {
            throw DashboardError.Api("Struttura risposta MyTIM non riconosciuta.")
        }
        r.advance()

        var status: String? = null
        var totalPages = 1
        var lastEventId = "null"
        var lastEventCdrKey = "null"
        var rawCount = 0
        var fpA = 0x9E3779B97F4A7C15UL.toLong()
        var fpB = 0xBF58476D1CE4E5B9UL.toLong()

        while (true) {
            r.skipWs()
            if (r.peek() == '}'.code) {
                r.advance()
                break
            }
            val key = r.readString()
            r.expectColon()
            when (key) {
                "status" -> status = r.readScalarAsStringOrNull()
                "totalPages" -> totalPages = r.readScalarAsStringOrNull()?.trim()?.toIntOrNull()?.takeIf { it >= 0 } ?: 1
                "lastEventId" -> lastEventId = r.readScalarAsStringOrNull().orEmpty().ifEmpty { "null" }
                "lastEventCdrKey" -> lastEventCdrKey = r.readScalarAsStringOrNull().orEmpty().ifEmpty { "null" }
                "movements" -> {
                    r.skipWs()
                    if (r.peek() == '['.code) {
                        r.advance()
                        while (true) {
                            r.skipWs()
                            if (r.peek() == ']'.code) {
                                r.advance()
                                break
                            }
                            if (r.peek() == '{'.code) {
                                val groupStats = parseMovementsGroup(r, msisdn, sourceProfile, accumulator)
                                rawCount += groupStats.rawCount
                                fpA = mix64(fpA xor groupStats.fpA)
                                fpB = mix64(fpB + groupStats.fpB)
                            } else {
                                r.skipValue()
                            }
                            r.skipWs()
                            if (r.peek() == ','.code) r.advance()
                        }
                    } else {
                        r.skipValue()
                    }
                }
                else -> r.skipValue()
            }
            r.skipWs()
            if (r.peek() == ','.code) r.advance()
        }

        if (status != "OK") {
            throw DashboardError.Api("MyTIM ha risposto con stato ${status ?: "assente"}.")
        }
        return StreamedDatiPage(
            totalPages = totalPages,
            lastEventId = lastEventId,
            lastEventCdrKey = lastEventCdrKey,
            rawDetailCount = rawCount,
            fingerprintA = fpA,
            fingerprintB = fpB,
        )
    }

    private data class GroupStats(val rawCount: Int, val fpA: Long, val fpB: Long)

    private fun parseMovementsGroup(
        r: JsonStreamReader,
        msisdn: String,
        sourceProfile: String,
        accumulator: MovementAccumulator,
    ): GroupStats {
        r.advance() // '{'
        var reqCategory: String? = null
        val startIndex = accumulator.movements.size
        val startSkipped = accumulator.skipped
        var rawCount = 0
        var fpA = 0L
        var fpB = 0L
        var readDetailsBeforeCategory = false

        while (true) {
            r.skipWs()
            if (r.peek() == '}'.code) {
                r.advance()
                break
            }
            val k = r.readString()
            r.expectColon()
            when (k) {
                "reqCategory" -> reqCategory = r.readScalarAsStringOrNull()
                "movementsDetails" -> {
                    if (reqCategory != null && reqCategory != "DATI") {
                        r.skipValue()
                    } else {
                        if (reqCategory == null) readDetailsBeforeCategory = true
                        r.skipWs()
                        if (r.peek() == '['.code) {
                            r.advance()
                            while (true) {
                                r.skipWs()
                                if (r.peek() == ']'.code) {
                                    r.advance()
                                    break
                                }
                                if (r.peek() == '{'.code) {
                                    val h = parseSingleMovement(r, msisdn, sourceProfile, accumulator)
                                    rawCount++
                                    fpA = mix64(fpA * 31L + h)
                                    fpB = mix64(fpB xor (h + rawCount.toLong() * 0x9E3779B9L))
                                } else {
                                    r.skipValue()
                                }
                                r.skipWs()
                                if (r.peek() == ','.code) r.advance()
                            }
                        } else {
                            r.skipValue()
                        }
                    }
                }
                else -> r.skipValue()
            }
            r.skipWs()
            if (r.peek() == ','.code) r.advance()
        }

        // If `movementsDetails` appeared before `reqCategory` and category wasn't DATI, roll back
        if (readDetailsBeforeCategory && reqCategory != "DATI") {
            accumulator.rollbackTo(startIndex, startSkipped)
            return GroupStats(0, 0L, 0L)
        }
        return GroupStats(rawCount, fpA, fpB)
    }

    private fun parseSingleMovement(
        r: JsonStreamReader,
        msisdn: String,
        sourceProfile: String,
        accumulator: MovementAccumulator,
    ): Long {
        r.advance() // '{'
        var dtStr = ""
        var volStr = ""
        var descStr = ""
        var amount = 0.0

        while (true) {
            r.skipWs()
            if (r.peek() == '}'.code) {
                r.advance()
                break
            }
            val kLen = r.readStringToBuf()
            r.expectColon()
            when {
                r.bufEquals(kLen, "dateTime") -> {
                    dtStr = r.readTrimmedScalarAsString()
                }
                r.bufEquals(kLen, "volume") -> {
                    val vLen = r.readTrimmedScalarToBuf()
                    volStr = accumulator.internVolumeFromBuf(r.charBuf, vLen)
                }
                r.bufEquals(kLen, "desc") -> {
                    val dLen = r.readTrimmedScalarToBuf()
                    descStr = accumulator.internDescFromBuf(r.charBuf, dLen)
                }
                r.bufEquals(kLen, "amount") -> {
                    amount = r.readDoubleOrZeroFast()
                }
                else -> r.skipValue()
            }
            r.skipWs()
            if (r.peek() == ','.code) r.advance()
        }

        val itemHash = mix64(
            dtStr.hashCode().toLong() * 1000003L xor
                volStr.hashCode().toLong() * 31L xor
                descStr.hashCode().toLong(),
        )

        accumulator.addRaw(msisdn, dtStr, volStr, descStr, amount, sourceProfile)
        return itemHash
    }

    fun parseRenewals(msisdn: String, input: InputStream): List<RenewalEvent> {
        val r = JsonStreamReader(input)
        r.skipWs()
        if (r.peek() != '{'.code) {
            throw DashboardError.Api("Struttura risposta MyTIM non riconosciuta.")
        }
        r.advance()

        var status: String? = null
        val out = ArrayList<RenewalEvent>(8)

        while (true) {
            r.skipWs()
            if (r.peek() == '}'.code) {
                r.advance()
                break
            }
            val key = r.readString()
            r.expectColon()
            when (key) {
                "status" -> status = r.readScalarAsStringOrNull()
                "movements" -> {
                    r.skipWs()
                    if (r.peek() == '['.code) {
                        r.advance()
                        while (true) {
                            r.skipWs()
                            if (r.peek() == ']'.code) {
                                r.advance()
                                break
                            }
                            if (r.peek() == '{'.code) {
                                r.advance()
                                while (true) {
                                    r.skipWs()
                                    if (r.peek() == '}'.code) {
                                        r.advance()
                                        break
                                    }
                                    val gk = r.readString()
                                    r.expectColon()
                                    if (gk == "movementsDetails") {
                                        r.skipWs()
                                        if (r.peek() == '['.code) {
                                            r.advance()
                                            while (true) {
                                                r.skipWs()
                                                if (r.peek() == ']'.code) {
                                                    r.advance()
                                                    break
                                                }
                                                if (r.peek() == '{'.code) {
                                                    r.advance()
                                                    var dt = ""
                                                    var desc = ""
                                                    var amount = 0.0
                                                    while (true) {
                                                        r.skipWs()
                                                        if (r.peek() == '}'.code) {
                                                            r.advance()
                                                            break
                                                        }
                                                        val ik = r.readString()
                                                        r.expectColon()
                                                        when (ik) {
                                                            "dateTime" -> dt = r.readScalarAsStringOrNull().orEmpty().trim()
                                                            "desc" -> desc = r.readScalarAsStringOrNull().orEmpty().trim()
                                                            "amount" -> amount = r.readDoubleOrZero()
                                                            else -> r.skipValue()
                                                        }
                                                        r.skipWs()
                                                        if (r.peek() == ','.code) r.advance()
                                                    }
                                                    val evDate = dt.take(10)
                                                    if (isValidIsoDateAscii(evDate)) {
                                                        out.add(RenewalEvent(msisdn, dt, evDate, desc, amount))
                                                    }
                                                } else {
                                                    r.skipValue()
                                                }
                                                r.skipWs()
                                                if (r.peek() == ','.code) r.advance()
                                            }
                                        } else {
                                            r.skipValue()
                                        }
                                    } else {
                                        r.skipValue()
                                    }
                                    r.skipWs()
                                    if (r.peek() == ','.code) r.advance()
                                }
                            } else {
                                r.skipValue()
                            }
                            r.skipWs()
                            if (r.peek() == ','.code) r.advance()
                        }
                    } else {
                        r.skipValue()
                    }
                }
                else -> r.skipValue()
            }
            r.skipWs()
            if (r.peek() == ','.code) r.advance()
        }

        if (status != "OK") {
            throw DashboardError.Api("MyTIM ha risposto con stato ${status ?: "assente"}.")
        }
        return out
    }

    /** Zero-allocation YYYY-MM-DD validator matching LocalDate.of calendar rules. */
    fun isValidIsoDateAscii(s: String): Boolean {
        if (s.length != 10 || s[4] != '-' || s[7] != '-') return false
        val y = parseDigits4(s, 0)
        val m = parseDigits2(s, 5)
        val d = parseDigits2(s, 8)
        if (y < 0 || m !in 1..12 || d < 1) return false
        val maxDay = when (m) {
            1, 3, 5, 7, 8, 10, 12 -> 31
            4, 6, 9, 11 -> 30
            2 -> if ((y % 4 == 0 && y % 100 != 0) || (y % 400 == 0)) 29 else 28
            else -> return false
        }
        return d <= maxDay
    }

    private fun parseDigits4(s: String, off: Int): Int {
        var v = 0
        for (i in off until off + 4) {
            val d = s[i] - '0'
            if (d !in 0..9) return -1
            v = v * 10 + d
        }
        return v
    }

    private fun parseDigits2(s: String, off: Int): Int {
        val d0 = s[off] - '0'
        val d1 = s[off + 1] - '0'
        if (d0 !in 0..9 || d1 !in 0..9) return -1
        return d0 * 10 + d1
    }

    private fun mix64(z0: Long): Long {
        var z = z0
        z = (z xor (z ushr 30)) * -4658895280553007687L
        z = (z xor (z ushr 27)) * -7723592293110705685L
        return z xor (z ushr 31)
    }
}

/**
 * Bounded-memory accumulator across pages of a single profile.
 * - Deduplicates repeated volume/description/day strings.
 * - Zero-HashMap fast-path when timestamps arrive monotonically (all TIM `order=1` pages):
 *   duplicate seconds are guaranteed adjacent, avoiding 3,300+ HashMap$Node & Triple allocations.
 * - Automatically promotes to a lazy HashMap if out-of-order timestamps ever appear.
 */
class MovementAccumulator(expectedCapacity: Int = 256) {
    val movements = ArrayList<DataMovement>(expectedCapacity.coerceIn(16, 16_384))
    var skipped: Int = 0
        private set

    // Tiny bounded caches (discarded once the profile finishes)
    // Open-addressing power-of-2 table: O(1) lookup, zero HashMap$Node, zero Long boxing (-1L = invalid).
    private var lastDayStr: String = ""
    private var lastDescStr: String = ""
    private var lastVolStr: String = ""
    private var lastVolBytes: Long = -1L
    private val volTableKeys = arrayOfNulls<String>(VOL_TABLE_SIZE)
    private val volTableBytes = LongArray(VOL_TABLE_SIZE)
    private var volTableCount: Int = 0

    // Monotonic fast-path state: direction 0=unknown, 1=asc, -1=desc, 2=unordered (uses compact HashMap)
    private var orderMode: Int = 0
    private var prevDt: String = ""
    private var sameSecStart: Int = 0
    private var firstByDt: HashMap<String, DataMovement>? = null
    private var collisionCounts: HashMap<Triple<String, String, String>, Int>? = null

    fun internVolume(raw: String): String {
        if (raw.isEmpty()) {
            lastVolStr = "0 B"
            lastVolBytes = 0L
            return "0 B"
        }
        if (raw === lastVolStr || raw == lastVolStr) return lastVolStr
        var slot = hashString(raw) and VOL_TABLE_MASK
        while (true) {
            val k = volTableKeys[slot] ?: break
            if (k == raw) {
                lastVolStr = k
                lastVolBytes = volTableBytes[slot]
                return k
            }
            slot = (slot + 1) and VOL_TABLE_MASK
        }
        val parsed = VolumeParser.parseVolumeToBytes(raw) ?: -1L
        if (volTableCount < VOL_TABLE_MAX) {
            volTableKeys[slot] = raw
            volTableBytes[slot] = parsed
            volTableCount++
        }
        lastVolStr = raw
        lastVolBytes = parsed
        return raw
    }

    fun internVolumeFromBuf(buf: CharArray, len: Int): String {
        if (len == 0) {
            lastVolStr = "0 B"
            lastVolBytes = 0L
            return "0 B"
        }
        if (bufMatchesString(buf, len, lastVolStr)) return lastVolStr
        var slot = hashChars(buf, len) and VOL_TABLE_MASK
        while (true) {
            val k = volTableKeys[slot] ?: break
            if (bufMatchesString(buf, len, k)) {
                lastVolStr = k
                lastVolBytes = volTableBytes[slot]
                return k
            }
            slot = (slot + 1) and VOL_TABLE_MASK
        }
        val s = String(buf, 0, len)
        val parsed = VolumeParser.parseVolumeToBytes(s) ?: -1L
        if (volTableCount < VOL_TABLE_MAX) {
            volTableKeys[slot] = s
            volTableBytes[slot] = parsed
            volTableCount++
        }
        lastVolStr = s
        lastVolBytes = parsed
        return s
    }

    fun internDesc(raw: String): String {
        if (raw == lastDescStr) return lastDescStr
        lastDescStr = raw
        return raw
    }

    fun internDescFromBuf(buf: CharArray, len: Int): String {
        if (len == 0) return ""
        if (bufMatchesString(buf, len, lastDescStr)) return lastDescStr
        val s = String(buf, 0, len)
        lastDescStr = s
        return s
    }

    private fun bufMatchesString(buf: CharArray, len: Int, s: String): Boolean {
        if (s.length != len) return false
        for (i in 0 until len) {
            if (buf[i] != s[i]) return false
        }
        return true
    }

    private fun hashChars(buf: CharArray, len: Int): Int {
        var h = 0
        for (i in 0 until len) h = h * 31 + buf[i].code
        return h xor (h ushr 16)
    }

    private fun hashString(s: String): Int {
        var h = 0
        for (i in 0 until s.length) h = h * 31 + s[i].code
        return h xor (h ushr 16)
    }

    /** Returns parsed volume bytes (>= 0L) or -1L if invalid, with zero Long boxing. */
    private fun resolveVolumeBytesFast(normalizedVol: String): Long {
        if (normalizedVol === lastVolStr) return lastVolBytes
        if (normalizedVol == "0 B") return 0L
        if (normalizedVol == lastVolStr) return lastVolBytes
        var slot = hashString(normalizedVol) and VOL_TABLE_MASK
        while (true) {
            val k = volTableKeys[slot] ?: break
            if (k === normalizedVol || k == normalizedVol) {
                lastVolStr = k
                lastVolBytes = volTableBytes[slot]
                return lastVolBytes
            }
            slot = (slot + 1) and VOL_TABLE_MASK
        }
        val parsed = VolumeParser.parseVolumeToBytes(normalizedVol) ?: -1L
        if (volTableCount < VOL_TABLE_MAX) {
            volTableKeys[slot] = normalizedVol
            volTableBytes[slot] = parsed
            volTableCount++
        }
        lastVolStr = normalizedVol
        lastVolBytes = parsed
        return parsed
    }

    private companion object {
        const val VOL_TABLE_SIZE = 128
        const val VOL_TABLE_MASK = VOL_TABLE_SIZE - 1
        const val VOL_TABLE_MAX = 64
    }

    private fun promoteToMap() {
        val cap = (movements.size + movements.size / 3).coerceAtLeast(32)
        val map = HashMap<String, DataMovement>(cap)
        var col: HashMap<Triple<String, String, String>, Int>? = null
        for (m in movements) {
            val prev = map.putIfAbsent(m.eventDatetime, m)
            if (prev != null) {
                val c = col ?: HashMap<Triple<String, String, String>, Int>(16).also { col = it }
                val pk = Triple(prev.eventDatetime, prev.volumeRaw, prev.description)
                if (!c.containsKey(pk)) c[pk] = 1
                val mk = Triple(m.eventDatetime, m.volumeRaw, m.description)
                c[mk] = (c[mk] ?: 0) + 1
            }
        }
        firstByDt = map
        collisionCounts = col
        orderMode = 2
    }

    fun addRaw(
        msisdn: String,
        dtStr: String,
        volStr: String,
        descStr: String,
        amount: Double,
        sourceProfile: String,
    ) {
        if (dtStr.length < 10) {
            skipped++
            return
        }
        val eventDate: String = if (lastDayStr.length == 10 && dtStr.startsWith(lastDayStr)) {
            lastDayStr
        } else {
            val cand = dtStr.substring(0, 10)
            if (!TimStreamParser.isValidIsoDateAscii(cand)) {
                skipped++
                return
            }
            lastDayStr = cand
            cand
        }

        val normalizedVol = volStr.ifEmpty { "0 B" }
        val volumeBytes = resolveVolumeBytesFast(normalizedVol)
        if (volumeBytes < 0L) {
            skipped++
            return
        }

        val occIdx: Int = if (orderMode != 2) {
            if (movements.isEmpty()) {
                prevDt = dtStr
                sameSecStart = 0
                0
            } else {
                val cmp = dtStr.compareTo(prevDt)
                if (cmp == 0) {
                    var count = 0
                    for (i in sameSecStart until movements.size) {
                        val m = movements[i]
                        if (m.volumeRaw == normalizedVol && m.description == descStr) count++
                    }
                    count
                } else {
                    val dir = if (cmp > 0) 1 else -1
                    if (orderMode == 0) {
                        orderMode = dir
                        prevDt = dtStr
                        sameSecStart = movements.size
                        0
                    } else if (orderMode == dir) {
                        prevDt = dtStr
                        sameSecStart = movements.size
                        0
                    } else {
                        promoteToMap()
                        lookupMapOccIdx(dtStr, normalizedVol, descStr)
                    }
                }
            }
        } else {
            lookupMapOccIdx(dtStr, normalizedVol, descStr)
        }

        val movement = DataMovement(
            msisdn = msisdn,
            eventDatetime = dtStr,
            eventDate = eventDate,
            volumeRaw = normalizedVol,
            volumeBytes = volumeBytes,
            description = descStr,
            amount = amount,
            occurrenceIndex = occIdx,
            sourceProfile = sourceProfile,
        )
        if (orderMode == 2) {
            val fMap = firstByDt!!
            if (!fMap.containsKey(dtStr)) fMap[dtStr] = movement
        }
        movements.add(movement)
    }

    private fun lookupMapOccIdx(dtStr: String, volStr: String, descStr: String): Int {
        val fMap = firstByDt!!
        val existing = fMap[dtStr] ?: return 0
        val cMap = collisionCounts ?: HashMap<Triple<String, String, String>, Int>(16).also {
            collisionCounts = it
        }
        val existingKey = Triple(existing.eventDatetime, existing.volumeRaw, existing.description)
        if (!cMap.containsKey(existingKey)) {
            cMap[existingKey] = 1
        }
        val curKey = Triple(dtStr, volStr, descStr)
        val prev = cMap[curKey] ?: 0
        cMap[curKey] = prev + 1
        return prev
    }

    fun rollbackTo(targetSize: Int, targetSkipped: Int) {
        while (movements.size > targetSize) {
            movements.removeAt(movements.lastIndex)
        }
        skipped = targetSkipped
        if (orderMode == 2) {
            promoteToMap()
        } else if (movements.isEmpty()) {
            orderMode = 0
            prevDt = ""
            sameSecStart = 0
        } else {
            prevDt = movements.last().eventDatetime
            var idx = movements.lastIndex
            while (idx > 0 && movements[idx - 1].eventDatetime == prevDt) idx--
            sameSecStart = idx
        }
    }
}

/**
 * Minimal RFC-8259 streaming UTF-8 JSON scanner over an [InputStream] using a compact 4 KB buffer
 * and zero-allocation key/value matching directly against [charBuf].
 */
internal class JsonStreamReader(private val input: InputStream) {
    private val buf = ByteArray(4096)
    private var pos = 0
    private var limit = 0
    private var eof = false
    var charBuf = CharArray(128)
        private set

    fun bufEquals(len: Int, target: String): Boolean {
        if (target.length != len) return false
        for (i in 0 until len) {
            if (charBuf[i] != target[i]) return false
        }
        return true
    }

    fun readStringToBuf(): Int {
        skipWs()
        consume('"'.code)
        var len = 0
        while (true) {
            while (pos < limit) {
                val b = buf[pos++].toInt() and 0xFF
                if (b == '"'.code) return len
                if (b == '\\'.code) {
                    len = appendChar(len, readEscape())
                    continue
                }
                if (b < 0x80) {
                    len = appendChar(len, b.toChar())
                } else {
                    len = appendUtf8Multibyte(len, b)
                }
            }
            if (!fill()) throw DashboardError.Api("Risposta MyTIM non in formato JSON valido.")
        }
    }

    private fun readBareTokenToBuf(): Int {
        var len = 0
        while (true) {
            val b = peek()
            if (b < 0 || b == ','.code || b == '}'.code || b == ']'.code ||
                b == ' '.code || b == '\n'.code || b == '\r'.code || b == '\t'.code
            ) {
                return len
            }
            advance()
            len = appendChar(len, b.toChar())
        }
    }

    private fun trimCharBufInPlace(rawLen: Int): Int {
        var s = 0
        var e = rawLen
        while (s < e && charBuf[s].isWhitespace()) s++
        while (e > s && charBuf[e - 1].isWhitespace()) e--
        val outLen = e - s
        if (s > 0 && outLen > 0) {
            System.arraycopy(charBuf, s, charBuf, 0, outLen)
        }
        return outLen
    }

    fun readTrimmedScalarToBuf(): Int {
        skipWs()
        val rawLen = when (peek()) {
            '"'.code -> readStringToBuf()
            'n'.code -> {
                val l = readBareTokenToBuf()
                if (bufEquals(l, "null")) 0 else l
            }
            '{'.code, '['.code -> {
                skipValue()
                0
            }
            else -> readBareTokenToBuf()
        }
        return trimCharBufInPlace(rawLen)
    }

    fun readTrimmedScalarAsString(): String {
        skipWs()
        // Zero-intermediate-buffer fast-path for pure ASCII quoted strings contained in `buf`
        // (covers 100% of TIM `dateTime` values like "2026-12-06T12:34:56").
        if (pos < limit && (buf[pos].toInt() and 0xFF) == '"'.code) {
            var p = pos + 1
            while (p < limit) {
                val b = buf[p].toInt() and 0xFF
                if (b == '"'.code) {
                    var s = pos + 1
                    var e = p
                    while (s < e && (buf[s].toInt() and 0xFF) <= ' '.code) s++
                    while (e > s && (buf[e - 1].toInt() and 0xFF) <= ' '.code) e--
                    pos = p + 1
                    return if (e <= s) "" else String(buf, s, e - s, StandardCharsets.ISO_8859_1)
                }
                if (b == '\\'.code || b >= 0x80) break
                p++
            }
        }
        val len = readTrimmedScalarToBuf()
        return if (len == 0) "" else String(charBuf, 0, len)
    }

    fun readDoubleOrZeroFast(): Double {
        val len = readTrimmedScalarToBuf()
        if (len == 0) return 0.0
        if (len == 1 && charBuf[0] == '0') return 0.0
        if (len == 3 && charBuf[0] == '0' && charBuf[1] == '.' && charBuf[2] == '0') return 0.0
        return String(charBuf, 0, len).toDoubleOrNull() ?: 0.0
    }

    private fun fill(): Boolean {
        if (eof) return false
        val n = input.read(buf, 0, buf.size)
        if (n <= 0) {
            eof = true
            pos = 0
            limit = 0
            return false
        }
        pos = 0
        limit = n
        return true
    }

    fun peek(): Int {
        if (pos >= limit && !fill()) return -1
        return buf[pos].toInt() and 0xFF
    }

    fun advance(): Int {
        if (pos >= limit && !fill()) return -1
        return buf[pos++].toInt() and 0xFF
    }

    fun skipWs() {
        while (true) {
            if (pos >= limit && !fill()) return
            val b = buf[pos].toInt() and 0xFF
            if (b == ' '.code || b == '\n'.code || b == '\r'.code || b == '\t'.code) {
                pos++
            } else {
                return
            }
        }
    }

    fun consume(expected: Int) {
        val c = advance()
        if (c != expected) {
            throw DashboardError.Api("Risposta MyTIM non in formato JSON valido.")
        }
    }

    fun expectColon() {
        skipWs()
        consume(':'.code)
    }

    fun readString(): String {
        skipWs()
        consume('"'.code)
        var len = 0
        while (true) {
            // Fast ASCII scan directly inside the current byte buffer
            while (pos < limit) {
                val b = buf[pos++].toInt() and 0xFF
                if (b == '"'.code) {
                    return String(charBuf, 0, len)
                }
                if (b == '\\'.code) {
                    len = appendChar(len, readEscape())
                    continue
                }
                if (b < 0x80) {
                    len = appendChar(len, b.toChar())
                } else {
                    len = appendUtf8Multibyte(len, b)
                }
            }
            if (!fill()) throw DashboardError.Api("Risposta MyTIM non in formato JSON valido.")
        }
    }

    private fun appendChar(len: Int, ch: Char): Int {
        if (len == charBuf.size) {
            charBuf = charBuf.copyOf(charBuf.size * 2)
        }
        charBuf[len] = ch
        return len + 1
    }

    private fun readEscape(): Char {
        return when (val esc = advance()) {
            '"'.code -> '"'
            '\\'.code -> '\\'
            '/'.code -> '/'
            'b'.code -> '\b'
            'f'.code -> '\u000C'
            'n'.code -> '\n'
            'r'.code -> '\r'
            't'.code -> '\t'
            'u'.code -> {
                var code = 0
                repeat(4) {
                    val h = advance()
                    val digit = when (h) {
                        in '0'.code..'9'.code -> h - '0'.code
                        in 'a'.code..'f'.code -> h - 'a'.code + 10
                        in 'A'.code..'F'.code -> h - 'A'.code + 10
                        else -> throw DashboardError.Api("Risposta MyTIM non in formato JSON valido.")
                    }
                    code = (code shl 4) or digit
                }
                code.toChar()
            }
            else -> throw DashboardError.Api("Risposta MyTIM non in formato JSON valido.")
        }
    }

    private fun appendUtf8Multibyte(startLen: Int, b0: Int): Int {
        var len = startLen
        if ((b0 and 0xE0) == 0xC0) {
            val b1 = advance()
            val cp = ((b0 and 0x1F) shl 6) or (b1 and 0x3F)
            len = appendChar(len, cp.toChar())
        } else if ((b0 and 0xF0) == 0xE0) {
            val b1 = advance()
            val b2 = advance()
            val cp = ((b0 and 0x0F) shl 12) or ((b1 and 0x3F) shl 6) or (b2 and 0x3F)
            len = appendChar(len, cp.toChar())
        } else if ((b0 and 0xF8) == 0xF0) {
            val b1 = advance()
            val b2 = advance()
            val b3 = advance()
            val cp = ((b0 and 0x07) shl 18) or ((b1 and 0x3F) shl 12) or
                ((b2 and 0x3F) shl 6) or (b3 and 0x3F)
            val adj = cp - 0x10000
            len = appendChar(len, (0xD800 + (adj ushr 10)).toChar())
            len = appendChar(len, (0xDC00 + (adj and 0x3FF)).toChar())
        } else {
            len = appendChar(len, '\uFFFD')
        }
        return len
    }

    private fun readBareToken(): String {
        var len = 0
        while (true) {
            val b = peek()
            if (b < 0 || b == ','.code || b == '}'.code || b == ']'.code ||
                b == ' '.code || b == '\n'.code || b == '\r'.code || b == '\t'.code
            ) {
                break
            }
            advance()
            len = appendChar(len, b.toChar())
        }
        return String(charBuf, 0, len)
    }

    fun readScalarAsStringOrNull(): String? {
        skipWs()
        return when (peek()) {
            '"'.code -> readString()
            'n'.code -> {
                val tok = readBareToken()
                if (tok == "null") null else tok
            }
            '{'.code, '['.code -> {
                skipValue()
                null
            }
            else -> readBareToken().ifEmpty { null }
        }
    }

    fun readDoubleOrZero(): Double {
        val raw = readScalarAsStringOrNull()?.trim() ?: return 0.0
        if (raw == "0" || raw == "0.0" || raw == "0.00") return 0.0
        return raw.toDoubleOrNull() ?: 0.0
    }

    fun readTruthy(): Boolean {
        skipWs()
        return when (peek()) {
            'n'.code -> {
                readBareToken()
                false
            }
            't'.code -> {
                readBareToken()
                true
            }
            'f'.code -> {
                readBareToken()
                false
            }
            '"'.code -> readString().isNotEmpty()
            '{'.code, '['.code -> {
                skipValue()
                true
            }
            else -> (readBareToken().toDoubleOrNull() ?: 0.0) != 0.0
        }
    }

    fun skipValue() {
        skipWs()
        when (peek()) {
            '"'.code -> skipString()
            '{'.code -> {
                advance()
                var depth = 1
                while (depth > 0) {
                    val b = advance()
                    if (b < 0) throw DashboardError.Api("Risposta MyTIM non in formato JSON valido.")
                    when (b) {
                        '"'.code -> skipStringAfterOpenQuote()
                        '{'.code -> depth++
                        '}'.code -> depth--
                    }
                }
            }
            '['.code -> {
                advance()
                var depth = 1
                while (depth > 0) {
                    val b = advance()
                    if (b < 0) throw DashboardError.Api("Risposta MyTIM non in formato JSON valido.")
                    when (b) {
                        '"'.code -> skipStringAfterOpenQuote()
                        '['.code -> depth++
                        ']'.code -> depth--
                    }
                }
            }
            // A value was expected: EOF or a stray delimiter means a truncated or malformed body.
            // Without this the callers' array/object loops would spin forever on EOF.
            else -> if (readBareToken().isEmpty()) {
                throw DashboardError.Api("Risposta MyTIM non in formato JSON valido.")
            }
        }
    }

    private fun skipString() {
        consume('"'.code)
        skipStringAfterOpenQuote()
    }

    private fun skipStringAfterOpenQuote() {
        while (true) {
            while (pos < limit) {
                val b = buf[pos++].toInt() and 0xFF
                if (b == '"'.code) return
                if (b == '\\'.code) {
                    if (pos < limit) pos++ else advance()
                }
            }
            if (!fill()) throw DashboardError.Api("Risposta MyTIM non in formato JSON valido.")
        }
    }
}
