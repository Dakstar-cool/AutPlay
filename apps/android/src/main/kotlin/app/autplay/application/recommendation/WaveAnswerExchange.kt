package app.autplay.application.recommendation

import app.autplay.data.network.WaveAnswerTransport

/** Short transactions are separated from transport calls, including a lost or cancelled reply. */
internal class WaveAnswerExchange(
    private val queue: WaveAnswerQueue,
    private val transport: WaveAnswerTransport,
) {
    private var cursor = 0
    private var session: WaveAnswerSession? = null
    private var journal: String? = null

    /** Absence on a filtered page is neither permission to show a cached conflict nor an undo. */
    suspend fun review(
        start: WaveAnswerSession, expected: WaveAnswerConflict, action: WaveConflictAction,
    ): Boolean {
        val epoch = queue.journalEpoch(start) ?: return false
        if (queue.conflict(start, expected.target) != expected.remote) return false
        val raw = transport.read(start, expected.local.recordingId, expected.local.theme) ?: return false
        return queue.review(start, expected, action, raw, epoch)
    }

    suspend fun synchronize(binding: WaveAnswerBinding, refresh: Boolean): WaveAnswerSession? {
        if (!WaveQuestions.pilot || !transport.supported(binding)) return null
        val start = WaveAnswerSession(binding, true)
        val epoch = queue.journalEpoch(start) ?: return null
        if (start != session || epoch != journal) {
            cursor = 0
            session = start
            journal = epoch
        }
        // Never turn a second edit into an implicit resolution of another device's decision.
        for (target in queue.targets(start, pendingOnly = true)) {
            val request = queue.begin(start, target, epoch) ?: continue
            val reply = transport.write(start, request, epoch) ?: continue
            queue.finish(start, request, reply.status, reply.raw, epoch)
        }
        if (!refresh) return start
        // A newly paired phone has no local event IDs. Discover only this owner's answers,
        // without uploading a list of tracks, titles, or the user's playlist names.
        repeat(4) {
            val page = transport.page(start, cursor) ?: return null
            for (state in page.states) {
                val target = WaveAnswerTarget(state.mutation.recordingId, state.mutation.theme)
                if (queue.prepareRead(start, target, epoch)) {
                    queue.receive(start, target, WaveAnswerWire.encodeState(state), epoch)
                }
            }
            cursor = page.next ?: 0
            if (cursor == 0) return start
        }
        return start
    }
}
