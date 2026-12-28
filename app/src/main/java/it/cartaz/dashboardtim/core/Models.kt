package it.cartaz.dashboardtim.core

import java.time.LocalDate
import kotlin.math.max
import kotlin.math.round

sealed class DashboardError(override val message: String) : Exception(message) {
    class Auth(message: String) : DashboardError(message)
    class Api(message: String) : DashboardError(message)

    /** MyTIM answered, but says it has no data for the request. */
    class Unavailable(message: String) : DashboardError(message)
    class Storage(message: String) : DashboardError(message)
    class Io(message: String) : DashboardError(message)
}

data class SimLine(
    val msisdn: String,
    val status: String = "ATTIVO",
    val lineType: String = "PP",
    val active: Boolean = true,
)

data class DataMovement(
    val msisdn: String,
    /** Local ISO-8601 datetime e.g. "2026-11-28T12:51:01". */
    val eventDatetime: String,
    /** "YYYY-MM-DD". */
    val eventDate: String,
    /** Raw string e.g. "192.01 MB". */
    val volumeRaw: String,
    val volumeBytes: Long,
    val description: String,
    val amount: Double,
    val occurrenceIndex: Int,
    val sourceProfile: String,
)

data class RenewalEvent(
    val msisdn: String,
    val eventDatetime: String,
    val eventDate: String,
    val description: String,
    val amount: Double,
)

data class DailyUsage(
    val day: LocalDate,
    val totalBytes: Long,
    val blockCount: Long,
    val firstEventTime: String,
    val lastEventTime: String,
) {
    fun totalGb(): Double = totalBytes.toDouble() / TimDefaults.BYTES_PER_GB.toDouble()
    fun totalMb(): Double = totalBytes.toDouble() / TimDefaults.BYTES_PER_MB.toDouble()
}

enum class PeriodPhase {
    PAST,
    CURRENT,
    FUTURE,
}

data class PeriodSummary(
    val startDate: LocalDate,
    val endDate: LocalDate,
    val limitGb: Double,
    val totalBytes: Long,
    val totalBlocks: Long,
    val days: List<DailyUsage>,
    val phase: PeriodPhase,
    /** Last day covered by downloaded data (the last sync day, never after today). */
    val dataThrough: LocalDate,
    /** Days of the period covered by downloaded data. */
    val elapsedDays: Int,
    val totalDays: Int,
    /**
     * Days left after [dataThrough], today included since it is still running
     * (from today when nothing in the period was downloaded yet); at least 1 while
     * the period is running.
     */
    val remainingDays: Int,
    val peakDay: DailyUsage?,
) {
    fun usedGb(): Double = totalBytes.toDouble() / TimDefaults.BYTES_PER_GB.toDouble()
    fun remainingGb(): Double = max(limitGb - usedGb(), 0.0)
    fun overLimitGb(): Double = max(usedGb() - limitGb, 0.0)
    fun isOverLimit(): Boolean = usedGb() > limitGb

    fun remainingPercent(): Double {
        if (limitGb <= 0.0) return 0.0
        return ((remainingGb() / limitGb) * 100.0).coerceIn(0.0, 100.0)
    }

    fun avgDailyGb(): Double {
        if (elapsedDays <= 0) return 0.0
        return usedGb() / elapsedDays.toDouble()
    }

    fun dailyAllowanceRemainingGb(): Double {
        if (remainingDays <= 0) return 0.0
        return remainingGb() / remainingDays.toDouble()
    }

    fun idealDailyBudgetGb(): Double {
        if (totalDays <= 0) return 0.0
        return limitGb / totalDays.toDouble()
    }

    fun projectedTotalGb(): Double {
        if (elapsedDays <= 0) return usedGb()
        return avgDailyGb() * totalDays.toDouble()
    }

    fun isProjectedOverLimit(): Boolean = elapsedDays > 0 && projectedTotalGb() > limitGb

    fun isStale(hasData: Boolean, today: LocalDate = LocalDate.now()): Boolean =
        hasData && phase == PeriodPhase.CURRENT && dataThrough.isBefore(today)
}

