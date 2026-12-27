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
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.withLock

/**
 * Local SQLite archive with exact schema parity to the Linux desktop `usage.db`,
 * enabling seamless backup/import between desktop and Android.
 */
class UsageStorage(context: Context) : StorageRepository {

    private val appContext = context.applicationContext
    // WAL concurrency: reads & WAL non-exclusive writes share readLock (writers serialize on writeMutex
    // with beginTransactionNonExclusive so SQLite readers never block on background syncs);
    // backup/import/clear acquire exclusive writeLock so helper swaps & API 26-28 checkpoints are atomic.
    private val rwLock = ReentrantReadWriteLock()
    private val writeMutex = Any()
    private var helper: DbHelper = DbHelper(appContext)
    // Seqlock counter: even = stable, odd = WAL commit in flight. Guarantees readers never observe
    // torn multi-query snapshots or poison cachedArchiveMeta across concurrent commits.
    private val dataVersionCounter = AtomicLong(0L)
    @Volatile
    private var cachedArchiveMeta: ArchiveMeta? = null

    fun dataVersion(): Long = dataVersionCounter.get()

    private fun invalidateArchiveMetaExclusiveLocked() {
        cachedArchiveMeta = null
        dataVersionCounter.addAndGet(2L)
    }

    private inline fun runNonExclusiveWriteTx(db: SQLiteDatabase, block: () -> Unit) {
        db.beginTransactionNonExclusive()
        var succeeded = false
        try {
            block()
            db.setTransactionSuccessful()
            succeeded = true
        } finally {
            if (succeeded) {
                dataVersionCounter.incrementAndGet()
                cachedArchiveMeta = null
                try {
                    db.endTransaction()
                } finally {
                    cachedArchiveMeta = null
                    dataVersionCounter.incrementAndGet()
                }
            } else {
                db.endTransaction()
            }
        }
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

    private class DbHelper(
        context: Context,
        private val autoBackfill: Boolean = true,
    ) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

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

        override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            createSchema(db)
        }

