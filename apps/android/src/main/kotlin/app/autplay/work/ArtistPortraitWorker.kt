package app.autplay.work

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import app.autplay.AutPlayRuntime
import app.autplay.application.artist.ArtistPortraitStore
import app.autplay.application.server.ServerFeatureHttpException
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.playback.PlaybackNetworkPriority
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

internal class ArtistPortraitWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val settings = applicationNonSecretSettingsStore(applicationContext).settings.first()
        val profile = settings.activeServerProfileId ?: return Result.success()
        val user = settings.activeUserId ?: return Result.success()
        val device = settings.deviceId ?: return Result.success()
        if (settings.accountSignedOut || profile.value != inputData.getString("profile") ||
            user.value != inputData.getString("user")) return Result.success()
        val id = inputData.getString("id") ?: return Result.failure()
        return try {
            val server = AutPlayRuntime.serverFeatures(applicationContext, ClientEventBinding(user, device, profile))
            val name = inputData.getString("artist_name")
            val mbid = if (name == null) id else {
                PlaybackNetworkPriority.current.afterAudio {
                    server.artistRanking(id, name, inputData.getString("country"), inputData.getString("note"))
                }["artist_mbid"]?.jsonPrimitive?.contentOrNull ?: return Result.success()
            }
            val photo = ArtistPortraitStore(applicationContext).load(mbid, server, pinned = true)
            if (photo == null && runAttemptCount < 2) Result.retry() else Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ServerFeatureHttpException) {
            if (error.status in setOf(429, 502, 503, 504) && runAttemptCount < 2) Result.retry() else Result.success()
        } catch (_: IOException) {
            if (runAttemptCount < 2) Result.retry() else Result.failure()
        }
    }
}
