package it.cartaz.dashboardtim.core

import kotlin.math.abs
import kotlin.math.roundToLong

object VolumeParser {

    /**
     * Zero-allocation parser for MyTIM volume strings (e.g. "192.01 MB", "536.78 KB", "260 B", "192,01 MB").
     * Returns null when the text is not a volume, so callers never mistake it for zero traffic.
     */
    fun parseVolumeToBytes(raw: String): Long? {
        var start = 0
        var end = raw.length
        while (start < end && raw[start].isWhitespace()) start++
        while (end > start && raw[end - 1].isWhitespace()) end--
        if (start == end) return null

        var i = start
        val intStart = i
        var intAcc = 0L
        var overflow = false
        while (i < end && raw[i] in '0'..'9') {
            val d = raw[i] - '0'
            if (intAcc <= 900_000_000_000_000L) {
                intAcc = intAcc * 10L + d
            } else {
                overflow = true
            }
            i++
        }
        if (i == intStart) return null

        var fracAcc = 0L
        var fracDiv = 1.0
        var hasComma = false
        if (i < end && (raw[i] == '.' || raw[i] == ',')) {
            hasComma = raw[i] == ','
            i++
            val fracStart = i
            while (i < end && raw[i] in '0'..'9') {
                val d = raw[i] - '0'
                if (fracDiv < 1e12) {
                    fracAcc = fracAcc * 10L + d
                    fracDiv *= 10.0
                } else {
                    overflow = true
                }
                i++
            }
            if (i == fracStart) return null
        }
        val numEnd = i

        while (i < end && raw[i].isWhitespace()) i++

        val unitStart = i
        while (i < end && (raw[i] in 'a'..'z' || raw[i] in 'A'..'Z')) i++
        if (i == unitStart || i != end) return null

        val multiplier = matchUnitMultiplier(raw, unitStart, end - unitStart) ?: return null

        val parsed: Double = if (!overflow) {
            if (fracAcc == 0L) intAcc.toDouble() else intAcc.toDouble() + (fracAcc.toDouble() / fracDiv)
        } else {
            val slice = raw.substring(start, numEnd)
            (if (hasComma) slice.replace(',', '.') else slice).toDoubleOrNull() ?: return null
        }

        if (!parsed.isFinite() || parsed < 0.0) return null
        val scaled = parsed * multiplier.toDouble()
        if (!scaled.isFinite()) return null
        return Math.rint(scaled).toLong()
    }

    private fun matchUnitMultiplier(s: String, off: Int, len: Int): Long? = when (len) {
        1 -> if (s[off] == 'B' || s[off] == 'b') 1L else null
        2 -> {
            val c0 = s[off].uppercaseChar()
            val c1 = s[off + 1].uppercaseChar()
            if (c1 != 'B') null else when (c0) {
                'K' -> TimDefaults.BYTES_PER_KB
                'M' -> TimDefaults.BYTES_PER_MB
                'G' -> TimDefaults.BYTES_PER_GB
                'T' -> TimDefaults.BYTES_PER_TB
                else -> null
            }
        }
        3 -> {
            val c0 = s[off].uppercaseChar()
            val c1 = s[off + 1].uppercaseChar()
            val c2 = s[off + 2].uppercaseChar()
            if (c1 != 'I' || c2 != 'B') null else when (c0) {
                'K' -> TimDefaults.BYTES_PER_KB
                'M' -> TimDefaults.BYTES_PER_MB
                'G' -> TimDefaults.BYTES_PER_GB
                'T' -> TimDefaults.BYTES_PER_TB
                else -> null
            }
        }
        4 -> if (s.regionMatches(off, "BYTE", 0, 4, ignoreCase = true)) 1L else null
        5 -> if (s.regionMatches(off, "BYTES", 0, 5, ignoreCase = true)) 1L else null
        else -> null
    }

