package app.autplay.work

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import app.autplay.AutPlayRuntime
import app.autplay.application.artist.artistSearchKey
import app.autplay.application.artist.musicSearchKey
import app.autplay.application.download.DownloadIntentRepository
import app.autplay.application.library.decoded
import app.autplay.application.library.names
import app.autplay.application.server.InternetMusicCandidate
import app.autplay.application.server.ServerFeatureHttpException
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.LocalId
import app.autplay.download.DownloadStorageClass
import java.io.IOException
import java.time.Duration
import kotlin.math.abs
import kotlinx.coroutines.flow.first

/** Acquires only an unambiguous match, then hands the original track to the normal download queue. */
@androidx.annotation.OptIn(UnstableApi::class)
class TrackAudioRecoveryWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val trackId = inputData.getString("track") ?: return Result.failure()
        val settings = applicationNonSecretSettingsStore(applicationContext).settings
        val active = settings.first()
        val profile = active.activeServerProfileId ?: return Result.failure()
        val user = active.activeUserId ?: return Result.failure()
        val device = active.deviceId ?: return Result.failure()
        if (active.accountSignedOut || profile.value != inputData.getString("profile") ||
            user.value != inputData.getString("user")) return Result.failure()
        val binding = ClientEventBinding(user, device, profile)
        val database = AutPlayRuntime.database(applicationContext)
        val track = database.libraryDao().trackRef(trackId)
            ?.takeIf { it.serverProfileId == profile.value && it.deletedAtMs == null }
            ?: return Result.failure()
        val server = AutPlayRuntime.serverFeatures(applicationContext, binding)
        return try {
            val vaultVariant = track.serverUserTrackRefId?.let { server.playbackVariantId(it) }
            val variant = if (vaultVariant != null) {
                vaultVariant
            } else {
                val description = database.trackMetadataDao().get(profile.value, trackId)?.decoded()
                val names = description.names(track.rawTitle, track.rawArtist)
                val title = names.title?.takeIf(String::isNotBlank) ?: return Result.failure()
                val artist = names.artist?.takeIf(String::isNotBlank) ?: return Result.failure()
                val duration = track.rawDurationMs ?: track.localRecordingId?.let {
                    database.catalogProjectionDao().recording(it)?.durationMs
                }
                val search = server.searchInternetMusic("$artist $title".take(200), id.toString(), null)
                val candidate = matchTrackAudio(search.candidates, title, artist, duration)
                    ?: return Result.failure()
                val selected = server.selectInternetMusic(search.id, candidate.id)
                val acquisition = server.internetMusicStatus(selected.id)
                when (acquisition.state) {
                    "READY" -> acquisition.variantId ?: return Result.failure()
                    "FAILED" -> return Result.failure()
                    else -> return retryOrFail()
                }
            }

            val latest = settings.first()
            if (latest.accountSignedOut || latest.activeServerProfileId != profile ||
                latest.activeUserId != user || latest.deviceId != device) return Result.failure()
            DownloadIntentRepository(applicationContext, database).requestVaultDownload(
                LocalId(trackId), profile, variant, DownloadStorageClass.USER_DOWNLOAD, System.currentTimeMillis(),
            )
            Result.success()
        } catch (error: ServerFeatureHttpException) {
            val retryable = error.retryable ?: (error.status == 429 || error.status >= 500)
            if (retryable && error.errorCode != "music_search_disabled") retryOrFail() else Result.failure()
        } catch (_: IOException) {
            retryOrFail()
        }
    }

    private fun retryOrFail(): Result = if (runAttemptCount < 60) Result.retry() else Result.failure()
}

internal object TrackAudioRecoveryWork {
    private const val TAG = "recover-track-audio"
    const val TRACK_TAG = "$TAG:track:"
    fun accountTag(binding: ClientEventBinding) = "$TAG:${binding.serverProfileId.value}:${binding.userId.value}"
    fun name(binding: ClientEventBinding, trackId: String) = "${accountTag(binding)}:$trackId"

    fun enqueue(context: Context, binding: ClientEventBinding, trackId: String) {
        val request = OneTimeWorkRequestBuilder<TrackAudioRecoveryWorker>()
            .addTag(accountTag(binding))
            .addTag("$TRACK_TAG$trackId")
            .setInputData(workDataOf("profile" to binding.serverProfileId.value, "user" to binding.userId.value, "track" to trackId))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.LINEAR, Duration.ofSeconds(15))
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(name(binding, trackId), ExistingWorkPolicy.KEEP, request)
    }
}

internal fun matchTrackAudio(
    candidates: List<InternetMusicCandidate>,
    title: String,
    artist: String,
    durationMs: Long?,
): InternetMusicCandidate? {
    val titleKey = musicSearchKey(title)
    val artistKey = artistSearchKey(artist)
    val exact = candidates.filter { musicSearchKey(it.title) == titleKey && artistSearchKey(it.artist) == artistKey }
    if (durationMs == null || durationMs <= 0) return exact.singleOrNull()
    val byDifference = exact.groupBy { abs(it.durationMs - durationMs) }
    val closest = byDifference.keys.minOrNull()?.takeIf { it <= 1_000 } ?: return null
    return byDifference[closest]?.singleOrNull()
}
