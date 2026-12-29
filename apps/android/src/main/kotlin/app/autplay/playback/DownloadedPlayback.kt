package app.autplay.playback

import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import app.autplay.data.local.entity.DownloadIntentEntity

internal fun refreshDownloadedAudio(unavailable: String?, source: String?, paused: Boolean, ordinary: Boolean): Boolean =
    unavailable.isMissingPlaybackAudio() ||
        (unavailable == null && source == SelectedAudioSource.VAULT_STREAM.name && paused && ordinary)

internal fun DownloadIntentEntity.matchesOriginal(track: String, profile: String, variant: String): Boolean =
    state == "COMPLETED" && localUserTrackRefId == track && serverProfileId == profile &&
        serverAudioVariantId == variant && qualityPolicy == "DIRECT_ORIGINAL"

@UnstableApi
internal fun MediaItem.asDownloadedOriginal(): MediaItem {
    val metadata = mediaMetadata
    val extras = Bundle(requireNotNull(metadata.extras)).apply {
        putString("selected_source", SelectedAudioSource.MEDIA3_DOWNLOAD.name)
    }
    // Drop the Opus query while this is still a network item. Keep the occurrence,
    // artwork, measurement tag and playback window from the resolved original.
    return withEconomyStream(false).buildUpon()
        .setMediaMetadata(metadata.buildUpon().setExtras(extras).build()).build()
}
