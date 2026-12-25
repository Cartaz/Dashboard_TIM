package it.cartaz.dashboardtim.data

/**
 * Pure-Kotlin SQL schema, query definitions, and storage decision helpers shared by
 * [UsageStorage] and JVM SQLite unit tests so production SQL is directly verified.
 */
internal object UsageStorageSql {
    const val DB_NAME = "usage.db"
    const val DB_VERSION = 2
    const val MAX_BACKUPS = 5
    const val MOVEMENT_BATCH_SIZE = 50 // 50 * 9 = 450 params (< SQLite 999 limit on API 26+)
    const val IO_BUFFER_SIZE = 64 * 1024

    const val META_DAILY_USAGE_READY = "daily_usage_ready"
    const val META_DAILY_USAGE_READY_VAL = "1"

    const val PRAGMA_SYNCHRONOUS_NORMAL = "PRAGMA synchronous=NORMAL"
    const val PRAGMA_TEMP_STORE_MEMORY = "PRAGMA temp_store=MEMORY"
    const val PRAGMA_CACHE_SIZE = "PRAGMA cache_size=-2000"
    const val PRAGMA_BUSY_TIMEOUT = "PRAGMA busy_timeout=5000"
    const val PRAGMA_WAL_CHECKPOINT_TRUNCATE = "PRAGMA wal_checkpoint(TRUNCATE)"
    const val PRAGMA_WAL_CHECKPOINT_FULL = "PRAGMA wal_checkpoint(FULL)"
    const val PRAGMA_PAGE_COUNT = "PRAGMA page_count"
    const val PRAGMA_FREELIST_COUNT = "PRAGMA freelist_count"

    val MOVEMENT_COLUMNS: Set<String> = setOf(
        "msisdn",
        "event_datetime",
        "event_date",
        "volume_raw",
        "volume_bytes",
        "description",
        "amount",
        "occurrence_index",
        "source_profile",
    )

    val SCHEMA_STATEMENTS: List<String> = listOf(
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
        """
        CREATE INDEX IF NOT EXISTS idx_movements_msisdn_date
            ON data_movements (msisdn, event_date)
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS daily_usage (
            msisdn TEXT NOT NULL,
            event_date TEXT NOT NULL,
            total_bytes INTEGER NOT NULL,
            block_count INTEGER NOT NULL,
            first_time TEXT NOT NULL,
            last_time TEXT NOT NULL,
            PRIMARY KEY (msisdn, event_date)
        ) WITHOUT ROWID
        """.trimIndent(),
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
        """
        CREATE TABLE IF NOT EXISTS sim_lines (
            msisdn TEXT PRIMARY KEY,
            status TEXT NOT NULL DEFAULT 'ATTIVO',
            line_type TEXT NOT NULL DEFAULT 'PP',
            active INTEGER NOT NULL DEFAULT 1,
            updated_at TEXT NOT NULL
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS sync_metadata (
            key TEXT PRIMARY KEY,
            value TEXT NOT NULL
        )
        """.trimIndent(),
    )

    // INSERT OR REPLACE works on all SQLite versions >= 3.0 (API 26+) and matches full-row upsert semantics.
    const val UPSERT_SIM_LINE =
        "INSERT OR REPLACE INTO sim_lines (msisdn, status, line_type, active, updated_at) VALUES (?, ?, ?, ?, ?)"

    const val UPSERT_RENEWAL =
        "INSERT OR REPLACE INTO renewals (msisdn, event_datetime, event_date, description, amount) VALUES (?, ?, ?, ?, ?)"

    val BATCH_INSERT_MOVEMENTS_50: String = buildBatchInsertMovementsSql(MOVEMENT_BATCH_SIZE)

    /**
     * Builds a multi-row `INSERT OR IGNORE` statement for `data_movements`.
     *
     * `volume_bytes` is a deterministic function of `volume_raw` (which is part of the PK) and
     * neither `amount` nor `source_profile` is read for traffic calculations, so ignoring PK
     * conflicts preserves exact data invariants while eliminating month-rollover WAL write-amp.
     */
    fun buildBatchInsertMovementsSql(rowCount: Int): String {
        require(rowCount in 1..MOVEMENT_BATCH_SIZE) { "Invalid movement batch size: $rowCount" }
        val sb = StringBuilder(160 + rowCount * 20)
        sb.append(
            "INSERT OR IGNORE INTO data_movements (" +
                "msisdn, event_datetime, event_date, volume_raw, " +
                "volume_bytes, description, amount, occurrence_index, source_profile" +
                ") VALUES ",
        )
        for (i in 0 until rowCount) {
            if (i > 0) sb.append(',')
            sb.append("(?,?,?,?,?,?,?,?,?)")
        }
        return sb.toString()
    }

    val REBUILD_DAILY_USAGE: String = """
        INSERT INTO daily_usage (
            msisdn, event_date, total_bytes, block_count, first_time, last_time
        )
        SELECT
            msisdn,
            event_date,
            COALESCE(SUM(volume_bytes), 0),
            COUNT(*),
            COALESCE(MIN(substr(event_datetime, 12, 5)), ''),
            COALESCE(MAX(substr(event_datetime, 12, 5)), '')
        FROM data_movements
        GROUP BY msisdn, event_date
    """.trimIndent()

