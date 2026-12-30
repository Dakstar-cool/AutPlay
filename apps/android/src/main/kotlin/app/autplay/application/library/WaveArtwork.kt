package app.autplay.application.library

import android.content.Context
import app.autplay.AutPlayRuntime
import app.autplay.application.artist.RoomArtistCatalogPort
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.dao.WaveCover
import app.autplay.playback.PlaybackNetworkPriority
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

// Invalidate older selections on manual clear, including one suspended by a network change.
internal val waveArtworkGeneration = MutableStateFlow(0L)
internal fun cancelWaveArtwork() = waveArtworkGeneration.update { it + 1 }

internal data class WaveArtworkRequest(
    val owner: ClientEventBinding,
    val tracks: List<String>,
    val generation: Long = waveArtworkGeneration.value,
)

/** Wave first, then the rest of the five lead artists. One speculative request at a time.
 * An oversized discography must not cycle through multiple cachefuls in one pass. */
internal suspend fun prefetchWaveCovers(
    request: WaveArtworkRequest,
    artistTracks: suspend () -> List<String>,
    page: suspend (List<String>) -> List<WaveCover>,
    fetch: suspend (WaveCover) -> Int,
    budget: Long = COVER_BUDGET,
) {
    val visited = hashSetOf<String>()
    val images = hashSetOf<String>()
    var written = 0L
    fun active() = request.generation == waveArtworkGeneration.value && written < budget
    suspend fun visit(ids: List<String>) {
        for (tracks in ids.filter(visited::add).chunked(200)) {
            if (!active()) return
            val rows = page(tracks).associateBy { it.track }
            for (id in tracks) {
                currentCoroutineContext().ensureActive()
                if (!active()) return
                val row = rows[id] ?: continue
                val source = row.source
                val key = source.sha?.takeUnless { it == MUZMO_PLACEHOLDER_ARTWORK_SHA256 || source.ref == null }
                    ?: source.releaseMbid
                if (key != null && !images.add(key)) continue
                try {
                    written += fetch(row)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // A stale association or unavailable cover must not block later tracks.
                    if (key != null) images.remove(key)
                }
            }
        }
    }
    visit(request.tracks)
    if (active()) visit(artistTracks())
}

internal suspend fun warmWaveArtwork(context: Context, request: WaveArtworkRequest) = withContext(Dispatchers.IO) {
    val database = AutPlayRuntime.database(context)
    val profile = request.owner.serverProfileId
    val dao = database.trackMetadataDao()
    val api = AutPlayRuntime.serverFeatures(context, request.owner)
    val repository = TrackMetadataRepository(context, database)
    val covers = ArtworkCache(context.filesDir, context.cacheDir)
    prefetchWaveCovers(
        request,
        artistTracks = { RoomArtistCatalogPort(database).waveArtworkTracks(profile, request.tracks) },
        page = { dao.waveCovers(profile.value, it) },
        fetch = fetch@{ row ->
            var source = row.source
            if (source.path?.let { File(it).isFile } == true) return@fetch 0
            PlaybackNetworkPriority.current.awaitAudio()
            if (!row.hasMetadata && source.releaseMbid == null) {
                val ref = source.ref ?: return@fetch 0
                repository.project(profile.value, row.track, api.trackMetadata(ref))
                source = dao.coverSource(profile.value, row.track).first() ?: return@fetch 0
                if (source.path != null) return@fetch 0
            }
            val sha = source.sha?.takeUnless { it == MUZMO_PLACEHOLDER_ARTWORK_SHA256 }
            val ref = source.ref
            if (sha != null && ref != null) {
                val bytes = api.metadataArtwork(ref, sha)
                currentCoroutineContext().ensureActive()
                if (request.generation != waveArtworkGeneration.value) return@fetch 0
                repository.storeArtwork(profile.value, bytes, sha)
                bytes.size
            } else {
                val id = source.releaseMbid ?: return@fetch 0
                repository.fetchReleaseCover(api, covers, id, offline = false)
            }
        },
    )
}
