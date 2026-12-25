package it.cartaz.dashboardtim.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteStatement
import it.cartaz.dashboardtim.core.DailyUsage
import it.cartaz.dashboardtim.core.DashboardError
import it.cartaz.dashboardtim.core.DataMovement
import it.cartaz.dashboardtim.core.DateRanges
import it.cartaz.dashboardtim.core.PeriodSummary
import it.cartaz.dashboardtim.core.RenewalEvent
import it.cartaz.dashboardtim.core.SimLine
import it.cartaz.dashboardtim.core.SummaryBuilder
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock

/**
 * Local SQLite archive with exact schema parity to the Linux desktop `usage.db`,
 * enabling seamless backup/import between desktop and Android.
 *
 * Concurrency model:
 * - Read queries hold [rwLock].readLock(), allowing concurrent WAL reads without stalling behind writes.
 * - Normal writes hold [rwLock].readLock() + [writeLock] and use [SQLiteDatabase.beginTransactionNonExclusive],
 *   serializing writers while Android's WAL connection pool continues serving concurrent readers.
 * - Only [importFrom] acquires [rwLock].writeLock() to drain all readers and writers before closing
 *   and swapping the underlying [DbHelper].
 */
class UsageStorage(context: Context) : StorageRepository {

    private val appContext = context.applicationContext
    private val rwLock = ReentrantReadWriteLock()
    private val writeLock = ReentrantLock()
    @Volatile
    private var helper: DbHelper = DbHelper(appContext, rebuildOnInit = true)

    private class DbHelper(
        context: Context,
        private val rebuildOnInit: Boolean,
    ) : SQLiteOpenHelper(context, UsageStorageSql.DB_NAME, null, UsageStorageSql.DB_VERSION) {

        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.enableWriteAheadLogging()
            // Crash-safe WAL mode with NORMAL sync (matches desktop storage.rs) + compact 2 MB cache.
            db.rawQuery(UsageStorageSql.PRAGMA_SYNCHRONOUS_NORMAL, null).use { it.moveToFirst() }
            db.rawQuery(UsageStorageSql.PRAGMA_TEMP_STORE_MEMORY, null).use { it.moveToFirst() }
            db.rawQuery(UsageStorageSql.PRAGMA_CACHE_SIZE, null).use { it.moveToFirst() }
            db.rawQuery(UsageStorageSql.PRAGMA_BUSY_TIMEOUT, null).use { it.moveToFirst() }
        }

        override fun onCreate(db: SQLiteDatabase) {
            createSchema(db)
            if (rebuildOnInit) {
                ensureDailyUsageReady(db)
            }
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            createSchema(db)
            if (rebuildOnInit) {
                rebuildDailyUsage(db)
            }
        }

