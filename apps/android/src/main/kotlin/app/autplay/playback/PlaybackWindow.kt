package app.autplay.playback

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.ClippingMediaSource
import androidx.media3.exoplayer.source.MediaSource
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

internal data class PlaybackWindow(val startMs: Long, val endMs: Long, val durationMs: Long, val exactEnd: Boolean = false)

internal data class PlaybackMeasurements(val gain: ServerLoudness?, val window: PlaybackWindow?)

private val sha256 = Regex("[0-9a-f]{64}")

/** Only the exact accepted variant (or byte-identical local content) can use these offsets. */
internal fun readPlaybackWindow(
    payload: JsonObject?,
    variant: String?,
    localSha256: String?,
): PlaybackWindow? {
    val data = payload?.get("playback_window_v1") as? JsonObject ?: return null
    fun text(key: String) = (data[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    fun number(key: String) = (data[key] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
    val digest = text("sha256")?.takeIf(sha256::matches) ?: return null
    val measured = text("audio_variant_id")?.takeIf { it.isNotBlank() } ?: return null
    if (variant == null && localSha256 == null) return null
    if (variant != null && variant != measured || localSha256 != null && localSha256 != digest) return null
    val start = number("start_ms") ?: return null
    val end = number("end_ms") ?: return null
    val duration = number("duration_ms") ?: return null
    if (duration !in 1L..3_600_000L || start !in 0L..30_000L || end !in (start + 1)..duration ||
        duration - end > 30_000L || start == 0L && end == duration) return null
    return PlaybackWindow(start, end, duration)
}

@UnstableApi
internal fun playbackMeasurements(
    payload: JsonObject?,
    source: ResolvedPlaybackSource,
    profile: String?,
): PlaybackMeasurements? {
    val uri = source.runtimeUri
    val window = when {
        source.source == SelectedAudioSource.LOCAL_URI -> readPlaybackWindow(payload, null, source.localSha256)
        profile != null && uri.scheme == AndroidPlaybackSourceResolver.VAULT_SCHEME && uri.authority == profile &&
            uri.pathSegments.size == 2 && uri.pathSegments.first() == "audio-variants" ->
            readPlaybackWindow(payload, uri.lastPathSegment, null)
        else -> null
    }
    val gain = serverLoudness(payload, source, profile)
    return if (window == null && gain == null) null else PlaybackMeasurements(gain, window)
}

/** Clip the playback timeline only. Keep the original URI and Media3 cache keys unchanged. */
@UnstableApi
internal fun MediaSource.withPlaybackWindow(window: PlaybackWindow?): MediaSource {
    if (window == null) return this
    return ClippingMediaSource.Builder(this)
        .setStartPositionMs(window.startMs)
        .setAllowUnseekableMedia(true)
        .apply { if (window.exactEnd || window.endMs < window.durationMs) setEndPositionMs(window.endMs) }
        .build()
}
