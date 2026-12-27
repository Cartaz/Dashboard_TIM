package it.cartaz.dashboardtim.core

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit

object DateRanges {

    private val MONTHS_IT = arrayOf(
        "", "Gen", "Feb", "Mar", "Apr", "Mag", "Giu",
        "Lug", "Ago", "Set", "Ott", "Nov", "Dic",
    )

    private fun weekdayIt(wd: DayOfWeek): String = when (wd) {
        DayOfWeek.MONDAY -> "Lun"
        DayOfWeek.TUESDAY -> "Mar"
        DayOfWeek.WEDNESDAY -> "Mer"
        DayOfWeek.THURSDAY -> "Gio"
        DayOfWeek.FRIDAY -> "Ven"
        DayOfWeek.SATURDAY -> "Sab"
        DayOfWeek.SUNDAY -> "Dom"
    }

    /** Returns LocalDate(year, month, day) clamped to the last valid day of that month. */
    fun clampDay(year: Int, month: Int, day: Int): LocalDate {
        val first = LocalDate.of(year, month, 1)
        val clamped = day.coerceIn(1, first.lengthOfMonth())
        return LocalDate.of(year, month, clamped)
    }

    /** Shifts (year, month) by [deltaMonths] months. */
    fun shiftMonth(year: Int, month: Int, deltaMonths: Int): Pair<Int, Int> {
        val total = year * 12 + (month - 1) + deltaMonths
        val newYear = Math.floorDiv(total, 12)
        val newMonth = Math.floorMod(total, 12) + 1
        return newYear to newMonth
    }

    /** Calculates the monthly billing cycle [start, end] anchored to [reference] and [renewalDay]. */
    fun billingCycleForDate(
        reference: LocalDate,
        renewalDay: Int,
        cycleOffset: Int,
    ): Pair<LocalDate, LocalDate> {
        val day = renewalDay.coerceIn(1, 31)
        val thisMonthAnchor = clampDay(reference.year, reference.monthValue, day)
        val (baseYear, baseMonth) = if (!reference.isBefore(thisMonthAnchor)) {
            reference.year to reference.monthValue
        } else {
            shiftMonth(reference.year, reference.monthValue, -1)
        }

        val (startYear, startMonth) = shiftMonth(baseYear, baseMonth, cycleOffset)
        val (nextYear, nextMonth) = shiftMonth(startYear, startMonth, 1)

        val startDate = clampDay(startYear, startMonth, day)
        val nextStart = clampDay(nextYear, nextMonth, day)
        val endDate = nextStart.minusDays(1)
        return startDate to endDate
    }

    /** Inclusive range of the last [days] days ending on [reference]. */
    fun lastNDays(reference: LocalDate, days: Int): Pair<LocalDate, LocalDate> {
        val span = days.coerceAtLeast(1)
        val start = reference.minusDays((span - 1).toLong())
        return start to reference
    }

    /** Inclusive [firstDay, lastDay] of a calendar month offset from [reference]. */
    fun calendarMonthRange(reference: LocalDate, monthOffset: Int): Pair<LocalDate, LocalDate> {
        val (year, month) = shiftMonth(reference.year, reference.monthValue, monthOffset)
        val first = LocalDate.of(year, month, 1)
        val last = LocalDate.of(year, month, first.lengthOfMonth())
        return first to last
    }

    /** Number of days in the inclusive range [start, end] (0 when inverted). */
    fun daysInclusive(start: LocalDate, end: LocalDate): Int {
        if (end.isBefore(start)) return 0
        return (ChronoUnit.DAYS.between(start, end) + 1L).toInt()
    }

    /** Parses a user-typed date (four-digit year, 2000..2100) in DD/MM/YYYY, YYYY-MM-DD, or DD.MM.YYYY. */
    fun parseUserDate(text: String): LocalDate? {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return null
        for (sep in charArrayOf('/', '-', '.')) {
            if (cleaned.contains(sep)) {
                val parts = cleaned.split(sep).map { it.trim() }
                if (parts.size != 3 || parts.any { p -> p.isEmpty() || !p.all { it in '0'..'9' } }) {
                    return null
                }
                val a = parts[0].toIntOrNull() ?: return null
                val b = parts[1].toIntOrNull() ?: return null
                val c = parts[2].toIntOrNull() ?: return null
                val (year, month, day) = when {
                    parts[0].length == 4 -> Triple(a, b, c)
                    parts[2].length == 4 -> Triple(c, b, a)
                    else -> return null
                }
                if (year !in 2000..2100 || month !in 1..12 || day !in 1..31) {
                    return null
                }
                return runCatching { LocalDate.of(year, month, day) }.getOrNull()
            }
        }
        return null
    }

    /** Fast zero-substring parser for ISO date YYYY-MM-DD. */
    fun parseIsoDate(text: String): LocalDate? {
        var s = 0
        var e = text.length
        while (s < e && text[s].isWhitespace()) s++
        while (e > s && text[e - 1].isWhitespace()) e--
        if (e - s == 10 && text[s + 4] == '-' && text[s + 7] == '-') {
            val year = parse4(text, s)
            val month = parse2(text, s + 5)
            val day = parse2(text, s + 8)
            if (year < 0 || month !in 1..12 || day !in 1..31) return null
            return runCatching { LocalDate.of(year, month, day) }.getOrNull()
        }
        return runCatching { LocalDate.parse(text.substring(s, e)) }.getOrNull()
    }

