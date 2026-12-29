package app.autplay.application.library

import app.autplay.data.local.entity.TrackMetadataEntity
import kotlin.random.Random

internal data class PlaylistArtwork(val trackId: String, val releaseMbid: String?)

internal fun TrackMetadata.playlistArtworkRelease(): String? =
    text("mb_release_id")?.takeIf { it.isNotBlank() }
        ?: albumGroup()?.takeIf { it.provider == "MUSICBRAINZ" }?.releaseId

/** A confirmed release can still have no cover. Prefer track art without probing the network. */
internal fun List<CorePlaylistDetailEntry>.preferredPlaylistArtwork(): PlaylistArtwork? {
    val row = firstOrNull { it.hasTrackArtwork } ?: firstOrNull { it.artworkReleaseMbid != null } ?: return null
    return PlaylistArtwork(row.localUserTrackRefId, row.artworkReleaseMbid)
}

/** Search the whole order for one SHA first. Only decode a bounded sample of potential releases on a miss. */
internal suspend fun firstPlaylistArtwork(
    candidates: suspend (trackArtwork: Boolean, limit: Int) -> List<TrackMetadataEntity>,
): PlaylistArtwork? {
    val own = candidates(true, 1).firstOrNull()
    if (own != null) {
        return PlaylistArtwork(own.localUserTrackRefId, runCatching { own.decoded() }.getOrNull()?.playlistArtworkRelease())
    }
    return candidates(false, 16).firstNotNullOfOrNull { row ->
        val release = runCatching { row.decoded() }.getOrNull()?.playlistArtworkRelease()
        release?.let { PlaylistArtwork(row.localUserTrackRefId, it) }
    }
}

/** Only this ordered identity and availability projection is kept for every entry. */
data class CorePlaylistOrderEntry(
    val localPlaylistEntryId: String,
    val localUserTrackRefId: String,
    val unavailable: Boolean,
)

internal fun playlistPlaybackOrder(
    order: List<CorePlaylistOrderEntry>,
    hidden: Set<String>,
    shuffle: Boolean,
    random: Random = Random.Default,
): List<Pair<String, String>> {
    val playable = order.mapNotNull { entry ->
        if (entry.unavailable || entry.localPlaylistEntryId in hidden) null
        else entry.localPlaylistEntryId to entry.localUserTrackRefId
    }
    if (!shuffle || playable.size < 2) return playable
    val result = playable.toMutableList()
    result.shuffle(random)
    // Swapping repeat occurrences alone can leave the audible order unchanged.
    if (result.indices.all { result[it].second == playable[it].second }) {
        val first = result.first()
        val index = result.indices.filter { result[it].second != first.second }.randomOrNull(random)
        if (index != null) {
            result[0] = result[index]
            result[index] = first
        }
    }
    return result
}

internal const val PLAYLIST_PAGE_SIZE = 100
private const val LARGE_PLAYLIST_THRESHOLD = 300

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
        val lastPage = lastEntry / PLAYLIST_PAGE_SIZE
        if (orderSize <= LARGE_PLAYLIST_THRESHOLD) return 0..lastPage
        val firstVisible = firstIndex.coerceIn(0, lastEntry) / PLAYLIST_PAGE_SIZE
        val lastVisible = lastIndex.coerceIn(0, lastEntry) / PLAYLIST_PAGE_SIZE
        return (firstVisible - 1).coerceAtLeast(0)..maxOf(firstVisible + 1, lastVisible).coerceAtMost(lastPage)
    }
}

internal fun List<CorePlaylistOrderEntry>.page(page: Int): List<CorePlaylistOrderEntry> {
    val start = page * PLAYLIST_PAGE_SIZE
    return subList(start, minOf(size, start + PLAYLIST_PAGE_SIZE))
}
