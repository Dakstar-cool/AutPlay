package app.autplay.application.library

import android.content.Context
import androidx.media3.common.util.UnstableApi
import app.autplay.AutPlayRuntime
import app.autplay.application.artist.artistSearchKey
import app.autplay.application.artist.musicSearchKey
import app.autplay.application.download.DownloadIntentRepository
import app.autplay.application.search.VaultSearchProjector
import app.autplay.application.server.RemoteLibraryEntry
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.LocalId
import app.autplay.download.DownloadStorageClass
import app.autplay.work.InternetMusicWork
import app.autplay.work.matchTrackAudio
import kotlin.math.abs
import kotlinx.coroutines.flow.first

internal sealed interface MusicShareDownload {
    data class Vault(val intentId: String) : MusicShareDownload
    data class Internet(val searchId: String, val candidateId: String) : MusicShareDownload
}

internal fun matchSharedVaultTrack(
    items: List<RemoteLibraryEntry>,
    track: MusicShareTrack,
    trustedRecordingId: String?,
): RemoteLibraryEntry? {
    val playable = items.filter { it.availabilityStatus == "VAULT" }
        .sortedBy { it.catalogId != null }
    if (trustedRecordingId != null) {
        playable.firstOrNull { it.recordingId == trustedRecordingId }?.let { return it }
    }
    val artist = track.artist?.let(::artistSearchKey)?.takeIf(String::isNotBlank) ?: return null
    val title = musicSearchKey(track.title)
    return playable.filter { row ->
        row.title?.let(::musicSearchKey) == title && row.artist?.let(::artistSearchKey) == artist &&
            (track.durationMs == null || row.durationMs?.let { abs(it - track.durationMs) <= 1_000 } == true)
    }.distinctBy { it.recordingId ?: it.userTrackRefId }.singleOrNull()
}

@androidx.annotation.OptIn(UnstableApi::class)
internal suspend fun downloadSharedTrack(
    context: Context,
    binding: ClientEventBinding,
    link: MusicShareLink,
    track: MusicShareTrack,
): MusicShareDownload? {
    val server = AutPlayRuntime.serverFeatures(context, binding)
    val profile = binding.serverProfileId
    val query = listOfNotNull(track.artist, track.title).joinToString(" ").take(200).trim()
    val found = server.searchLibrary(query, limit = 100, includeCatalog = true)
    val trustedId = track.recordingId.takeIf { server.isMusicShareOrigin(link) }
    val vault = matchSharedVaultTrack(found, track, trustedId)
    val database = AutPlayRuntime.database(context)
    if (vault != null) {
        val grants = vault.catalogId?.let { server.prepareCatalogPlayback(listOf(it)) }.orEmpty()
        val projector = VaultSearchProjector(database)
        val rows = projector.project(profile.value, listOf(vault))
        val ref = projector.playbackRows(profile.value, rows, grants).singleOrNull()?.second
        if (ref != null) {
            requireActiveMusicShareBinding(context, binding)
            val variant = server.playbackVariantId(vault.userTrackRefId)
            if (variant != null) {
                val intent = DownloadIntentRepository(context, database).requestVaultDownload(
                    LocalId(ref), profile, variant, DownloadStorageClass.USER_DOWNLOAD, System.currentTimeMillis(),
                )
                return MusicShareDownload.Vault(intent.downloadIntentId)
            }
        }
    }
    val artist = track.artist ?: return null
    val search = server.searchInternetMusic(query, LocalId.random().value)
    val candidate = matchTrackAudio(search.candidates, track.title, artist, track.durationMs) ?: return null
    requireActiveMusicShareBinding(context, binding)
    InternetMusicWork.enqueue(context, profile.value, search.id, candidate.id, download = true)
    return MusicShareDownload.Internet(search.id, candidate.id)
}

private suspend fun requireActiveMusicShareBinding(context: Context, binding: ClientEventBinding) {
    val active = applicationNonSecretSettingsStore(context).settings.first()
    check(!active.accountSignedOut && active.activeServerProfileId == binding.serverProfileId &&
        active.activeUserId == binding.userId && active.deviceId == binding.deviceId)
}
