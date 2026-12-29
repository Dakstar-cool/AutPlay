package app.autplay.ui

import app.autplay.application.artist.normalizedArtistName
import app.autplay.application.server.InternetMusicCandidate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

// Preview and final candidates can have different action IDs. A bare source ID
// can also occur on two distinct tracks in the same response.
internal data class SearchSourceKey(val id: String, val title: String, val artist: String, val durationMs: Long)

internal fun InternetMusicCandidate.searchKey() = SearchSourceKey(id, title, artist, durationMs)

/** Only the most recent selection may open a playlist dialog. */
internal class SearchPlaylistTarget(private val scope: CoroutineScope) {
    private var pending: Job? = null

    fun select(local: String?, vault: String?, resolve: suspend (String) -> String?, open: (String) -> Unit) {
        pending?.cancel()
        pending = null
        if (local != null) open(local)
        else if (vault != null) pending = scope.launch {
            val id = resolve(vault) ?: return@launch
            if (isActive) open(id)
        }
    }
}

/** The queue builders take different IDs. Never pass a Vault-only local reference to onPlay. */
internal data class SearchTrackRow(
    val local: CoreTrackUiItem?,
    val vault: VaultSearchUiItem?,
    val sources: List<InternetMusicCandidate>,
    val offline: Boolean,
    val serverLinked: Boolean,
    val localBlocked: Boolean,
) {
    val trackId get() = local?.id ?: vault?.localTrackId
    val tag get() = local?.let { "local-result-" + it.id } ?: vault?.let { "vault-result-" + it.id }
    val serverPlayable get() = vault?.playable?.takeIf { it || local == null || localBlocked }
    private val useLocal get() = local != null && (offline || vault == null ||
        vault.playable && vault.localTrackId == local.id)
    // Keep the playable reference for both commands. A null result on a Vault-only
    // target asks the caller to prepare its local reference before opening the dialog.
    val playlistTrackId get() = if (!useLocal && vault != null && (vault.playable || offline)) vault.localTrackId else trackId

    fun play(onLocal: ((String) -> Unit)?, onVault: ((String) -> Unit)?): (() -> Unit)? = when {
        local != null && onLocal != null && useLocal -> ({ onLocal(local.id) })
        vault != null && onVault != null && (vault.playable || offline) -> ({ onVault(vault.id) })
        local != null && onLocal != null && !localBlocked -> ({ onLocal(local.id) })
        else -> null
    }

    fun source(preferred: List<SearchSourceKey>, selected: Set<String>): InternetMusicCandidate =
        preferred.firstNotNullOfOrNull { key -> sources.firstOrNull { it.searchKey() == key } }
            ?: sources.firstOrNull { it.id in selected }
            ?: sources.firstOrNull { it.actionSearchId != null }
            ?: sources.first()
}

private data class TrackHit(
    val local: CoreTrackUiItem? = null,
    val vault: VaultSearchUiItem? = null,
    val source: InternetMusicCandidate? = null,
) {
    val localId get() = local?.id ?: vault?.localTrackId
    val recordingId get() = local?.recordingId ?: vault?.recordingId
    val duration get() = local?.durationMs ?: vault?.durationMs ?: source?.durationMs
    val label: Pair<String, String>?
        get() {
            val title = local?.title ?: vault?.title ?: source?.title
            val artist = local?.artist ?: vault?.artist ?: source?.artist
            if (title.isNullOrBlank() || artist.isNullOrBlank() || (duration ?: 0L) <= 0L) return null
            return normalizedArtistName(title) to normalizedArtistName(artist)
        }
}

/** Group only connected IDs within their own namespace. Preserve the first occurrence's rank. */
internal fun <T> List<T>.linkedSearchResults(links: (T) -> List<String?>): List<List<T>> {
    val parent = IntArray(size) { it }
    fun root(index: Int): Int {
        var i = index
        while (parent[i] != i) {
            parent[i] = parent[parent[i]]
            i = parent[i]
        }
        return i
    }
    val seen = mutableMapOf<Pair<Int, String>, Int>()
    forEachIndexed { index, item ->
        links(item).forEachIndexed { namespace, id ->
            if (!id.isNullOrBlank()) {
                val previous = seen.getOrPut(namespace to id) { index }
                parent[root(index)] = root(previous)
            }
        }
    }
    return indices.groupBy(::root) { this[it] }.values.toList()
}

