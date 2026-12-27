package it.cartaz.dashboardtim.data

import it.cartaz.dashboardtim.core.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.StandardCharsets

class SessionAndSettingsStoresTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun settingsStoreCachesLoadsAndSkipsRedundantDiskWrites() {
        val file = File(tempDir.root, "settings.json")
        val store = SettingsStore(file)

        // Missing file returns defaults; saving defaults still persists because file did not exist.
        assertEquals(AppSettings(), store.load())
        store.save(AppSettings())
        assertTrue(file.isFile)

        // Saving identical settings skips disk rewrite (mtime unchanged).
        file.setLastModified(1_000_000_000L)
        store.save(AppSettings())
        assertEquals(1_000_000_000L, file.lastModified())

        // Saving different settings writes to disk and updates in-memory cache.
        val updated = AppSettings(monthlyLimitGb = 300.0, renewalDay = 15, activeMsisdn = "3330000000")
        store.save(updated)
        assertEquals(updated, store.load())
        assertEquals(updated, SettingsStore(file).load())
    }

    @Test
    fun settingsStoreOverwritesCorruptFileEvenWithDefaults() {
        val file = File(tempDir.root, "settings.json")
        file.writeText("{corrupt-json", StandardCharsets.UTF_8)
        val store = SettingsStore(file)

        assertEquals(AppSettings(), store.load())
        store.save(AppSettings())
        assertTrue(file.readText(StandardCharsets.UTF_8).contains("\"monthly_limit_gb\""))
    }

    @Test
    fun atomicWriteBytesReplacesTargetAndLeavesNoTempFiles() {
        val file = File(tempDir.root, "payload.bin")
        atomicWriteBytes(file, "first".toByteArray(StandardCharsets.UTF_8))
        atomicWriteBytes(file, "second".toByteArray(StandardCharsets.UTF_8))

        assertEquals("second", file.readText(StandardCharsets.UTF_8))
        assertEquals(listOf("payload.bin"), tempDir.root.listFiles()?.map { it.name })
    }
}
