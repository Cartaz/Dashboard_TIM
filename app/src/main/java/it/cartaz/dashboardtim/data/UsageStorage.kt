package it.cartaz.dashboardtim.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import it.cartaz.dashboardtim.core.DailyUsage
import it.cartaz.dashboardtim.core.DashboardError
import it.cartaz.dashboardtim.core.DataMovement
import it.cartaz.dashboardtim.core.DateRanges
import it.cartaz.dashboardtim.core.PeriodSummary
import it.cartaz.dashboardtim.core.RenewalEvent
import it.cartaz.dashboardtim.core.SimLine
import it.cartaz.dashboardtim.core.SummaryBuilder
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicLong

/**
 * Local SQLite archive with exact schema parity to the Linux desktop `usage.db`,
 * enabling seamless backup/import between desktop and Android.
 */
class UsageStorage(context: Context) : StorageRepository {

    private val appContext = context.applicationContext
    private val dbLock = Any()
    private var helper: DbHelper = DbHelper(appContext)
    private val dataVersionCounter = AtomicLong(0L)
    private var cachedArchiveMeta: ArchiveMeta? = null

    fun dataVersion(): Long = dataVersionCounter.get()

    private fun invalidateArchiveMetaLocked() {
        cachedArchiveMeta = null
        dataVersionCounter.incrementAndGet()
    }

    private data class ArchiveMeta(
        val version: Long,
        val simLines: List<SimLine>,
        val msisdn: String,
        val lastSyncAt: String,
        val totalMovementsCount: Long,
        val minDate: LocalDate?,
        val maxDate: LocalDate?,
        val latestRenewal: RenewalEvent?,
    )