data class ParsedMovements(
    val movements: List<DataMovement> = emptyList(),
    /** Rows dropped because their date or volume could not be read. */
    val skipped: Int = 0,
    /** Rows MyTIM announced but never sent. */
    val missing: Int = 0,
)

sealed class RenewalDetection {
    data object Unknown : RenewalDetection()
    data class Day(val day: Int) : RenewalDetection()

    /** Several offers renew on different days: the choice is the user's. */
    data object Ambiguous : RenewalDetection()

    companion object {
        private fun sameRenewalDay(a: LocalDate, b: LocalDate): Boolean {
            fun clampedTo(day: Int, other: LocalDate): Boolean =
                minOf(day, other.lengthOfMonth()) == other.dayOfMonth
            return clampedTo(a.dayOfMonth, b) || clampedTo(b.dayOfMonth, a)
        }

        /**
         * Renewal day implied by the stored renewals, newest first.
         *
         * A line can renew several offers (e.g. base plan and data add-on). When another offer renewed
         * on a different day in the two months before the latest event, the choice is the user's. A
         * renewal on the last day of a short month is clamped, so the highest recent day of that
         * offer wins.
         */
        fun detectRenewalDay(newestFirst: List<RenewalEvent>): RenewalDetection {
            val latest = newestFirst.firstOrNull() ?: return Unknown
            val latestDate = DateRanges.parseIsoDate(latest.eventDate) ?: return Unknown

            val recentFrom = latestDate.minusDays(62)
            var sameOfferMax = latestDate.dayOfMonth
            for (event in newestFirst) {
                val date = DateRanges.parseIsoDate(event.eventDate) ?: continue
                if (date.isBefore(recentFrom)) continue
                if (event.description == latest.description) {
                    sameOfferMax = maxOf(sameOfferMax, date.dayOfMonth)
                } else if (!sameRenewalDay(date, latestDate)) {
                    return Ambiguous
                }
            }
            val clamped = latestDate.dayOfMonth == latestDate.lengthOfMonth()
            return Day(if (clamped) sameOfferMax else latestDate.dayOfMonth)
        }
    }
}

data class SyncResult(
    val msisdn: String,
    /** The line requested by the settings was missing, so [msisdn] was picked instead. */
    val lineReplaced: Boolean,
    val eventsFetched: Int,
    val renewal: RenewalDetection,
    /** Non-fatal problems the user must know about (partial downloads, unreadable rows). */
    val warnings: List<String>,
)

