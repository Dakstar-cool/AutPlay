package app.autplay.application.playback

import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.dao.QueueDao
import app.autplay.data.local.entity.QueueSnapshotEntity
import app.autplay.application.recommendation.PersonalWaveSession
import app.autplay.application.recommendation.WavePath
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * Small presentation-facing view of the durable active queue.  It deliberately does not expose
 * queue contents: player presentation needs only the identity and mode needed to fail closed.
 */
class ActiveQueueContextRepository(
    private val queueDao: QueueDao,
    scope: CoroutineScope,
) {
    val context: StateFlow<ActiveQueueContext> = queueDao.activeSnapshot()
        // Position checkpoints do not change the path of a queue occurrence.
        .distinctUntilChanged { a, b ->
            a?.queueSnapshotId == b?.queueSnapshotId && a?.currentEntryId == b?.currentEntryId &&
                a?.queueType == b?.queueType && a?.sourceContextId == b?.sourceContextId
        }
        .map(::toContext)
        .catch { emit(ActiveQueueContext.Unavailable) }
        .stateIn(scope, SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000), ActiveQueueContext.Loading)

    private suspend fun toContext(snapshot: QueueSnapshotEntity?): ActiveQueueContext = snapshot?.let {
        val path = if (PersonalWaveSession.genreOf(it.sourceContextId) != null) {
            it.currentEntryId?.let { id -> queueDao.entry(id) }?.takeIf { row ->
                row.queueSnapshotId == it.queueSnapshotId
            }?.wavePath
        } else null
        ActiveQueueContext.Loaded(
            snapshotId = it.queueSnapshotId,
            currentEntryId = it.currentEntryId,
            queueType = it.queueType,
            sourceContextId = WavePath.contextFor(it.sourceContextId, path),
        )
    } ?: ActiveQueueContext.Absent

    companion object {
        /** Keeps QueueDao selection inside the application boundary instead of Compose. */
        fun fromDatabase(database: AutPlayDatabase, scope: CoroutineScope): ActiveQueueContextRepository =
            ActiveQueueContextRepository(database.queueDao(), scope)
    }
}
