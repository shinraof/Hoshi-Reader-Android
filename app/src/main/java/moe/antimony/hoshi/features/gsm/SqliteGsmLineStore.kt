package moe.antimony.hoshi.features.gsm

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max

@Singleton
internal class SqliteGsmLineStore @Inject constructor(
    @ApplicationContext context: Context,
) : GsmLineStore {
    private val helper = GsmDatabaseHelper(context)
    private val lock = Any()

    override fun recordLines(
        bookFolder: String,
        bookTitle: String,
        spine: Int,
        activeDwellSecs: Double,
        leaveTs: Double,
        blocks: List<GsmCapturedBlock>,
    ): GsmRecordResult {
        val cleanedBlocks = blocks.mapNotNull { block ->
            val text = GsmProtocol.cleanLineText(block.text)
            if (text.isEmpty() || block.endChar <= block.startChar) {
                null
            } else {
                block.copy(text = text)
            }
        }
        if (cleanedBlocks.isEmpty()) return GsmRecordResult()

        val uuid = GsmProtocol.bookUuid(bookFolder)
        val cleanTitle = GsmProtocol.cleanBookTitle(bookTitle)
        val nowSecs = System.currentTimeMillis() / 1000L

        return synchronized(lock) {
            val db = helper.writableDatabase
            db.beginTransaction()
            try {
                var syncedTitle: String? = null
                var cycle = 1
                var bookExists = false
                db.rawQuery(
                    "SELECT synced_title, reread_cycle FROM gsm_books WHERE book_uuid = ?",
                    arrayOf(uuid),
                ).use { cursor ->
                    if (cursor.moveToFirst()) {
                        bookExists = true
                        syncedTitle = if (cursor.isNull(0)) null else cursor.getString(0)
                        cycle = max(1, cursor.getInt(1))
                    }
                }

                if (bookExists) {
                    db.execSQL(
                        "UPDATE gsm_books SET book_folder = ?, book_title = ?, updated_at = ? WHERE book_uuid = ?",
                        arrayOf<Any>(bookFolder, cleanTitle, nowSecs, uuid),
                    )
                } else {
                    db.insertOrThrow(
                        "gsm_books",
                        null,
                        ContentValues().apply {
                            put("book_uuid", uuid)
                            put("book_folder", bookFolder)
                            put("book_title", cleanTitle)
                            putNull("synced_title")
                            put("reread_cycle", 1)
                            put("updated_at", nowSecs)
                        },
                    )
                }

                val effectiveTitle = syncedTitle ?: cleanTitle

                val prevMaxTs: Double? = db.rawQuery(
                    "SELECT MAX(read_timestamp) FROM gsm_lines WHERE book_uuid = ?",
                    arrayOf(uuid),
                ).use { cursor ->
                    if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getDouble(0) else null
                }

                val timestamps = GsmProtocol.computeBatchTimestamps(
                    blocks = cleanedBlocks,
                    activeDwellSecs = activeDwellSecs,
                    leaveTs = leaveTs,
                    prevMaxTs = prevMaxTs,
                )
                if (timestamps.isEmpty()) {
                    db.setTransactionSuccessful()
                    return@synchronized GsmRecordResult(recorded = 0, skipped = cleanedBlocks.size)
                }

                val existingIds = HashSet<String>()
                val existingSpans = ArrayList<IntRange>()
                db.rawQuery(
                    """
                    SELECT given_identifier, start_char, end_char
                    FROM gsm_lines
                    WHERE book_uuid = ? AND reread_cycle = ? AND spine = ?
                    """.trimIndent(),
                    arrayOf(uuid, cycle.toString(), spine.toString()),
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        existingIds.add(cursor.getString(0))
                        existingSpans.add(cursor.getInt(1)..cursor.getInt(2))
                    }
                }

                var recorded = 0
                var skipped = 0
                val stmt = db.compileStatement(
                    """
                    INSERT INTO gsm_lines (
                        book_uuid, given_identifier, reread_cycle, book_folder, book_title,
                        spine, start_char, end_char, line_text, read_timestamp, created_at, synced_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL)
                    """.trimIndent(),
                )
                try {
                    for ((block, ts) in cleanedBlocks.zip(timestamps)) {
                        val gid = GsmProtocol.givenIdentifier(spine, block.startChar, block.endChar, cycle)
                        if (gid in existingIds ||
                            GsmProtocol.overlapRatio(block.startChar, block.endChar, existingSpans) >=
                            GsmProtocol.OverlapDedupThreshold
                        ) {
                            skipped += 1
                            continue
                        }
                        stmt.clearBindings()
                        stmt.bindString(1, uuid)
                        stmt.bindString(2, gid)
                        stmt.bindLong(3, cycle.toLong())
                        stmt.bindString(4, bookFolder)
                        stmt.bindString(5, effectiveTitle)
                        stmt.bindLong(6, spine.toLong())
                        stmt.bindLong(7, block.startChar.toLong())
                        stmt.bindLong(8, block.endChar.toLong())
                        stmt.bindString(9, block.text)
                        stmt.bindDouble(10, ts)
                        stmt.bindLong(11, nowSecs)
                        stmt.executeInsert()
                        existingIds.add(gid)
                        existingSpans.add(block.startChar..block.endChar)
                        recorded += 1
                    }
                } finally {
                    stmt.close()
                }

                db.setTransactionSuccessful()
                GsmRecordResult(recorded = recorded, skipped = skipped)
            } finally {
                db.endTransaction()
            }
        }
    }

    override fun fetchPendingChunk(limit: Int): List<GsmQueuedRow> = synchronized(lock) {
        val db = helper.readableDatabase
        val out = ArrayList<GsmQueuedRow>()
        db.rawQuery(
            """
            SELECT l.book_uuid, l.given_identifier, COALESCE(b.synced_title, l.book_title), l.line_text, l.read_timestamp
            FROM gsm_lines l
            LEFT JOIN gsm_books b ON b.book_uuid = l.book_uuid
            WHERE l.synced_at IS NULL
            ORDER BY l.read_timestamp ASC
            LIMIT ?
            """.trimIndent(),
            arrayOf(limit.coerceAtLeast(1).toString()),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                out.add(
                    GsmQueuedRow(
                        bookUuid = cursor.getString(0),
                        givenIdentifier = cursor.getString(1),
                        bookTitle = cursor.getString(2),
                        lineText = cursor.getString(3),
                        readTimestamp = cursor.getDouble(4),
                    ),
                )
            }
        }
        out
    }

    override fun markChunkSynced(rows: List<GsmQueuedRow>, syncedAtSecs: Long): Int {
        if (rows.isEmpty()) return 0
        return synchronized(lock) {
            val db = helper.writableDatabase
            db.beginTransaction()
            try {
                var marked = 0
                val syncedTitles = LinkedHashMap<String, String>()
                val lineStmt = db.compileStatement(
                    """
                    UPDATE gsm_lines SET synced_at = ?
                    WHERE book_uuid = ? AND given_identifier = ? AND synced_at IS NULL
                    """.trimIndent(),
                )
                try {
                    for (row in rows) {
                        lineStmt.clearBindings()
                        lineStmt.bindLong(1, syncedAtSecs)
                        lineStmt.bindString(2, row.bookUuid)
                        lineStmt.bindString(3, row.givenIdentifier)
                        marked += lineStmt.executeUpdateDelete()
                        syncedTitles.putIfAbsent(row.bookUuid, row.bookTitle)
                    }
                } finally {
                    lineStmt.close()
                }

                val bookStmt = db.compileStatement(
                    """
                    UPDATE gsm_books
                    SET synced_title = COALESCE(synced_title, ?), updated_at = ?
                    WHERE book_uuid = ?
                    """.trimIndent(),
                )
                try {
                    for ((uuid, title) in syncedTitles) {
                        bookStmt.clearBindings()
                        bookStmt.bindString(1, title)
                        bookStmt.bindLong(2, syncedAtSecs)
                        bookStmt.bindString(3, uuid)
                        bookStmt.executeUpdateDelete()
                    }
                } finally {
                    bookStmt.close()
                }

                db.setTransactionSuccessful()
                marked
            } finally {
                db.endTransaction()
            }
        }
    }

    override fun pendingCount(): Int = synchronized(lock) {
        val db = helper.readableDatabase
        db.rawQuery("SELECT COUNT(*) FROM gsm_lines WHERE synced_at IS NULL", null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0).coerceAtLeast(0) else 0
        }
    }

    override fun status(): GsmStatus = synchronized(lock) {
        val db = helper.readableDatabase
        val pendingCount = db.rawQuery(
            "SELECT COUNT(*) FROM gsm_lines WHERE synced_at IS NULL",
            null,
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0).coerceAtLeast(0) else 0
        }

        val syncedCount = db.rawQuery(
            "SELECT COUNT(*) FROM gsm_lines WHERE synced_at IS NOT NULL",
            null,
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0).coerceAtLeast(0) else 0
        }

        val lastSyncedAt = db.rawQuery(
            "SELECT MAX(synced_at) FROM gsm_lines WHERE synced_at IS NOT NULL",
            null,
        ).use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
        }

        val books = ArrayList<GsmBookSummary>()
        db.rawQuery(
            """
            SELECT b.book_uuid, b.book_folder, b.book_title, b.synced_title, b.reread_cycle, b.updated_at,
                   COALESCE(SUM(CASE WHEN l.book_uuid IS NOT NULL AND l.synced_at IS NULL THEN 1 ELSE 0 END), 0) AS pending,
                   COALESCE(SUM(CASE WHEN l.book_uuid IS NOT NULL AND l.synced_at IS NOT NULL THEN 1 ELSE 0 END), 0) AS synced
            FROM gsm_books b
            LEFT JOIN gsm_lines l ON l.book_uuid = b.book_uuid
            GROUP BY b.book_uuid
            ORDER BY b.updated_at DESC
            """.trimIndent(),
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                books.add(
                    GsmBookSummary(
                        bookUuid = cursor.getString(0),
                        bookFolder = cursor.getString(1),
                        bookTitle = cursor.getString(2),
                        syncedTitle = if (cursor.isNull(3)) null else cursor.getString(3),
                        rereadCycle = cursor.getInt(4),
                        updatedAt = cursor.getLong(5),
                        pendingCount = cursor.getInt(6).coerceAtLeast(0),
                        syncedCount = cursor.getInt(7).coerceAtLeast(0),
                    ),
                )
            }
        }

        GsmStatus(
            pendingCount = pendingCount,
            syncedCount = syncedCount,
            lastSyncedAt = lastSyncedAt,
            books = books,
        )
    }

    override fun startReread(
        bookFolder: String,
        bookTitle: String,
        onlyIfHasLines: Boolean,
    ): GsmStartRereadResult {
        val uuid = GsmProtocol.bookUuid(bookFolder)
        val cleanTitle = GsmProtocol.cleanBookTitle(bookTitle)
        val nowSecs = System.currentTimeMillis() / 1000L

        return synchronized(lock) {
            val db = helper.writableDatabase
            db.beginTransaction()
            try {
                var bookExists = false
                var currentCycle = 1
                db.rawQuery(
                    "SELECT reread_cycle FROM gsm_books WHERE book_uuid = ?",
                    arrayOf(uuid),
                ).use { cursor ->
                    if (cursor.moveToFirst()) {
                        bookExists = true
                        currentCycle = max(1, cursor.getInt(0))
                    }
                }

                val lineCount = db.rawQuery(
                    "SELECT COUNT(*) FROM gsm_lines WHERE book_uuid = ? AND reread_cycle = ?",
                    arrayOf(uuid, currentCycle.toString()),
                ).use { cursor ->
                    if (cursor.moveToFirst()) cursor.getLong(0) else 0L
                }

                if (onlyIfHasLines && lineCount == 0L) {
                    db.setTransactionSuccessful()
                    return@synchronized GsmStartRereadResult(cycle = currentCycle, incremented = false)
                }

                val nextCycle = currentCycle + 1
                if (bookExists) {
                    db.execSQL(
                        """
                        UPDATE gsm_books
                        SET book_folder = ?, book_title = ?, reread_cycle = ?, updated_at = ?
                        WHERE book_uuid = ?
                        """.trimIndent(),
                        arrayOf<Any>(bookFolder, cleanTitle, nextCycle, nowSecs, uuid),
                    )
                } else {
                    db.insertOrThrow(
                        "gsm_books",
                        null,
                        ContentValues().apply {
                            put("book_uuid", uuid)
                            put("book_folder", bookFolder)
                            put("book_title", cleanTitle)
                            putNull("synced_title")
                            put("reread_cycle", nextCycle)
                            put("updated_at", nowSecs)
                        },
                    )
                }

                db.setTransactionSuccessful()
                GsmStartRereadResult(cycle = nextCycle, incremented = true)
            } finally {
                db.endTransaction()
            }
        }
    }

    override fun renameBook(bookFolder: String, newTitle: String): Boolean {
        val uuid = GsmProtocol.bookUuid(bookFolder)
        val cleanTitle = GsmProtocol.cleanBookTitle(newTitle)
        val nowSecs = System.currentTimeMillis() / 1000L

        return synchronized(lock) {
            val db = helper.writableDatabase
            db.beginTransaction()
            try {
                var bookExists = false
                var syncedTitle: String? = null
                db.rawQuery(
                    "SELECT synced_title FROM gsm_books WHERE book_uuid = ?",
                    arrayOf(uuid),
                ).use { cursor ->
                    if (cursor.moveToFirst()) {
                        bookExists = true
                        syncedTitle = if (cursor.isNull(0)) null else cursor.getString(0)
                    }
                }

                if (!bookExists) {
                    db.setTransactionSuccessful()
                    return@synchronized false
                }

                db.execSQL(
                    "UPDATE gsm_books SET book_title = ?, updated_at = ? WHERE book_uuid = ?",
                    arrayOf<Any>(cleanTitle, nowSecs, uuid),
                )

                // Once lines have been uploaded to GSM, keep synced_title on remaining rows so GSM
                // does not split one book into two separate game records.
                if (syncedTitle == null) {
                    db.execSQL(
                        "UPDATE gsm_lines SET book_title = ? WHERE book_uuid = ? AND synced_at IS NULL",
                        arrayOf<Any>(cleanTitle, uuid),
                    )
                }

                db.setTransactionSuccessful()
                true
            } finally {
                db.endTransaction()
            }
        }
    }

    override fun exportRows(onlyUnsynced: Boolean): List<GsmCsvRow> = synchronized(lock) {
        val db = helper.readableDatabase
        val sql = if (onlyUnsynced) {
            """
            SELECT l.book_uuid, l.given_identifier, COALESCE(b.synced_title, l.book_title), l.line_text, l.read_timestamp
            FROM gsm_lines l
            LEFT JOIN gsm_books b ON b.book_uuid = l.book_uuid
            WHERE l.synced_at IS NULL
            ORDER BY l.read_timestamp ASC
            """.trimIndent()
        } else {
            """
            SELECT l.book_uuid, l.given_identifier, COALESCE(b.synced_title, l.book_title), l.line_text, l.read_timestamp
            FROM gsm_lines l
            LEFT JOIN gsm_books b ON b.book_uuid = l.book_uuid
            ORDER BY l.read_timestamp ASC
            """.trimIndent()
        }
        val out = ArrayList<GsmCsvRow>()
        db.rawQuery(sql, null).use { cursor ->
            while (cursor.moveToNext()) {
                out.add(
                    GsmCsvRow(
                        uuid = cursor.getString(0),
                        givenIdentifier = cursor.getString(1),
                        name = cursor.getString(2),
                        line = cursor.getString(3),
                        time = cursor.getDouble(4),
                    ),
                )
            }
        }
        out
    }

    private class GsmDatabaseHelper(
        context: Context,
    ) : SQLiteOpenHelper(context, DB_FILE_NAME, null, DB_VERSION) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.enableWriteAheadLogging()
            db.rawQuery("PRAGMA busy_timeout = 5000", null).use { it.moveToFirst() }
            db.execSQL("PRAGMA synchronous = NORMAL")
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS gsm_books (
                    book_uuid    TEXT PRIMARY KEY,
                    book_folder  TEXT NOT NULL,
                    book_title   TEXT NOT NULL,
                    synced_title TEXT,
                    reread_cycle INTEGER NOT NULL DEFAULT 1,
                    updated_at   INTEGER NOT NULL
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS gsm_lines (
                    book_uuid        TEXT NOT NULL,
                    given_identifier TEXT NOT NULL,
                    reread_cycle     INTEGER NOT NULL DEFAULT 1,
                    book_folder      TEXT NOT NULL,
                    book_title       TEXT NOT NULL,
                    spine            INTEGER NOT NULL,
                    start_char       INTEGER NOT NULL,
                    end_char         INTEGER NOT NULL,
                    line_text        TEXT NOT NULL,
                    read_timestamp   REAL NOT NULL,
                    created_at       INTEGER NOT NULL,
                    synced_at        INTEGER,
                    PRIMARY KEY (book_uuid, given_identifier)
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE INDEX IF NOT EXISTS idx_gsm_lines_unsynced
                    ON gsm_lines(synced_at) WHERE synced_at IS NULL
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE INDEX IF NOT EXISTS idx_gsm_lines_cycle_span
                    ON gsm_lines(book_uuid, reread_cycle, spine, start_char, end_char)
                """.trimIndent(),
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    private companion object {
        const val DB_FILE_NAME = "gsm_lines.sqlite"
        const val DB_VERSION = 1
    }
}