/** Rebuild from the whole current snapshot. Weak matches never bridge two confirmed recordings. */
internal fun mergeSearchTracks(
    local: List<CoreTrackUiItem>,
    vault: List<VaultSearchUiItem>,
    sources: List<InternetMusicCandidate> = emptyList(),
    offline: Set<String> = emptySet(),
    serverLinked: Set<String> = emptySet(),
): List<SearchTrackRow> {
    val uniqueSources = sources.groupBy { it.searchKey() }.values.map { copies ->
        copies.firstOrNull { it.actionSearchId != null } ?: copies.first()
    }
    val hits = local.map { TrackHit(local = it) } + vault.map { TrackHit(vault = it) } +
        uniqueSources.map { TrackHit(source = it) }
    val groups = hits.linkedSearchResults { hit ->
        listOf(hit.localId, hit.local?.serverTrackRefId ?: hit.vault?.serverTrackRefId,
            hit.recordingId, hit.local?.recordingMbid, hit.vault?.id, hit.local?.localRecordingId)
    }
    val merged = groups.toMutableList()
    // Exact titles retain version suffixes. A duration is required on both sides.
    // Split at real gaps, then check the *whole* range so 180/182/184 cannot chain.
    val byLabel = groups.indices.groupBy { index -> groups[index].firstNotNullOfOrNull { it.label } }
    for ((label, indices) in byLabel) {
        if (label == null || indices.size < 2) continue
        val times = indices.associateWith { i -> groups[i].first { it.label != null }.duration!! }
        val ordered = indices.sortedBy { times.getValue(it) }
        var start = 0
        while (start < ordered.size) {
            var end = start + 1
            while (end < ordered.size && times.getValue(ordered[end]) - times.getValue(ordered[end - 1]) <= 2_000L) end++
            if (end > start + 1) {
                val block = ordered.subList(start, end).sorted()
                val matches = block.flatMap { groups[it] }
                val lengths = matches.mapNotNull { it.duration?.takeIf { value -> value > 0 } }
                val variants = matches.mapNotNull { it.source }.map { it.originalCoverCandidateId }.distinct()
                val compatible = matches.mapNotNull { it.recordingId }.distinct().size <= 1 &&
                    matches.mapNotNull { it.local?.recordingMbid }.distinct().size <= 1 &&
                    matches.mapNotNull { it.local?.localRecordingId }.distinct().size <= 1
                if (lengths.max() - lengths.min() <= 2_000L && variants.size <= 1) {
                    // Ambiguous library versions do not identify a source. Still keep
                    // the equivalent providers together, without borrowing playback.
                    val join = if (compatible) block else block.filter { groups[it].first().source != null }
                    if (join.size > 1) {
                        merged[join.first()] = if (compatible) matches else join.flatMap { groups[it] }
                        join.drop(1).forEach { merged[it] = emptyList() }
                    }
                }
            }
            start = end
        }
    }
    return merged.filter { it.isNotEmpty() }.map { members ->
        val locals = members.mapNotNull { it.local }
        val remote = members.mapNotNull { it.vault }
        val phone = locals.firstOrNull { it.id in offline }
        // Keep the first playable entry for a server reference, just as the Vault queue does.
        val playable = remote.filter { it.playable || it.localTrackId in offline }
            .distinctBy { it.serverTrackRefId ?: it.id }
        val bestVault = playable.firstOrNull { it.localTrackId in offline } ?: playable.firstOrNull() ?: remote.firstOrNull()
        fun blocked(local: CoreTrackUiItem): Boolean {
            val linked = remote.filter { it.localTrackId == local.id ||
                local.serverTrackRefId != null && it.serverTrackRefId == local.serverTrackRefId }
            return linked.isNotEmpty() && linked.none { it.playable }
        }
        val bestLocal = phone ?: if (bestVault?.localTrackId in offline) null else
            locals.firstOrNull { it.id == bestVault?.localTrackId && !blocked(it) }
                ?: locals.firstOrNull { !blocked(it) } ?: locals.firstOrNull()
        SearchTrackRow(bestLocal, bestVault, members.mapNotNull { it.source },
            phone != null || bestVault?.localTrackId in offline,
            remote.isNotEmpty() || locals.any { it.id in serverLinked }, bestLocal != null && blocked(bestLocal))
    }.sortedBy { row -> row.sources.firstOrNull()?.let { sources.indexOf(it) } ?: Int.MAX_VALUE }
}
