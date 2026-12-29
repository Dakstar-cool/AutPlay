package app.autplay.work

import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import app.autplay.application.portableaccount.DeferredLogout
import app.autplay.application.portableaccount.DeferredLogoutQueue
import app.autplay.application.portableaccount.DeferredLogoutTransport
import app.autplay.data.security.AndroidKeystoreCredentialStore
import app.autplay.data.settings.applicationNonSecretSettingsStore
import java.time.Duration
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

private const val LOGOUT_TAG = "autplay-logout:"

// The first worker's ID is the signed operation ID, including jobs from older installations.
// Each daily successor gets a new WorkManager ID and carries the original opaque ID as a tag.
private fun operationId(id: UUID, tags: Set<String>): UUID =
    tags.firstOrNull { it.startsWith(LOGOUT_TAG) }?.let { UUID.fromString(it.removePrefix(LOGOUT_TAG)) } ?: id

/** WorkManager persists only a random ID. The signed request stays encrypted, independently of login. */
class DeferredLogoutWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val debug = (applicationContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
            val operation = operationId(id, tags)
            val finished = DeferredLogout.deliver(
                operation, AndroidKeystoreCredentialStore(applicationContext),
                applicationNonSecretSettingsStore(applicationContext),
                scheduleAt = { due ->
                    WorkManagerDeferredLogoutQueue(applicationContext).scheduleNext(operation, id, due)
                },
                send = DeferredLogoutTransport(debug)::deliver,
            )
            if (finished) Result.success() else Result.retry()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Result.retry()
        }
    }
}

class WorkManagerDeferredLogoutQueue(context: Context) : DeferredLogoutQueue {
    private val app = context.applicationContext
    private val manager get() = WorkManager.getInstance(app)

    private fun request() = OneTimeWorkRequestBuilder<DeferredLogoutWorker>()
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, Duration.ofMinutes(1))

    override suspend fun enqueue(id: UUID) {
        manager.enqueue(request().setId(id).build()).await()
    }

    internal suspend fun scheduleNext(operation: UUID, predecessor: UUID, due: Long) {
        val delay = (due - System.currentTimeMillis()).coerceAtLeast(0)
        val next = request()
            .addTag(LOGOUT_TAG + operation)
            .setInitialDelay(Duration.ofMillis(delay))
            .build()
        // A stopped predecessor can run again after its successor was durably enqueued.
        manager.enqueueUniqueWork("autplay-logout-next:$predecessor", ExistingWorkPolicy.KEEP, next).await()
    }

    // WorkManager adds the worker class tag even to jobs scheduled before queue cleanup existed.
    override suspend fun pending(): List<UUID> =
        manager.getWorkInfosByTagFlow(DeferredLogoutWorker::class.java.name).first()
            .filterNot { it.state.isFinished }.map { operationId(it.id, it.tags) }.distinct()

    override suspend fun cancel(id: UUID) {
        manager.cancelAllWorkByTag(LOGOUT_TAG + id).await()
        manager.cancelWorkById(id).await()
    }
}
