package app.autplay.work

import androidx.work.Data
import androidx.work.Constraints
import androidx.work.NetworkType
import androidx.work.BackoffPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import app.autplay.domain.DeviceId
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Kinds of finite deferred work owned by WorkManager, never media byte transfer. */
enum class DeferredWorkKind {
    SYNC,
    LOCAL_RESCAN,
    METADATA_REFRESH,
}

/** A stable Room/domain identity that a worker can resolve after process recreation. */
sealed interface DeferredWorkSubject {
    val value: String
    val kind: String

    data class LocalAggregate(val id: LocalId) : DeferredWorkSubject {
        override val value: String = id.value
        override val kind: String = "local_aggregate"
    }

    data class Device(val id: DeviceId) : DeferredWorkSubject {
        override val value: String = id.value
        override val kind: String = "device"
    }
}

/**
 * A deliberately small WorkManager payload. Domain data stays in Room; network transport is owned
 * by P09, not this scheduling seam.
 */
data class DeferredWorkRequest(
    val kind: DeferredWorkKind,
    val subject: DeferredWorkSubject,
    val serverProfileId: ServerProfileId? = null,
)

/** Port allowing application code to schedule durable metadata/sync work without WorkManager APIs. */
interface DeferredWorkScheduler {
    suspend fun enqueue(request: DeferredWorkRequest)

    /** Join existing work, or advance a delayed retry when there is a network. */
    suspend fun enqueueManual(request: DeferredWorkRequest, networkAvailable: Boolean) = enqueue(request)

    /** Re-evaluates constraints for already queued unique work after a policy change. */
    suspend fun reconcile(request: DeferredWorkRequest) = enqueue(request)
}

// Shared across the foreground poll, manual taps and worker instances. Never hold across I/O
// with Sona. The worker rechecks its admission after an overlapping backoff replacement.
internal val syncWorkAdmission = Mutex()
internal const val MANUAL_SYNC_TAG = "autplay-manual-sync"

/** WorkManager adapter which passes only typed stable IDs through input [Data]. */
class WorkManagerDeferredWorkScheduler(
    private val workManager: WorkManager,
    private val workerClass: Class<out ListenableWorker>,
) : DeferredWorkScheduler {
    // The durable payload lives in Room. Keep one successor for edits committed during a
    // running exchange. A queued (including backed-off) worker has not read those edits yet,
    // so appending once per play/import would just replay empty bind/pull cycles on reconnect.
    // SyncWorker takes this same lock before reading the journal.
    override suspend fun enqueue(request: DeferredWorkRequest) = syncWorkAdmission.withLock {
        if (request.kind == DeferredWorkKind.SYNC) {
            val chain = workManager.getWorkInfosForUniqueWorkFlow(request.uniqueName()).first()
            if (chain.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }) {
                return@withLock
            }
        }
        enqueue(request, ExistingWorkPolicy.APPEND_OR_REPLACE)
    }

    /** Foreground polling must not accumulate a chain while offline or while sync is running. */
    suspend fun enqueueIfIdle(request: DeferredWorkRequest) = scheduleIfNeeded(request, advanceRetry = false)

    /** Upgrade queued Wi-Fi-only work without starting a second pass if it has already finished. */
    internal suspend fun restoreNetworkPolicy(request: DeferredWorkRequest) =
        scheduleIfNeeded(request, advanceRetry = false, existingOnly = true)

    override suspend fun enqueueManual(request: DeferredWorkRequest, networkAvailable: Boolean) =
        scheduleIfNeeded(request, advanceRetry = networkAvailable, manual = true)

    private suspend fun scheduleIfNeeded(
        request: DeferredWorkRequest, advanceRetry: Boolean, existingOnly: Boolean = false, manual: Boolean = false,
    ) =
        syncWorkAdmission.withLock {
            val active = workManager.getWorkInfosForUniqueWorkFlow(request.uniqueName())
                .first().filterNot { it.state.isFinished }
            if (active.isEmpty()) {
                if (!existingOnly) enqueue(request, ExistingWorkPolicy.KEEP, manual)
                return@withLock
            }
            // Blocked successors represent edits already in Room. If the head is waiting for
            // backoff, a fresh sync can drain them all. Never replace a running exchange.
            if (request.kind != DeferredWorkKind.SYNC || active.any { it.state == WorkInfo.State.RUNNING }) return@withLock
            val queued = active.singleOrNull { it.state == WorkInfo.State.ENQUEUED } ?: return@withLock
            val legacyRestriction = queued.constraints.requiredNetworkType == NetworkType.UNMETERED
            val delayed = queued.runAttemptCount > 0 && queued.nextScheduleTimeMillis > System.currentTimeMillis()
            if (legacyRestriction || (advanceRetry && delayed)) enqueue(request, ExistingWorkPolicy.REPLACE, manual)
        }

    override suspend fun reconcile(request: DeferredWorkRequest) = enqueueIfIdle(request)

    private suspend fun enqueue(request: DeferredWorkRequest, policy: ExistingWorkPolicy, manual: Boolean = false) {
        val workRequest = OneTimeWorkRequest.Builder(workerClass)
            .setInputData(request.toInputData())
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, java.time.Duration.ofSeconds(10))
            .addTag("autplay-deferred-${request.kind.name.lowercase()}")
            .apply { if (manual && request.kind == DeferredWorkKind.SYNC) addTag(MANUAL_SYNC_TAG) }
            .build()
        workManager.enqueueUniqueWork(
            request.uniqueName(),
            policy,
            workRequest,
        ).await()
    }
}

