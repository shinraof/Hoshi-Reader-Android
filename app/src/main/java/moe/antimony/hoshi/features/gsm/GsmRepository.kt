package moe.antimony.hoshi.features.gsm

import java.io.IOException
import java.io.OutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.R
import moe.antimony.hoshi.di.ApplicationScope
import moe.antimony.hoshi.di.IoDispatcher
import moe.antimony.hoshi.ui.ErrorDiagnosticEvents
import moe.antimony.hoshi.ui.UiText

@Singleton
internal class GsmRepository @Inject constructor(
    private val store: GsmLineStore,
    private val settingsRepository: GsmSettingsRepository,
    private val httpClient: GsmHttpClient,
    private val syncScheduler: GsmSyncScheduler,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    @param:ApplicationScope private val applicationScope: CoroutineScope,
) : GsmBookEvents {
    private val recordMutex = Mutex()
    private val syncMutex = Mutex()
    private val _changes = MutableStateFlow(0)
    val changes: StateFlow<Int> = _changes.asStateFlow()

    suspend fun recordLines(
        bookFolder: String,
        bookTitle: String,
        spine: Int,
        activeDwellSecs: Double,
        leaveTs: Double,
        blocks: List<GsmCapturedBlock>,
    ): GsmRecordResult = recordMutex.withLock {
        val result = withContext(ioDispatcher) {
            store.recordLines(
                bookFolder = bookFolder,
                bookTitle = bookTitle,
                spine = spine,
                activeDwellSecs = activeDwellSecs,
                leaveTs = leaveTs,
                blocks = blocks,
            )
        }
        if (result.recorded > 0) {
            _changes.update { it + 1 }
        }
        result
    }

    suspend fun syncPending(explicitBaseUrl: String? = null): GsmSyncResult {
        val targetUrl = explicitBaseUrl ?: settingsRepository.settings.first().baseUrl
        val validatedUrl = GsmUrlValidator.requireValidBaseUrl(targetUrl)

        return syncMutex.withLock {
            // Drain any in-flight page turn write before reading pending lines.
            recordMutex.withLock {}

            var totalUploaded = 0
            var totalImported = 0
            var totalWarnings = 0
            val collectedWarnings = ArrayList<String>()

            withContext(ioDispatcher) {
                while (true) {
                    val chunk = store.fetchPendingChunk(GsmProtocol.SyncChunkSize)
                    if (chunk.isEmpty()) break

                    val csvRows = chunk.map { row ->
                        GsmCsvRow(
                            uuid = row.bookUuid,
                            givenIdentifier = row.givenIdentifier,
                            name = row.bookTitle,
                            line = row.lineText,
                            time = row.readTimestamp,
                        )
                    }
                    val csvBytes = GsmProtocol.formatExstaticCsv(csvRows).toByteArray(Charsets.UTF_8)
                    val nowSecs = System.currentTimeMillis() / 1000L
                    val filename = "hoshi-reader-$nowSecs.csv"

                    val response = httpClient.importExstatic(
                        baseUrl = validatedUrl,
                        filename = filename,
                        csvBytes = csvBytes,
                        fallbackCount = chunk.size,
                    )

                    val marked = store.markChunkSynced(chunk, nowSecs)
                    totalUploaded += chunk.size
                    totalImported += response.importedCount
                    totalWarnings += response.warningCount
                    for (warning in response.warnings) {
                        if (collectedWarnings.size >= 10) break
                        collectedWarnings.add(warning)
                    }

                    if (marked == 0 || chunk.size < GsmProtocol.SyncChunkSize) {
                        break
                    }
                }
            }

            val pendingRemaining = withContext(ioDispatcher) { store.pendingCount() }
            if (totalUploaded > 0) {
                _changes.update { it + 1 }
            }

            GsmSyncResult(
                uploaded = totalUploaded,
                importedCount = totalImported,
                pendingRemaining = pendingRemaining,
                warningCount = totalWarnings,
                warnings = collectedWarnings,
            )
        }
    }

    fun syncPendingOnStartupIfConfigured() {
        applicationScope.launch(ioDispatcher) {
            val settings = runCatching { settingsRepository.settings.first() }.getOrNull() ?: return@launch
            if (!settings.enabled || !settings.autoSyncOnStartup) return@launch
            syncPendingSilently(settings.baseUrl, scheduleRetryOnFailure = true)
        }
    }

    fun syncPendingOnCloseIfConfigured() {
        applicationScope.launch(ioDispatcher) {
            val settings = runCatching { settingsRepository.settings.first() }.getOrNull() ?: return@launch
            if (!settings.enabled || !settings.autoSyncOnClose) return@launch
            syncPendingSilently(settings.baseUrl, scheduleRetryOnFailure = true)
        }
    }

    internal suspend fun syncPendingSilently(
        baseUrl: String,
        scheduleRetryOnFailure: Boolean = true,
    ) {
        if (GsmUrlValidator.validate(baseUrl) !is GsmUrlValidationResult.Valid) return
        val hasPending = withContext(ioDispatcher) { store.pendingCount() > 0 }
        if (!hasPending) return
        try {
            syncPending(baseUrl)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: IOException) {
            // Automatic offline sync suppression stays quiet per error contract and queues WorkManager retry.
            if (scheduleRetryOnFailure && (error !is GsmHttpException || error.statusCode >= 500)) {
                syncScheduler.enqueueRetry()
            }
        } catch (error: Exception) {
            ErrorDiagnosticEvents.buffer.record(UiText.Resource(R.string.gsm_sync_failed), error)
        }
    }

    suspend fun ping(rawUrl: String) {
        val validated = GsmUrlValidator.requireValidBaseUrl(rawUrl)
        withContext(ioDispatcher) {
            httpClient.ping(validated)
        }
    }

    suspend fun exportCsv(outputStream: OutputStream, onlyUnsynced: Boolean = false): Int =
        withContext(ioDispatcher) {
            val rows = store.exportRows(onlyUnsynced)
            val bytes = GsmProtocol.formatExstaticCsv(rows).toByteArray(Charsets.UTF_8)
            outputStream.use { stream ->
                stream.write(bytes)
                stream.flush()
            }
            rows.size
        }

    suspend fun status(): GsmStatus = withContext(ioDispatcher) {
        store.status()
    }

    suspend fun startReread(
        bookFolder: String,
        bookTitle: String,
        onlyIfHasLines: Boolean = true,
    ): GsmStartRereadResult {
        val result = withContext(ioDispatcher) {
            store.startReread(bookFolder, bookTitle, onlyIfHasLines)
        }
        if (result.incremented) {
            _changes.update { it + 1 }
        }
        return result
    }

    override suspend fun onBookRenamed(bookFolder: String, newTitle: String) {
        val changed = withContext(ioDispatcher) {
            store.renameBook(bookFolder, newTitle)
        }
        if (changed) {
            _changes.update { it + 1 }
        }
    }

    override suspend fun onBookMarkedUnread(bookFolder: String, bookTitle: String) {
        val enabled = settingsRepository.settings.first().enabled
        if (!enabled) return
        startReread(bookFolder = bookFolder, bookTitle = bookTitle, onlyIfHasLines = true)
    }
}