    /** Zero-regex fixed-point decimal formatter using Italian comma or dot separator. */
    fun appendFixedDecimal(
        sb: StringBuilder,
        value: Double,
        decimals: Int,
        decimalSep: Char = ',',
    ) {
        if (!value.isFinite()) {
            sb.append("0")
            return
        }
        val neg = value < 0.0
        val scale = when (decimals) {
            0 -> 1L
            1 -> 10L
            2 -> 100L
            3 -> 1_000L
            4 -> 10_000L
            else -> {
                var p = 1L
                repeat(decimals) { p *= 10L }
                p
            }
        }
        val scaled = (abs(value) * scale.toDouble()).roundToLong()
        if (neg && scaled > 0L) sb.append('-')
        val intPart = scaled / scale
        sb.append(intPart)
        if (decimals > 0) {
            sb.append(decimalSep)
            val fracPart = scaled % scale
            var div = scale / 10L
            while (div > 0L) {
                sb.append(('0'.code + ((fracPart / div) % 10L).toInt()).toChar())
                div /= 10L
            }
        }
    }

    /** Formats a byte count into Italian human-readable units (GB/MB/KB/B) without regex/Formatter. */
    fun formatBytesHuman(numBytes: Long): String {
        if (numBytes <= 0L) return "0,00 GB"
        if (numBytes >= TimDefaults.BYTES_PER_GB) {
            val gb = numBytes.toDouble() / TimDefaults.BYTES_PER_GB.toDouble()
            val sb = StringBuilder(12)
            appendFixedDecimal(sb, gb, 2, ',')
            sb.append(" GB")
            return sb.toString()
        }
        if (numBytes >= TimDefaults.BYTES_PER_MB) {
            val mb = numBytes.toDouble() / TimDefaults.BYTES_PER_MB.toDouble()
            val sb = StringBuilder(12)
            appendFixedDecimal(sb, mb, 1, ',')
            sb.append(" MB")
            return sb.toString()
        }
        if (numBytes >= TimDefaults.BYTES_PER_KB) {
            val kb = (numBytes.toDouble() / TimDefaults.BYTES_PER_KB.toDouble()).roundToLong()
            return "$kb KB"
        }
        return "$numBytes B"
    }

    /** Formats a GB value with Italian decimal comma. */
    fun formatGb(valueGb: Double, decimals: Int): String {
        val sb = StringBuilder(12)
        appendFixedDecimal(sb, valueGb, decimals, ',')
        sb.append(" GB")
        return sb.toString()
    }

    /** Formats a percentage with 1 decimal and Italian comma (e.g. "18,5%"). */
    fun formatPercentIt(valuePct: Double): String {
        val sb = StringBuilder(8)
        appendFixedDecimal(sb, valuePct, 1, ',')
        sb.append('%')
        return sb.toString()
    }

    /** Formats a 10-digit Italian MSISDN as "XXX XXX XXXX". */
    fun formatMsisdn(msisdn: String): String {
        val clean = msisdn.trim()
        if (clean.length == 10 && clean.all { it in '0'..'9' }) {
            val c = CharArray(12)
            c[0] = clean[0]; c[1] = clean[1]; c[2] = clean[2]
            c[3] = ' '
            c[4] = clean[3]; c[5] = clean[4]; c[6] = clean[5]
            c[7] = ' '
            c[8] = clean[6]; c[9] = clean[7]; c[10] = clean[8]; c[11] = clean[9]
            return String(c)
        }
        return clean
    }

    /** Formats a non-negative integer with Italian dot thousands separator (e.g. 9031 -> "9.031"). */
    fun formatIntIt(value: Long): String {
        val s = value.coerceAtLeast(0L).toString()
        val len = s.length
        if (len <= 3) return s
        val out = StringBuilder(len + len / 3)
        for (idx in 0 until len) {
            if (idx > 0 && (len - idx) % 3 == 0) {
                out.append('.')
            }
            out.append(s[idx])
        }
        return out.toString()
    }

    fun formatBlocksLabel(blocks: Long): String = if (blocks == 1L) "1 blocco" else "$blocks blocchi"
}
