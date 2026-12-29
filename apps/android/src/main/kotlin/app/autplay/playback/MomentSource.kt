package app.autplay.playback

import android.content.Context
import android.media.MediaMetadataRetriever
import androidx.media3.common.util.UnstableApi
import app.autplay.AutPlayRuntime
import app.autplay.application.library.decoded
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.LocalId
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

internal data class MomentSource(
    val ref: String,
    val version: String,
    val bounds: PlaybackWindow,
    val position: Long,
    val source: ResolvedPlaybackSource,
    val title: String?,
    val artist: String? = null,
)

@UnstableApi
internal suspend fun ResolvedPlaybackSource.momentVersion(context: Context, profile: String): String? {
    if (source != SelectedAudioSource.LOCAL_URI) {
        if (runtimeUri.authority != profile || runtimeUri.scheme != AndroidPlaybackSourceResolver.VAULT_SCHEME ||
            runtimeUri.pathSegments.size != 2 || runtimeUri.pathSegments.first() != "audio-variants") return null
        return "vault:${runtimeUri.lastPathSegment}"
    }
    // A replacement may have the same size, URI and tags. Never rely on the cached import hash.
    return withContext(Dispatchers.IO) {
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            context.contentResolver.openInputStream(runtimeUri)?.use { file ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    ensureActive()
                    val n = file.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
                "sha256:${digest.digest().toHexString()}"
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { null }
    }
}

internal fun ResolvedPlaybackSource.originalDuration(context: Context, fallback: Long?): Long? {
    if (source != SelectedAudioSource.LOCAL_URI) return fallback
    val retriever = MediaMetadataRetriever()
    return try {
        retriever.setDataSource(context, runtimeUri)
        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: fallback
    } catch (_: Exception) { fallback } finally { retriever.release() }
}

@UnstableApi
internal suspend fun loadMomentSource(
    context: Context, profile: String, ref: String, queueEntry: String?, position: Long, duration: Long?,
): MomentSource = withContext(Dispatchers.IO) {
    val db = AutPlayRuntime.database(context)
    val settings = applicationNonSecretSettingsStore(context).settings.first()
    check(!settings.accountSignedOut && (settings.activeServerProfileId?.value ?: "legacy-unscoped") == profile)
    val track = checkNotNull(db.libraryDao().trackRef(ref))
    check(track.deletedAtMs == null && track.serverProfileId == profile)
    val source = (AndroidPlaybackSourceResolver.production(context, db)
        .resolve(LocalId(ref), System.currentTimeMillis()) as AndroidSourceResolution.Available).value
    val version = checkNotNull(source.momentVersion(context, profile))
    val metadata = db.trackMetadataDao().get(profile, ref)?.decoded()
    val trim = playbackMeasurements(metadata?.payload, source, profile)?.window
    val old = queueEntry?.let { MomentClip.decode(db.queueDao().entry(it)?.moment) }
    val ms = trim?.durationMs ?: checkNotNull(source.originalDuration(context, track.rawDurationMs ?: duration))
    check(ms in 1..3_600_000L)
    val window = trim ?: PlaybackWindow(0, ms, ms)
    MomentSource(ref, version, window, ((old?.startMs ?: window.startMs) + position).coerceIn(window.startMs, window.endMs),
        source, track.rawTitle, track.rawArtist)
}