/** Parses the stable-ID-only input supplied by [WorkManagerDeferredWorkScheduler]. */
object DeferredWorkInput {
    fun read(data: Data): DeferredWorkRequest? = runCatching {
        val kind = DeferredWorkKind.valueOf(data.getString(KEY_KIND) ?: return null)
        val subjectValue = data.getString(KEY_SUBJECT_VALUE) ?: return null
        val subject = when (data.getString(KEY_SUBJECT_KIND)) {
            SUBJECT_LOCAL_AGGREGATE -> DeferredWorkSubject.LocalAggregate(LocalId(subjectValue))
            SUBJECT_DEVICE -> DeferredWorkSubject.Device(DeviceId(subjectValue))
            else -> return null
        }
        DeferredWorkRequest(
            kind = kind,
            subject = subject,
            serverProfileId = data.getString(KEY_SERVER_PROFILE_ID)?.let(::ServerProfileId),
        )
    }.getOrNull()

    internal const val KEY_KIND = "autplay.work.kind"
    internal const val KEY_SUBJECT_KIND = "autplay.work.subject_kind"
    internal const val KEY_SUBJECT_VALUE = "autplay.work.subject_value"
    internal const val KEY_SERVER_PROFILE_ID = "autplay.work.server_profile_id"
    internal const val SUBJECT_LOCAL_AGGREGATE = "local_aggregate"
    internal const val SUBJECT_DEVICE = "device"
}

private fun DeferredWorkRequest.toInputData(): Data = Data.Builder()
    .putString(DeferredWorkInput.KEY_KIND, kind.name)
    .putString(DeferredWorkInput.KEY_SUBJECT_KIND, subject.kind)
    .putString(DeferredWorkInput.KEY_SUBJECT_VALUE, subject.value)
    .apply { serverProfileId?.let { putString(DeferredWorkInput.KEY_SERVER_PROFILE_ID, it.value) } }
    .build()

internal fun DeferredWorkRequest.uniqueName(): String = buildString {
    append("autplay-deferred-")
    append(kind.name.lowercase())
    append('-')
    append(subject.kind)
    append('-')
    append(subject.value)
    serverProfileId?.let { append('-').append(it.value) }
}
