package it.cartaz.dashboardtim.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.time.LocalDate

data class DatiPage(
    val details: List<JsonObject>,
    val totalPages: Int,
    val lastEventId: String,
    val lastEventCdrKey: String,
)

data class ParsedMovements(
    val movements: List<DataMovement> = emptyList(),
    /** Rows dropped because their date or volume could not be read. */
    val skipped: Int = 0,
    /** Rows MyTIM announced but never sent. */
    val missing: Int = 0,
)

object TimPayloadParser {

    /** Parses `/api/v6/consistenze` response into [SimLine] entries, preserving exact prefix deduplication. */
    fun parseSimLinesPayload(payload: JsonElement): List<SimLine> {
        val obj = payload as? JsonObject
            ?: throw DashboardError.Api("Struttura risposta MyTIM non riconosciuta.")

        val status = obj["status"]
        if (status != null && status !is JsonNull) {
            val statusStr = (status as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (statusStr != "OK") {
                throw DashboardError.Api("Stato inatteso da consistenze: $status")
            }
        }

        val rawSims = obj["sim"] as? JsonArray ?: emptyList()
        val lines = mutableListOf<SimLine>()
        for (entry in rawSims) {
            val map = entry as? JsonObject ?: continue
            var msisdn = valToString(map["fullMsisdn"]).trim()
            if (msisdn.isEmpty()) {
                val prefix = valToString(map["prefix"]).trim()
                val num = valToString(map["msisdn"]).trim()
                msisdn = when {
                    num.isNotEmpty() && prefix.isNotEmpty() && !num.startsWith(prefix) -> "$prefix$num"
                    num.isNotEmpty() -> num
                    else -> prefix
                }
            }
            msisdn = msisdn.trim()
            if (msisdn.isEmpty()) continue

            val st = nonEmptyOr(map["stato"], "ATTIVO")
            val lineType = nonEmptyOr(map["type"], "PP")
            val active = map["active"]?.let(::jsonTruthy) ?: true
            lines.add(SimLine(msisdn = msisdn, status = st, lineType = lineType, active = active))
        }
        return lines
    }

    private fun requireOk(payload: JsonElement): JsonObject {
        val obj = payload as? JsonObject
            ?: throw DashboardError.Api("Struttura risposta MyTIM non riconosciuta.")
        val statusStr = (obj["status"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (statusStr != "OK") {
            throw DashboardError.Api("MyTIM ha risposto con stato ${statusStr ?: "assente"}.")
        }
        return obj
    }

    /**
     * Extracts (datiEventCount, boundaryCrStr) from an `AGGR` payload.
     * Null means there are no DATI events; a non-OK status throws [DashboardError.Unavailable].
     */
    fun extractAggrDatiInfo(aggr: JsonElement): Pair<Int, String>? {
        val obj = try {
            requireOk(aggr)
        } catch (e: DashboardError) {
            throw DashboardError.Unavailable(e.message)
        }

        var datiEvents = 0
        val movements = obj["movements"] as? JsonArray
        if (movements != null) {
            for (item in movements) {
                val map = item as? JsonObject ?: continue
                val cat = (map["reqCategory"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (cat == "DATI") {
                    datiEvents = valToInt(map["numOfEvents"])
                    break
                }
            }
        }
        if (datiEvents == 0) return null

        val boundaryStr = when (val finalCr = obj["finalCR"]) {
            null, is JsonNull -> "null"
            is JsonPrimitive -> finalCr.content
            else -> finalCr.toString()
        }
        return datiEvents to boundaryStr
    }

    /** Extracts a page of raw `DATI` movement detail objects and pagination metadata. */
    fun extractDatiPage(payload: JsonElement): DatiPage {
        val obj = requireOk(payload)
        val details = mutableListOf<JsonObject>()
        val movements = obj["movements"] as? JsonArray
        if (movements != null) {
            for (groupEl in movements) {
                val group = groupEl as? JsonObject ?: continue
                val cat = (group["reqCategory"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (cat == "DATI") {
                    val items = group["movementsDetails"] as? JsonArray ?: continue
                    for (item in items) {
                        if (item is JsonObject) {
                            details.add(item)
                        }
                    }
                }
            }
        }
        val totalPages = valToIntOrNull(obj["totalPages"]) ?: 1
        val lastEventId = nonEmptyOr(obj["lastEventId"], "null")
        val lastEventCdrKey = nonEmptyOr(obj["lastEventCdrKey"], "null")
        return DatiPage(
            details = details,
            totalPages = totalPages,
            lastEventId = lastEventId,
            lastEventCdrKey = lastEventCdrKey,
        )
    }

    /**
     * Normalizes raw DATI movement maps and assigns deterministic [DataMovement.occurrenceIndex]
     * to duplicate events falling in the same second with identical volume and description.
     */
    fun parseDataMovementsPayload(
        msisdn: String,
        rawDetails: List<JsonObject>,
        sourceProfile: String,
    ): ParsedMovements {
        val acc = MovementAccumulator(expectedCapacity = rawDetails.size)
        for (item in rawDetails) {
            val dtStr = valToString(item["dateTime"]).trim()
            val volStr = acc.internVolume(valToString(item["volume"]).trim())
            val descStr = acc.internDesc(valToString(item["desc"]).trim())
            val amount = safeFloat(item["amount"])
            acc.addRaw(msisdn, dtStr, volStr, descStr, amount, sourceProfile)
        }
        return ParsedMovements(movements = acc.movements, skipped = acc.skipped, missing = 0)
    }

    /** Parses `ATTRINN` renewal events payload. */
    fun parseRenewalsPayload(msisdn: String, payload: JsonElement): List<RenewalEvent> {
        val obj = requireOk(payload)
        val renewals = mutableListOf<RenewalEvent>()
        val groups = obj["movements"] as? JsonArray ?: return renewals
        for (groupEl in groups) {
            val group = groupEl as? JsonObject ?: continue
            val items = group["movementsDetails"] as? JsonArray ?: continue
            for (itemEl in items) {
                val map = itemEl as? JsonObject ?: continue
                val dt = valToString(map["dateTime"]).trim()
                val eventDate = dt.take(10)
                if (DateRanges.parseIsoDate(eventDate) == null) continue
                val desc = valToString(map["desc"]).trim()
                val amount = safeFloat(map["amount"])
                renewals.add(
                    RenewalEvent(
                        msisdn = msisdn,
                        eventDatetime = dt,
                        eventDate = eventDate,
                        description = desc,
                        amount = amount,
                    ),
                )
            }
        }
        return renewals
    }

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
        val latest = newestFirst.firstOrNull() ?: return RenewalDetection.Unknown
        val latestDate = DateRanges.parseIsoDate(latest.eventDate) ?: return RenewalDetection.Unknown

        val recentFrom = latestDate.minusDays(62)
        var sameOfferMax = latestDate.dayOfMonth
        for (event in newestFirst) {
            val date = DateRanges.parseIsoDate(event.eventDate) ?: continue
            if (date.isBefore(recentFrom)) continue
            if (event.description == latest.description) {
                sameOfferMax = maxOf(sameOfferMax, date.dayOfMonth)
            } else if (!sameRenewalDay(date, latestDate)) {
                return RenewalDetection.Ambiguous
            }
        }
        val clamped = latestDate.dayOfMonth == latestDate.lengthOfMonth()
        return RenewalDetection.Day(if (clamped) sameOfferMax else latestDate.dayOfMonth)
    }

    private fun valToString(v: JsonElement?): String = when (v) {
        null, is JsonNull -> ""
        is JsonPrimitive -> v.content
        else -> v.toString()
    }

    private fun nonEmptyOr(v: JsonElement?, fallback: String): String {
        val s = valToString(v)
        return s.ifEmpty { fallback }
    }

    private fun jsonTruthy(v: JsonElement): Boolean = when (v) {
        is JsonNull -> false
        is JsonPrimitive -> when {
            v.isString -> v.content.isNotEmpty()
            v.booleanOrNull != null -> v.booleanOrNull == true
            v.doubleOrNull != null -> (v.doubleOrNull ?: 0.0) != 0.0
            else -> v.content.isNotEmpty()
        }
        is JsonArray -> v.isNotEmpty()
        is JsonObject -> v.isNotEmpty()
    }

    private fun valToInt(v: JsonElement?): Int {
        val p = v as? JsonPrimitive ?: return 0
        p.longOrNull?.let { return it.coerceAtLeast(0L).toInt() }
        return p.content.trim().toIntOrNull()?.coerceAtLeast(0) ?: 0
    }

    private fun valToIntOrNull(v: JsonElement?): Int? {
        val p = v as? JsonPrimitive ?: return null
        p.intOrNull?.let { return it.takeIf { it >= 0 } }
        return p.content.trim().toIntOrNull()?.takeIf { it >= 0 }
    }

    private fun safeFloat(v: JsonElement?): Double {
        val p = v as? JsonPrimitive ?: return 0.0
        val c = p.content
        if (c.isEmpty() || c == "0" || c == "0.0" || c == "0.00") return 0.0
        p.doubleOrNull?.let { return it }
        return c.trim().toDoubleOrNull() ?: 0.0
    }
}