        override fun onOpen(db: SQLiteDatabase) {
            super.onOpen(db)
            if (rebuildOnInit && !db.isReadOnly) {
                ensureDailyUsageReady(db)
            }
        }
    }

    private inline fun <T> withReadDb(block: (SQLiteDatabase) -> T): T {
        val rl = rwLock.readLock()
        rl.lock()
        return try {
            block(helper.readableDatabase)
        } catch (e: DashboardError) {
            throw e
        } catch (e: Exception) {
            throw DashboardError.Storage(e.message ?: "Errore database SQLite.")
        } finally {
            rl.unlock()
        }
    }

    private inline fun <T> withWriteDb(block: (SQLiteDatabase) -> T): T {
        val rl = rwLock.readLock()
        rl.lock()
        try {
            writeLock.lock()
            return try {
                block(helper.writableDatabase)
            } catch (e: DashboardError) {
                throw e
            } catch (e: Exception) {
                throw DashboardError.Storage(e.message ?: "Errore database SQLite.")
            } finally {
                writeLock.unlock()
            }
        } finally {
            rl.unlock()
        }
    }

    private inline fun <T> withExclusiveLock(block: () -> T): T {
        val wl = rwLock.writeLock()
        wl.lock()
        return try {
            block()
        } catch (e: DashboardError) {
            throw e
        } catch (e: Exception) {
            throw DashboardError.Storage(e.message ?: "Errore database SQLite.")
        } finally {
            wl.unlock()
        }
    }

    override fun upsertSimLines(lines: List<SimLine>) = withWriteDb { db ->
        val valid = lines.filter { it.msisdn.isNotEmpty() }
        if (valid.isEmpty()) return@withWriteDb
        val nowIso = LocalDateTime.now().format(ISO_DT_FMT)
        db.beginTransactionNonExclusive()
        try {
            db.compileStatement(UsageStorageSql.UPSERT_SIM_LINE).use { stmt ->
                for (line in valid) {
                    stmt.clearBindings()
                    stmt.bindString(1, line.msisdn)
                    stmt.bindString(2, line.status)
                    stmt.bindString(3, line.lineType)
                    stmt.bindLong(4, if (line.active) 1L else 0L)
                    stmt.bindString(5, nowIso)
                    stmt.execute()
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun listSimLines(): List<SimLine> = withReadDb { db ->
        val result = mutableListOf<SimLine>()
        db.rawQuery(UsageStorageSql.QUERY_LIST_SIM_LINES, null).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(
                    SimLine(
                        msisdn = cursor.getString(0),
                        status = cursor.getString(1),
                        lineType = cursor.getString(2),
                        active = cursor.getLong(3) != 0L,
                    ),
                )
            }
        }
        if (result.isEmpty()) {
            db.rawQuery(UsageStorageSql.QUERY_LIST_SIM_LINES_FALLBACK, null).use { cursor ->
                while (cursor.moveToNext()) {
                    result.add(SimLine(msisdn = cursor.getString(0)))
                }
            }
        }
        result
    }

    override fun upsertMovements(movements: List<DataMovement>) = withWriteDb { db ->
        if (movements.isEmpty()) return@withWriteDb
        val batchSize = UsageStorageSql.MOVEMENT_BATCH_SIZE
        val fullBatches = movements.size / batchSize
        val remainder = movements.size % batchSize
        val dirtyDays = LinkedHashSet<Pair<String, String>>()

        db.beginTransactionNonExclusive()
        try {
            if (fullBatches > 0) {
                db.compileStatement(UsageStorageSql.BATCH_INSERT_MOVEMENTS_50).use { stmt ->
                    for (b in 0 until fullBatches) {
                        val start = b * batchSize
                        stmt.clearBindings()
                        for (k in 0 until batchSize) {
                            bindMovement(stmt, k * 9, movements[start + k])
                        }
                        if (stmt.executeUpdateDelete() > 0) {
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
                db.compileStatement(UsageStorageSql.buildBatchInsertMovementsSql(remainder)).use { stmt ->
                    stmt.clearBindings()
                    for (k in 0 until remainder) {
                        bindMovement(stmt, k * 9, movements[start + k])
                    }
                    if (stmt.executeUpdateDelete() > 0) {
                        for (k in 0 until remainder) {
                            val m = movements[start + k]
                            dirtyDays.add(m.msisdn to m.eventDate)
                        }
                    }
                }
            }
            if (dirtyDays.isNotEmpty()) {
                db.compileStatement(UsageStorageSql.REFRESH_DAILY_USAGE_DAY).use { refreshStmt ->
                    for ((msisdn, eventDate) in dirtyDays) {
                        refreshStmt.clearBindings()
                        refreshStmt.bindString(1, msisdn)
                        refreshStmt.bindString(2, eventDate)
                        refreshStmt.execute()
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun bindMovement(stmt: SQLiteStatement, base: Int, m: DataMovement) {
        stmt.bindString(base + 1, m.msisdn)
        stmt.bindString(base + 2, m.eventDatetime)
        stmt.bindString(base + 3, m.eventDate)
        stmt.bindString(base + 4, m.volumeRaw)
        stmt.bindLong(base + 5, m.volumeBytes)
        stmt.bindString(base + 6, m.description)
        stmt.bindDouble(base + 7, m.amount)
        stmt.bindLong(base + 8, m.occurrenceIndex.toLong())
        stmt.bindString(base + 9, m.sourceProfile)
    }

    override fun upsertRenewals(renewals: List<RenewalEvent>) = withWriteDb { db ->
        if (renewals.isEmpty()) return@withWriteDb
        db.beginTransactionNonExclusive()
        try {
            db.compileStatement(UsageStorageSql.UPSERT_RENEWAL).use { stmt ->
                for (r in renewals) {
                    stmt.clearBindings()
                    stmt.bindString(1, r.msisdn)
                    stmt.bindString(2, r.eventDatetime)
                    stmt.bindString(3, r.eventDate)
                    stmt.bindString(4, r.description)
                    stmt.bindDouble(5, r.amount)
                    stmt.execute()
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun renewals(msisdn: String): List<RenewalEvent> = withReadDb { db ->
        val result = mutableListOf<RenewalEvent>()
        db.rawQuery(UsageStorageSql.QUERY_RENEWALS, arrayOf(msisdn)).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(
                    RenewalEvent(
                        msisdn = cursor.getString(0),
                        eventDatetime = cursor.getString(1),
                        eventDate = cursor.getString(2),
                        description = cursor.getString(3),
                        amount = cursor.getDouble(4),
                    ),
                )
            }
        }
        result
    }

    override fun latestRenewal(msisdn: String): RenewalEvent? = withReadDb { db ->
        db.rawQuery(UsageStorageSql.QUERY_LATEST_RENEWAL, arrayOf(msisdn)).use { cursor ->
            if (cursor.moveToFirst()) {
                RenewalEvent(
                    msisdn = cursor.getString(0),
                    eventDatetime = cursor.getString(1),
                    eventDate = cursor.getString(2),
                    description = cursor.getString(3),
                    amount = cursor.getDouble(4),
                )
            } else {
                null
            }
        }
    }

    override fun setLastSync(msisdn: String, value: String): Unit =
        setMetadata("last_sync_at:$msisdn", value)

    override fun setMetadata(key: String, value: String): Unit = withWriteDb { db ->
        val cv = ContentValues().apply {
            put("key", key)
            put("value", value)
        }
        db.insertWithOnConflict("sync_metadata", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        Unit
    }

    override fun getMetadata(key: String): String = withReadDb { db ->
        db.rawQuery(UsageStorageSql.QUERY_METADATA_BY_KEY, arrayOf(key)).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) ?: "" else ""
        }
    }

    override fun lastSync(msisdn: String): String = withReadDb { db ->
        val scoped = db.rawQuery(
            UsageStorageSql.QUERY_METADATA_BY_KEY,
            arrayOf("last_sync_at:$msisdn"),
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) ?: "" else ""
        }
        if (scoped.isNotEmpty()) return@withReadDb scoped

        val hasAnyScoped = db.rawQuery(UsageStorageSql.QUERY_HAS_ANY_SCOPED_LAST_SYNC, null).use { cursor ->
            cursor.moveToFirst() && cursor.getLong(0) != 0L
        }
        if (hasAnyScoped) return@withReadDb ""

        db.rawQuery(UsageStorageSql.QUERY_LEGACY_LAST_SYNC, null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) ?: "" else ""
        }
    }

    override fun hasMovements(msisdn: String): Boolean = withReadDb { db ->
        db.rawQuery(UsageStorageSql.QUERY_HAS_MOVEMENTS, arrayOf(msisdn)).use { cursor ->
            cursor.moveToFirst() && cursor.getLong(0) != 0L
        }
    }

    override fun countMovements(msisdn: String): Long = withReadDb { db ->
        db.rawQuery(UsageStorageSql.QUERY_COUNT_MOVEMENTS, arrayOf(msisdn)).use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0).coerceAtLeast(0L) else 0L
        }
    }

    override fun dataDateBounds(msisdn: String): Pair<LocalDate?, LocalDate?> = withReadDb { db ->
        db.rawQuery(UsageStorageSql.QUERY_DATA_DATE_BOUNDS, arrayOf(msisdn, msisdn)).use { cursor ->
            if (cursor.moveToFirst()) {
                val minS = if (cursor.isNull(0)) null else cursor.getString(0)
                val maxS = if (cursor.isNull(1)) null else cursor.getString(1)
                (minS?.let(DateRanges::parseIsoDate)) to (maxS?.let(DateRanges::parseIsoDate))
            } else {
                null to null
            }
        }
    }

    override fun latestEventDate(msisdn: String): LocalDate? = withReadDb { db ->
        db.rawQuery(UsageStorageSql.QUERY_LATEST_EVENT_DATE, arrayOf(msisdn)).use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) {
                DateRanges.parseIsoDate(cursor.getString(0))
            } else {
                null
            }
        }
    }

    override fun queryDailyUsageMap(
        msisdn: String,
        startDate: LocalDate,
        endDate: LocalDate,
    ): Map<LocalDate, DailyUsage> = withReadDb { db ->
        if (endDate.isBefore(startDate) || msisdn.isEmpty()) return@withReadDb emptyMap()
        val startIso = DateRanges.formatDateIso(startDate)
        val endIso = DateRanges.formatDateIso(endDate)
        val byDate = LinkedHashMap<LocalDate, DailyUsage>()
        db.rawQuery(
            UsageStorageSql.QUERY_DAILY_USAGE_RANGE,
            arrayOf(msisdn, startIso, endIso),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val dateStr = cursor.getString(0) ?: continue
                val day = DateRanges.parseIsoDate(dateStr) ?: continue
                val totalBytes = if (cursor.isNull(1)) 0L else cursor.getLong(1).coerceAtLeast(0L)
                val blockCount = if (cursor.isNull(2)) 0L else cursor.getLong(2).coerceAtLeast(0L)
                val firstTime = if (cursor.isNull(3)) "" else cursor.getString(3)
                val lastTime = if (cursor.isNull(4)) "" else cursor.getString(4)
                byDate[day] = DailyUsage(
                    day = day,
                    totalBytes = totalBytes,
                    blockCount = blockCount,
                    firstEventTime = firstTime,
                    lastEventTime = lastTime,
                )
            }
        }
        byDate
    }

    override fun buildPeriodSummary(
        msisdn: String,
        startDate: LocalDate,
        endDate: LocalDate,
        limitGb: Double,
        today: LocalDate,
        lastSync: LocalDate?,
    ): PeriodSummary {
        val byDate = queryDailyUsageMap(msisdn, startDate, endDate)
        return SummaryBuilder.buildPeriodSummaryFromMap(
            startDate = startDate,
            endDate = endDate,
            limitGb = limitGb,
            byDate = byDate,
            today = today,
            lastSync = lastSync,
        )
    }

    /**
     * Streams a consistent standalone copy of the SQLite archive (compatible with Linux desktop
     * `usage.db`) directly to [out] in a single pass with a 64 KB buffer (zero temp file).
     * Falls back to `VACUUM INTO` only if freelist pages exceed 10% of `page_count` or WAL
     * truncation could not complete cleanly.
     */
    fun exportToStream(out: OutputStream): Unit = withWriteDb { db ->
        exportLocked(db, out)
    }

    /** Writes a consistent standalone copy of the SQLite archive (compatible with Linux desktop `usage.db`). */
    fun backupTo(destFile: File): Unit = withWriteDb { db ->
        backupToLocked(db, destFile)
    }

    private fun exportLocked(db: SQLiteDatabase, out: OutputStream) {
        val dbFile = appContext.getDatabasePath(UsageStorageSql.DB_NAME)
        val checkpointOk = checkpointTruncate(db)
        val pageCount = queryPragmaLong(db, UsageStorageSql.PRAGMA_PAGE_COUNT)
        val freelistCount = queryPragmaLong(db, UsageStorageSql.PRAGMA_FREELIST_COUNT)

        if (checkpointOk && dbFile.isFile && !UsageStorageSql.shouldVacuumBeforeExport(pageCount, freelistCount)) {
            copyFileToStreamBuffered(dbFile, out)
            out.flush()
            return
        }

        val tmp = File(appContext.cacheDir, "dashboard-tim-export-${System.nanoTime()}.db")
        try {
            try {
                db.execSQL("VACUUM INTO ?", arrayOf(tmp.absolutePath))
                copyFileToStreamBuffered(tmp, out)
            } catch (_: Exception) {
                // Fallback for older SQLite (< 3.27)
                db.rawQuery(UsageStorageSql.PRAGMA_WAL_CHECKPOINT_FULL, null).use { it.moveToFirst() }
                copyFileToStreamBuffered(dbFile, out)
            }
            out.flush()
        } finally {
            tmp.delete()
        }
    }

    private fun backupToLocked(db: SQLiteDatabase, destFile: File) {
        if (destFile.exists()) destFile.delete()
        val dbFile = appContext.getDatabasePath(UsageStorageSql.DB_NAME)
        val checkpointOk = checkpointTruncate(db)
        val pageCount = queryPragmaLong(db, UsageStorageSql.PRAGMA_PAGE_COUNT)
        val freelistCount = queryPragmaLong(db, UsageStorageSql.PRAGMA_FREELIST_COUNT)

        if (checkpointOk && dbFile.isFile && !UsageStorageSql.shouldVacuumBeforeExport(pageCount, freelistCount)) {
            copyFileBuffered(dbFile, destFile)
            return
        }

        try {
            db.execSQL("VACUUM INTO ?", arrayOf(destFile.absolutePath))
        } catch (_: Exception) {
            // Fallback for older SQLite (< 3.27)
            db.rawQuery(UsageStorageSql.PRAGMA_WAL_CHECKPOINT_FULL, null).use { it.moveToFirst() }
            copyFileBuffered(dbFile, destFile)
        }
    }

    /**
     * Imports a desktop or previously exported `usage.db` archive after verifying its schema.
     * Unconditionally rebuilds `daily_usage` so archives edited on desktop are always consistent.
     */
    fun importFrom(sourceFile: File) {
        if (!sourceFile.isFile || sourceFile.length() == 0L) {
            throw DashboardError.Storage("Il file selezionato è vuoto o non valido.")
        }
        // Validate SQLite integrity and required tables in read-only mode before draining active readers.
        val probe = try {
            SQLiteDatabase.openDatabase(
                sourceFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY,
            )
        } catch (e: Exception) {
            throw DashboardError.Storage(e.message ?: "File database SQLite non valido.")
        }
        try {
            val foundTables = mutableSetOf<String>()
            probe.rawQuery(
                "SELECT name FROM sqlite_master WHERE type='table'",
                null,
            ).use { c ->
                while (c.moveToNext()) foundTables.add(c.getString(0))
            }
            if (!foundTables.contains("data_movements")) {
                throw DashboardError.Storage(
                    "Il file non è un archivio Dashboard TIM valido (tabella data_movements assente).",
                )
            }
            val columns = mutableSetOf<String>()
            probe.rawQuery("PRAGMA table_info(data_movements)", null).use { c ->
                val nameIdx = c.getColumnIndexOrThrow("name")
                while (c.moveToNext()) columns.add(c.getString(nameIdx))
            }
            val missing = UsageStorageSql.MOVEMENT_COLUMNS - columns
            if (missing.isNotEmpty()) {
                throw DashboardError.Storage(
                    "Archivio non compatibile: colonne mancanti (${missing.joinToString()}).",
                )
            }
        } catch (e: DashboardError) {
            throw e
        } catch (e: Exception) {
            throw DashboardError.Storage(e.message ?: "Errore verifica archivio SQLite.")
        } finally {
            probe.close()
        }

        // Exclusive lock drains all active readers and writers before closing and swapping `helper`.
        withExclusiveLock {
            // The current archive may hold months MyTIM no longer serves: keep a copy and roll back
            // to it if the imported file cannot be opened.
            val backup = backupToDirLocked(helper.writableDatabase, BACKUP_PREFIX_IMPORT)
            helper.close()
            val dbFile = appContext.getDatabasePath(UsageStorageSql.DB_NAME)
            dbFile.parentFile?.mkdirs()
            try {
                File("${dbFile.absolutePath}-wal").delete()
                File("${dbFile.absolutePath}-shm").delete()
                copyFileBuffered(sourceFile, dbFile)
                helper = DbHelper(appContext, rebuildOnInit = false)
                val newDb = helper.writableDatabase
                // Ensure all schema tables exist and unconditionally rebuild daily_usage from data_movements.
                createSchema(newDb)
                rebuildDailyUsage(newDb)
            } catch (e: Exception) {
                runCatching { helper.close() }
                File("${dbFile.absolutePath}-wal").delete()
                File("${dbFile.absolutePath}-shm").delete()
                copyFileBuffered(backup, dbFile)
                helper = DbHelper(appContext, rebuildOnInit = true)
                throw DashboardError.Storage("Import non riuscito, archivio precedente ripristinato: ${e.message}")
            }
        }
    }

    /**
     * Writes a timestamped copy of the archive into `files/backups` and keeps only the most
     * recent [UsageStorageSql.MAX_BACKUPS] copies with the same [prefix].
     */
    fun backupToDir(prefix: String): File = withWriteDb { db ->
        backupToDirLocked(db, prefix)
    }

    private fun backupToDirLocked(db: SQLiteDatabase, prefix: String): File {
        val dir = File(appContext.filesDir, "backups").apply { mkdirs() }
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
        val file = File(dir, "$prefix-$stamp.db")
        backupToLocked(db, file)
        dir.listFiles { f -> f.name.startsWith("$prefix-") && f.name.endsWith(".db") }
            ?.sortedByDescending { it.name }
            ?.drop(UsageStorageSql.MAX_BACKUPS)
            ?.forEach { it.delete() }
        return file
    }

    override fun clearAllData(): Unit = withWriteDb { db ->
        db.beginTransactionNonExclusive()
        try {
            db.delete("data_movements", null, null)
            db.delete("daily_usage", null, null)
            db.delete("renewals", null, null)
            db.delete("sim_lines", null, null)
            db.delete("sync_metadata", null, null)
            db.execSQL(UsageStorageSql.MARK_DAILY_USAGE_READY)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        // Reclaim freed pages and truncate WAL so clearing a large archive shrinks disk usage immediately.
        db.execSQL("VACUUM")
        db.rawQuery(UsageStorageSql.PRAGMA_WAL_CHECKPOINT_TRUNCATE, null).use { it.moveToFirst() }
        Unit
    }

    companion object {
        const val BACKUP_PREFIX_CLEAR = "usage-cleared"
        const val BACKUP_PREFIX_IMPORT = "usage-before-import"
        private val ISO_DT_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")

        private fun createSchema(db: SQLiteDatabase) {
            for (sql in UsageStorageSql.SCHEMA_STATEMENTS) {
                db.execSQL(sql)
            }
        }

        private fun ensureDailyUsageReady(db: SQLiteDatabase) {
            val ready = db.rawQuery(
                UsageStorageSql.QUERY_METADATA_BY_KEY,
                arrayOf(UsageStorageSql.META_DAILY_USAGE_READY),
            ).use { c ->
                c.moveToFirst() && c.getString(0) == UsageStorageSql.META_DAILY_USAGE_READY_VAL
            }
            if (ready) {
                val hasRollup = runCatching {
                    db.rawQuery(UsageStorageSql.QUERY_HAS_ANY_DAILY_USAGE, null).use { c ->
                        c.moveToFirst() && c.getLong(0) != 0L
                    }
                }.getOrNull()
                if (hasRollup == true) return
                if (hasRollup == false) {
                    val hasMovements = db.rawQuery(UsageStorageSql.QUERY_HAS_ANY_MOVEMENTS, null).use { c ->
                        c.moveToFirst() && c.getLong(0) != 0L
                    }
                    if (!hasMovements) return
                }
            }
            createSchema(db)
            rebuildDailyUsage(db)
        }

        private fun rebuildDailyUsage(db: SQLiteDatabase) {
            db.beginTransactionNonExclusive()
            try {
                db.delete("daily_usage", null, null)
                db.execSQL(UsageStorageSql.REBUILD_DAILY_USAGE)
                db.execSQL(UsageStorageSql.MARK_DAILY_USAGE_READY)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }

        private fun checkpointTruncate(db: SQLiteDatabase): Boolean =
            db.rawQuery(UsageStorageSql.PRAGMA_WAL_CHECKPOINT_TRUNCATE, null).use { c ->
                if (c.moveToFirst()) {
                    UsageStorageSql.isCheckpointComplete(c.getInt(0), c.getInt(1), c.getInt(2))
                } else {
                    false
                }
            }

        private fun queryPragmaLong(db: SQLiteDatabase, sql: String): Long =
            db.rawQuery(sql, null).use { c ->
                if (c.moveToFirst()) c.getLong(0) else 0L
            }

        private fun copyFileToStreamBuffered(src: File, out: OutputStream) {
            val buf = ByteArray(UsageStorageSql.IO_BUFFER_SIZE)
            FileInputStream(src).use { input ->
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    out.write(buf, 0, read)
                }
            }
        }

        private fun copyFileBuffered(src: File, dst: File) {
            FileOutputStream(dst).use { out ->
                copyFileToStreamBuffered(src, out)
            }
        }
    }
}
