package it.cartaz.dashboardtim.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.time.LocalDate
import kotlin.math.max
import kotlin.math.round

sealed class DashboardError(override val message: String) : Exception(message) {
    class Auth(message: String) : DashboardError(message)
    class Api(message: String) : DashboardError(message)

    /** MyTIM answered, but says it has no data for the request. */
    class Unavailable(message: String) : DashboardError(message)
    class Cancelled : DashboardError("Operazione annullata.")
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
     * Days left after [dataThrough] (after yesterday when nothing in the period was
     * downloaded yet); at least 1 while the period is running.
     */
    val remainingDays: Int,
    val peakDay: DailyUsage?,
) {
    fun usedGb(): Double = totalBytes.toDouble() / TimDefaults.BYTES_PER_GB.toDouble()
    fun remainingGb(): Double = max(limitGb - usedGb(), 0.0)
    fun overLimitGb(): Double = max(usedGb() - limitGb, 0.0)
    fun isOverLimit(): Boolean = usedGb() > limitGb

    fun usagePercent(): Double {
        if (limitGb <= 0.0) return 0.0
        return (usedGb() / limitGb) * 100.0
    }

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
        val obj = buildJsonObject {
            put("monthly_limit_gb", norm.monthlyLimitGb)
            put("renewal_day", norm.renewalDay)
            put("auto_detect_renewal_day", norm.autoDetectRenewalDay)
            put("sync_history_months", norm.syncHistoryMonths)
            put("active_msisdn", norm.activeMsisdn)
            put("auto_sync_interval_hours", norm.autoSyncIntervalHours)
        }
        return prettyJson.encodeToString(JsonObject.serializer(), obj)
    }

    companion object {
        private val prettyJson = Json { prettyPrint = true }

        /** Tolerant parser: ignores unknown keys and falls back to defaults for malformed fields. */
        fun fromJsonStr(raw: String): AppSettings {
            val obj = runCatching {
                Json.parseToJsonElement(raw) as? JsonObject
            }.getOrNull() ?: return AppSettings()

            var s = AppSettings()
            (obj["monthly_limit_gb"] as? JsonPrimitive)?.doubleOrNull?.let {
                s = s.copy(monthlyLimitGb = it)
            }
            (obj["renewal_day"] as? JsonPrimitive)?.intOrNull?.let {
                s = s.copy(renewalDay = it.coerceIn(1, 31))
            }
            (obj["auto_detect_renewal_day"] as? JsonPrimitive)?.booleanOrNull?.let {
                s = s.copy(autoDetectRenewalDay = it)
            }
            (obj["sync_history_months"] as? JsonPrimitive)?.booleanOrNull?.let {
                s = s.copy(syncHistoryMonths = it)
            }
            (obj["active_msisdn"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let {
                s = s.copy(activeMsisdn = it)
            }
            (obj["auto_sync_interval_hours"] as? JsonPrimitive)?.intOrNull?.let {
                s = s.copy(autoSyncIntervalHours = it)
            }
            return s.normalized()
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
    fun hasToken(): Boolean = authToken.trim().isNotEmpty()

    fun hasRefreshToken(nowEpochSec: Long): Boolean =
        refreshToken.isNotBlank() && (refreshExpiresAt == 0L || refreshExpiresAt > nowEpochSec + 30)

    /** True when the access token is known to be expired (or about to, within [marginSec]). */
    fun accessExpired(nowEpochSec: Long, marginSec: Long = 60): Boolean =
        accessExpiresAt != 0L && accessExpiresAt <= nowEpochSec + marginSec

    fun toJsonStr(): String {
        val obj = buildJsonObject {
            put("auth_token", authToken.trim())
            put("msisdn", msisdn.trim())
            put("updated_at", updatedAt.trim())
            put("refresh_token", refreshToken.trim())
            put("access_expires_at", accessExpiresAt)
            put("refresh_expires_at", refreshExpiresAt)
        }
        return Json.encodeToString(JsonObject.serializer(), obj)
    }

    companion object {
        fun fromJsonStr(raw: String): SavedSession {
            val obj = runCatching {
                Json.parseToJsonElement(raw) as? JsonObject
            }.getOrNull() ?: return SavedSession()

            fun str(key: String): String =
                (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()

            fun long(key: String): Long =
                (obj[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: 0L

            return SavedSession(
                authToken = str("auth_token"),
                msisdn = str("msisdn"),
                updatedAt = str("updated_at"),
                refreshToken = str("refresh_token"),
                accessExpiresAt = long("access_expires_at"),
                refreshExpiresAt = long("refresh_expires_at"),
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
    val blockCount: Long,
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
    val isPeak: Boolean,
)
