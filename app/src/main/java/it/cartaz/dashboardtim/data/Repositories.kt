package it.cartaz.dashboardtim.data

import it.cartaz.dashboardtim.core.DataMovement
import it.cartaz.dashboardtim.core.RenewalEvent
import it.cartaz.dashboardtim.core.SavedSession
import it.cartaz.dashboardtim.core.SimLine

interface StorageRepository {
    fun upsertSimLines(lines: List<SimLine>)
    fun upsertMovements(movements: List<DataMovement>)
    fun upsertRenewals(renewals: List<RenewalEvent>)
    fun renewals(msisdn: String): List<RenewalEvent>
    fun setLastSync(msisdn: String, value: String)
    fun lastSync(msisdn: String): String
    fun getMetadata(key: String): String
    fun setMetadata(key: String, value: String)
    fun setMetadataBatch(entries: Map<String, String>) {
        entries.forEach { (k, v) -> setMetadata(k, v) }
    }
    fun countMovements(msisdn: String): Long
    fun hasMovements(msisdn: String): Boolean = countMovements(msisdn) > 0L
}

interface SessionRepository {
    fun loadSession(): SavedSession
    fun saveSession(session: SavedSession)
}
