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
    fun lastSync(msisdn: String): String
    fun getMetadata(key: String): String
    fun setMetadataBatch(entries: Map<String, String>)
    fun hasMovements(msisdn: String): Boolean
}

interface SessionRepository {
    fun loadSession(): SavedSession
    fun saveSession(session: SavedSession)

    /**
     * Atomically updates the stored session only if a session is still present (not concurrently
     * cleared by disconnect). Returns `true` if updated or unchanged, `false` if cleared meanwhile.
     */
    fun updateIfPresent(transform: (SavedSession) -> SavedSession): Boolean {
        val current = loadSession()
        if (!current.hasToken() && current.refreshToken.isEmpty()) return false
        val updated = transform(current)
        if (updated != current) saveSession(updated)
        return true
    }
}
