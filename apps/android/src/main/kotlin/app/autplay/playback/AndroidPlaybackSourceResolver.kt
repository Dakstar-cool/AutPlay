package app.autplay.playback

import app.autplay.application.library.decoded
import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.exoplayer.offline.Download
import app.autplay.application.importing.ContentUriInspector
import app.autplay.application.importing.ContentUriStatus
import app.autplay.application.server.ServerFeatureHttpException
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.LocalAudioStateEntity
import app.autplay.data.settings.NonSecretSettingsStore
import app.autplay.download.MediaDownloadComponents
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

enum class SelectedAudioSource { LOCAL_URI, MEDIA3_DOWNLOAD, VAULT_STREAM }

data class ResolvedPlaybackSource(
    val trackRefId: LocalId,
    val runtimeUri: Uri,
    val source: SelectedAudioSource,
    val unavailableLocalReason: PlaybackUnavailableReason? = null,
    val localSha256: String? = null,
)

sealed interface AndroidSourceResolution {
    data class Available(val value: ResolvedPlaybackSource) : AndroidSourceResolution
    data class Unavailable(val reason: PlaybackUnavailableReason) : AndroidSourceResolution
}

/** Fresh LOCAL -> completed Media3 download -> authorized-at-open Vault selection. */
@UnstableApi
class AndroidPlaybackSourceResolver(
    context: Context,
    private val database: AutPlayDatabase,
    private val settings: NonSecretSettingsStore,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val remoteVariantLookup: suspend (ServerProfileId, String) -> String? = { _, _ -> null },
) {
    private val applicationContext = context.applicationContext
    private val inspector = ContentUriInspector(applicationContext.contentResolver)

    suspend fun resolve(trackRefId: LocalId, nowMs: Long): AndroidSourceResolution =
        withContext(ioDispatcher) { resolveOffMain(trackRefId, nowMs) }

    /** A Room completion alone cannot prove that the exact original is still on disk. */
    internal suspend fun hasDownloadedOriginal(track: String, uri: Uri): Boolean = withContext(ioDispatcher) {
        val profile = uri.authority ?: return@withContext false
        val variant = uri.lastPathSegment ?: return@withContext false
        val components = MediaDownloadComponents.get(applicationContext)
        val cache = components.downloadCache
        val key = uri.toString()
        val length = ContentMetadata.getContentLength(cache.getContentMetadata(key))
        if (length <= 0 || !cache.isCached(key, 0, length)) return@withContext false
        database.localAudioDao().downloadIntentsForTrack(track, MAX_SOURCES).any { intent ->
            if (!intent.matchesOriginal(track, profile, variant)) return@any false
            val id = intent.media3DownloadId ?: return@any false
            val download = try {
                components.downloadManager.downloadIndex.getDownload(id)
            } catch (_: java.io.IOException) {
                null
            } ?: return@any false
            download.state == Download.STATE_COMPLETED && download.request.uri == uri &&
                download.request.customCacheKey == null &&
                (download.contentLength < 0 || download.contentLength == length)
        }
    }

    private suspend fun resolveOffMain(trackRefId: LocalId, nowMs: Long): AndroidSourceResolution {
        val track = database.libraryDao().trackRef(trackRefId.value)
        val localStates = database.localAudioDao().statesForPlayback(trackRefId.value, MAX_SOURCES)
        var localFailure: PlaybackUnavailableReason? = null
        // Synced library rows and the phone import may reference the same recording separately.
        val sources = localStates + database.localAudioDao().otherAudioForRecording(trackRefId.value, MAX_SOURCES)
        for (state in sources) {
            val inspection = inspector.inspectForPlayback(state.contentUri) ?: continue
            if (inspection.status == ContentUriStatus.AVAILABLE) {
                markInspected(state, "AVAILABLE", nowMs)
                return AndroidSourceResolution.Available(
                    ResolvedPlaybackSource(trackRefId, state.contentUri.toUri(), SelectedAudioSource.LOCAL_URI,
                        localSha256 = state.localSha256?.takeIf { state.byteSize != null && state.byteSize == inspection.byteSize }?.toHexString()),
                )
            }
            val status = when (inspection.status) {
                ContentUriStatus.MISSING -> "MISSING"
                ContentUriStatus.PERMISSION_REVOKED -> "PERMISSION_REVOKED"
                ContentUriStatus.INVALID -> "MISSING"
                ContentUriStatus.AVAILABLE -> error("handled")
            }
            markInspected(state, status, nowMs)
            localFailure = when (inspection.status) {
                ContentUriStatus.MISSING, ContentUriStatus.INVALID -> PlaybackUnavailableReason.LOCAL_MISSING_AND_VAULT_UNAVAILABLE
                ContentUriStatus.PERMISSION_REVOKED -> PlaybackUnavailableReason.LOCAL_PERMISSION_REVOKED_AND_VAULT_UNAVAILABLE
                ContentUriStatus.AVAILABLE -> error("handled")
            }
        }

        val intents = database.localAudioDao().downloadIntentsForTrack(trackRefId.value, MAX_SOURCES)
        val components = MediaDownloadComponents.get(applicationContext)
        intents.firstNotNullOfOrNull { intent ->
            val id = intent.media3DownloadId ?: return@firstNotNullOfOrNull null
            components.downloadManager.downloadIndex.getDownload(id)
                ?.takeIf { it.state == Download.STATE_COMPLETED }
        }?.let { download ->
            return AndroidSourceResolution.Available(
                ResolvedPlaybackSource(
                    trackRefId,
                    download.request.uri,
                    SelectedAudioSource.MEDIA3_DOWNLOAD,
                    localFailure,
                ),
            )
        }

        val active = settings.settings.first()
        val profile = active.activeServerProfileId
        if (track != null && track.deletedAtMs == null && track.serverProfileId == (profile?.value ?: "legacy-unscoped")) {
            val tagged = database.trackMetadataDao().get(track.serverProfileId, trackRefId.value)?.decoded()
            val localUri = findPhoneRecording(applicationContext, tagged?.text("title", track.rawTitle) ?: track.rawTitle,
                tagged?.text("artist", track.rawArtist) ?: track.rawArtist, track.rawDurationMs)
            if (localUri != null && inspector.inspectForPlayback(localUri.toString())?.status == ContentUriStatus.AVAILABLE) {
                return AndroidSourceResolution.Available(ResolvedPlaybackSource(trackRefId, localUri, SelectedAudioSource.LOCAL_URI))
            }
        }
        val knownVariantId = (localStates.mapNotNull { it.serverAudioVariantId } +
            intents.mapNotNull { it.serverAudioVariantId }).firstOrNull()
        val serverTrackRefId = track?.takeIf { it.deletedAtMs == null }?.serverUserTrackRefId
        if (knownVariantId == null && serverTrackRefId != null && profile == null) {
            return AndroidSourceResolution.Unavailable(PlaybackUnavailableReason.VAULT_AUTHORIZATION_UNAVAILABLE)
        }
        val remoteVariantId = if (
            knownVariantId == null &&
            serverTrackRefId != null &&
            profile != null
        ) {
            // A re-paired device can retain a track's former profile namespace. Resolve only
            // through the active authenticated server; that endpoint still enforces ownership.
            try {
                // A slow successful response and all transport retries share one deadline.
                val result = kotlinx.coroutines.withTimeoutOrNull(8_000) {
                    Result.success(lookupVariant(profile, serverTrackRefId))
                } ?: throw java.net.SocketTimeoutException()
                result.getOrThrow()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                return AndroidSourceResolution.Unavailable(
                    if (temporaryLookupFailure(error)) PlaybackUnavailableReason.VAULT_NETWORK_UNAVAILABLE
                    else localFailure ?: PlaybackUnavailableReason.VAULT_AUTHORIZATION_UNAVAILABLE,
                )
            }
        } else {
            null
        }
        val variantId = knownVariantId ?: remoteVariantId
            ?: return AndroidSourceResolution.Unavailable(localFailure ?: PlaybackUnavailableReason.NO_AUDIO_SOURCE)
        val profileId = profile?.value
            ?: return AndroidSourceResolution.Unavailable(PlaybackUnavailableReason.VAULT_AUTHORIZATION_UNAVAILABLE)
        if (active.serverBaseUrl == null || active.streamBaseUrl == null) {
            return AndroidSourceResolution.Unavailable(PlaybackUnavailableReason.VAULT_AUTHORIZATION_UNAVAILABLE)
        }
        if (track?.serverProfileId == profileId && track.deletedAtMs == null) {
            VaultPlaybackAdmission.remember(profileId, variantId, track.serverRecordingId)
        }
        val stableUri = Uri.Builder()
            .scheme(VAULT_SCHEME)
            .authority(profileId)
            .appendPath("audio-variants")
            .appendPath(variantId)
            .build()
        return AndroidSourceResolution.Available(
            ResolvedPlaybackSource(trackRefId, stableUri, SelectedAudioSource.VAULT_STREAM, localFailure),
        )
    }

    private suspend fun lookupVariant(profile: ServerProfileId, track: String): String? {
        for (backoffMs in listOf(250L, 750L)) {
            try {
                return remoteVariantLookup(profile, track)
            } catch (error: Exception) {
                if (!temporaryLookupFailure(error)) throw error
                kotlinx.coroutines.delay(backoffMs)
            }
        }
        return remoteVariantLookup(profile, track)
    }

    private fun temporaryLookupFailure(error: Exception) = when (error) {
        is ServerFeatureHttpException -> error.status in setOf(408, 500, 502, 503, 504)
        is java.io.IOException -> error !is javax.net.ssl.SSLException &&
            error !is java.net.ProtocolException && error !is java.io.FileNotFoundException
        else -> false
    }

    private suspend fun markInspected(state: LocalAudioStateEntity, status: String, nowMs: Long) {
        if (state.status != status || state.lastVerifiedAtMs != nowMs) {
            database.localAudioDao().upsertState(
                state.copy(status = status, lastVerifiedAtMs = nowMs, updatedAtMs = nowMs),
            )
        }
    }

    companion object {
        internal fun production(context: Context, database: AutPlayDatabase) = AndroidPlaybackSourceResolver(
            context, database, app.autplay.data.settings.applicationNonSecretSettingsStore(context),
        ) { profile, track -> app.autplay.AutPlayRuntime.serverPlaybackVariantId(context, profile, track) }

        const val VAULT_SCHEME = "autplay-vault"
        private const val MAX_SOURCES = 32
    }
}