data class AppSettings(
    val monthlyLimitGb: Double = TimDefaults.DEFAULT_MONTHLY_LIMIT_GB,
    val renewalDay: Int = TimDefaults.DEFAULT_RENEWAL_DAY,
    val autoDetectRenewalDay: Boolean = true,
    val syncHistoryMonths: Boolean = true,
    val activeMsisdn: String = "",
    val autoSyncIntervalHours: Int = TimDefaults.DEFAULT_AUTO_SYNC_HOURS,
) {
    fun normalized(): AppSettings {
        val limit = if (monthlyLimitGb.isFinite()) {
            monthlyLimitGb.coerceIn(
                TimDefaults.MIN_MONTHLY_LIMIT_GB,
                TimDefaults.MAX_MONTHLY_LIMIT_GB,
            )
        } else {
            TimDefaults.DEFAULT_MONTHLY_LIMIT_GB
        }
        val renewal = renewalDay.coerceIn(1, 31)
        val interval = if (autoSyncIntervalHours in TimDefaults.ALLOWED_AUTO_SYNC_HOURS) {
            autoSyncIntervalHours
        } else {
            TimDefaults.DEFAULT_AUTO_SYNC_HOURS
        }
        return copy(
            monthlyLimitGb = round(limit * 100.0) / 100.0,
            renewalDay = renewal,
            activeMsisdn = activeMsisdn.trim(),
            autoSyncIntervalHours = interval,
        )
    }

    fun toJsonStr(): String {
        val norm = normalized()
        return buildString(192) {
            append("{\n    \"monthly_limit_gb\": ").append(norm.monthlyLimitGb)
            append(",\n    \"renewal_day\": ").append(norm.renewalDay)
            append(",\n    \"auto_detect_renewal_day\": ").append(norm.autoDetectRenewalDay)
            append(",\n    \"sync_history_months\": ").append(norm.syncHistoryMonths)
            append(",\n    \"active_msisdn\": ")
            FlatJson.appendQuotedString(this, norm.activeMsisdn)
            append(",\n    \"auto_sync_interval_hours\": ").append(norm.autoSyncIntervalHours)
            append("\n}")
        }
    }

    companion object {
        /** Tolerant parser: ignores unknown keys and falls back to defaults for malformed fields. */
        fun fromJsonStr(raw: String): AppSettings = parseJsonObjectOrNull(raw) ?: AppSettings()

        /** Single-pass strict RFC-8259 object parse returning null when [raw] is not a valid JSON object. */
        internal fun parseJsonObjectOrNull(raw: String): AppSettings? {
            val defaults = AppSettings()
            var monthlyLimitGb = defaults.monthlyLimitGb
            var renewalDay = defaults.renewalDay
            var autoDetectRenewalDay = defaults.autoDetectRenewalDay
            var syncHistoryMonths = defaults.syncHistoryMonths
            var activeMsisdn = defaults.activeMsisdn
            var autoSyncIntervalHours = defaults.autoSyncIntervalHours

            val valid = FlatJson.parseObject(raw) { key, kind, value ->
                when (key) {
                    "monthly_limit_gb" -> {
                        monthlyLimitGb = if (kind == FlatJson.ValueKind.NUMBER || kind == FlatJson.ValueKind.STRING) {
                            value.toDoubleOrNull() ?: defaults.monthlyLimitGb
                        } else {
                            defaults.monthlyLimitGb
                        }
                    }
                    "renewal_day" -> {
                        renewalDay = if (kind == FlatJson.ValueKind.NUMBER || kind == FlatJson.ValueKind.STRING) {
                            value.toIntOrNull() ?: defaults.renewalDay
                        } else {
                            defaults.renewalDay
                        }
                    }
                    "auto_detect_renewal_day" -> {
                        autoDetectRenewalDay = if (kind == FlatJson.ValueKind.BOOLEAN || kind == FlatJson.ValueKind.STRING) {
                            FlatJson.parseBooleanOrNull(value) ?: defaults.autoDetectRenewalDay
                        } else {
                            defaults.autoDetectRenewalDay
                        }
                    }
                    "sync_history_months" -> {
                        syncHistoryMonths = if (kind == FlatJson.ValueKind.BOOLEAN || kind == FlatJson.ValueKind.STRING) {
                            FlatJson.parseBooleanOrNull(value) ?: defaults.syncHistoryMonths
                        } else {
                            defaults.syncHistoryMonths
                        }
                    }
                    "active_msisdn" -> {
                        activeMsisdn = if (kind == FlatJson.ValueKind.STRING) value else defaults.activeMsisdn
                    }
                    "auto_sync_interval_hours" -> {
                        autoSyncIntervalHours = if (kind == FlatJson.ValueKind.NUMBER || kind == FlatJson.ValueKind.STRING) {
                            value.toIntOrNull() ?: defaults.autoSyncIntervalHours
                        } else {
                            defaults.autoSyncIntervalHours
                        }
                    }
                }
            }
            if (!valid) return null
            return AppSettings(
                monthlyLimitGb = monthlyLimitGb,
                renewalDay = renewalDay,
                autoDetectRenewalDay = autoDetectRenewalDay,
                syncHistoryMonths = syncHistoryMonths,
                activeMsisdn = activeMsisdn,
                autoSyncIntervalHours = autoSyncIntervalHours,
            ).normalized()
        }
    }
}

