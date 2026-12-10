package moe.antimony.hoshi.features.gsm

interface GsmBookEvents {
    suspend fun onBookRenamed(bookFolder: String, newTitle: String)
    suspend fun onBookMarkedUnread(bookFolder: String, bookTitle: String)
}

object NoOpGsmBookEvents : GsmBookEvents {
    override suspend fun onBookRenamed(bookFolder: String, newTitle: String) = Unit
    override suspend fun onBookMarkedUnread(bookFolder: String, bookTitle: String) = Unit
}