    val REFRESH_DAILY_USAGE_DAY: String = """
        INSERT OR REPLACE INTO daily_usage (
            msisdn, event_date, total_bytes, block_count, first_time, last_time
        )
        SELECT
            msisdn,
            event_date,
            COALESCE(SUM(volume_bytes), 0),
            COUNT(*),
            COALESCE(MIN(substr(event_datetime, 12, 5)), ''),
            COALESCE(MAX(substr(event_datetime, 12, 5)), '')
        FROM data_movements
        WHERE msisdn = ? AND event_date = ?
        GROUP BY msisdn, event_date
    """.trimIndent()

    const val MARK_DAILY_USAGE_READY =
        "INSERT OR REPLACE INTO sync_metadata (key, value) VALUES ('$META_DAILY_USAGE_READY', '$META_DAILY_USAGE_READY_VAL')"

    const val QUERY_LIST_SIM_LINES =
        "SELECT msisdn, status, line_type, active FROM sim_lines ORDER BY active DESC, msisdn ASC"

    // O(K log N) recursive CTE loose index skip-scan over idx_movements_msisdn_date.
    val QUERY_LIST_SIM_LINES_FALLBACK: String = """
        WITH RECURSIVE m(msisdn) AS (
            SELECT MIN(msisdn) FROM data_movements WHERE msisdn > ''
            UNION ALL
            SELECT (SELECT MIN(d.msisdn) FROM data_movements d WHERE d.msisdn > m.msisdn)
            FROM m WHERE m.msisdn IS NOT NULL
        )
        SELECT msisdn FROM m WHERE msisdn IS NOT NULL ORDER BY msisdn ASC
    """.trimIndent()

    val QUERY_RENEWALS: String = """
        SELECT msisdn, event_datetime, event_date, description, amount
        FROM renewals
        WHERE msisdn = ?
        ORDER BY event_datetime DESC
    """.trimIndent()

    val QUERY_LATEST_RENEWAL: String = """
        SELECT msisdn, event_datetime, event_date, description, amount
        FROM renewals
        WHERE msisdn = ?
        ORDER BY event_datetime DESC
        LIMIT 1
    """.trimIndent()

    const val QUERY_METADATA_BY_KEY = "SELECT value FROM sync_metadata WHERE key = ?"

    // ASCII ':' (58) to ';' (59) range seek uses sync_metadata's PRIMARY KEY B-tree directly.
    const val QUERY_HAS_ANY_SCOPED_LAST_SYNC =
        "SELECT EXISTS(SELECT 1 FROM sync_metadata WHERE key >= 'last_sync_at:' AND key < 'last_sync_at;' LIMIT 1)"

    const val QUERY_LEGACY_LAST_SYNC =
        "SELECT value FROM sync_metadata WHERE key = 'last_sync_at'"

    const val QUERY_HAS_MOVEMENTS =
        "SELECT EXISTS(SELECT 1 FROM data_movements WHERE msisdn = ? LIMIT 1)"

    const val QUERY_HAS_ANY_MOVEMENTS =
        "SELECT EXISTS(SELECT 1 FROM data_movements LIMIT 1)"

    const val QUERY_HAS_ANY_DAILY_USAGE =
        "SELECT EXISTS(SELECT 1 FROM daily_usage LIMIT 1)"

    const val QUERY_COUNT_MOVEMENTS =
        "SELECT COALESCE(SUM(block_count), 0) FROM daily_usage WHERE msisdn = ?"

    // Dual scalar subqueries allow SQLite to perform two O(log N) SeekGE/SeekLE index lookups.
    val QUERY_DATA_DATE_BOUNDS: String = """
        SELECT
            (SELECT event_date FROM data_movements WHERE msisdn = ? ORDER BY event_date ASC LIMIT 1),
            (SELECT event_date FROM data_movements WHERE msisdn = ? ORDER BY event_date DESC LIMIT 1)
    """.trimIndent()

    const val QUERY_LATEST_EVENT_DATE =
        "SELECT event_date FROM data_movements WHERE msisdn = ? ORDER BY event_date DESC LIMIT 1"

    val QUERY_DAILY_USAGE_RANGE: String = """
        SELECT event_date, total_bytes, block_count, first_time, last_time
        FROM daily_usage
        WHERE msisdn = ?
          AND event_date >= ?
          AND event_date <= ?
        ORDER BY event_date ASC
    """.trimIndent()

    fun shouldVacuumBeforeExport(pageCount: Long, freelistCount: Long): Boolean =
        pageCount > 0L && freelistCount * 10L > pageCount

    fun isCheckpointComplete(busy: Int, logFrames: Int, checkpointedFrames: Int): Boolean =
        busy == 0 && (logFrames <= 0 || checkpointedFrames == logFrames)
}
