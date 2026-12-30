package app.autplay.work

import android.content.Context
import androidx.work.*
import app.autplay.AutPlayRuntime
import app.autplay.application.library.ArtworkCache
import app.autplay.data.settings.applicationNonSecretSettingsStore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/** No network constraint: cleanup and preservation of existing release covers work offline. */
class ArtworkMaintenanceWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val daily = inputData.getBoolean("daily", false)
        if (!daily) pending.set(false)
        val context = applicationContext
        return try {
            ArtworkCache(context.filesDir, context.cacheDir).trim(AutPlayRuntime.database(context))
            if (daily) {
                applicationNonSecretSettingsStore(context).settings.first().activeServerProfileId?.let {
                    TrackMetadataWork.artwork(context, it.value)
                }
            }
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }

    companion object {
        private val pending = AtomicBoolean()

        fun start(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "artwork-daily", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<ArtworkMaintenanceWorker>(1, TimeUnit.DAYS)
                    .setInputData(workDataOf("daily" to true))
                    .setInitialDelay(15, TimeUnit.SECONDS).build(),
            )
        }

        // Coalesce bursts. A write during a pass queues a successor, not another parallel scan.
        internal fun afterWrite(context: Context) {
            if (!pending.compareAndSet(false, true)) return
            try {
                WorkManager.getInstance(context).enqueueUniqueWork(
                    "artwork-trim", ExistingWorkPolicy.APPEND_OR_REPLACE,
                    OneTimeWorkRequestBuilder<ArtworkMaintenanceWorker>().setInitialDelay(20, TimeUnit.SECONDS).build(),
                )
            } catch (_: IllegalStateException) {
                pending.set(false)
            }
        }
    }
}