data class SavedSession(
    val authToken: String = "",
    val msisdn: String = "",
    val updatedAt: String = "",
    /** OAuth2 refresh token from `api.tim.it/auth/oauth/v2/token` (empty for cookie-only logins). */
    val refreshToken: String = "",
    /** Epoch seconds when [authToken] expires; 0 = unknown. */
    val accessExpiresAt: Long = 0L,
    /** Epoch seconds when [refreshToken] expires; 0 = unknown. */
    val refreshExpiresAt: Long = 0L,
) {
    fun hasToken(): Boolean = authToken.isNotBlank()

    fun hasRefreshToken(nowEpochSec: Long): Boolean =
        refreshToken.isNotBlank() && (refreshExpiresAt == 0L || refreshExpiresAt > nowEpochSec + 30)

    /** True when the access token is known to be expired (or about to, within [marginSec]). */
    fun accessExpired(nowEpochSec: Long, marginSec: Long = 60): Boolean =
        accessExpiresAt != 0L && accessExpiresAt <= nowEpochSec + marginSec

    fun toJsonStr(): String = buildString(256) {
        append("{\"auth_token\":")
        FlatJson.appendQuotedString(this, authToken.trim())
        append(",\"msisdn\":")
        FlatJson.appendQuotedString(this, msisdn.trim())
        append(",\"updated_at\":")
        FlatJson.appendQuotedString(this, updatedAt.trim())
        append(",\"refresh_token\":")
        FlatJson.appendQuotedString(this, refreshToken.trim())
        append(",\"access_expires_at\":").append(accessExpiresAt)
        append(",\"refresh_expires_at\":").append(refreshExpiresAt)
        append('}')
    }

    companion object {
        fun fromJsonStr(raw: String): SavedSession {
            var authToken = ""
            var msisdn = ""
            var updatedAt = ""
            var refreshToken = ""
            var accessExpiresAt = 0L
            var refreshExpiresAt = 0L

            val valid = FlatJson.parseObject(raw) { key, kind, value ->
                when (key) {
                    "auth_token" -> authToken = if (kind == FlatJson.ValueKind.STRING) value.trim() else ""
                    "msisdn" -> msisdn = if (kind == FlatJson.ValueKind.STRING) value.trim() else ""
                    "updated_at" -> updatedAt = if (kind == FlatJson.ValueKind.STRING) value.trim() else ""
                    "refresh_token" -> refreshToken = if (kind == FlatJson.ValueKind.STRING) value.trim() else ""
                    "access_expires_at" -> accessExpiresAt = if (kind == FlatJson.ValueKind.NUMBER) value.toLongOrNull() ?: 0L else 0L
                    "refresh_expires_at" -> refreshExpiresAt = if (kind == FlatJson.ValueKind.NUMBER) value.toLongOrNull() ?: 0L else 0L
                }
            }
            if (!valid) return SavedSession()
            return SavedSession(
                authToken = authToken,
                msisdn = msisdn,
                updatedAt = updatedAt,
                refreshToken = refreshToken,
                accessExpiresAt = accessExpiresAt,
                refreshExpiresAt = refreshExpiresAt,
            )
        }
    }
}

enum class SortMode {
    DATE_DESC,
    DATE_ASC,
    USAGE_DESC,
}

enum class PresetMode {
    CYCLE,
    LAST_30,
    MONTH_CURR,
    MONTH_PREV,
    CUSTOM,
}

data class DailyRowItem(
    val isoDate: String,
    val dateLabel: String,
    val formattedVolume: String,
    val blocksLabel: String,
    val ratio: Float,
    val isToday: Boolean,
    val isPeak: Boolean,
    val overBudget: Boolean,
)

data class ChartPoint(
    val isoDate: String,
    val dayNum: String,
    val fullLabel: String,
    val gb: Double,
    val blocks: Long,
    val isToday: Boolean,
)