    internal fun parse4(s: String, off: Int): Int {
        val d0 = s[off] - '0'
        val d1 = s[off + 1] - '0'
        val d2 = s[off + 2] - '0'
        val d3 = s[off + 3] - '0'
        if ((d0 or d1 or d2 or d3) < 0 || d0 > 9 || d1 > 9 || d2 > 9 || d3 > 9) return -1
        return d0 * 1000 + d1 * 100 + d2 * 10 + d3
    }

    internal fun parse2(s: String, off: Int): Int {
        val d0 = s[off] - '0'
        val d1 = s[off + 1] - '0'
        if ((d0 or d1) < 0 || d0 > 9 || d1 > 9) return -1
        return d0 * 10 + d1
    }

    /** Zero-regex formatter: DD/MM/YYYY. */
    fun formatDateIt(value: LocalDate): String {
        val d = value.dayOfMonth
        val m = value.monthValue
        val y = value.year
        val c = CharArray(10)
        c[0] = ('0'.code + d / 10).toChar()
        c[1] = ('0'.code + d % 10).toChar()
        c[2] = '/'
        c[3] = ('0'.code + m / 10).toChar()
        c[4] = ('0'.code + m % 10).toChar()
        c[5] = '/'
        c[6] = ('0'.code + (y / 1000) % 10).toChar()
        c[7] = ('0'.code + (y / 100) % 10).toChar()
        c[8] = ('0'.code + (y / 10) % 10).toChar()
        c[9] = ('0'.code + y % 10).toChar()
        return String(c)
    }

    /** Appends ISO date YYYY-MM-DD directly into [sb] with zero intermediate CharArray/String. */
    fun appendDateIso(sb: StringBuilder, value: LocalDate) {
        val y = value.year
        val m = value.monthValue
        val d = value.dayOfMonth
        sb.append(('0'.code + (y / 1000) % 10).toChar())
        sb.append(('0'.code + (y / 100) % 10).toChar())
        sb.append(('0'.code + (y / 10) % 10).toChar())
        sb.append(('0'.code + y % 10).toChar())
        sb.append('-')
        sb.append(('0'.code + m / 10).toChar())
        sb.append(('0'.code + m % 10).toChar())
        sb.append('-')
        sb.append(('0'.code + d / 10).toChar())
        sb.append(('0'.code + d % 10).toChar())
    }

    /** Zero-regex formatter: YYYY-MM-DD. */
    fun formatDateIso(value: LocalDate): String {
        val y = value.year
        val m = value.monthValue
        val d = value.dayOfMonth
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

    /** Zero-regex formatter: "28 Nov". */
    fun formatDateShortIt(value: LocalDate): String =
        "${value.dayOfMonth} ${MONTHS_IT[value.monthValue]}"

    /** Zero-regex formatter: "Sab 28 Nov 2026". */
    fun formatDateRowIt(value: LocalDate): String {
        val wd = weekdayIt(value.dayOfWeek)
        val mon = MONTHS_IT[value.monthValue]
        val d = value.dayOfMonth
        val y = value.year
        val c = CharArray(15)
        c[0] = wd[0]; c[1] = wd[1]; c[2] = wd[2]
        c[3] = ' '
        c[4] = ('0'.code + d / 10).toChar()
        c[5] = ('0'.code + d % 10).toChar()
        c[6] = ' '
        c[7] = mon[0]; c[8] = mon[1]; c[9] = mon[2]
        c[10] = ' '
        c[11] = ('0'.code + (y / 1000) % 10).toChar()
        c[12] = ('0'.code + (y / 100) % 10).toChar()
        c[13] = ('0'.code + (y / 10) % 10).toChar()
        c[14] = ('0'.code + y % 10).toChar()
        return String(c)
    }

    /** Formats a range as "15 Nov – 14 Dic 2026" (or with both years if crossing a year boundary). */
    fun formatRangeLabelIt(startDate: LocalDate, endDate: LocalDate): String {
        return if (startDate.year == endDate.year) {
            "${formatDateShortIt(startDate)} – ${formatDateShortIt(endDate)} ${endDate.year}"
        } else {
            "${formatDateShortIt(startDate)} ${startDate.year} – ${formatDateShortIt(endDate)} ${endDate.year}"
        }
    }

    /** Compact range label without year for widgets (e.g. "15 Nov – 14 Dic"). */
    fun formatRangeShortIt(startDate: LocalDate, endDate: LocalDate): String =
        "${formatDateShortIt(startDate)} – ${formatDateShortIt(endDate)}"

    /** Zero-allocation two-digit day lookup ("01".."31"). */
    private val DAY_NUMS = Array(32) { i ->
        charArrayOf(('0'.code + i / 10).toChar(), ('0'.code + i % 10).toChar()).concatToString()
    }

    fun formatDayNum2(dayOfMonth: Int): String =
        if (dayOfMonth in 0..31) DAY_NUMS[dayOfMonth] else dayOfMonth.toString()
}
