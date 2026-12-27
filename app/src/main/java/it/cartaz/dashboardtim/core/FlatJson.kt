package it.cartaz.dashboardtim.core

/**
 * Strict RFC-8259 flat JSON object parser and escaped JSON string writer for [AppSettings]
 * and [SavedSession]. Avoids classloading `kotlinx.serialization.json` (~70–250 ms on cold
 * startup, widget updates, and background worker wake-ups) and builds zero DOM AST trees.
 */
internal object FlatJson {

    private const val MAX_NESTING_DEPTH = 64
    private val HEX_LOWER = "0123456789abcdef".toCharArray()

    enum class ValueKind {
        STRING,
        NUMBER,
        BOOLEAN,
        NULL,
        OTHER,
    }

    /**
     * Parses [raw] strictly as a single top-level RFC-8259 JSON object, invoking [onEntry] for
     * every top-level key-value pair in encounter order (last duplicate key wins).
     * Returns `true` if [raw] is a valid JSON object with no trailing tokens, `false` otherwise.
     */
    inline fun parseObject(
        raw: String,
        onEntry: (key: String, kind: ValueKind, value: String) -> Unit,
    ): Boolean {
        val r = Reader(raw)
        r.skipWs()
        if (!r.consume('{')) return false
        r.skipWs()
        if (r.peek() == '}'.code) {
            r.pos++
            r.skipWs()
            return r.pos == r.len
        }
        while (true) {
            r.skipWs()
            val key = r.readString() ?: return false
            r.skipWs()
            if (!r.consume(':')) return false
            r.skipWs()
            val c = r.peek()
            when (c) {
                '"'.code -> {
                    val v = r.readString() ?: return false
                    onEntry(key, ValueKind.STRING, v)
                }
                't'.code -> {
                    if (!r.consumeLiteral("true")) return false
                    onEntry(key, ValueKind.BOOLEAN, "true")
                }
                'f'.code -> {
                    if (!r.consumeLiteral("false")) return false
                    onEntry(key, ValueKind.BOOLEAN, "false")
                }
                'n'.code -> {
                    if (!r.consumeLiteral("null")) return false
                    onEntry(key, ValueKind.NULL, "null")
                }
                '{'.code, '['.code -> {
                    if (!r.skipValue(1)) return false
                    onEntry(key, ValueKind.OTHER, "")
                }
                '-'.code, in '0'.code..'9'.code -> {
                    val num = r.readNumber() ?: return false
                    onEntry(key, ValueKind.NUMBER, num)
                }
                else -> return false
            }
            r.skipWs()
            when (r.peek()) {
                ','.code -> r.pos++
                '}'.code -> {
                    r.pos++
                    r.skipWs()
                    return r.pos == r.len
                }
                else -> return false
            }
        }
    }

    /** Matches `kotlinx.serialization.json.JsonPrimitive.booleanOrNull` (case-insensitive true/false). */
    fun parseBooleanOrNull(s: String): Boolean? = when {
        s.equals("true", ignoreCase = true) -> true
        s.equals("false", ignoreCase = true) -> false
        else -> null
    }

    /** Appends [s] wrapped in double quotes with RFC-8259 escaping. */
    fun appendQuotedString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (i in 0 until s.length) {
            when (val ch = s[i]) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) {
                    val v = ch.code
                    sb.append("\\u00")
                    sb.append(HEX_LOWER[(v ushr 4) and 0x0F])
                    sb.append(HEX_LOWER[v and 0x0F])
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
    }

    @PublishedApi
    internal class Reader(private val s: String) {
        @JvmField val len: Int = s.length
        @JvmField var pos: Int = 0

        fun peek(): Int = if (pos < len) s[pos].code else -1

        fun skipWs() {
            while (pos < len) {
                val c = s[pos]
                if (c == ' ' || c == '\n' || c == '\r' || c == '\t') pos++ else return
            }
        }

