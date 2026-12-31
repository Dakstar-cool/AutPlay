package app.autplay.work

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.autplay.AutPlayRuntime
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.sync.SyncBindingInitializer
import app.autplay.application.sync.SyncRunOutcome
import app.autplay.application.sync.requiresJournalReview
import app.autplay.application.sync.syncNetworkErrorCode
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.LocalId
import java.io.IOException
import java.util.concurrent.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock

/** Durable P09 coordinator entry point; input holds no payload, token, URL, or cursor. */
class SyncWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val request = DeferredWorkInput.read(inputData) ?: return Result.failure()
        if (request.kind != DeferredWorkKind.SYNC || request.serverProfileId == null) return Result.failure()
        val admitted = syncWorkAdmission.withLock {
            WorkManager.getInstance(applicationContext).getWorkInfoByIdFlow(id).first()?.state == WorkInfo.State.RUNNING
        }
        if (!admitted) return Result.success()
        val settings = applicationNonSecretSettingsStore(applicationContext).settings.first()
        val user = settings.activeUserId ?: return Result.success()
        val device = settings.deviceId ?: return Result.success()
        if (settings.accountSignedOut || settings.activeServerProfileId != request.serverProfileId ||
            request.subject != DeferredWorkSubject.Device(device)) return Result.success()
        return try {
            val database = AutPlayRuntime.database(applicationContext)
            // A new play or edit also schedules durable work. Do not retry an
            // incompatible epoch on every change while waiting for device review.
            // WorkManager retains tags on a resumed or retried work request. An
            // explicit tap permits one probe, not another probe after a restart.
            if ((MANUAL_SYNC_TAG !in tags || runAttemptCount > 0) &&
                database.syncDao().runtimeStatus(request.serverProfileId.value)?.lastErrorCode.requiresJournalReview()) {
                return Result.failure()
            }
            val initial = ClientEventBinding(user, device, request.serverProfileId)
            val cursor = SyncBindingInitializer(database).ensure(initial)
            val binding = initial.copy(journalEpoch = LocalId(cursor.journalEpoch))
            when (AutPlayRuntime.syncCoordinator(applicationContext, binding).runForWorker(binding)) {
                SyncRunOutcome.COMPLETE, SyncRunOutcome.SUPERSEDED -> Result.success()
                SyncRunOutcome.RETRY -> Result.retry()
                SyncRunOutcome.CONTINUE -> {
                    // The preceding pages are committed. Chain a fresh bounded worker without
                    // exponential failure backoff so large first snapshots can finish in time.
                    AutPlayRuntime.syncScheduler(applicationContext).enqueue(request)
                    Result.success()
                }
            }
        } catch (error: Exception) {
            when (syncWorkerErrorDisposition(error)) {
                SyncWorkerErrorDisposition.CANCEL -> throw error
                SyncWorkerErrorDisposition.FAILURE -> Result.failure()
                SyncWorkerErrorDisposition.RETRY -> Result.retry()
            }
        }
    }
}

internal enum class SyncWorkerErrorDisposition { CANCEL, FAILURE, RETRY }

internal fun syncWorkerErrorDisposition(error: Exception): SyncWorkerErrorDisposition = when {
    error is CancellationException -> SyncWorkerErrorDisposition.CANCEL
    error is IOException && syncNetworkErrorCode(error) == "SYNC_TRUST_ERROR" -> SyncWorkerErrorDisposition.FAILURE
    error is IOException -> SyncWorkerErrorDisposition.RETRY
    error is IllegalStateException && error.message.requiresJournalReview() -> SyncWorkerErrorDisposition.FAILURE
    error is IllegalStateException && error.message == "SYNC_PAGE_STALLED" -> SyncWorkerErrorDisposition.FAILURE
    error is IllegalStateException && terminalServerWorkError(serverWorkErrorCode(error)) ->
        SyncWorkerErrorDisposition.FAILURE
    else -> SyncWorkerErrorDisposition.RETRY
}
