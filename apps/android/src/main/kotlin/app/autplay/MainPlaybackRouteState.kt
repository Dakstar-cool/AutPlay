package app.autplay

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import app.autplay.application.artist.ArtistSummary
import app.autplay.application.artist.RoomArtistCatalogPort
import app.autplay.application.artist.artistScope
import app.autplay.application.library.CoreAlbumTrackIdentity
import app.autplay.application.library.CoreProductRepository
import app.autplay.application.playback.ActiveQueueContext
import app.autplay.playback.presentation.PlaybackPresentationState
import app.autplay.ui.AutPlayNavigationState
import app.autplay.ui.UiDestination
import app.autplay.ui.core.DetailKind
import app.autplay.ui.core.DetailTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal class AlbumRouteFocus {
    private var target by mutableStateOf<Pair<String, CoreAlbumTrackIdentity>?>(null)

    fun trackFor(releaseId: String?): CoreAlbumTrackIdentity? = target?.takeIf { it.first == releaseId }?.second

    fun clear() { target = null }

    fun set(releaseId: String, track: CoreAlbumTrackIdentity) {
        target = releaseId to track
    }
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

@Composable
internal fun rememberOpenPlayingAlbum(
    repository: CoreProductRepository,
    navigation: AutPlayNavigationState,
    player: PlaybackPresentationState,
    profileId: String?,
    ownerKey: String,
    focus: AlbumRouteFocus,
    openDetail: (DetailTarget) -> Unit,
    reportUnavailable: () -> Unit,
): (() -> Unit)? {
    val scope = rememberCoroutineScope()
    val activeRequest by rememberUpdatedState(ownerKey to player.mediaId)
    var opening by remember(ownerKey) { mutableStateOf(false) }
    val entryId = player.mediaId ?: return null
    return openAlbum@{
        if (opening) return@openAlbum
        val request = ownerKey to entryId
        val preferred = (player.context as? ActiveQueueContext.Loaded)
            ?.takeIf { it.queueType == "LIBRARY" && it.currentEntryId == entryId }?.sourceContextId
        opening = true
        scope.launch {
            fun isCurrent() = activeRequest == request && navigation.current == UiDestination.NowPlaying
            try {
                val track = player.localTrackRefId?.let { repository.albumTrackIdentity(it, profileId) }
                val album = track?.let { repository.releaseForPlaybackTrack(it, profileId, preferred) }
                if (isCurrent()) {
                    if (track != null && album != null) {
                        openDetail(DetailTarget(DetailKind.Release, album.localReleaseId))
                        focus.set(album.localReleaseId, track.withOccurrence(player))
                    } else reportUnavailable()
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
