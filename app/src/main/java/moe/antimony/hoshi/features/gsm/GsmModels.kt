package moe.antimony.hoshi.features.gsm

import kotlinx.serialization.Serializable

@Serializable
data class GsmCapturedBlock(
    val startChar: Int,
    val endChar: Int,
    val text: String,
)

data class GsmRecordResult(
    val recorded: Int = 0,
    val skipped: Int = 0,
)

data class GsmSyncResult(
    val uploaded: Int = 0,
    val importedCount: Int = 0,
    val pendingRemaining: Int = 0,
    val warningCount: Int = 0,
    val warnings: List<String> = emptyList(),
)

data class GsmBookSummary(
    val bookUuid: String,
    val bookFolder: String,
    val bookTitle: String,
    val syncedTitle: String?,
    val rereadCycle: Int,
    val pendingCount: Int,
    val syncedCount: Int,
    val updatedAt: Long,
)

data class GsmStatus(
    val pendingCount: Int = 0,
    val syncedCount: Int = 0,
    val lastSyncedAt: Long? = null,
    val books: List<GsmBookSummary> = emptyList(),
)

data class GsmStartRereadResult(
    val cycle: Int = 1,
    val incremented: Boolean = false,
)

data class GsmCsvRow(
    val uuid: String,
    val givenIdentifier: String,
    val name: String,
    val line: String,
    val time: Double,
)

data class GsmQueuedRow(
    val bookUuid: String,
    val givenIdentifier: String,
    val bookTitle: String,
    val lineText: String,
    val readTimestamp: Double,
)

data class GsmSettings(
    val enabled: Boolean = false,
    val baseUrl: String = "",
    val autoSyncOnClose: Boolean = true,
    val autoSyncOnStartup: Boolean = true,
)
