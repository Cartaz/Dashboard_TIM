package it.cartaz.dashboardtim.data

import it.cartaz.dashboardtim.core.DailyUsage
import it.cartaz.dashboardtim.core.DataMovement
import it.cartaz.dashboardtim.core.PeriodSummary
import it.cartaz.dashboardtim.core.RenewalEvent
import it.cartaz.dashboardtim.core.SavedSession
import it.cartaz.dashboardtim.core.SimLine
import java.time.LocalDate

interface StorageRepository {
    fun upsertSimLines(lines: List<SimLine>)
    fun listSimLines(): List<SimLine>
    fun upsertMovements(movements: List<DataMovement>)
    fun upsertRenewals(renewals: List<RenewalEvent>)
    fun renewals(msisdn: String): List<RenewalEvent>
    fun latestRenewal(msisdn: String): RenewalEvent? = renewals(msisdn).firstOrNull()
    fun setLastSync(msisdn: String, value: String)
    fun lastSync(msisdn: String): String
    fun getMetadata(key: String): String = ""
    fun setMetadata(key: String, value: String) {}
    fun hasMovements(msisdn: String): Boolean = countMovements(msisdn) > 0L
    fun countMovements(msisdn: String): Long
    fun dataDateBounds(msisdn: String): Pair<LocalDate?, LocalDate?>
    fun latestEventDate(msisdn: String): LocalDate? = dataDateBounds(msisdn).second
    fun queryDailyUsageMap(msisdn: String, startDate: LocalDate, endDate: LocalDate): Map<LocalDate, DailyUsage>
    fun buildPeriodSummary(
        msisdn: String,
        startDate: LocalDate,
        endDate: LocalDate,
        limitGb: Double,
        today: LocalDate,
        lastSync: LocalDate?,
    ): PeriodSummary
    fun clearAllData()
}

interface SessionRepository {
    fun loadSession(): SavedSession
    fun saveSession(session: SavedSession)
    fun clearSession()
}