        override fun onOpen(db: SQLiteDatabase) {
            super.onOpen(db)
            if (db.isReadOnly) return
            // Ensure additive rollup table exists (keeping DB_VERSION = 1 for 100% v1 backup/restore
            // compatibility), then O(1) self-heal if data_movements is non-empty while rollup is empty.
            createSchema(db)
            if (!autoBackfill) return
            val needsBackfill = db.rawQuery(
                """
                SELECT 1 WHERE EXISTS (SELECT 1 FROM data_movements LIMIT 1)
                           AND NOT EXISTS (SELECT 1 FROM daily_usage_summary LIMIT 1)
                """.trimIndent(),
                null,
            ).use { it.moveToFirst() }
            if (needsBackfill) {
                rebuildDailyUsageSummaryLocked(db)
            }
        }
    }

    private fun writableDb(): SQLiteDatabase = helper.writableDatabase
    private fun readableDb(): SQLiteDatabase = helper.readableDatabase

    private inline fun <T> withReadDb(block: () -> T): T = rwLock.readLock().withLock {
        try {
            block()
        } catch (e: DashboardError) {
            throw e
        } catch (e: Exception) {
            throw DashboardError.Storage(e.message ?: "Errore database SQLite.")
        }
    }

    private inline fun <T> withWriteDb(block: () -> T): T = rwLock.readLock().withLock {
        synchronized(writeMutex) {
            try {
                block()
            } catch (e: DashboardError) {
                throw e
            } catch (e: Exception) {
                throw DashboardError.Storage(e.message ?: "Errore database SQLite.")
            }
        }
    }

    private inline fun <T> withExclusiveDb(block: () -> T): T = rwLock.writeLock().withLock {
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

    override fun upsertSimLines(lines: List<SimLine>) = withWriteDb {
        val valid = lines.filter { it.msisdn.isNotEmpty() }
        if (valid.isEmpty()) return@withWriteDb
        val nowIso = LocalDateTime.now().format(ISO_DT_FMT)
        val db = writableDb()
        runNonExclusiveWriteTx(db) {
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
        }
    }

    fun listSimLines(): List<SimLine> = withReadDb { listSimLinesLocked(readableDb()) }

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
                "SELECT DISTINCT msisdn FROM daily_usage_summary WHERE msisdn != '' ORDER BY msisdn ASC",
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    result.add(SimLine(msisdn = cursor.getString(0)))
                }
            }
        }
        return result
    }

    private data class DayKey(val msisdn: String, val eventDate: String)

    private data class ExistingDayDigest(
        val blockCount: Long,
        val hashA: Long?,
        val hashB: Long?,
    )

    private data class DirtyDayBatch(
        val key: DayKey,
        val rows: ArrayList<DataMovement>,
        val isBrandNew: Boolean,
        val hasDupPks: Boolean,
        val hashA: Long,
        val hashB: Long,
    )

    override fun upsertMovements(movements: List<DataMovement>) = withWriteDb {
        if (movements.isEmpty()) return@withWriteDb
        val grouped = LinkedHashMap<DayKey, ArrayList<DataMovement>>()
        val boundsByMsisdn = LinkedHashMap<String, Array<String>>(2)
        for (m in movements) {
            grouped.getOrPut(DayKey(m.msisdn, m.eventDate)) { ArrayList() }.add(m)
            val b = boundsByMsisdn[m.msisdn]
            if (b == null) {
                boundsByMsisdn[m.msisdn] = arrayOf(m.eventDate, m.eventDate)
            } else {
                if (m.eventDate < b[0]) b[0] = m.eventDate
                if (m.eventDate > b[1]) b[1] = m.eventDate
            }
        }

        val db = writableDb()
        // 1 range query per MSISDN instead of N per-day queries (serialized under writeMutex so
        // no concurrent writer can modify the DB before the non-exclusive transaction below).
        val existingByDay = HashMap<DayKey, ExistingDayDigest>(grouped.size * 2)
        for ((msisdn, bounds) in boundsByMsisdn) {
            readExistingDayDigestsInRangeLocked(db, msisdn, bounds[0], bounds[1], existingByDay)
        }

        val dirtyDays = ArrayList<DirtyDayBatch>(grouped.size)
        val hashPair = LongArray(2)
        var totalDirtyRows = 0
        for ((key, rows) in grouped) {
            val hasDupPks = hasDuplicatePrimaryKeys(rows)
            var sumA = 0L
            var sumB = 0L
            for (m in rows) {
                hashMovementPair(
                    m.msisdn, m.eventDatetime, m.eventDate, m.volumeRaw,
                    m.volumeBytes, m.description, m.amount, m.occurrenceIndex, m.sourceProfile,
                    hashPair,
                )
                sumA += hashPair[0]
                sumB += hashPair[1]
            }
            val existing = existingByDay[key]
            if (!hasDupPks &&
                existing != null &&
                existing.hashA != null &&
                existing.hashB != null &&
                existing.blockCount == rows.size.toLong() &&
                existing.hashA == sumA &&
                existing.hashB == sumB
            ) {
                continue
            }
            dirtyDays.add(
                DirtyDayBatch(
                    key = key,
                    rows = rows,
                    isBrandNew = existing == null,
                    hasDupPks = hasDupPks,
                    hashA = sumA,
                    hashB = sumB,
                ),
            )
            totalDirtyRows += rows.size
        }
        if (dirtyDays.isEmpty()) return@withWriteDb

        runNonExclusiveWriteTx(db) {
            // Fixed batch sizes (50 + 1) avoid thrashing Android's 25-entry prepared statement cache
            // while cutting VDBE executions & JNI execute() crossings up to 50x on bulk syncs.
            val chunkStmt = if (totalDirtyRows >= UPSERT_BATCH_SIZE) {
                db.compileStatement(BATCH_UPSERT_SQL)
            } else {
                null
            }
            val singleStmt = db.compileStatement(SINGLE_UPSERT_SQL)
            try {
                val flatBuf = if (chunkStmt != null) ArrayList<DataMovement>(UPSERT_BATCH_SIZE) else null
                for (day in dirtyDays) {
                    if (chunkStmt != null && flatBuf != null) {
                        for (m in day.rows) {
                            flatBuf.add(m)
                            if (flatBuf.size == UPSERT_BATCH_SIZE) {
                                bindAndExecuteBatch(chunkStmt, flatBuf)
                                flatBuf.clear()
                            }
                        }
                    } else {
                        for (m in day.rows) {
                            bindSingleMovement(singleStmt, m)
                            singleStmt.execute()
                        }
                    }
                }
                if (flatBuf != null) {
                    for (m in flatBuf) {
                        bindSingleMovement(singleStmt, m)
                        singleStmt.execute()
                    }
                }
            } finally {
                chunkStmt?.close()
                singleStmt.close()
            }

            db.compileStatement(
                """
                INSERT OR REPLACE INTO daily_usage_summary (
                    msisdn, event_date, total_bytes, block_count,
                    first_time, last_time, day_hash_a, day_hash_b
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { summaryStmt ->
                for (day in dirtyDays) {
                    if (day.isBrandNew && !day.hasDupPks && day.rows.all { it.eventDatetime.startsWith(day.key.eventDate) }) {
                        var totalBytes = 0L
                        var firstTime: String? = null
                        var lastTime: String? = null
                        for (m in day.rows) {
                            totalBytes += m.volumeBytes
                            val t = extractHhMm(m.eventDatetime)
                            if (firstTime == null || t < firstTime) firstTime = t
                            if (lastTime == null || t > lastTime) lastTime = t
                        }
                        summaryStmt.bindString(1, day.key.msisdn)
                        summaryStmt.bindString(2, day.key.eventDate)
                        summaryStmt.bindLong(3, totalBytes)
                        summaryStmt.bindLong(4, day.rows.size.toLong())
                        summaryStmt.bindString(5, firstTime ?: "")
                        summaryStmt.bindString(6, lastTime ?: "")
                        summaryStmt.bindLong(7, day.hashA)
                        summaryStmt.bindLong(8, day.hashB)
                        summaryStmt.execute()
                    } else {
                        recomputeDaySummaryFromTableLocked(db, summaryStmt, day.key.msisdn, day.key.eventDate, hashPair)
                    }
                }
            }
        }
    }

    private fun bindSingleMovement(stmt: android.database.sqlite.SQLiteStatement, m: DataMovement) {
        stmt.bindString(1, m.msisdn)
        stmt.bindString(2, m.eventDatetime)
        stmt.bindString(3, m.eventDate)
        stmt.bindString(4, m.volumeRaw)
        stmt.bindLong(5, m.volumeBytes)
        stmt.bindString(6, m.description)
        stmt.bindDouble(7, m.amount)
        stmt.bindLong(8, m.occurrenceIndex.toLong())
        stmt.bindString(9, m.sourceProfile)
    }

    private fun bindAndExecuteBatch(stmt: android.database.sqlite.SQLiteStatement, batch: List<DataMovement>) {
        var idx = 1
        for (i in 0 until batch.size) {
            val m = batch[i]
            stmt.bindString(idx++, m.msisdn)
            stmt.bindString(idx++, m.eventDatetime)
            stmt.bindString(idx++, m.eventDate)
            stmt.bindString(idx++, m.volumeRaw)
            stmt.bindLong(idx++, m.volumeBytes)
            stmt.bindString(idx++, m.description)
            stmt.bindDouble(idx++, m.amount)
            stmt.bindLong(idx++, m.occurrenceIndex.toLong())
            stmt.bindString(idx++, m.sourceProfile)
        }
        stmt.execute()
    }

    private fun readExistingDayDigestsInRangeLocked(
        db: SQLiteDatabase,
        msisdn: String,
        minDate: String,
        maxDate: String,
        out: HashMap<DayKey, ExistingDayDigest>,
    ) {
        db.rawQuery(
            """
            SELECT event_date, block_count, day_hash_a, day_hash_b
            FROM daily_usage_summary
            WHERE msisdn = ? AND event_date >= ? AND event_date <= ?
            """.trimIndent(),
            arrayOf(msisdn, minDate, maxDate),
        ).use { c ->
            while (c.moveToNext()) {
                out[DayKey(msisdn, c.getString(0))] = ExistingDayDigest(
                    blockCount = c.getLong(1),
                    hashA = if (c.isNull(2)) null else c.getLong(2),
                    hashB = if (c.isNull(3)) null else c.getLong(3),
                )
            }
        }
    }

    private fun recomputeDaySummaryFromTableLocked(
        db: SQLiteDatabase,
        summaryStmt: android.database.sqlite.SQLiteStatement,
        msisdn: String,
        eventDate: String,
        hashPair: LongArray,
    ) {
        var totalBytes = 0L
        var blockCount = 0L
        var firstTime: String? = null
        var lastTime: String? = null
        var sumA = 0L
        var sumB = 0L
        db.rawQuery(
            """
            SELECT event_datetime, volume_raw, volume_bytes, description, amount, occurrence_index, source_profile
            FROM data_movements
            WHERE msisdn = ? AND event_date = ?
            """.trimIndent(),
            arrayOf(msisdn, eventDate),
        ).use { c ->
            while (c.moveToNext()) {
                val dt = c.getString(0)
                val volRaw = c.getString(1)
                val volBytes = c.getLong(2)
                val desc = c.getString(3)
                val amount = c.getDouble(4)
                val occIdx = c.getInt(5)
                val srcProf = c.getString(6)
                totalBytes += volBytes
                blockCount++
                val t = extractHhMm(dt)
                if (firstTime == null || t < firstTime) firstTime = t
                if (lastTime == null || t > lastTime) lastTime = t
                hashMovementPair(msisdn, dt, eventDate, volRaw, volBytes, desc, amount, occIdx, srcProf, hashPair)
                sumA += hashPair[0]
                sumB += hashPair[1]
            }
        }
        if (blockCount > 0L) {
            summaryStmt.bindString(1, msisdn)
            summaryStmt.bindString(2, eventDate)
            summaryStmt.bindLong(3, totalBytes)
            summaryStmt.bindLong(4, blockCount)
            summaryStmt.bindString(5, firstTime ?: "")
            summaryStmt.bindString(6, lastTime ?: "")
            summaryStmt.bindLong(7, sumA)
            summaryStmt.bindLong(8, sumB)
            summaryStmt.execute()
        }
    }

    override fun upsertRenewals(renewals: List<RenewalEvent>) = withWriteDb {
        if (renewals.isEmpty()) return@withWriteDb
        val db = writableDb()
        runNonExclusiveWriteTx(db) {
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
        }
    }

    override fun renewals(msisdn: String): List<RenewalEvent> = withReadDb {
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

    override fun setMetadata(key: String, value: String): Unit = withWriteDb {
        val db = writableDb()
        val cv = ContentValues().apply {
            put("key", key)
            put("value", value)
        }
        dataVersionCounter.incrementAndGet()
        cachedArchiveMeta = null
        try {
            db.insertWithOnConflict("sync_metadata", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        } finally {
            cachedArchiveMeta = null
            dataVersionCounter.incrementAndGet()
        }
        Unit
    }

    override fun setMetadataBatch(entries: Map<String, String>) = withWriteDb {
        if (entries.isEmpty()) return@withWriteDb
        val db = writableDb()
        runNonExclusiveWriteTx(db) {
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
        }
    }

    override fun getMetadata(key: String): String = withReadDb {
        val db = readableDb()
        db.rawQuery(
            "SELECT value FROM sync_metadata WHERE key = ?",
            arrayOf(key),
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) ?: "" else ""
        }
    }

    override fun lastSync(msisdn: String): String = withReadDb { lastSyncLocked(readableDb(), msisdn) }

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

    override fun countMovements(msisdn: String): Long = withReadDb {
        val db = readableDb()
        db.rawQuery(
            "SELECT COALESCE(SUM(block_count), 0) FROM daily_usage_summary WHERE msisdn = ?",
            arrayOf(msisdn),
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0).coerceAtLeast(0L) else 0L
        }
    }

    override fun hasMovements(msisdn: String): Boolean = withReadDb { hasMovementsLocked(readableDb(), msisdn) }

    private fun hasMovementsLocked(db: SQLiteDatabase, msisdn: String): Boolean =
        db.rawQuery(
            "SELECT 1 FROM daily_usage_summary WHERE msisdn = ? LIMIT 1",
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
            SELECT event_date, total_bytes, block_count, first_time, last_time
            FROM daily_usage_summary
            WHERE msisdn = ?
              AND event_date >= ?
              AND event_date <= ?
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
     * Reads all dashboard state under a shared WAL read lock with seqlock validation so reads run
     * concurrently with background sync writes without ever returning a torn snapshot or poisoning
     * [cachedArchiveMeta]. Falls back to [writeMutex] only if 3 consecutive attempts straddle commits.
     */
    fun readDashboardSnapshot(
        preferredMsisdn: String,
        sessionMsisdn: String,
        startDate: LocalDate,
        endDate: LocalDate,
        limitGb: Double,
        today: LocalDate,
    ): DashboardDbSnapshot = withReadDb {
        repeat(3) {
            val v1 = dataVersionCounter.get()
            if ((v1 and 1L) == 0L) {
                val snap = readDashboardSnapshotOnce(
                    preferredMsisdn, sessionMsisdn, startDate, endDate, limitGb, today, v1,
                )
                if (dataVersionCounter.get() == v1) return@withReadDb snap
            }
            Thread.yield()
        }
        synchronized(writeMutex) {
            readDashboardSnapshotOnce(
                preferredMsisdn, sessionMsisdn, startDate, endDate, limitGb, today, dataVersionCounter.get(),
            )
        }
    }

    private fun readDashboardSnapshotOnce(
        preferredMsisdn: String,
        sessionMsisdn: String,
        startDate: LocalDate,
        endDate: LocalDate,
        limitGb: Double,
        today: LocalDate,
        currentVersion: Long,
    ): DashboardDbSnapshot {
        val db = readableDb()
        val cached = cachedArchiveMeta?.takeIf { it.version == currentVersion }
        val simLines = cached?.simLines ?: listSimLinesLocked(db)
        val msisdn = preferredMsisdn
            .ifEmpty { sessionMsisdn }
            .ifEmpty { simLines.firstOrNull()?.msisdn.orEmpty() }
        if (msisdn.isEmpty()) {
            val emptyMeta = ArchiveMeta(
                version = currentVersion,
                simLines = simLines,
                msisdn = "",
                lastSyncAt = "",
                totalMovementsCount = 0L,
                minDate = null,
                maxDate = null,
                latestRenewal = null,
            )
            if ((currentVersion and 1L) == 0L && dataVersionCounter.get() == currentVersion) {
                cachedArchiveMeta = emptyMeta
            }
            return DashboardDbSnapshot(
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
            // O(days) rollup scan (~365 rows) instead of scanning all raw data_movements rows.
            db.rawQuery(
                """
                SELECT COALESCE(SUM(block_count), 0), MIN(event_date), MAX(event_date)
                FROM daily_usage_summary
                WHERE msisdn = ?
                """.trimIndent(),
                arrayOf(msisdn),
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
            ).also { built ->
                if ((currentVersion and 1L) == 0L && dataVersionCounter.get() == currentVersion) {
                    cachedArchiveMeta = built
                }
            }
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
        return DashboardDbSnapshot(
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
     * Reads all widget cycle data under a shared WAL read lock with seqlock validation using
     * an O(log N) `MAX(event_date)` B-tree seek on `daily_usage_summary`.
     */
    fun readWidgetCycleSnapshot(
        msisdn: String,
        startDate: LocalDate,
        endDate: LocalDate,
        limitGb: Double,
        today: LocalDate,
    ): WidgetDbSnapshot = withReadDb {
        repeat(3) {
            val v1 = dataVersionCounter.get()
            if ((v1 and 1L) == 0L) {
                val snap = readWidgetCycleSnapshotOnce(msisdn, startDate, endDate, limitGb, today)
                if (dataVersionCounter.get() == v1) return@withReadDb snap
            }
            Thread.yield()
        }
        synchronized(writeMutex) {
            readWidgetCycleSnapshotOnce(msisdn, startDate, endDate, limitGb, today)
        }
    }

    private fun readWidgetCycleSnapshotOnce(
        msisdn: String,
        startDate: LocalDate,
        endDate: LocalDate,
        limitGb: Double,
        today: LocalDate,
    ): WidgetDbSnapshot {
        val db = readableDb()
        val lastSyncAt = lastSyncLocked(db, msisdn)
        val maxDateRaw: String? = db.rawQuery(
            "SELECT MAX(event_date) FROM daily_usage_summary WHERE msisdn = ?",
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
        return WidgetDbSnapshot(
            hasData = hasData,
            lastSyncAt = lastSyncAt,
            summary = summary,
        )
    }

    /** Writes a consistent standalone copy of the SQLite archive (compatible with Linux desktop `usage.db`). */
    fun backupTo(destFile: File) = withExclusiveDb {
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
    fun importFrom(sourceFile: File) = withExclusiveDb {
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
            helper = DbHelper(appContext, autoBackfill = false)
            // Ensure all schema tables exist and rebuild daily rollup unconditionally
            // (imported file may be a legacy desktop archive or desktop-edited export).
            val importedDb = helper.writableDatabase
            createSchema(importedDb)
            rebuildDailyUsageSummaryLocked(importedDb)
            invalidateArchiveMetaExclusiveLocked()
        } catch (e: Exception) {
            runCatching { helper.close() }
            File("${dbFile.absolutePath}-wal").delete()
            File("${dbFile.absolutePath}-shm").delete()
            backup.copyTo(dbFile, overwrite = true)
            helper = DbHelper(appContext)
            invalidateArchiveMetaExclusiveLocked()
            throw DashboardError.Storage("Import non riuscito, archivio precedente ripristinato: ${e.message}")
        }
    }

    /**
     * Writes a timestamped copy of the archive into `files/backups` and keeps only the most
     * recent [MAX_BACKUPS] copies with the same [prefix].
     */
    fun backupToDir(prefix: String): File = withExclusiveDb {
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

    fun clearAllData() = withExclusiveDb {
        val db = writableDb()
        db.beginTransaction()
        try {
            db.delete("data_movements", null, null)
            db.delete("daily_usage_summary", null, null)
            db.delete("renewals", null, null)
            db.delete("sim_lines", null, null)
            db.delete("sync_metadata", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        invalidateArchiveMetaExclusiveLocked()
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
        internal const val UPSERT_BATCH_SIZE = 50
        private val ISO_DT_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")

        private const val UPSERT_PREFIX =
            "INSERT INTO data_movements (" +
                "msisdn, event_datetime, event_date, volume_raw, " +
                "volume_bytes, description, amount, occurrence_index, source_profile" +
                ") VALUES "
        private const val UPSERT_SUFFIX =
            " ON CONFLICT(msisdn, event_datetime, volume_raw, description, occurrence_index) " +
                "DO UPDATE SET " +
                "volume_bytes = excluded.volume_bytes, " +
                "amount = excluded.amount, " +
                "source_profile = excluded.source_profile " +
                "WHERE volume_bytes != excluded.volume_bytes " +
                "OR amount != excluded.amount " +
                "OR source_profile != excluded.source_profile"

        private val SINGLE_UPSERT_SQL = "$UPSERT_PREFIX(?,?,?,?,?,?,?,?,?)$UPSERT_SUFFIX"
        private val BATCH_UPSERT_SQL: String = buildString(UPSERT_BATCH_SIZE * 20 + 256) {
            append(UPSERT_PREFIX)
            for (i in 0 until UPSERT_BATCH_SIZE) {
                if (i > 0) append(',')
                append("(?,?,?,?,?,?,?,?,?)")
            }
            append(UPSERT_SUFFIX)
        }

        internal fun extractHhMm(eventDatetime: String): String =
            if (eventDatetime.length <= 11) "" else eventDatetime.substring(11, minOf(16, eventDatetime.length))

        private fun mix64(z0: Long): Long {
            var z = z0
            z = (z xor (z ushr 30)) * -4658895280553007687L
            z = (z xor (z ushr 27)) * -7723592293110705685L
            return z xor (z ushr 31)
        }

        private fun mixStringDual(a0: Long, b0: Long, s: String, out: LongArray) {
            val len = s.length
            var ha = mix64(a0 xor len.toLong())
            var hb = mix64(b0 xor (len.toLong() * -7046029254386353131L))
            for (i in 0 until len) {
                val c = s[i].code.toLong()
                ha = (ha * -7046029288466431989L) xor c
                hb = (hb * -4417276706812531889L) xor (c + i.toLong())
            }
            out[0] = mix64(ha)
            out[1] = mix64(hb)
        }

        /** Single-pass 128-bit SplitMix64 row digest (canonicalizes `-0.0 -> +0.0`, length-delimited). */
        internal fun hashMovementPair(
            msisdn: String,
            eventDatetime: String,
            eventDate: String,
            volumeRaw: String,
            volumeBytes: Long,
            description: String,
            amount: Double,
            occurrenceIndex: Int,
            sourceProfile: String,
            out: LongArray,
        ) {
            val normAmountBits = java.lang.Double.doubleToLongBits(if (amount == 0.0) 0.0 else amount)
            out[0] = 0x243F6A8885A308D3L
            out[1] = -0x4D8B97F3E2A1C567L
            mixStringDual(out[0], out[1], msisdn, out)
            mixStringDual(out[0], out[1], eventDatetime, out)
            mixStringDual(out[0], out[1], eventDate, out)
            mixStringDual(out[0], out[1], volumeRaw, out)
            out[0] = mix64(out[0] xor volumeBytes)
            out[1] = mix64(out[1] + volumeBytes * -7046029254386353131L)
            mixStringDual(out[0], out[1], description, out)
            out[0] = mix64(out[0] xor normAmountBits)
            out[1] = mix64(out[1] + normAmountBits)
            out[0] = mix64(out[0] xor occurrenceIndex.toLong())
            out[1] = mix64(out[1] xor (occurrenceIndex.toLong() * -4417276706812531889L))
            mixStringDual(out[0], out[1], sourceProfile, out)
        }

        internal fun hashMovementA(
            msisdn: String, eventDatetime: String, eventDate: String, volumeRaw: String,
            volumeBytes: Long, description: String, amount: Double, occurrenceIndex: Int, sourceProfile: String,
        ): Long = LongArray(2).also {
            hashMovementPair(msisdn, eventDatetime, eventDate, volumeRaw, volumeBytes, description, amount, occurrenceIndex, sourceProfile, it)
        }[0]

        internal fun hashMovementB(
            msisdn: String, eventDatetime: String, eventDate: String, volumeRaw: String,
            volumeBytes: Long, description: String, amount: Double, occurrenceIndex: Int, sourceProfile: String,
        ): Long = LongArray(2).also {
            hashMovementPair(msisdn, eventDatetime, eventDate, volumeRaw, volumeBytes, description, amount, occurrenceIndex, sourceProfile, it)
        }[1]

        private data class MovementPk(
            val msisdn: String,
            val eventDatetime: String,
            val volumeRaw: String,
            val description: String,
            val occurrenceIndex: Int,
        )

        /**
         * Zero-HashMap fast-path when timestamps arrive monotonically (all TIM `order=1` pages)
         * and same-second runs stay compact (<= 8 entries); promotes to an O(N) HashSet when
         * timestamp direction reverses or a same-second burst exceeds 8 rows.
         */
        internal fun hasDuplicatePrimaryKeys(rows: List<DataMovement>): Boolean {
            val n = rows.size
            if (n <= 1) return false
            var dir = 0
            var sameSecStart = 0
            var prevDt = rows[0].eventDatetime
            for (i in 1 until n) {
                val m = rows[i]
                val cmp = m.eventDatetime.compareTo(prevDt)
                if (cmp == 0) {
                    if (i - sameSecStart >= 8) {
                        return hasDuplicatePrimaryKeysUnordered(rows)
                    }
                    for (j in sameSecStart until i) {
                        val prev = rows[j]
                        if (prev.msisdn == m.msisdn &&
                            prev.volumeRaw == m.volumeRaw &&
                            prev.description == m.description &&
                            prev.occurrenceIndex == m.occurrenceIndex
                        ) {
                            return true
                        }
                    }
                } else {
                    val step = if (cmp > 0) 1 else -1
                    if (dir == 0) {
                        dir = step
                    } else if (dir != step) {
                        return hasDuplicatePrimaryKeysUnordered(rows)
                    }
                    prevDt = m.eventDatetime
                    sameSecStart = i
                }
            }
            return false
        }

        private fun hasDuplicatePrimaryKeysUnordered(rows: List<DataMovement>): Boolean {
            val seen = HashSet<MovementPk>(rows.size * 2)
            for (m in rows) {
                if (!seen.add(MovementPk(m.msisdn, m.eventDatetime, m.volumeRaw, m.description, m.occurrenceIndex))) {
                    return true
                }
            }
            return false
        }

        private fun rebuildDailyUsageSummaryLocked(db: SQLiteDatabase) {
            val ownTx = !db.inTransaction()
            if (ownTx) db.beginTransaction()
            try {
                db.execSQL("DELETE FROM daily_usage_summary")
                db.execSQL(
                    """
                    INSERT INTO daily_usage_summary (
                        msisdn, event_date, total_bytes, block_count,
                        first_time, last_time, day_hash_a, day_hash_b
                    )
                    SELECT
                        msisdn,
                        event_date,
                        SUM(volume_bytes),
                        COUNT(*),
                        COALESCE(MIN(substr(event_datetime, 12, 5)), ''),
                        COALESCE(MAX(substr(event_datetime, 12, 5)), ''),
                        NULL,
                        NULL
                    FROM data_movements
                    GROUP BY msisdn, event_date
                    """.trimIndent(),
                )
                if (ownTx) db.setTransactionSuccessful()
            } finally {
                if (ownTx) db.endTransaction()
            }
        }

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
                CREATE TABLE IF NOT EXISTS daily_usage_summary (
                    msisdn TEXT NOT NULL,
                    event_date TEXT NOT NULL,
                    total_bytes INTEGER NOT NULL,
                    block_count INTEGER NOT NULL,
                    first_time TEXT NOT NULL,
                    last_time TEXT NOT NULL,
                    day_hash_a INTEGER,
                    day_hash_b INTEGER,
                    PRIMARY KEY (msisdn, event_date)
                ) WITHOUT ROWID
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
