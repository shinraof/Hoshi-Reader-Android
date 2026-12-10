package moe.antimony.hoshi.features.gsm

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GsmRepositoryTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun dedupsExactAndOverlappingSpansWhilePreservingRepeatedDialogueText() = runBlocking {
        val store = InMemoryGsmLineStore()
        withRepository(store) { repo, _, _ ->
            val first = repo.recordLines(
                bookFolder = "folder-a",
                bookTitle = "Book A",
                spine = 0,
                activeDwellSecs = 3.0,
                leaveTs = 1700000100.0,
                blocks = listOf(
                    GsmCapturedBlock(10, 20, "「おはよう」"),
                    GsmCapturedBlock(25, 35, "「おはよう」"),
                ),
            )
            assertEquals(GsmRecordResult(recorded = 2, skipped = 0), first)

            // Exact repeat + 80% overlap -> both skipped; non-overlapping same text preserved.
            val second = repo.recordLines(
                bookFolder = "folder-a",
                bookTitle = "Book A",
                spine = 0,
                activeDwellSecs = 3.0,
                leaveTs = 1700000200.0,
                blocks = listOf(
                    GsmCapturedBlock(10, 20, "「おはよう」"),
                    GsmCapturedBlock(12, 22, "う」です。"), // 8 / 10 = 0.8 overlap with 10..20
                    GsmCapturedBlock(40, 50, "「おはよう」"),
                ),
            )
            assertEquals(GsmRecordResult(recorded = 1, skipped = 2), second)
            assertEquals(3, repo.status().pendingCount)
        }
    }

    @Test
    fun renameUpdatesPendingTitleBeforeSyncAndLocksSyncedTitleAfterSync() = runBlocking {
        val store = InMemoryGsmLineStore()
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val baseUrl = "http://127.0.0.1:${server.port}"
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"imported_count":1}"""))

            withRepository(store) { repo, _, _ ->
                repo.recordLines(
                    bookFolder = "folder-a",
                    bookTitle = "Initial Title",
                    spine = 0,
                    activeDwellSecs = 2.0,
                    leaveTs = 1700000100.0,
                    blocks = listOf(GsmCapturedBlock(0, 10, "ライン1")),
                )

                // Pre-sync rename updates pending line name.
                repo.onBookRenamed("folder-a", "Renamed Pre Sync")
                val csvBefore = ByteArrayOutputStream().apply { repo.exportCsv(this) }.toString("UTF-8")
                assertTrue(csvBefore.contains(",Renamed Pre Sync,"))

                val syncResult = repo.syncPending(baseUrl)
                assertEquals(1, syncResult.uploaded)
                assertEquals(1, syncResult.importedCount)
                assertEquals(0, syncResult.pendingRemaining)

                val body = server.takeRequest().body.readUtf8()
                assertTrue(body.contains("Renamed Pre Sync"))

                // Post-sync rename updates book summary display title, but new lines lock syncedTitle.
                repo.onBookRenamed("folder-a", "Renamed Post Sync")
                repo.recordLines(
                    bookFolder = "folder-a",
                    bookTitle = "Renamed Post Sync",
                    spine = 0,
                    activeDwellSecs = 2.0,
                    leaveTs = 1700000200.0,
                    blocks = listOf(GsmCapturedBlock(12, 22, "ライン2")),
                )

                val book = repo.status().books.single()
                assertEquals("Renamed Post Sync", book.bookTitle)
                assertEquals("Renamed Pre Sync", book.syncedTitle)

                val unsyncedCsv = ByteArrayOutputStream().apply {
                    repo.exportCsv(this, onlyUnsynced = true)
                }.toString("UTF-8")
                assertTrue(unsyncedCsv.contains(",Renamed Pre Sync,ライン2,"))
            }
        }
    }

    @Test
    fun rereadAndMarkUnreadIncrementCycleAndProduceRereadIdentifiers() = runBlocking {
        val store = InMemoryGsmLineStore()
        withRepository(store) { repo, settingsRepo, _ ->
            settingsRepo.update { it.copy(enabled = true) }

            // No lines yet -> markUnread should NOT increment past cycle 1.
            repo.onBookMarkedUnread("folder-a", "Book A")
            assertEquals(0, repo.status().books.size)

            repo.recordLines(
                bookFolder = "folder-a",
                bookTitle = "Book A",
                spine = 1,
                activeDwellSecs = 2.0,
                leaveTs = 1700000100.0,
                blocks = listOf(GsmCapturedBlock(0, 8, "first read")),
            )

            // Mark unread starts cycle 2 (:r2).
            repo.onBookMarkedUnread("folder-a", "Book A")
            val recorded2 = repo.recordLines(
                bookFolder = "folder-a",
                bookTitle = "Book A",
                spine = 1,
                activeDwellSecs = 2.0,
                leaveTs = 1700000200.0,
                blocks = listOf(GsmCapturedBlock(0, 8, "first read")),
            )
            assertEquals(1, recorded2.recorded)

            val csv = ByteArrayOutputStream().apply { repo.exportCsv(this) }.toString("UTF-8")
            assertTrue(csv.contains(",1:0-8,Book A,first read,"))
            assertTrue(csv.contains(",1:0-8:r2,Book A,first read,"))

            // Manual startReread moves to cycle 3 even before reading new lines.
            val manual = repo.startReread("folder-a", "Book A", onlyIfHasLines = false)
            assertEquals(GsmStartRereadResult(cycle = 3, incremented = true), manual)
        }
    }

    @Test
    fun syncHandlesHttp500RetryHttp400NoRetryAndMalformedJson() = runBlocking {
        val store = InMemoryGsmLineStore()
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val baseUrl = "http://127.0.0.1:${server.port}"

            withRepository(store) { repo, _, scheduler ->
                repo.recordLines(
                    bookFolder = "folder-a",
                    bookTitle = "Book A",
                    spine = 0,
                    activeDwellSecs = 2.0,
                    leaveTs = 1700000100.0,
                    blocks = listOf(GsmCapturedBlock(0, 8, "line one")),
                )

                // Silent sync on HTTP 500 preserves pending lines and schedules WorkManager retry.
                server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":"server error"}"""))
                repo.syncPendingSilently(baseUrl, scheduleRetryOnFailure = true)
                assertEquals("/api/import-exstatic", server.takeRequest().path)
                assertEquals(1, scheduler.retryCount)
                assertEquals(1, repo.status().pendingCount)

                // Manual sync on HTTP 400 with non-JSON body throws GsmHttpException, silent sync does NOT retry.
                server.enqueue(MockResponse().setResponseCode(400).setBody("bad request"))
                try {
                    repo.syncPending(baseUrl)
                    fail("Expected GsmHttpException")
                } catch (e: GsmHttpException) {
                    assertEquals(400, e.statusCode)
                    assertTrue(e.message.contains("bad request"))
                }
                assertEquals("/api/import-exstatic", server.takeRequest().path)

                server.enqueue(MockResponse().setResponseCode(400).setBody("bad request"))
                repo.syncPendingSilently(baseUrl, scheduleRetryOnFailure = true)
                assertEquals("/api/import-exstatic", server.takeRequest().path)
                assertEquals(1, scheduler.retryCount) // unchanged
                assertEquals(1, repo.status().pendingCount)

                // Malformed/unexpected JSON types on HTTP 200 fall back safely without throwing.
                server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .setBody("""{"imported_count":{"bad":1},"warning_count":"bad","warnings":[{"obj":1},"ok warn"]}"""),
                )
                val recovered = repo.syncPending(baseUrl)
                assertEquals("/api/import-exstatic", server.takeRequest().path)
                assertEquals(1, recovered.uploaded)
                assertEquals(1, recovered.importedCount) // fallbackCount
                assertEquals(0, recovered.warningCount)
                assertEquals(listOf("ok warn"), recovered.warnings)
                assertEquals(0, recovered.pendingRemaining)

                // ping checks GET /get_status
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"ok"}"""))
                repo.ping(baseUrl)
                assertEquals("/get_status", server.takeRequest().path)
            }
        }
    }

    @Test
    fun pingRejectsNon2xxResponses() = runBlocking {
        val store = InMemoryGsmLineStore()
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val baseUrl = "http://127.0.0.1:${server.port}"
            server.enqueue(MockResponse().setResponseCode(503))

            withRepository(store) { repo, _, _ ->
                try {
                    repo.ping(baseUrl)
                    fail("Expected GsmHttpException")
                } catch (e: GsmHttpException) {
                    assertEquals(503, e.statusCode)
                }
            }
        }
    }

    private suspend fun withRepository(
        store: GsmLineStore,
        block: suspend (GsmRepository, GsmSettingsRepository, RecordingGsmSyncScheduler) -> Unit,
    ) {
        val dsScope = CoroutineScope(Dispatchers.IO + Job())
        val appScope = CoroutineScope(Dispatchers.IO + Job())
        try {
            val file = tempFolder.newFile("gsm-settings-${System.nanoTime()}.preferences_pb")
            val dataStore = PreferenceDataStoreFactory.create(scope = dsScope) { file }
            val settingsRepo = GsmSettingsRepository(dataStore)
            val scheduler = RecordingGsmSyncScheduler()
            val repo = GsmRepository(
                store = store,
                settingsRepository = settingsRepo,
                httpClient = OkHttpGsmHttpClient(),
                syncScheduler = scheduler,
                ioDispatcher = Dispatchers.IO,
                applicationScope = appScope,
            )
            block(repo, settingsRepo, scheduler)
        } finally {
            appScope.cancel()
            dsScope.cancel()
        }
    }
}

private class RecordingGsmSyncScheduler : GsmSyncScheduler {
    var retryCount = 0
    override fun enqueueRetry() {
        retryCount += 1
    }
}

private class InMemoryGsmLineStore : GsmLineStore {
    private data class BookRecord(
        val bookUuid: String,
        var bookFolder: String,
        var bookTitle: String,
        var syncedTitle: String? = null,
        var rereadCycle: Int = 1,
        var updatedAt: Long = 0L,
    )

    private data class LineRecord(
        val bookUuid: String,
        val givenIdentifier: String,
        val rereadCycle: Int,
        val bookFolder: String,
        var bookTitle: String,
        val spine: Int,
        val startChar: Int,
        val endChar: Int,
        val lineText: String,
        val readTimestamp: Double,
        var syncedAt: Long? = null,
    )

    private val books = LinkedHashMap<String, BookRecord>()
    private val lines = ArrayList<LineRecord>()
    private var nowSecs = 1_700_000_000L

    override fun recordLines(
        bookFolder: String,
        bookTitle: String,
        spine: Int,
        activeDwellSecs: Double,
        leaveTs: Double,
        blocks: List<GsmCapturedBlock>,
    ): GsmRecordResult {
        val cleaned = blocks.mapNotNull { b ->
            val t = GsmProtocol.cleanLineText(b.text)
            if (t.isEmpty() || b.endChar <= b.startChar) null else b.copy(text = t)
        }
        if (cleaned.isEmpty()) return GsmRecordResult()

        val uuid = GsmProtocol.bookUuid(bookFolder)
        val cleanTitle = GsmProtocol.cleanBookTitle(bookTitle)
        nowSecs += 1
        val book = books.getOrPut(uuid) {
            BookRecord(uuid, bookFolder, cleanTitle, null, 1, nowSecs)
        }
        book.bookFolder = bookFolder
        book.bookTitle = cleanTitle
        book.updatedAt = nowSecs
        val effectiveTitle = book.syncedTitle ?: cleanTitle

        val prevMaxTs = lines.filter { it.bookUuid == uuid }.maxOfOrNull { it.readTimestamp }
        val timestamps = GsmProtocol.computeBatchTimestamps(cleaned, activeDwellSecs, leaveTs, prevMaxTs)
        if (timestamps.isEmpty()) return GsmRecordResult(recorded = 0, skipped = cleaned.size)

        val existingIds = lines
            .filter { it.bookUuid == uuid && it.rereadCycle == book.rereadCycle && it.spine == spine }
            .mapTo(HashSet()) { it.givenIdentifier }
        val existingSpans = lines
            .filter { it.bookUuid == uuid && it.rereadCycle == book.rereadCycle && it.spine == spine }
            .mapTo(ArrayList()) { it.startChar..it.endChar }

        var recorded = 0
        var skipped = 0
        for ((block, ts) in cleaned.zip(timestamps)) {
            val gid = GsmProtocol.givenIdentifier(spine, block.startChar, block.endChar, book.rereadCycle)
            if (gid in existingIds ||
                GsmProtocol.overlapRatio(block.startChar, block.endChar, existingSpans) >= GsmProtocol.OverlapDedupThreshold
            ) {
                skipped += 1
                continue
            }
            lines.add(
                LineRecord(
                    bookUuid = uuid,
                    givenIdentifier = gid,
                    rereadCycle = book.rereadCycle,
                    bookFolder = bookFolder,
                    bookTitle = effectiveTitle,
                    spine = spine,
                    startChar = block.startChar,
                    endChar = block.endChar,
                    lineText = block.text,
                    readTimestamp = ts,
                ),
            )
            existingIds.add(gid)
            existingSpans.add(block.startChar..block.endChar)
            recorded += 1
        }
        return GsmRecordResult(recorded = recorded, skipped = skipped)
    }

    override fun fetchPendingChunk(limit: Int): List<GsmQueuedRow> =
        lines
            .filter { it.syncedAt == null }
            .sortedBy { it.readTimestamp }
            .take(limit)
            .map { l ->
                val book = books[l.bookUuid]
                GsmQueuedRow(
                    bookUuid = l.bookUuid,
                    givenIdentifier = l.givenIdentifier,
                    bookTitle = book?.syncedTitle ?: l.bookTitle,
                    lineText = l.lineText,
                    readTimestamp = l.readTimestamp,
                )
            }

    override fun markChunkSynced(rows: List<GsmQueuedRow>, syncedAtSecs: Long): Int {
        var marked = 0
        for (row in rows) {
            val line = lines.firstOrNull {
                it.bookUuid == row.bookUuid && it.givenIdentifier == row.givenIdentifier && it.syncedAt == null
            } ?: continue
            line.syncedAt = syncedAtSecs
            marked += 1
            val book = books[row.bookUuid]
            if (book != null && book.syncedTitle == null) {
                book.syncedTitle = row.bookTitle
                book.updatedAt = syncedAtSecs
            }
        }
        return marked
    }

    override fun pendingCount(): Int = lines.count { it.syncedAt == null }

    override fun status(): GsmStatus = GsmStatus(
        pendingCount = lines.count { it.syncedAt == null },
        syncedCount = lines.count { it.syncedAt != null },
        lastSyncedAt = lines.mapNotNull { it.syncedAt }.maxOrNull(),
        books = books.values.sortedByDescending { it.updatedAt }.map { b ->
            GsmBookSummary(
                bookUuid = b.bookUuid,
                bookFolder = b.bookFolder,
                bookTitle = b.bookTitle,
                syncedTitle = b.syncedTitle,
                rereadCycle = b.rereadCycle,
                pendingCount = lines.count { it.bookUuid == b.bookUuid && it.syncedAt == null },
                syncedCount = lines.count { it.bookUuid == b.bookUuid && it.syncedAt != null },
                updatedAt = b.updatedAt,
            )
        },
    )

    override fun startReread(bookFolder: String, bookTitle: String, onlyIfHasLines: Boolean): GsmStartRereadResult {
        val uuid = GsmProtocol.bookUuid(bookFolder)
        val cleanTitle = GsmProtocol.cleanBookTitle(bookTitle)
        val existing = books[uuid]
        val cycle = existing?.rereadCycle ?: 1
        val lineCount = lines.count { it.bookUuid == uuid && it.rereadCycle == cycle }
        if (onlyIfHasLines && lineCount == 0) {
            return GsmStartRereadResult(cycle = cycle, incremented = false)
        }
        val next = cycle + 1
        nowSecs += 1
        if (existing != null) {
            existing.bookFolder = bookFolder
            existing.bookTitle = cleanTitle
            existing.rereadCycle = next
            existing.updatedAt = nowSecs
        } else {
            books[uuid] = BookRecord(uuid, bookFolder, cleanTitle, null, next, nowSecs)
        }
        return GsmStartRereadResult(cycle = next, incremented = true)
    }

    override fun renameBook(bookFolder: String, newTitle: String): Boolean {
        val uuid = GsmProtocol.bookUuid(bookFolder)
        val book = books[uuid] ?: return false
        val clean = GsmProtocol.cleanBookTitle(newTitle)
        nowSecs += 1
        book.bookTitle = clean
        book.updatedAt = nowSecs
        if (book.syncedTitle == null) {
            lines.filter { it.bookUuid == uuid && it.syncedAt == null }.forEach { it.bookTitle = clean }
        }
        return true
    }

    override fun exportRows(onlyUnsynced: Boolean): List<GsmCsvRow> =
        lines
            .filter { !onlyUnsynced || it.syncedAt == null }
            .sortedBy { it.readTimestamp }
            .map { l ->
                val book = books[l.bookUuid]
                GsmCsvRow(
                    uuid = l.bookUuid,
                    givenIdentifier = l.givenIdentifier,
                    name = book?.syncedTitle ?: l.bookTitle,
                    line = l.lineText,
                    time = l.readTimestamp,
                )
            }
}
