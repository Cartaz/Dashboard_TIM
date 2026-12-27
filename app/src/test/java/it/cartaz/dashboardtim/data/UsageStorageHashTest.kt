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

    @Test
    fun canonicalizesNegativeZeroToPositiveZero() {
        val pos = mov(amount = 0.0)
        val neg = mov(amount = -0.0)
        assertEquals(
            UsageStorage.hashMovementA(
                pos.msisdn, pos.eventDatetime, pos.eventDate, pos.volumeRaw,
                pos.volumeBytes, pos.description, pos.amount, pos.occurrenceIndex, pos.sourceProfile,
            ),
            UsageStorage.hashMovementA(
                neg.msisdn, neg.eventDatetime, neg.eventDate, neg.volumeRaw,
                neg.volumeBytes, neg.description, neg.amount, neg.occurrenceIndex, neg.sourceProfile,
            ),
        )
        assertEquals(
            UsageStorage.hashMovementB(
                pos.msisdn, pos.eventDatetime, pos.eventDate, pos.volumeRaw,
                pos.volumeBytes, pos.description, pos.amount, pos.occurrenceIndex, pos.sourceProfile,
            ),
            UsageStorage.hashMovementB(
                neg.msisdn, neg.eventDatetime, neg.eventDate, neg.volumeRaw,
                neg.volumeBytes, neg.description, neg.amount, neg.occurrenceIndex, neg.sourceProfile,
            ),
        )
    }

    @Test
    fun distinguishesFieldBoundaryShiftsAndProfileChanges() {
        val a = mov(volRaw = "192 MB", desc = "foo")
        val b = mov(volRaw = "192 MBf", desc = "oo")
        val c = mov(prof = "PROF17")
        val hA1 = UsageStorage.hashMovementA(
            a.msisdn, a.eventDatetime, a.eventDate, a.volumeRaw,
            a.volumeBytes, a.description, a.amount, a.occurrenceIndex, a.sourceProfile,
        )
        val hB1 = UsageStorage.hashMovementA(
            b.msisdn, b.eventDatetime, b.eventDate, b.volumeRaw,
            b.volumeBytes, b.description, b.amount, b.occurrenceIndex, b.sourceProfile,
        )
        val hC1 = UsageStorage.hashMovementA(
            c.msisdn, c.eventDatetime, c.eventDate, c.volumeRaw,
            c.volumeBytes, c.description, c.amount, c.occurrenceIndex, c.sourceProfile,
        )
        assertNotEquals(hA1, hB1)
        assertNotEquals(hA1, hC1)
    }

    @Test
    fun multisetAdditionIsOrderIndependentAndNeverCancelsDuplicates() {
        val m1 = mov(dt = "2026-12-26T09:00:00", occ = 0)
        val m2 = mov(dt = "2026-12-26T10:00:00", occ = 0)
        fun sum(list: List<DataMovement>): Pair<Long, Long> {
            var a = 0L
            var b = 0L
            for (m in list) {
                a += UsageStorage.hashMovementA(
                    m.msisdn, m.eventDatetime, m.eventDate, m.volumeRaw,
                    m.volumeBytes, m.description, m.amount, m.occurrenceIndex, m.sourceProfile,
                )
                b += UsageStorage.hashMovementB(
                    m.msisdn, m.eventDatetime, m.eventDate, m.volumeRaw,
                    m.volumeBytes, m.description, m.amount, m.occurrenceIndex, m.sourceProfile,
                )
            }
            return a to b
        }
        assertEquals(sum(listOf(m1, m2)), sum(listOf(m2, m1)))
        assertNotEquals(0L to 0L, sum(listOf(m1, m1)))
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
}
