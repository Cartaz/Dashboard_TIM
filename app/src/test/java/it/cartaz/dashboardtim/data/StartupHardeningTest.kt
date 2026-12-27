package it.cartaz.dashboardtim.data

import it.cartaz.dashboardtim.core.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class StartupHardeningTest {

    @Test
    fun staleSyncFlagClearsOnlyWhenUntouchedInCurrentProcess() {
        var persisted = true
        val gate = SyncingFlagGate(
            readPersisted = { persisted },
            writePersisted = { persisted = it },
        )
        assertFalse(gate.isSyncingInCurrentProcess())
        assertTrue(gate.clearStaleFromPreviousProcess())
        assertFalse(persisted)
        // Second call is a no-op
        assertFalse(gate.clearStaleFromPreviousProcess())
    }

    @Test
    fun coldStartWidgetTapIsNeverBlockedByStaleFlagFromKilledProcess() {
        var persisted = true // leftover from previous dead process
        val gate = SyncingFlagGate(
            readPersisted = { persisted },
            writePersisted = { persisted = it },
        )
        // Widget tap arrives BEFORE Application.onCreate's background coroutine clears stale flag
        assertTrue(gate.tryBegin { false })
        assertTrue(gate.isSyncingInCurrentProcess())
        assertTrue(persisted)
        // Delayed startup cleanup sees touchedInProcess == true and MUST NOT clear the live sync
        assertFalse(gate.clearStaleFromPreviousProcess())
        assertTrue(persisted)
    }

    @Test
    fun concurrentWidgetDoubleTapAllowsOnlyOneSync() {
        var persisted = false
        val gate = SyncingFlagGate(
            readPersisted = { persisted },
            writePersisted = { persisted = it },
        )
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val winners = AtomicInteger(0)
        val futures = (1..4).map {
            pool.submit {
                start.await()
                if (gate.tryBegin { false }) winners.incrementAndGet()
            }
        }
        start.countDown()
        futures.forEach { it.get() }
        pool.shutdown()
        assertEquals(1, winners.get())
        assertTrue(persisted)
    }

    @Test
    fun parseJsonObjectOrNullDistinguishesValidObjectsFromCorruptOrNonObjectJson() {
        val valid = AppSettings.parseJsonObjectOrNull("""{"monthly_limit_gb": 150, "renewal_day": 12}""")
        assertNotNull(valid)
        assertEquals(150.0, valid!!.monthlyLimitGb, 0.001)
        assertEquals(12, valid.renewalDay)

        assertNull(AppSettings.parseJsonObjectOrNull("{broken"))
        assertNull(AppSettings.parseJsonObjectOrNull("[1,2,3]"))
    }
}