    private class DbHelper(context: Context) :
        SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.enableWriteAheadLogging()
            // Crash-safe WAL mode with NORMAL sync (matches desktop storage.rs) + compact 2 MB cache.
            db.rawQuery("PRAGMA synchronous=NORMAL", null).use { it.moveToFirst() }
            db.rawQuery("PRAGMA temp_store=MEMORY", null).use { it.moveToFirst() }
            db.rawQuery("PRAGMA cache_size=-2000", null).use { it.moveToFirst() }
        }

        override fun onCreate(db: SQLiteDatabase) {
            createSchema(db)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            createSchema(db)
        }
    }

    private fun writableDb(): SQLiteDatabase = helper.writableDatabase
    private fun readableDb(): SQLiteDatabase = helper.readableDatabase

    private inline fun <T> withDb(block: () -> T): T = synchronized(dbLock) {
        try {
            block()
        } catch (e: DashboardError) {
            throw e
        } catch (e: Exception) {
            throw DashboardError.Storage(e.message ?: "Errore database SQLite.")
        }
    }

    data class DashboardDbSnapshot(
        val msisdn: String,
        val simLines: List<SimLine>,
        val lastSyncAt: String,
        val totalMovementsCount: Long,
        val dataBounds: Pair<LocalDate?, LocalDate?>,
        val latestRenewal: RenewalEvent?,
        val summary: PeriodSummary,
    )

    data class WidgetDbSnapshot(
        val hasData: Boolean,
        val lastSyncAt: String,
        val summary: PeriodSummary,
    )

    override fun upsertSimLines(lines: List<SimLine>) = withDb {
        val valid = lines.filter { it.msisdn.isNotEmpty() }
        if (valid.isEmpty()) return@withDb
        val nowIso = LocalDateTime.now().format(ISO_DT_FMT)
        val db = writableDb()
        db.beginTransaction()
        try {
            db.compileStatement(
                """
                INSERT INTO sim_lines (msisdn, status, line_type, active, updated_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT(msisdn) DO UPDATE SET
                    status = excluded.status,
                    line_type = excluded.line_type,
                    active = excluded.active,
                    updated_at = excluded.updated_at
                WHERE status != excluded.status
                   OR line_type != excluded.line_type
                   OR active != excluded.active
                """.trimIndent(),
            ).use { stmt ->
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
        invalidateArchiveMetaLocked()
    }

    fun listSimLines(): List<SimLine> = withDb { listSimLinesLocked(readableDb()) }

    private fun listSimLinesLocked(db: SQLiteDatabase): List<SimLine> {
        val result = mutableListOf<SimLine>()
        db.rawQuery(
            "SELECT msisdn, status, line_type, active FROM sim_lines ORDER BY active DESC, msisdn ASC",
            null,
        ).use { cursor ->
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
            db.rawQuery(
                "SELECT DISTINCT msisdn FROM data_movements WHERE msisdn != '' ORDER BY msisdn ASC",
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    result.add(SimLine(msisdn = cursor.getString(0)))
                }
            }
        }
        return result
    }

    override fun upsertMovements(movements: List<DataMovement>) = withDb {
        if (movements.isEmpty()) return@withDb
        val db = writableDb()
        db.beginTransaction()
        try {
            db.compileStatement(
                """
                INSERT INTO data_movements (
                    msisdn, event_datetime, event_date, volume_raw,
                    volume_bytes, description, amount, occurrence_index, source_profile
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(msisdn, event_datetime, volume_raw, description, occurrence_index)
                DO UPDATE SET
                    volume_bytes = excluded.volume_bytes,
                    amount = excluded.amount,
                    source_profile = excluded.source_profile
                WHERE volume_bytes != excluded.volume_bytes
                   OR amount != excluded.amount
                   OR source_profile != excluded.source_profile
                """.trimIndent(),
            ).use { stmt ->
                for (m in movements) {
                    stmt.clearBindings()
                    stmt.bindString(1, m.msisdn)
                    stmt.bindString(2, m.eventDatetime)
                    stmt.bindString(3, m.eventDate)
                    stmt.bindString(4, m.volumeRaw)
                    stmt.bindLong(5, m.volumeBytes)
                    stmt.bindString(6, m.description)
                    stmt.bindDouble(7, m.amount)
                    stmt.bindLong(8, m.occurrenceIndex.toLong())
                    stmt.bindString(9, m.sourceProfile)
                    stmt.execute()
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        invalidateArchiveMetaLocked()
    }

    override fun upsertRenewals(renewals: List<RenewalEvent>) = withDb {
        if (renewals.isEmpty()) return@withDb
        val db = writableDb()
        db.beginTransaction()
        try {
            db.compileStatement(
                """
                INSERT INTO renewals (msisdn, event_datetime, event_date, description, amount)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT(msisdn, event_datetime, description)
                DO UPDATE SET amount = excluded.amount
                WHERE amount != excluded.amount
                """.trimIndent(),
            ).use { stmt ->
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
        invalidateArchiveMetaLocked()
    }

    override fun renewals(msisdn: String): List<RenewalEvent> = withDb {
        val db = readableDb()
        val result = mutableListOf<RenewalEvent>()
        db.rawQuery(
            """
            SELECT msisdn, event_datetime, event_date, description, amount
            FROM renewals
            WHERE msisdn = ?
            ORDER BY event_datetime DESC
            """.trimIndent(),
            arrayOf(msisdn),
        ).use { cursor ->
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

    private fun latestRenewalLocked(db: SQLiteDatabase, msisdn: String): RenewalEvent? =
        db.rawQuery(
            """
            SELECT msisdn, event_datetime, event_date, description, amount
            FROM renewals
            WHERE msisdn = ?
            ORDER BY event_datetime DESC
            LIMIT 1
            """.trimIndent(),
            arrayOf(msisdn),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            RenewalEvent(
                msisdn = cursor.getString(0),
                eventDatetime = cursor.getString(1),
                eventDate = cursor.getString(2),
                description = cursor.getString(3),
                amount = cursor.getDouble(4),
            )
        }

    override fun setLastSync(msisdn: String, value: String): Unit =
        setMetadata("last_sync_at:$msisdn", value)

    override fun setMetadata(key: String, value: String): Unit = withDb {
        val db = writableDb()
        val cv = ContentValues().apply {
            put("key", key)
            put("value", value)
        }
        db.insertWithOnConflict("sync_metadata", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        invalidateArchiveMetaLocked()
        Unit
    }

    override fun setMetadataBatch(entries: Map<String, String>) = withDb {
        if (entries.isEmpty()) return@withDb
        val db = writableDb()
        db.beginTransaction()
        try {
            db.compileStatement(
                "INSERT OR REPLACE INTO sync_metadata (key, value) VALUES (?, ?)",
            ).use { stmt ->
                for ((k, v) in entries) {
                    stmt.clearBindings()
                    stmt.bindString(1, k)
                    stmt.bindString(2, v)
                    stmt.execute()
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        invalidateArchiveMetaLocked()
    }

    override fun getMetadata(key: String): String = withDb {
        val db = readableDb()
        db.rawQuery(
            "SELECT value FROM sync_metadata WHERE key = ?",
            arrayOf(key),
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) ?: "" else ""
        }
    }

    override fun lastSync(msisdn: String): String = withDb { lastSyncLocked(readableDb(), msisdn) }

    private fun lastSyncLocked(db: SQLiteDatabase, msisdn: String): String {
        // Direct PK lookup first (99.9% hit); fall back to legacy single-line key only if absent.
        db.rawQuery(
            "SELECT value FROM sync_metadata WHERE key = ?",
            arrayOf("last_sync_at:$msisdn"),
        ).use { cursor ->
            if (cursor.moveToFirst()) return cursor.getString(0) ?: ""
        }
        return db.rawQuery(
            """
            SELECT value FROM sync_metadata
            WHERE key = 'last_sync_at'
              AND NOT EXISTS (SELECT 1 FROM sync_metadata WHERE key LIKE 'last_sync_at:%')
            """.trimIndent(),
            null,
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) ?: "" else ""
        }
    }

    override fun countMovements(msisdn: String): Long = withDb {
        val db = readableDb()
        db.rawQuery(
            "SELECT COUNT(*) FROM data_movements WHERE msisdn = ?",
            arrayOf(msisdn),
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0).coerceAtLeast(0L) else 0L
        }
    }

    override fun hasMovements(msisdn: String): Boolean = withDb { hasMovementsLocked(readableDb(), msisdn) }

    private fun hasMovementsLocked(db: SQLiteDatabase, msisdn: String): Boolean =
        db.rawQuery(
            "SELECT 1 FROM data_movements WHERE msisdn = ? LIMIT 1",
            arrayOf(msisdn),
        ).use { it.moveToFirst() }

    private fun queryDailyUsageMapLocked(
        db: SQLiteDatabase,
        msisdn: String,
        startDate: LocalDate,
        endDate: LocalDate,
    ): Map<LocalDate, DailyUsage> {
        if (endDate.isBefore(startDate) || msisdn.isEmpty()) return emptyMap()
        val startIso = DateRanges.formatDateIso(startDate)
        val endIso = DateRanges.formatDateIso(endDate)
        val byDate = LinkedHashMap<LocalDate, DailyUsage>()
        db.rawQuery(
            """
            SELECT
                event_date,
                SUM(volume_bytes) AS total_bytes,
                COUNT(*) AS block_count,
                MIN(substr(event_datetime, 12, 5)) AS first_time,
                MAX(substr(event_datetime, 12, 5)) AS last_time
            FROM data_movements
            WHERE msisdn = ?
              AND event_date >= ?
              AND event_date <= ?
            GROUP BY event_date
            ORDER BY event_date ASC
            """.trimIndent(),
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
        return byDate
    }

    /**
     * Reads all dashboard state under a single [dbLock] acquisition, using O(log N) scalar B-tree
     * seeks for MIN/MAX bounds, `LIMIT 1` for the latest renewal, and skipping daily aggregation
     * when the line has no movements.
     */
    fun readDashboardSnapshot(
        preferredMsisdn: String,
        sessionMsisdn: String,
        startDate: LocalDate,
        endDate: LocalDate,
        limitGb: Double,
        today: LocalDate,
    ): DashboardDbSnapshot = withDb {
        val db = readableDb()
        val currentVersion = dataVersionCounter.get()
        val cached = cachedArchiveMeta?.takeIf { it.version == currentVersion }
        val simLines = cached?.simLines ?: listSimLinesLocked(db)
        val msisdn = preferredMsisdn
            .ifEmpty { sessionMsisdn }
            .ifEmpty { simLines.firstOrNull()?.msisdn.orEmpty() }
        if (msisdn.isEmpty()) {
            cachedArchiveMeta = ArchiveMeta(
                version = currentVersion,
                simLines = simLines,
                msisdn = "",
                lastSyncAt = "",
                totalMovementsCount = 0L,
                minDate = null,
                maxDate = null,
                latestRenewal = null,
            )
            return@withDb DashboardDbSnapshot(
                msisdn = "",
                simLines = simLines,
                lastSyncAt = "",
                totalMovementsCount = 0L,
                dataBounds = null to null,
                latestRenewal = null,
                summary = SummaryBuilder.buildPeriodSummaryFromMap(
                    startDate, endDate, limitGb, emptyMap(), today, null,
                ),
            )
        }

        val meta = if (cached != null && cached.msisdn == msisdn) {
            cached
        } else {
            val lastSyncAt = lastSyncLocked(db, msisdn)
            var totalCount = 0L
            var minDate: LocalDate? = null
            var maxDate: LocalDate? = null
            // Separate scalar MIN/MAX let SQLite use O(log N) index endpoint seeks instead of scanning all rows.
            db.rawQuery(
                """
                SELECT
                    (SELECT COUNT(*) FROM data_movements WHERE msisdn = ?),
                    (SELECT MIN(event_date) FROM data_movements WHERE msisdn = ?),
                    (SELECT MAX(event_date) FROM data_movements WHERE msisdn = ?)
                """.trimIndent(),
                arrayOf(msisdn, msisdn, msisdn),
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    totalCount = cursor.getLong(0).coerceAtLeast(0L)
                    minDate = if (cursor.isNull(1)) null else DateRanges.parseIsoDate(cursor.getString(1))
                    maxDate = if (cursor.isNull(2)) null else DateRanges.parseIsoDate(cursor.getString(2))
                }
            }
            val latestRenewal = latestRenewalLocked(db, msisdn)
            ArchiveMeta(
                version = currentVersion,
                simLines = simLines,
                msisdn = msisdn,
                lastSyncAt = lastSyncAt,
                totalMovementsCount = totalCount,
                minDate = minDate,
                maxDate = maxDate,
                latestRenewal = latestRenewal,
            ).also { cachedArchiveMeta = it }
        }

        val coveredTo = SummaryBuilder.computeCoveredTo(meta.lastSyncAt, meta.maxDate)
        val byDate = if (meta.totalMovementsCount > 0L) {
            queryDailyUsageMapLocked(db, msisdn, startDate, endDate)
        } else {
            emptyMap()
        }
        val summary = SummaryBuilder.buildPeriodSummaryFromMap(
            startDate = startDate,
            endDate = endDate,
            limitGb = limitGb,
            byDate = byDate,
            today = today,
            lastSync = coveredTo,
        )
        DashboardDbSnapshot(
            msisdn = msisdn,
            simLines = meta.simLines,
            lastSyncAt = meta.lastSyncAt,
            totalMovementsCount = meta.totalMovementsCount,
            dataBounds = meta.minDate to meta.maxDate,
            latestRenewal = meta.latestRenewal,
            summary = summary,
        )
    }

    /**
     * Reads all widget cycle data under a single [dbLock] acquisition using a single O(log N)
     * `MAX(event_date)` B-tree seek (no full-table `COUNT(*)` scan).
     */
    fun readWidgetCycleSnapshot(
        msisdn: String,
        startDate: LocalDate,
        endDate: LocalDate,
        limitGb: Double,
        today: LocalDate,
    ): WidgetDbSnapshot = withDb {
        val db = readableDb()
        val lastSyncAt = lastSyncLocked(db, msisdn)
        val maxDateRaw: String? = db.rawQuery(
            "SELECT MAX(event_date) FROM data_movements WHERE msisdn = ?",
            arrayOf(msisdn),
        ).use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
        }
        val hasData = maxDateRaw != null || hasMovementsLocked(db, msisdn)
        val maxDate = maxDateRaw?.let(DateRanges::parseIsoDate)
        val coveredTo = SummaryBuilder.computeCoveredTo(lastSyncAt, maxDate)
        val byDate = if (maxDateRaw != null) {
            queryDailyUsageMapLocked(db, msisdn, startDate, endDate)
        } else {
            emptyMap()
        }
        val summary = SummaryBuilder.buildPeriodSummaryFromMap(
            startDate = startDate,
            endDate = endDate,
            limitGb = limitGb,
            byDate = byDate,
            today = today,
            lastSync = coveredTo,
        )
        WidgetDbSnapshot(
            hasData = hasData,
            lastSyncAt = lastSyncAt,
            summary = summary,
        )
    }

    /** Writes a consistent standalone copy of the SQLite archive (compatible with Linux desktop `usage.db`). */
    fun backupTo(destFile: File) = withDb {
        if (destFile.exists()) destFile.delete()
        val db = writableDb()
        try {
            db.execSQL("VACUUM INTO ?", arrayOf(destFile.absolutePath))
        } catch (_: Exception) {
            // Fallback for older SQLite (< 3.27)
            db.rawQuery("PRAGMA wal_checkpoint(FULL)", null).use { it.moveToFirst() }
            appContext.getDatabasePath(DB_NAME).copyTo(destFile, overwrite = true)
        }
    }

    /**
     * Imports a desktop or previously exported `usage.db` archive after verifying its schema.
     */
    fun importFrom(sourceFile: File) = withDb {
        if (!sourceFile.isFile || sourceFile.length() == 0L) {
            throw DashboardError.Storage("Il file selezionato è vuoto o non valido.")
        }
        // Validate SQLite integrity and required tables in read-only mode before replacing
        val probe = SQLiteDatabase.openDatabase(
            sourceFile.absolutePath,
            null,
            SQLiteDatabase.OPEN_READONLY,
        )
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
            val missing = MOVEMENT_COLUMNS - columns
            if (missing.isNotEmpty()) {
                throw DashboardError.Storage(
                    "Archivio non compatibile: colonne mancanti (${missing.joinToString()}).",
                )
            }
        } finally {
            probe.close()
        }

        // The current archive may hold months MyTIM no longer serves: keep a copy and roll back
        // to it if the imported file cannot be opened.
        val backup = backupToDir(BACKUP_PREFIX_IMPORT)
        helper.close()
        val dbFile = appContext.getDatabasePath(DB_NAME)
        dbFile.parentFile?.mkdirs()
        try {
            File("${dbFile.absolutePath}-wal").delete()
            File("${dbFile.absolutePath}-shm").delete()
            sourceFile.copyTo(dbFile, overwrite = true)
            helper = DbHelper(appContext)
            // Ensure all 4 schema tables exist even if imported from an older version
            createSchema(helper.writableDatabase)
            invalidateArchiveMetaLocked()
        } catch (e: Exception) {
            runCatching { helper.close() }
            File("${dbFile.absolutePath}-wal").delete()
            File("${dbFile.absolutePath}-shm").delete()
            backup.copyTo(dbFile, overwrite = true)
            helper = DbHelper(appContext)
            invalidateArchiveMetaLocked()
            throw DashboardError.Storage("Import non riuscito, archivio precedente ripristinato: ${e.message}")
        }
    }

    /**
     * Writes a timestamped copy of the archive into `files/backups` and keeps only the most
     * recent [MAX_BACKUPS] copies with the same [prefix].
     */
    fun backupToDir(prefix: String): File = withDb {
        val dir = File(appContext.filesDir, "backups").apply { mkdirs() }
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
        val file = File(dir, "$prefix-$stamp.db")
        backupTo(file)
        dir.listFiles { f -> f.name.startsWith("$prefix-") && f.name.endsWith(".db") }
            ?.sortedByDescending { it.name }
            ?.drop(MAX_BACKUPS)
            ?.forEach { it.delete() }
        file
    }

    fun clearAllData() = withDb {
        val db = writableDb()
        db.beginTransaction()
        try {
            db.delete("data_movements", null, null)
            db.delete("renewals", null, null)
            db.delete("sim_lines", null, null)
            db.delete("sync_metadata", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        invalidateArchiveMetaLocked()
    }

    companion object {
        private const val DB_NAME = "usage.db"
        private const val MAX_BACKUPS = 5
        const val BACKUP_PREFIX_CLEAR = "usage-cleared"
        const val BACKUP_PREFIX_IMPORT = "usage-before-import"
        private val MOVEMENT_COLUMNS = setOf(
            "msisdn", "event_datetime", "event_date", "volume_raw", "volume_bytes",
            "description", "amount", "occurrence_index", "source_profile",
        )
        private const val DB_VERSION = 1
        private val ISO_DT_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")

        private fun createSchema(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS data_movements (
                    msisdn TEXT NOT NULL,
                    event_datetime TEXT NOT NULL,
                    event_date TEXT NOT NULL,
                    volume_raw TEXT NOT NULL,
                    volume_bytes INTEGER NOT NULL,
                    description TEXT NOT NULL,
                    amount REAL NOT NULL DEFAULT 0.0,
                    occurrence_index INTEGER NOT NULL DEFAULT 0,
                    source_profile TEXT NOT NULL DEFAULT 'PROF16',
                    PRIMARY KEY (msisdn, event_datetime, volume_raw, description, occurrence_index)
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE INDEX IF NOT EXISTS idx_movements_msisdn_date
                    ON data_movements (msisdn, event_date)
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS renewals (
                    msisdn TEXT NOT NULL,
                    event_datetime TEXT NOT NULL,
                    event_date TEXT NOT NULL,
                    description TEXT NOT NULL,
                    amount REAL NOT NULL DEFAULT 0.0,
                    PRIMARY KEY (msisdn, event_datetime, description)
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS sim_lines (
                    msisdn TEXT PRIMARY KEY,
                    status TEXT NOT NULL DEFAULT 'ATTIVO',
                    line_type TEXT NOT NULL DEFAULT 'PP',
                    active INTEGER NOT NULL DEFAULT 1,
                    updated_at TEXT NOT NULL
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS sync_metadata (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL
                )
                """.trimIndent(),
            )
        }
    }
}
