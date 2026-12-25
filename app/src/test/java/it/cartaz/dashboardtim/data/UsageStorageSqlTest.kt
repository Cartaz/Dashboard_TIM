package it.cartaz.dashboardtim.data

import it.cartaz.dashboardtim.core.DailyUsage
import it.cartaz.dashboardtim.core.DataMovement
import it.cartaz.dashboardtim.core.DateRanges
import it.cartaz.dashboardtim.core.RenewalEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.sql.Connection
import java.sql.DriverManager
import java.time.LocalDate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock

/**
 * Real SQLite verification suite for [UsageStorageSql] schema, query plans, materialized
 * `daily_usage` rollup accuracy, desktop import compatibility, WAL concurrency, export integrity,
 * and `clearAllData()` space reclamation.
 */
class UsageStorageSqlTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun openDb(file: File, initSchema: Boolean = true): Connection {
        val conn = DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}")
        conn.createStatement().use { st ->
            st.execute("PRAGMA journal_mode=WAL")
            st.execute(UsageStorageSql.PRAGMA_SYNCHRONOUS_NORMAL)
            st.execute(UsageStorageSql.PRAGMA_TEMP_STORE_MEMORY)
            st.execute(UsageStorageSql.PRAGMA_CACHE_SIZE)
            st.execute(UsageStorageSql.PRAGMA_BUSY_TIMEOUT)
        }
        if (initSchema) {
            createSchema(conn)
            conn.createStatement().use { it.execute(UsageStorageSql.MARK_DAILY_USAGE_READY) }
        }
        return conn
    }

    private fun createSchema(conn: Connection) {
        conn.createStatement().use { st ->
            for (sql in UsageStorageSql.SCHEMA_STATEMENTS) {
                st.execute(sql)
            }
        }
    }

    private fun rebuildDailyUsage(conn: Connection) {
        conn.autoCommit = false
        try {
            conn.createStatement().use { st ->
                st.execute("DELETE FROM daily_usage")
                st.execute(UsageStorageSql.REBUILD_DAILY_USAGE)
                st.execute(UsageStorageSql.MARK_DAILY_USAGE_READY)
            }
            conn.commit()
        } catch (e: Exception) {
            conn.rollback()
            throw e
        } finally {
            conn.autoCommit = true
        }
    }

    /** Executes the exact batched upsert + dirty-day rollup refresh algorithm used by [UsageStorage]. */
    private fun upsertMovements(conn: Connection, movements: List<DataMovement>): Pair<Int, Int> {
        if (movements.isEmpty()) return 0 to 0
        val batchSize = UsageStorageSql.MOVEMENT_BATCH_SIZE
        val fullBatches = movements.size / batchSize
        val remainder = movements.size % batchSize
        val dirtyDays = LinkedHashSet<Pair<String, String>>()
        var totalInserted = 0

        conn.autoCommit = false
        try {
            if (fullBatches > 0) {
                conn.prepareStatement(UsageStorageSql.BATCH_INSERT_MOVEMENTS_50).use { ps ->
                    for (b in 0 until fullBatches) {
                        val start = b * batchSize
                        for (k in 0 until batchSize) {
                            bindMovement(ps, k * 9, movements[start + k])
                        }
                        val changed = ps.executeUpdate()
                        totalInserted += changed
                        if (changed > 0) {
                            for (k in 0 until batchSize) {
                                val m = movements[start + k]
                                dirtyDays.add(m.msisdn to m.eventDate)
                            }
                        }
                    }
                }
            }
            if (remainder > 0) {
                val start = fullBatches * batchSize
                conn.prepareStatement(UsageStorageSql.buildBatchInsertMovementsSql(remainder)).use { ps ->
                    for (k in 0 until remainder) {
                        bindMovement(ps, k * 9, movements[start + k])
                    }
                    val changed = ps.executeUpdate()
                    totalInserted += changed
                    if (changed > 0) {
                        for (k in 0 until remainder) {
                            val m = movements[start + k]
                            dirtyDays.add(m.msisdn to m.eventDate)
                        }
                    }
                }
            }
            if (dirtyDays.isNotEmpty()) {
                conn.prepareStatement(UsageStorageSql.REFRESH_DAILY_USAGE_DAY).use { refresh ->
                    for ((msisdn, eventDate) in dirtyDays) {
                        refresh.setString(1, msisdn)
                        refresh.setString(2, eventDate)
                        refresh.executeUpdate()
                    }
                }
            }
            conn.commit()
        } catch (e: Exception) {
            conn.rollback()
            throw e
        } finally {
            conn.autoCommit = true
        }
        return totalInserted to dirtyDays.size
    }

    private fun bindMovement(ps: java.sql.PreparedStatement, base: Int, m: DataMovement) {
        ps.setString(base + 1, m.msisdn)
        ps.setString(base + 2, m.eventDatetime)
        ps.setString(base + 3, m.eventDate)
        ps.setString(base + 4, m.volumeRaw)
        ps.setLong(base + 5, m.volumeBytes)
        ps.setString(base + 6, m.description)
        ps.setDouble(base + 7, m.amount)
        ps.setInt(base + 8, m.occurrenceIndex)
        ps.setString(base + 9, m.sourceProfile)
    }

    private fun queryDailyUsageFromRollup(
        conn: Connection,
        msisdn: String,
        start: LocalDate,
        end: LocalDate,
    ): Map<LocalDate, DailyUsage> {
        val out = LinkedHashMap<LocalDate, DailyUsage>()
        conn.prepareStatement(UsageStorageSql.QUERY_DAILY_USAGE_RANGE).use { ps ->
            ps.setString(1, msisdn)
            ps.setString(2, DateRanges.formatDateIso(start))
            ps.setString(3, DateRanges.formatDateIso(end))
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val day = DateRanges.parseIsoDate(rs.getString(1))!!
                    out[day] = DailyUsage(
                        day = day,
                        totalBytes = rs.getLong(2),
                        blockCount = rs.getLong(3),
                        firstEventTime = rs.getString(4),
                        lastEventTime = rs.getString(5),
                    )
                }
            }
        }
        return out
    }

    private fun queryDailyUsageRaw(
        conn: Connection,
        msisdn: String,
        start: LocalDate,
        end: LocalDate,
    ): Map<LocalDate, DailyUsage> {
        val out = LinkedHashMap<LocalDate, DailyUsage>()
        conn.prepareStatement(
            """
            SELECT event_date, SUM(volume_bytes), COUNT(*),
                   MIN(substr(event_datetime, 12, 5)), MAX(substr(event_datetime, 12, 5))
            FROM data_movements
            WHERE msisdn = ? AND event_date >= ? AND event_date <= ?
            GROUP BY event_date ORDER BY event_date ASC
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, msisdn)
            ps.setString(2, DateRanges.formatDateIso(start))
            ps.setString(3, DateRanges.formatDateIso(end))
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val day = DateRanges.parseIsoDate(rs.getString(1))!!
                    out[day] = DailyUsage(
                        day = day,
                        totalBytes = rs.getLong(2),
                        blockCount = rs.getLong(3),
                        firstEventTime = rs.getString(4),
                        lastEventTime = rs.getString(5),
                    )
                }
            }
        }
        return out
    }

    private fun queryCountMovements(conn: Connection, msisdn: String): Long =
        conn.prepareStatement(UsageStorageSql.QUERY_COUNT_MOVEMENTS).use { ps ->
            ps.setString(1, msisdn)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }

    private fun queryHasMovements(conn: Connection, msisdn: String): Boolean =
        conn.prepareStatement(UsageStorageSql.QUERY_HAS_MOVEMENTS).use { ps ->
            ps.setString(1, msisdn)
            ps.executeQuery().use { rs -> rs.next() && rs.getLong(1) != 0L }
        }

    private fun queryBounds(conn: Connection, msisdn: String): Pair<LocalDate?, LocalDate?> =
        conn.prepareStatement(UsageStorageSql.QUERY_DATA_DATE_BOUNDS).use { ps ->
            ps.setString(1, msisdn)
            ps.setString(2, msisdn)
            ps.executeQuery().use { rs ->
                if (rs.next()) {
                    rs.getString(1)?.let(DateRanges::parseIsoDate) to rs.getString(2)?.let(DateRanges::parseIsoDate)
                } else {
                    null to null
                }
            }
        }

    private fun queryLatestEventDate(conn: Connection, msisdn: String): LocalDate? =
        conn.prepareStatement(UsageStorageSql.QUERY_LATEST_EVENT_DATE).use { ps ->
            ps.setString(1, msisdn)
            ps.executeQuery().use { rs ->
                if (rs.next()) rs.getString(1)?.let(DateRanges::parseIsoDate) else null
            }
        }

    private fun queryListSimFallback(conn: Connection): List<String> {
        val out = mutableListOf<String>()
        conn.createStatement().use { st ->
            st.executeQuery(UsageStorageSql.QUERY_LIST_SIM_LINES_FALLBACK).use { rs ->
                while (rs.next()) out.add(rs.getString(1))
            }
        }
        return out
    }

    private fun queryLatestRenewal(conn: Connection, msisdn: String): RenewalEvent? =
        conn.prepareStatement(UsageStorageSql.QUERY_LATEST_RENEWAL).use { ps ->
            ps.setString(1, msisdn)
            ps.executeQuery().use { rs ->
                if (rs.next()) {
                    RenewalEvent(
                        msisdn = rs.getString(1),
                        eventDatetime = rs.getString(2),
                        eventDate = rs.getString(3),
                        description = rs.getString(4),
                        amount = rs.getDouble(5),
                    )
                } else {
                    null
                }
            }
        }

    private fun queryLastSync(conn: Connection, msisdn: String): String {
        val scoped = conn.prepareStatement(UsageStorageSql.QUERY_METADATA_BY_KEY).use { ps ->
            ps.setString(1, "last_sync_at:$msisdn")
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1).orEmpty() else "" }
        }
        if (scoped.isNotEmpty()) return scoped

        val hasAnyScoped = conn.createStatement().use { st ->
            st.executeQuery(UsageStorageSql.QUERY_HAS_ANY_SCOPED_LAST_SYNC).use { rs ->
                rs.next() && rs.getLong(1) != 0L
            }
        }
        if (hasAnyScoped) return ""

        return conn.createStatement().use { st ->
            st.executeQuery(UsageStorageSql.QUERY_LEGACY_LAST_SYNC).use { rs ->
                if (rs.next()) rs.getString(1).orEmpty() else ""
            }
        }
    }

    private fun explainPlan(conn: Connection, sql: String, vararg args: String): String {
        val lines = mutableListOf<String>()
        conn.prepareStatement("EXPLAIN QUERY PLAN $sql").use { ps ->
            args.forEachIndexed { idx, v -> ps.setString(idx + 1, v) }
            ps.executeQuery().use { rs ->
                while (rs.next()) lines.add(rs.getString("detail"))
            }
        }
        return lines.joinToString("\n")
    }

    private fun mov(
        msisdn: String,
        date: String,
        time: String,
        bytes: Long = 1024L * 1024L,
        volRaw: String = "1.00 MB",
        occ: Int = 0,
        prof: String = "PROF16",
    ) = DataMovement(
        msisdn = msisdn,
        eventDatetime = "${date}T$time",
        eventDate = date,
        volumeRaw = volRaw,
        volumeBytes = bytes,
        description = "Traffico Dati",
        amount = 0.0,
        occurrenceIndex = occ,
        sourceProfile = prof,
    )

    @Test
    fun schemaCreatesDesktopTablesAndWithoutRowidDailyUsage() {
        openDb(tempFolder.newFile("schema.db")).use { conn ->
            val tables = mutableMapOf<String, String>()
            conn.createStatement().use { st ->
                st.executeQuery("SELECT name, sql FROM sqlite_master WHERE type='table'").use { rs ->
                    while (rs.next()) tables[rs.getString(1)] = rs.getString(2).orEmpty()
                }
            }
            assertTrue(tables.containsKey("data_movements"))
            assertTrue(tables.containsKey("daily_usage"))
            assertTrue(tables.containsKey("renewals"))
            assertTrue(tables.containsKey("sim_lines"))
            assertTrue(tables.containsKey("sync_metadata"))
            assertTrue(
                "daily_usage must be WITHOUT ROWID: ${tables["daily_usage"]}",
                tables.getValue("daily_usage").contains("WITHOUT ROWID", ignoreCase = true),
            )
            // Verify all desktop-required data_movements columns exist
            val cols = mutableSetOf<String>()
            conn.createStatement().use { st ->
                st.executeQuery("PRAGMA table_info(data_movements)").use { rs ->
                    while (rs.next()) cols.add(rs.getString("name"))
                }
            }
            assertEquals(UsageStorageSql.MOVEMENT_COLUMNS, cols)
        }
    }

    @Test
    fun queryPlansUseIndexSeeksWithoutFullTableScans() {
        openDb(tempFolder.newFile("plans.db")).use { conn ->
            val planBounds = explainPlan(conn, UsageStorageSql.QUERY_DATA_DATE_BOUNDS, "3331111111", "3331111111")
            assertTrue("Expected covering index seek for bounds, got:\n$planBounds", planBounds.contains("idx_movements_msisdn_date"))
            assertFalse("Unexpected SCAN in bounds:\n$planBounds", planBounds.contains("SCAN data_movements"))

            val planLatest = explainPlan(conn, UsageStorageSql.QUERY_LATEST_EVENT_DATE, "3331111111")
            assertTrue(planLatest.contains("SEARCH data_movements USING COVERING INDEX idx_movements_msisdn_date"))

            val planHas = explainPlan(conn, UsageStorageSql.QUERY_HAS_MOVEMENTS, "3331111111")
            assertTrue(planHas.contains("SEARCH data_movements USING COVERING INDEX idx_movements_msisdn_date"))

            val planSimFallback = explainPlan(conn, UsageStorageSql.QUERY_LIST_SIM_LINES_FALLBACK)
            assertTrue("Expected index seek in recursive CTE, got:\n$planSimFallback", planSimFallback.contains("idx_movements_msisdn_date"))
            assertFalse("Unexpected full scan in recursive CTE:\n$planSimFallback", planSimFallback.contains("SCAN data_movements"))

            val planDaily = explainPlan(conn, UsageStorageSql.QUERY_DAILY_USAGE_RANGE, "3331111111", "2026-11-01", "2026-11-30")
            assertTrue("Expected PK seek on daily_usage, got:\n$planDaily", planDaily.contains("SEARCH daily_usage USING PRIMARY KEY"))

            val planCount = explainPlan(conn, UsageStorageSql.QUERY_COUNT_MOVEMENTS, "3331111111")
            assertTrue("Expected PK seek for countMovements, got:\n$planCount", planCount.contains("SEARCH daily_usage USING PRIMARY KEY"))

            val planRenewal = explainPlan(conn, UsageStorageSql.QUERY_LATEST_RENEWAL, "3331111111")
            assertTrue("Expected PK seek for latestRenewal, got:\n$planRenewal", planRenewal.contains("SEARCH renewals USING"))
        }
    }

    @Test
    fun dailyUsageAccuracyAcrossMultiBatchInsertsOverlapsRolloverAndClear() {
        openDb(tempFolder.newFile("rollup.db")).use { conn ->
            val msisdn = "3331111111"
            val other = "3332222222"

            // 137 movements exercises 2 full 50-row batches + 37-row remainder across 4 days & 2 SIMs
            val initial = mutableListOf<DataMovement>()
            for (i in 0 until 120) {
                val day = "2026-11-%02d".format(10 + (i % 4))
                val hour = (i % 24)
                val min = (i * 7) % 60
                val time = "%02d:%02d:00".format(hour, min)
                initial.add(mov(msisdn, day, time, bytes = (i + 1) * 1000L, volRaw = "${i + 1} KB", occ = i))
            }
            for (i in 0 until 17) {
                initial.add(mov(other, "2026-11-12", "09:%02d:00".format(i), bytes = 500_000L, volRaw = "500 KB", occ = i))
            }

            val (ins1, dirty1) = upsertMovements(conn, initial)
            assertEquals(137, ins1)
            assertEquals(5, dirty1) // 4 days for msisdn + 1 day for other

            val start = LocalDate.of(2026, 11, 1)
            val end = LocalDate.of(2026, 11, 30)
            assertEquals(queryDailyUsageRaw(conn, msisdn, start, end), queryDailyUsageFromRollup(conn, msisdn, start, end))
            assertEquals(queryDailyUsageRaw(conn, other, start, end), queryDailyUsageFromRollup(conn, other, start, end))
            assertEquals(120L, queryCountMovements(conn, msisdn))
            assertEquals(17L, queryCountMovements(conn, other))

            // 100% duplicate overlap: zero rows inserted, zero dirty days refreshed!
            val (insDup, dirtyDup) = upsertMovements(conn, initial)
            assertEquals(0, insDup)
            assertEquals(0, dirtyDup)

            // Month rollover churn (PROF16 -> PROF17 on existing rows): zero rows modified, zero dirty days!
            val rollover = initial.map { it.copy(sourceProfile = "PROF17") }
            val (insRollover, dirtyRollover) = upsertMovements(conn, rollover)
            assertEquals(0, insRollover)
            assertEquals(0, dirtyRollover)

            // Partial overlap: 10 existing + 2 new movements updating first_time and last_time on 2026-11-10
            val partial = initial.take(10) + listOf(
                mov(msisdn, "2026-11-10", "00:00:01", bytes = 777_000L, volRaw = "777 KB", occ = 999),
                mov(msisdn, "2026-11-10", "23:59:58", bytes = 888_000L, volRaw = "888 KB", occ = 1000),
            )
            val (insPartial, dirtyPartial) = upsertMovements(conn, partial)
            assertEquals(2, insPartial)
            assertTrue(dirtyPartial >= 1)

            val rollupAfter = queryDailyUsageFromRollup(conn, msisdn, start, end)
            val rawAfter = queryDailyUsageRaw(conn, msisdn, start, end)
            assertEquals(rawAfter, rollupAfter)
            assertEquals("00:00", rollupAfter[LocalDate.of(2026, 11, 10)]?.firstEventTime)
            assertEquals("23:59", rollupAfter[LocalDate.of(2026, 11, 10)]?.lastEventTime)
            assertEquals(122L, queryCountMovements(conn, msisdn))

            // Clear all data: rollup & movements both empty
            conn.autoCommit = false
            conn.createStatement().use { st ->
                st.execute("DELETE FROM data_movements")
                st.execute("DELETE FROM daily_usage")
                st.execute("DELETE FROM renewals")
                st.execute("DELETE FROM sim_lines")
                st.execute("DELETE FROM sync_metadata")
                st.execute(UsageStorageSql.MARK_DAILY_USAGE_READY)
            }
            conn.commit()
            conn.autoCommit = true

            assertTrue(queryDailyUsageFromRollup(conn, msisdn, start, end).isEmpty())
            assertEquals(0L, queryCountMovements(conn, msisdn))
            assertFalse(queryHasMovements(conn, msisdn))
            assertEquals(null to null, queryBounds(conn, msisdn))
        }
    }

    @Test
    fun desktopImportWithoutDailyUsageAndStaleDailyUsageBothRebuildAccurately() {
        val dbFile = tempFolder.newFile("desktop_import.db")
        // Simulate legacy Linux desktop usage.db with only the 4 original tables (NO daily_usage!)
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
                st.execute(UsageStorageSql.SCHEMA_STATEMENTS[0]) // data_movements
                st.execute(UsageStorageSql.SCHEMA_STATEMENTS[1]) // idx_movements_msisdn_date
                st.execute(UsageStorageSql.SCHEMA_STATEMENTS[3]) // renewals
                st.execute(UsageStorageSql.SCHEMA_STATEMENTS[4]) // sim_lines
                st.execute(UsageStorageSql.SCHEMA_STATEMENTS[5]) // sync_metadata
                st.execute(
                    "INSERT INTO data_movements VALUES " +
                        "('3331111111','2026-10-05T08:15:00','2026-10-05','100 MB',104857600,'D',0.0,0,'PROF17')," +
                        "('3331111111','2026-10-05T21:45:00','2026-10-05','200 MB',209715200,'D',0.0,1,'PROF17')," +
                        "('3332222222','2026-10-06T11:30:00','2026-10-06','50 MB',52428800,'D',0.0,0,'PROF17')",
                )
            }
        }

        // Open and run import flow: createSchema + unconditional rebuildDailyUsage
        openDb(dbFile, initSchema = false).use { conn ->
            createSchema(conn)
            rebuildDailyUsage(conn)

            val start = LocalDate.of(2026, 10, 1)
            val end = LocalDate.of(2026, 10, 31)
            assertEquals(queryDailyUsageRaw(conn, "3331111111", start, end), queryDailyUsageFromRollup(conn, "3331111111", start, end))
            assertEquals(2L, queryCountMovements(conn, "3331111111"))
            assertEquals(1L, queryCountMovements(conn, "3332222222"))

            // Now simulate a desktop edit to data_movements that leaves a STALE daily_usage + ready='1'
            conn.createStatement().use { st ->
                st.execute("UPDATE daily_usage SET total_bytes = 1, block_count = 999")
                st.execute(
                    "INSERT INTO data_movements VALUES " +
                        "('3331111111','2026-10-07T14:00:00','2026-10-07','10 MB',10485760,'D',0.0,0,'PROF16')",
                )
            }
            // Unconditional rebuild on import must completely heal stale rollup rows
            rebuildDailyUsage(conn)

            assertEquals(queryDailyUsageRaw(conn, "3331111111", start, end), queryDailyUsageFromRollup(conn, "3331111111", start, end))
            assertEquals(3L, queryCountMovements(conn, "3331111111"))
        }
    }

    @Test
    fun dataDateBoundsLatestEventDateAndHasMovementsEdgeCases() {
        openDb(tempFolder.newFile("bounds.db")).use { conn ->
            val m1 = "3331111111"
            val m2 = "3332222222"

            assertFalse(queryHasMovements(conn, m1))
            assertEquals(null to null, queryBounds(conn, m1))
            assertNull(queryLatestEventDate(conn, m1))

            upsertMovements(conn, listOf(mov(m1, "2026-06-15", "12:00:00")))
            assertTrue(queryHasMovements(conn, m1))
            assertFalse(queryHasMovements(conn, m2))
            assertEquals(LocalDate.of(2026, 6, 15) to LocalDate.of(2026, 6, 15), queryBounds(conn, m1))
            assertEquals(LocalDate.of(2026, 6, 15), queryLatestEventDate(conn, m1))

            upsertMovements(
                conn,
                listOf(
                    mov(m1, "2025-01-02", "08:00:00"),
                    mov(m1, "2026-12-24", "23:10:00"),
                    mov(m2, "2024-01-01", "01:00:00"),
                    mov(m2, "2027-05-05", "01:00:00"),
                ),
            )
            assertEquals(LocalDate.of(2025, 1, 2) to LocalDate.of(2026, 12, 24), queryBounds(conn, m1))
            assertEquals(LocalDate.of(2026, 12, 24), queryLatestEventDate(conn, m1))
            assertEquals(LocalDate.of(2024, 1, 1) to LocalDate.of(2027, 5, 5), queryBounds(conn, m2))
            assertEquals(LocalDate.of(2027, 5, 5), queryLatestEventDate(conn, m2))
        }
    }

    @Test
    fun listSimLinesFallbackRecursiveCteHandlesZeroOneTwoFiveSimsAndEmptyRows() {
        openDb(tempFolder.newFile("sims.db")).use { conn ->
            // 0 rows
            assertEquals(emptyList<String>(), queryListSimFallback(conn))

            // Only empty-string msisdn rows
            upsertMovements(
                conn,
                listOf(
                    mov("", "2026-11-01", "10:00:00", occ = 0),
                    mov("", "2026-11-02", "10:00:00", occ = 1),
                ),
            )
            assertEquals(emptyList<String>(), queryListSimFallback(conn))

            // 1 SIM (+ empty-string rows)
            upsertMovements(conn, listOf(mov("3335555555", "2026-11-01", "10:00:00")))
            assertEquals(listOf("3335555555"), queryListSimFallback(conn))

            // 2 SIMs (inserted out of order)
            upsertMovements(conn, listOf(mov("3331111111", "2026-11-01", "10:00:00")))
            assertEquals(listOf("3331111111", "3335555555"), queryListSimFallback(conn))

            // 5 SIMs (multiple rows per SIM, out of order, plus empty-string rows)
            upsertMovements(
                conn,
                listOf(
                    mov("3339999999", "2026-11-03", "10:00:00"),
                    mov("3332222222", "2026-11-04", "10:00:00"),
                    mov("3337777777", "2026-11-05", "10:00:00"),
                    mov("3332222222", "2026-11-06", "11:00:00"),
                    mov("3339999999", "2026-11-07", "12:00:00"),
                ),
            )
            assertEquals(
                listOf("3331111111", "3332222222", "3335555555", "3337777777", "3339999999"),
                queryListSimFallback(conn),
            )
        }
    }

    @Test
    fun latestRenewalAndLastSyncScopedAndLegacyFallback() {
        openDb(tempFolder.newFile("ren_sync.db")).use { conn ->
            val m1 = "3331111111"
            val m2 = "3332222222"

            assertNull(queryLatestRenewal(conn, m1))
            conn.prepareStatement(UsageStorageSql.UPSERT_RENEWAL).use { ps ->
                val list = listOf(
                    RenewalEvent(m1, "2026-09-15T00:01:00", "2026-09-15", "TIM Power", -9.99),
                    RenewalEvent(m1, "2026-11-15T00:02:00", "2026-11-15", "TIM Power", -9.99),
                    RenewalEvent(m1, "2026-10-15T00:01:00", "2026-10-15", "TIM Power", -9.99),
                    RenewalEvent(m2, "2026-12-20T00:01:00", "2026-12-20", "Altra SIM", -14.99),
                )
                for (r in list) {
                    ps.setString(1, r.msisdn)
                    ps.setString(2, r.eventDatetime)
                    ps.setString(3, r.eventDate)
                    ps.setString(4, r.description)
                    ps.setDouble(5, r.amount)
                    ps.executeUpdate()
                }
            }
            val latest = queryLatestRenewal(conn, m1)
            assertNotNull(latest)
            assertEquals("2026-11-15T00:02:00", latest?.eventDatetime)
            assertEquals("TIM Power", latest?.description)

            // lastSync: empty initially
            assertEquals("", queryLastSync(conn, m1))

            // Legacy key present and no scoped keys -> fallback returns legacy value
            conn.createStatement().use {
                it.execute("INSERT OR REPLACE INTO sync_metadata VALUES ('last_sync_at', '01/10/2026 10:00')")
            }
            assertEquals("01/10/2026 10:00", queryLastSync(conn, m1))

            // Once a scoped key exists for m1, m1 returns its scoped value and m2 must NOT inherit legacy value
            conn.createStatement().use {
                it.execute("INSERT OR REPLACE INTO sync_metadata VALUES ('last_sync_at:$m1', '15/11/2026 18:30')")
            }
            assertEquals("15/11/2026 18:30", queryLastSync(conn, m1))
            assertEquals("", queryLastSync(conn, m2))
        }
    }

    @Test
    fun exportDecisionHelpersExportStreamIntegrityAndClearVacuumReclaim() {
        assertFalse(UsageStorageSql.shouldVacuumBeforeExport(0, 0))
        assertFalse(UsageStorageSql.shouldVacuumBeforeExport(100, 0))
        assertFalse(UsageStorageSql.shouldVacuumBeforeExport(100, 10))
        assertTrue(UsageStorageSql.shouldVacuumBeforeExport(100, 11))
        assertTrue(UsageStorageSql.isCheckpointComplete(0, 0, 0))
        assertTrue(UsageStorageSql.isCheckpointComplete(0, 5, 5))
        assertFalse(UsageStorageSql.isCheckpointComplete(1, 5, 5))
        assertFalse(UsageStorageSql.isCheckpointComplete(0, 5, 3))

        val dbFile = tempFolder.newFile("export_test.db")
        val exportedFile = tempFolder.newFile("exported_out.db")
        val msisdn = "3331111111"

        openDb(dbFile).use { conn ->
            // Insert 5,000 movements so DB grows to >600 KB
            val rows = (0 until 5_000).map { i ->
                val day = "2026-%02d-%02d".format(1 + ((i / 150) % 12), 1 + (i % 28))
                mov(msisdn, day, "%02d:%02d:%02d".format((i / 3600) % 24, (i / 60) % 60, i % 60), occ = i)
            }
            upsertMovements(conn, rows)

            // Fast single-pass export: checkpoint truncate -> stream directly with 64 KB buffer
            var ckptOk = false
            conn.createStatement().use { st ->
                st.executeQuery(UsageStorageSql.PRAGMA_WAL_CHECKPOINT_TRUNCATE).use { rs ->
                    if (rs.next()) {
                        ckptOk = UsageStorageSql.isCheckpointComplete(rs.getInt(1), rs.getInt(2), rs.getInt(3))
                    }
                }
            }
            assertTrue("Expected WAL checkpoint truncate to succeed", ckptOk)
            val pageCount = conn.createStatement().use { st ->
                st.executeQuery(UsageStorageSql.PRAGMA_PAGE_COUNT).use { rs -> rs.next(); rs.getLong(1) }
            }
            val freelist = conn.createStatement().use { st ->
                st.executeQuery(UsageStorageSql.PRAGMA_FREELIST_COUNT).use { rs -> rs.next(); rs.getLong(1) }
            }
            assertFalse(UsageStorageSql.shouldVacuumBeforeExport(pageCount, freelist))

            val baos = ByteArrayOutputStream()
            val buf = ByteArray(UsageStorageSql.IO_BUFFER_SIZE)
            FileInputStream(dbFile).use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    baos.write(buf, 0, n)
                }
            }
            exportedFile.writeBytes(baos.toByteArray())

            // Verify exported standalone DB integrity and exact contents
            DriverManager.getConnection("jdbc:sqlite:${exportedFile.absolutePath}").use { vc ->
                vc.createStatement().use { st ->
                    st.executeQuery("PRAGMA integrity_check").use { rs ->
                        assertTrue(rs.next())
                        assertEquals("ok", rs.getString(1))
                    }
                }
                assertEquals(5_000L, queryCountMovements(vc, msisdn))
            }

            // Now clearAllData + VACUUM + wal_checkpoint(TRUNCATE) and verify real disk space reclamation
            val sizeBefore = dbFile.length() +
                File("${dbFile.absolutePath}-wal").let { if (it.exists()) it.length() else 0L }
            assertTrue("Expected populated DB > 300 KB, got $sizeBefore", sizeBefore > 300_000L)

            conn.autoCommit = false
            conn.createStatement().use { st ->
                st.execute("DELETE FROM data_movements")
                st.execute("DELETE FROM daily_usage")
                st.execute("DELETE FROM renewals")
                st.execute("DELETE FROM sim_lines")
                st.execute("DELETE FROM sync_metadata")
                st.execute(UsageStorageSql.MARK_DAILY_USAGE_READY)
            }
            conn.commit()
            conn.autoCommit = true
            conn.createStatement().use { st ->
                st.execute("VACUUM")
                st.execute(UsageStorageSql.PRAGMA_WAL_CHECKPOINT_TRUNCATE)
            }

            val sizeAfter = dbFile.length() +
                File("${dbFile.absolutePath}-wal").let { if (it.exists()) it.length() else 0L }
            assertTrue(
                "Expected VACUUM to reclaim >80% of DB space (before=$sizeBefore, after=$sizeAfter)",
                sizeAfter < sizeBefore / 5 && sizeAfter < 100_000L,
            )
        }
    }

    @Test
    fun walConcurrencyAllowsReadersDuringActiveBatchedWrite() {
        val dbFile = tempFolder.newFile("wal_concurrent.db")
        val msisdn = "3331111111"
        openDb(dbFile).use { initConn ->
            upsertMovements(
                initConn,
                (0 until 500).map { i -> mov(msisdn, "2026-10-01", "10:%02d:%02d".format(i / 60, i % 60), occ = i) },
            )
        }

        val rwLock = ReentrantReadWriteLock()
        val writeLock = ReentrantLock()
        val writerStarted = CountDownLatch(1)
        val writerDone = AtomicBoolean(false)
        val readsCompleted = AtomicInteger(0)
        val error = AtomicReference<Throwable?>()

        val batch = (0 until 4_000).map { i ->
            mov(msisdn, "2026-11-%02d".format(1 + (i % 28)), "12:%02d:%02d".format((i / 60) % 60, i % 60), occ = i)
        }

        openDb(dbFile, initSchema = false).use { writerConn ->
            openDb(dbFile, initSchema = false).use { readerConn ->
                val writer = Thread {
                    rwLock.readLock().lock()
                    writeLock.lock()
                    try {
                        writerStarted.countDown()
                        upsertMovements(writerConn, batch)
                    } catch (t: Throwable) {
                        error.compareAndSet(null, t)
                    } finally {
                        writerDone.set(true)
                        writeLock.unlock()
                        rwLock.readLock().unlock()
                    }
                }
                val reader = Thread {
                    try {
                        assertTrue(writerStarted.await(5, TimeUnit.SECONDS))
                        while (!writerDone.get() || readsCompleted.get() < 5) {
                            rwLock.readLock().lock()
                            try {
                                assertTrue(queryHasMovements(readerConn, msisdn))
                                assertNotNull(queryLatestEventDate(readerConn, msisdn))
                                assertTrue(queryCountMovements(readerConn, msisdn) >= 500L)
                            } finally {
                                rwLock.readLock().unlock()
                            }
                            readsCompleted.incrementAndGet()
                            if (readsCompleted.get() > 200) break
                        }
                    } catch (t: Throwable) {
                        error.compareAndSet(null, t)
                    }
                }

                writer.start()
                reader.start()
                writer.join(15_000)
                reader.join(15_000)

                assertNull("Concurrent WAL error: ${error.get()}", error.get())
                assertTrue("Expected concurrent reads to succeed, got ${readsCompleted.get()}", readsCompleted.get() >= 5)
                assertEquals(4_500L, queryCountMovements(readerConn, msisdn))
            }
        }
    }
}
