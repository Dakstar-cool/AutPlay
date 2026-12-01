package app.autplay.application.library

/** Only this ordered identity and availability projection is kept for every entry. */
data class CorePlaylistOrderEntry(
    val localPlaylistEntryId: String,
    val localUserTrackRefId: String,
    val unavailable: Boolean,
)

internal const val PLAYLIST_PAGE_SIZE = 64
private const val PLAYLIST_PREFETCH_ROWS = 20

internal data class PlaylistViewport(
    val anchorId: String? = null,
    val firstIndex: Int = 0,
    val lastIndex: Int = 0,
) {
    fun aroundAnchor(order: List<CorePlaylistOrderEntry>): PlaylistViewport {
        if (anchorId == null || order.getOrNull(firstIndex)?.localPlaylistEntryId == anchorId) return this
        val anchor = anchorId.let { id -> order.indexOfFirst { it.localPlaylistEntryId == id } }
        val first = if (anchor >= 0) anchor else firstIndex
        return copy(firstIndex = first, lastIndex = first + (lastIndex - firstIndex))
    }

    fun pages(orderSize: Int): IntRange {
        if (orderSize == 0) return IntRange.EMPTY
        val lastEntry = orderSize - 1
        val start = (firstIndex - PLAYLIST_PREFETCH_ROWS).coerceIn(0, lastEntry) / PLAYLIST_PAGE_SIZE
        val end = (lastIndex + PLAYLIST_PREFETCH_ROWS).coerceIn(0, lastEntry) / PLAYLIST_PAGE_SIZE
        return start..maxOf(start, end)
    }
}

internal fun List<CorePlaylistOrderEntry>.page(page: Int): List<CorePlaylistOrderEntry> {
    val start = page * PLAYLIST_PAGE_SIZE
    return subList(start, minOf(size, start + PLAYLIST_PAGE_SIZE))
}
