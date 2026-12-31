package app.autplay

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import app.autplay.application.artist.ArtistSummary
import app.autplay.application.artist.RoomArtistCatalogPort
import app.autplay.application.artist.artistScope
import app.autplay.application.library.CoreAlbumTrackIdentity
import app.autplay.application.library.CoreProductRepository
import app.autplay.application.playback.ActiveQueueContext
import app.autplay.playback.presentation.PlaybackPresentationState
import app.autplay.ui.AutPlayNavigationState
import app.autplay.ui.core.DetailKind
import app.autplay.ui.core.DetailTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal data class PlayingAlbum(val releaseId: String, val track: CoreAlbumTrackIdentity)

internal class AlbumRouteFocus {
    private var target by mutableStateOf<PlayingAlbum?>(null)

    fun trackFor(releaseId: String?): CoreAlbumTrackIdentity? = target?.takeIf { it.releaseId == releaseId }?.track

    fun clear() { target = null }

    fun set(album: PlayingAlbum) { target = album }
}

@Composable
internal fun rememberAlbumRouteFocus(ownerKey: String): AlbumRouteFocus = remember(ownerKey) { AlbumRouteFocus() }

@Composable
internal fun rememberPlayingAlbumTrack(
    repository: CoreProductRepository,
    profileId: String?,
    player: PlaybackPresentationState,
    albumVisible: Boolean,
): CoreAlbumTrackIdentity? {
    val trackRefId = player.localTrackRefId ?: return null
    if (!albumVisible) return null
    return key(repository, profileId, trackRefId) {
        produceState(CoreAlbumTrackIdentity(trackRefId)) {
            repository.albumTrackIdentity(trackRefId, profileId)?.let { value = it }
        }.value.withOccurrence(player)
    }
}

private fun CoreAlbumTrackIdentity.withOccurrence(player: PlaybackPresentationState): CoreAlbumTrackIdentity {
    val context = player.context as? ActiveQueueContext.Loaded ?: return this
    if (context.currentEntryId == null || context.currentEntryId != player.mediaId) return this
    return copy(snapshotId = context.snapshotId, queueEntryId = context.currentEntryId)
}

@Composable
internal fun rememberPlayingArtists(
    catalog: RoomArtistCatalogPort,
    profileId: String?,
    trackRefId: String?,
): List<ArtistSummary> {
    if (trackRefId == null) return emptyList()
    return key(catalog, profileId, trackRefId) {
        remember { catalog.observeTrackArtists(artistScope(profileId), trackRefId) }
            .collectAsState(initial = emptyList()).value
    }
}

internal suspend fun CoreProductRepository.findPlayingAlbum(
    player: PlaybackPresentationState,
    profileId: String?,
): PlayingAlbum? {
    val track = player.localTrackRefId?.let { albumTrackIdentity(it, profileId) } ?: return null
    val preferred = (player.context as? ActiveQueueContext.Loaded)
        ?.takeIf { it.queueType == "LIBRARY" && it.currentEntryId == player.mediaId }?.sourceContextId
    val album = releaseForPlaybackTrack(track, profileId, preferred) ?: return null
    return PlayingAlbum(album.localReleaseId, track.withOccurrence(player))
}

@Composable
internal fun rememberOpenPlayingAlbum(
    navigation: AutPlayNavigationState,
    player: PlaybackPresentationState,
    ownerKey: String,
    focus: AlbumRouteFocus,
    selectedDetail: () -> DetailTarget?,
    findAlbum: suspend (PlaybackPresentationState) -> PlayingAlbum?,
    openDetail: (DetailTarget) -> Unit,
    reportUnavailable: () -> Unit,
): (() -> Unit)? {
    val entryId = player.mediaId ?: return null
    val origin = navigation.current
    val originDetail = selectedDetail()
    // Leaving a card also frees the next card to open an album immediately, even on the same tab.
    val scope = key(ownerKey, entryId, player.localTrackRefId, origin, originDetail) { rememberCoroutineScope() }
    var opening by remember(scope) { mutableStateOf(false) }
    return openAlbum@{
        if (opening) return@openAlbum
        opening = true
        scope.launch {
            fun isCurrent() = isActive && navigation.current == origin && selectedDetail() == originDetail
            try {
                val album = findAlbum(player)
                if (!isCurrent()) return@launch
                if (album == null) reportUnavailable() else {
                    openDetail(DetailTarget(DetailKind.Release, album.releaseId))
                    focus.set(album)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (isCurrent()) reportUnavailable()
            } finally {
                opening = false
            }
        }
    }
}
