package moe.antimony.hoshi.features.gsm

internal interface GsmLineStore {
    fun recordLines(
        bookFolder: String,
        bookTitle: String,
        spine: Int,
        activeDwellSecs: Double,
        leaveTs: Double,
        blocks: List<GsmCapturedBlock>,
    ): GsmRecordResult

    fun fetchPendingChunk(limit: Int): List<GsmQueuedRow>

    fun markChunkSynced(rows: List<GsmQueuedRow>, syncedAtSecs: Long): Int

    fun pendingCount(): Int

    fun status(): GsmStatus

    fun startReread(
        bookFolder: String,
        bookTitle: String,
        onlyIfHasLines: Boolean = true,
    ): GsmStartRereadResult

    fun renameBook(bookFolder: String, newTitle: String): Boolean

    fun exportRows(onlyUnsynced: Boolean): List<GsmCsvRow>
}
