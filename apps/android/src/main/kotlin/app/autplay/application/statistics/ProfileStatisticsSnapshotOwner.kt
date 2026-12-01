package app.autplay.application.statistics

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

data class OwnerProfileStatisticsState(
    val snapshot: OwnerProfileStatistics? = null,
    val loading: Boolean = false,
    val refreshFailed: Boolean = false,
    val accountBased: Boolean = false,
)

/** Remember one owner per profile identity and keep its last completed read visible. */
class ProfileStatisticsSnapshotOwner(
    private val scope: CoroutineScope,
    private val profileId: String?,
    private val accountBased: Boolean = false,
    private val load: suspend (String?) -> OwnerProfileStatistics,
) {
    private val mutableState = MutableStateFlow(OwnerProfileStatisticsState(accountBased = accountBased))
    val state: StateFlow<OwnerProfileStatisticsState> = mutableState.asStateFlow()
    private var refreshJob: Job? = null
    private var cacheJob: Job? = null
    private var closed = false

    /** UI commands are serialized on its scope; repeated taps while loading coalesce into one read. */
    fun refresh() = refreshWith { load(profileId) }

    fun refreshWith(readSnapshot: suspend () -> OwnerProfileStatistics) {
        if (closed || mutableState.value.loading) return
        cacheJob?.cancel()
        val previous = mutableState.value.snapshot
        mutableState.value = OwnerProfileStatisticsState(snapshot = previous, loading = true,
            accountBased = previous?.accountId != null)
        refreshJob = scope.launch {
            try {
                val snapshot = readSnapshot()
                coroutineContext.ensureActive()
                if (!closed) mutableState.value = OwnerProfileStatisticsState(snapshot = snapshot, accountBased = snapshot.accountId != null)
            } catch (cancelled: CancellationException) {
                if (!closed) mutableState.value = OwnerProfileStatisticsState(snapshot = previous, accountBased = previous?.accountId != null)
                throw cancelled
            } catch (_: Exception) {
                if (!closed) mutableState.value = OwnerProfileStatisticsState(snapshot = previous, refreshFailed = true, accountBased = previous?.accountId != null)
            }
        }
    }

    /** New listening facts and genre corrections can update the open card quietly. */
    fun refreshFromCache(readSnapshot: suspend () -> OwnerProfileStatistics) {
        if (closed || mutableState.value.loading || cacheJob?.isActive == true) return
        cacheJob = scope.launch {
            try {
                val snapshot = readSnapshot()
                coroutineContext.ensureActive()
                val current = mutableState.value
                val previous = current.snapshot
                val genreCorrection = previous != null && snapshot.accountId == previous.accountId &&
                    snapshot.throughMs >= previous.throughMs && snapshot.listenedMs == previous.listenedMs &&
                    snapshot.topGenres != previous.topGenres
                if (!closed && (previous == null || snapshot.listenedMs > previous.listenedMs || genreCorrection)) {
                    mutableState.value = current.copy(
                        snapshot = snapshot, refreshFailed = false, accountBased = snapshot.accountId != null,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep the visible snapshot and let an explicit refresh report failures.
            }
        }
    }

    /** Dispose when the owning profile changes so a late old-profile result cannot be displayed. */
    fun close() {
        closed = true
        refreshJob?.cancel()
        cacheJob?.cancel()
    }
}
