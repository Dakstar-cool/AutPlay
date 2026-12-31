package app.autplay.work

import android.content.Context
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.sync.SyncWorkState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

data class SyncWorkSnapshot(
    val work: SyncWorkState = SyncWorkState.IDLE,
    val accountWork: SyncWorkState = SyncWorkState.IDLE,
)

/** Separate unique chains. A completed page or successful local capture cannot finish the other pass. */
fun observeSyncWork(context: Context, binding: ClientEventBinding): Flow<SyncWorkSnapshot> {
    val manager = WorkManager.getInstance(context.applicationContext)
    val request = DeferredWorkRequest(
        DeferredWorkKind.SYNC, DeferredWorkSubject.Device(binding.deviceId), binding.serverProfileId,
    )
    val account = PortableAccountWork.uniqueName(binding.userId.value, binding.serverProfileId.value)
    return combine(
        manager.getWorkInfosForUniqueWorkFlow(request.uniqueName()),
        manager.getWorkInfosForUniqueWorkFlow(account),
    ) { sync, portable ->
        SyncWorkSnapshot(sync.workState(), portable.workState())
    }.distinctUntilChanged()
}

private fun List<WorkInfo>.workState(): SyncWorkState = when {
    any { it.state == WorkInfo.State.RUNNING } -> SyncWorkState.RUNNING
    any { it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount > 0 } -> SyncWorkState.RETRY
    any { !it.state.isFinished } -> SyncWorkState.QUEUED
    any { it.state == WorkInfo.State.FAILED } -> SyncWorkState.FAILED
    else -> SyncWorkState.IDLE
}
