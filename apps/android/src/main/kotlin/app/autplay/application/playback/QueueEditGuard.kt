package app.autplay.application.playback

/**
 * Snapshot ID survives add, remove and reorder. Match the displayed entry identities, including
 * repeated songs, inside the writer transaction. The liveness predicate must not do IO.
 */
class QueueEditGuard(
    private val current: String?,
    private val order: List<String>,
    private val stillCurrent: () -> Boolean,
) {
    internal fun verify(currentId: String?, entryIds: List<String>) {
        if (currentId != current || order != entryIds || !stillCurrent()) {
            throw QueueEditFailure("QUEUE_SNAPSHOT_STALE")
        }
    }

    internal fun checkLive() {
        if (!stillCurrent()) throw QueueEditFailure("QUEUE_SNAPSHOT_STALE")
    }
}