        fun consume(ch: Char): Boolean {
            if (pos < len && s[pos] == ch) {
                pos++
                return true
            }
            return false
        }

        fun consumeLiteral(lit: String): Boolean {
            if (!s.regionMatches(pos, lit, 0, lit.length)) return false
            pos += lit.length
            return true
        }

        fun readString(): String? {
            if (pos >= len || s[pos] != '"') return null
            pos++
            val start = pos
            // Fast path: unescaped valid string without control characters
            while (pos < len) {
                val ch = s[pos]
                if (ch == '"') {
                    val out = s.substring(start, pos)
                    pos++
                    return out
                }
                if (ch == '\\') break
                if (ch.code < 0x20) return null
                pos++
            }
            if (pos >= len) return null
            val sb = StringBuilder(pos - start + 16)
            sb.append(s, start, pos)
            while (pos < len) {
                val ch = s[pos++]
                when {
                    ch == '"' -> return sb.toString()
                    ch == '\\' -> {
                        if (pos >= len) return null
                        when (s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > len) return null
                                var code = 0
                                for (k in 0 until 4) {
                                    val hc = s[pos++]
                                    val d = when (hc) {
                                        in '0'..'9' -> hc - '0'
                                        in 'a'..'f' -> hc - 'a' + 10
                                        in 'A'..'F' -> hc - 'A' + 10
                                        else -> return null
                                    }
                                    code = (code shl 4) or d
                                }
                                sb.append(code.toChar())
                            }
                            else -> return null
                        }
                    }
                    ch.code < 0x20 -> return null
                    else -> sb.append(ch)
                }
            }
            return null
        }

        fun readNumber(): String? {
            val start = pos
            if (pos < len && s[pos] == '-') pos++
            if (pos >= len) return null
            when (s[pos]) {
                '0' -> pos++
                in '1'..'9' -> {
                    pos++
                    while (pos < len && s[pos] in '0'..'9') pos++
                }
                else -> return null
            }
            if (pos < len && s[pos] == '.') {
                pos++
                val fracStart = pos
                while (pos < len && s[pos] in '0'..'9') pos++
                if (pos == fracStart) return null
            }
            if (pos < len && (s[pos] == 'e' || s[pos] == 'E')) {
                pos++
                if (pos < len && (s[pos] == '+' || s[pos] == '-')) pos++
                val expStart = pos
                while (pos < len && s[pos] in '0'..'9') pos++
                if (pos == expStart) return null
            }
            return s.substring(start, pos)
        }

        fun skipValue(depth: Int): Boolean {
            if (depth > MAX_NESTING_DEPTH) return false
            skipWs()
            return when (peek()) {
                '"'.code -> readString() != null
                't'.code -> consumeLiteral("true")
                'f'.code -> consumeLiteral("false")
                'n'.code -> consumeLiteral("null")
                '-'.code, in '0'.code..'9'.code -> readNumber() != null
                '{'.code -> {
                    pos++
                    skipWs()
                    if (peek() == '}'.code) {
                        pos++
                        return true
                    }
                    while (true) {
                        skipWs()
                        if (readString() == null) return false
                        skipWs()
                        if (!consume(':')) return false
                        if (!skipValue(depth + 1)) return false
                        skipWs()
                        when (peek()) {
                            ','.code -> pos++
                            '}'.code -> {
                                pos++
                                return true
                            }
                            else -> return false
                        }
                    }
                    @Suppress("UNREACHABLE_CODE")
                    false
                }
                '['.code -> {
                    pos++
                    skipWs()
                    if (peek() == ']'.code) {
                        pos++
                        return true
                    }
                    while (true) {
                        if (!skipValue(depth + 1)) return false
                        skipWs()
                        when (peek()) {
                            ','.code -> pos++
                            ']'.code -> {
                                pos++
                                return true
                            }
                            else -> return false
                        }
                    }
                    @Suppress("UNREACHABLE_CODE")
                    false
                }
                else -> false
            }
        }
    }
}
