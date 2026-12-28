package app.autplay

import android.content.Context
import app.autplay.application.library.CoreReleaseDetailTrack
import app.autplay.application.recommendation.AlbumWave
import app.autplay.application.search.LibrarySearchKind
import app.autplay.application.search.VaultSearchProjector
import app.autplay.application.search.VaultSearchResult
import app.autplay.application.server.AlbumPosition
import app.autplay.application.server.AlbumTracklist
import app.autplay.application.sync.ClientEventBinding
import app.autplay.ui.localEditionRows
import app.autplay.domain.LocalId
import java.util.UUID
import kotlinx.coroutines.CancellationException

class AlbumPlaybackActions(
    val listen: () -> Unit,
    val playFrom: (Int) -> Unit,
    val resolve: suspend (AlbumPosition) -> String?,
)

/** Edition positions are ordered by the provider. Printed numbers can repeat or contain letters. */
internal fun AlbumTracklist.slot(index: Int): String {
    val row = tracks[index]
    return "edition:${edition?.source}:${edition?.id}:$index:${row.disc ?: 1}:${row.position}"
}

// Reconstruct the selected occurrence after restoring Media3, even for two identical refs.
// The snapshot salt keeps IDs from an earlier activation invalid.
internal fun albumEntryId(snapshot: String, slot: String): LocalId =
    LocalId(UUID.nameUUIDFromBytes("$snapshot:$slot".encodeToByteArray()).toString())

internal fun localAlbumRows(local: List<CoreReleaseDetailTrack>): List<Pair<String, String>> =
    local.sortedWith(compareBy<CoreReleaseDetailTrack> { it.mediumPosition ?: 1 }
        .thenBy { it.sequenceNo ?: Int.MAX_VALUE }).mapNotNull { track ->
        track.localUserTrackRefId?.let { track.localReleaseTrackId to it }
    }

internal fun editionQueueRows(
    edition: AlbumTracklist,
    linked: Map<Int, CoreReleaseDetailTrack>,
    byRecording: Map<String, String>,
    local: List<Pair<String, String>> = emptyList(),
): List<Pair<String, String>> {
    val represented = mutableSetOf<String>()
    val rows = edition.tracks.mapIndexedNotNull { index, row ->
        val track = linked[index]
        val ref = track?.localUserTrackRefId ?: byRecording[row.recording] ?: return@mapIndexedNotNull null
        track?.let { represented.add(it.localReleaseTrackId) }
        edition.slot(index) to ref
    }
    return rows + local.filterNot { it.first in represented }
}

internal fun buildAlbumPlaybackActions(
    context: Context,
    owner: ClientEventBinding?,
    title: String?,
    artist: String?,
    localTracks: List<CoreReleaseDetailTrack>,
    tracklist: AlbumTracklist?,
    projector: VaultSearchProjector,
    prepareVaultTargets: suspend (ClientEventBinding, List<VaultSearchResult>) -> List<Pair<String, String>>,
    commands: CoreCommandActions,
): AlbumPlaybackActions? {
    val album = title?.let { AlbumWave(it, artist) } ?: return null
    val edition = tracklist?.tracks.orEmpty()
    if (localTracks.none { it.localUserTrackRefId != null } &&
        edition.none { it.inVault == true && it.recording != null }) return null

    suspend fun resolve(query: String, kind: LibrarySearchKind, ids: Set<String>): Map<String, String> {
        if (owner == null || ids.isEmpty()) return emptyMap()
        val server = AutPlayRuntime.serverFeatures(context, owner)
        val found = server.searchLibrary(query.take(200), VaultSearchProjector.MAX_RESULTS, kind, includeCatalog = true)
        val rows = projector.project(owner.serverProfileId.value, found)
            .filter { it.recordingId in ids && it.playable }.distinctBy { it.recordingId }
        val refs = prepareVaultTargets(owner, rows).toMap()
        return rows.mapNotNull { row ->
            refs[row.remoteLibraryEntryId]?.let { requireNotNull(row.recordingId) to it }
        }.toMap()
    }

    suspend fun resolveOne(row: AlbumPosition): String? {
        val id = row.recording?.takeIf { row.inVault == true } ?: return null
        return resolve(row.title, LibrarySearchKind.Track, setOf(id))[id]
    }

    val local by lazy { localAlbumRows(localTracks) }
    suspend fun rows(selected: Int?): List<Pair<String, String>> {
        if (tracklist == null || edition.isEmpty()) return local
        val linked = localEditionRows(tracklist, localTracks)
        val missing = edition.mapIndexedNotNull { index, row ->
            row.recording?.takeIf { row.inVault == true && linked[index]?.localUserTrackRefId == null }
        }.toSet()
        val known = if (owner == null) emptyMap() else albumRecordingRefs(context, owner, missing)
        val resolved = try {
            val remote = resolve(album.title, LibrarySearchKind.Album, missing - known.keys)
            val requested = selected?.let { edition.getOrNull(it) }
            val id = requested?.recording
            // Album search is bounded. Look up an omitted selected track separately by its exact recording ID.
            if (id != null && id in missing && id !in known && id !in remote) {
                val ref = resolveOne(requested)
                if (ref != null) remote + (id to ref) else remote
            } else remote
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyMap()
        }
        return editionQueueRows(tracklist, linked, known + resolved, local)
    }

    return AlbumPlaybackActions(
        listen = { commands.startAlbum(album, local) { rows(null) } },
        playFrom = { index ->
            if (tracklist != null && index in edition.indices) {
                commands.startEditionEntry(tracklist.slot(index)) { rows(index) }
            }
        },
        resolve = ::resolveOne,
    )
}

internal suspend fun albumRecordingRefs(
    context: Context,
    owner: ClientEventBinding,
    recordingIds: Set<String>,
): Map<String, String> {
    val library = AutPlayRuntime.database(context).libraryDao()
    return recordingIds.chunked(500).flatMap {
        library.trackRefsByServerRecordings(owner.serverProfileId.value, it, it.size)
    }.associate { requireNotNull(it.serverRecordingId) to it.localUserTrackRefId }
}
