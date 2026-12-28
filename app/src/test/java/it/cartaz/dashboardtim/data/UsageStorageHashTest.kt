package it.cartaz.dashboardtim.data

import it.cartaz.dashboardtim.core.DataMovement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UsageStorageHashTest {

    private fun mov(
        dt: String = "2026-12-26T10:15:00",
        volRaw: String = "192.01 MB",
        volBytes: Long = 201337078L,
        desc: String = "Traffico Dati",
        amount: Double = 0.0,
        occ: Int = 0,
        prof: String = "PROF16",
    ) = DataMovement(
        msisdn = "3331234567",
        eventDatetime = dt,
        eventDate = dt.take(10),
        volumeRaw = volRaw,
        volumeBytes = volBytes,
        description = desc,
        amount = amount,
        occurrenceIndex = occ,
        sourceProfile = prof,
    )

    private fun hashPair(m: DataMovement): Pair<Long, Long> {
        val out = LongArray(2)
        UsageStorage.hashMovementPair(
            m.msisdn, m.eventDatetime, m.eventDate, m.volumeRaw,
            m.volumeBytes, m.description, m.amount, m.occurrenceIndex, m.sourceProfile, out,
        )
        return out[0] to out[1]
    }

    @Test
    fun canonicalizesNegativeZeroToPositiveZero() {
        assertEquals(hashPair(mov(amount = 0.0)), hashPair(mov(amount = -0.0)))
    }

    @Test
    fun distinguishesFieldBoundaryShiftsAndProfileChanges() {
        val a = hashPair(mov(volRaw = "192 MB", desc = "foo"))
        val b = hashPair(mov(volRaw = "192 MBf", desc = "oo"))
        val c = hashPair(mov(prof = "PROF17"))
        assertNotEquals(a, b)
        assertNotEquals(a, c)
    }

    @Test
    fun extractHhMmMatchesSqliteSubstr12Len5() {
        assertEquals("10:15", UsageStorage.extractHhMm("2026-12-26T10:15:30"))
        assertEquals("10:1", UsageStorage.extractHhMm("2026-12-26T10:1"))
        assertEquals("", UsageStorage.extractHhMm("2026-12-26"))
        assertEquals("", UsageStorage.extractHhMm(""))
    }

    @Test
    fun detectsDuplicatePrimaryKeysInSameBatch() {
        val m1 = mov(dt = "2026-12-26T10:00:00", occ = 0)
        val m2 = mov(dt = "2026-12-26T10:00:00", occ = 1)
        val m1Dup = mov(dt = "2026-12-26T10:00:00", occ = 0, volBytes = 999L)
        val m3 = mov(dt = "2026-12-26T10:05:00", occ = 0)
        val m0 = mov(dt = "2026-12-26T09:55:00", occ = 0)
        // Monotonic distinct (ascending & descending)
        assertFalse(UsageStorage.hasDuplicatePrimaryKeys(listOf(m0, m1, m2, m3)))
        assertFalse(UsageStorage.hasDuplicatePrimaryKeys(listOf(m3, m2, m1, m0)))
        // Same-second non-adjacent duplicate [T1/A, T1/B, T1/A] in monotonic run
        assertTrue(UsageStorage.hasDuplicatePrimaryKeys(listOf(m1, m2, m1Dup)))
        // Unordered (direction reversal) with and without duplicate
        assertFalse(UsageStorage.hasDuplicatePrimaryKeys(listOf(m1, m3, m0)))
        assertTrue(UsageStorage.hasDuplicatePrimaryKeys(listOf(m1, m3, m0, m1Dup)))
    }

    @Test
    fun importColumnValidatorsMatchCreateSchemaDdl() {
        fun ddlColumns(ddl: String): Set<String> {
            val body = ddl.substringAfter('(').substringBeforeLast(')')
            return body.lines()
                .map { it.trim().trimEnd(',') }
                .filter { it.isNotEmpty() && !it.startsWith("PRIMARY KEY", ignoreCase = true) }
                .map { it.substringBefore(' ') }
                .toSet()
        }

        assertEquals(ddlColumns(UsageStorage.DATA_MOVEMENTS_DDL), UsageStorage.MOVEMENT_COLUMNS)
        assertEquals(ddlColumns(UsageStorage.RENEWALS_DDL), UsageStorage.RENEWAL_COLUMNS)
        assertEquals(ddlColumns(UsageStorage.SIM_LINES_DDL), UsageStorage.SIM_LINE_COLUMNS)
        assertEquals(ddlColumns(UsageStorage.SYNC_METADATA_DDL), UsageStorage.SYNC_META_COLUMNS)
    }
}
