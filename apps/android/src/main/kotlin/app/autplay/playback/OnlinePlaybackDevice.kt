package app.autplay.playback

import app.autplay.application.playback.OnlinePlaybackCheckpoint
import app.autplay.application.playback.OnlinePlaybackReply
import app.autplay.application.server.ServerFeatureHttpException
import app.autplay.application.sync.ClientEventBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

internal data class OnlinePlaybackUi(
    val otherDevice: String? = null,
    val transferring: Boolean = false,
    val error: String? = null,
)

internal class OnlinePlaybackDevice(
    private val scope: CoroutineScope,
    private val binding: () -> ClientEventBinding?,
    private val queueId: () -> String?,
    private val connected: () -> Boolean,
    private val now: () -> Long,
    private val wantsPlayback: () -> Boolean,
    private val pause: () -> Unit,
    private val play: () -> Unit,
    private val checkpoint: suspend () -> OnlinePlaybackCheckpoint?,
    private val applyCheckpoint: suspend (OnlinePlaybackCheckpoint, ClientEventBinding) -> Boolean,
    private val call: suspend (ClientEventBinding, String?, String?, OnlinePlaybackCheckpoint?) -> OnlinePlaybackReply,
    private val publish: (OnlinePlaybackUi) -> Unit,
    private val authorizationChanged: () -> Unit = {},
) {
    private data class Lease(val owner: ClientEventBinding, val id: String, val deadline: Long)

    private val operations = Mutex()
    private var lease: Lease? = null
    private var expiry: Job? = null
    private var requested: Job? = null
    var awaitingAuthorization = false
        private set(value) {
            if (field == value) return
            field = value
            authorizationChanged()
        }
    private var unsupported: ClientEventBinding? = null
    private var ui = OnlinePlaybackUi()

    fun requiresAuthorization(): Boolean =
        connected() && queueId() != null && binding()?.let { it != unsupported } == true

    // A valid grant lets the session execute the original play command. Returning SKIPPED
    // after playing synchronously can leave the requesting controller at the paused position.
    fun needsPlaybackGrant(): Boolean =
        requiresAuthorization() && binding()?.let { !lease.validFor(it) } == true

    fun start(action: () -> Unit = play) {
        startWhile({ true }, action)
    }

    /** A delayed resume can be superseded without changing either account or queue. */
    fun startWhile(current: () -> Boolean, action: () -> Unit): Job? {
        if (!current()) return null
        val owner = binding()
        val snapshot = queueId()
        if (!requiresAuthorization() || owner == null || snapshot == null || lease.validFor(owner)) {
            action()
            return null
        }
        val previous = requested
        val attempt = scope.launch(start = CoroutineStart.LAZY) {
            operations.withLock {
                fun stillCurrent() = isActive && binding() == owner && queueId() == snapshot && current()
                if (!stillCurrent()) return@withLock
                val details = if (connected()) readCheckpoint() else null
                if (!stillCurrent()) return@withLock
                // The network can disappear while waiting for the monitor or reading Room.
                // Use the same offline path as a play command issued after disconnection.
                if (!connected()) {
                    action()
                    return@withLock
                }
                val sent = now()
                val response = request(owner, "acquire", details = details)
                // A cancelled socket can surface as IOException while the device goes offline.
                // Never let that cancelled acquire enter the offline start path.
                if (!stillCurrent()) return@withLock
                if (accept(owner, response, sent) || unsupported == owner || !connected()) {
                    update(OnlinePlaybackUi())
                    action()
                } else {
                    showConflict(response)
                    if (response == null) update(ui.copy(error = "connection"))
                }
            }
        }
        // A replaced request must not let optional traffic through during its successor.
        requested = attempt
        previous?.cancel()
        awaitingAuthorization = true
        attempt.invokeOnCompletion {
            scope.launch {
                if (requested === attempt) awaitingAuthorization = false
            }
        }
        attempt.start()
        return attempt
    }

    fun cancelStart() {
        requested?.cancel()
        requested = null
        awaitingAuthorization = false
    }

    fun transfer() {
        val owner = binding() ?: return
        if (!connected() || ui.transferring) return
        cancelStart()
        update(ui.copy(transferring = true, error = null))
        requested = scope.launch {
            try {
                operations.withLock {
                    var failure = "connection"
                    repeat(18) {
                        if (binding() != owner || !connected()) return@withLock
                        val sent = now()
                        val response = request(owner, "transfer")
                        if (response?.state == "pending") {
                            delay(650)
                        } else {
                            if (accept(owner, response, sent)) {
                                val received = response?.checkpoint
                                if (received != null && applyCheckpoint(received, owner) && lease.validFor(owner)) {
                                    update(OnlinePlaybackUi())
                                    play()
                                    return@withLock
                                }
                                // The local queue was never adopted. Leave the source checkpoint available for retry.
                                release(saveCheckpoint = false)
                                failure = "track"
                            } else if (response?.state == "empty") {
                                failure = "track"
                            } else if (response?.state == "busy") {
                                showConflict(response)
                                failure = "busy"
                            }
                            update(ui.copy(error = failure))
                            return@withLock
                        }
                    }
                    update(ui.copy(error = failure))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                operations.withLock { release(saveCheckpoint = false) }
                update(ui.copy(error = "connection"))
            } finally {
                update(ui.copy(transferring = false))
            }
        }
    }

    suspend fun monitor() {
        while (scope.isActive) {
            delay(2_000)
            if (requested?.isActive == true) continue
            operations.withLock {
                val owner = binding()
                if (owner == null || !connected()) {
                    forgetLease()
                    update(OnlinePlaybackUi())
                    return@withLock
                }
                if (owner == unsupported) return@withLock
                val current = lease
                if (current != null) {
                    if (current.owner != owner || queueId() == null || !wantsPlayback()) {
                        release()
                        return@withLock
                    }
                    val sent = now()
                    val response = request(owner, "checkpoint", current.id, readCheckpoint())
                    if (response?.state == "yield") {
                        pause()
                        release()
                    } else if (response?.state == "lost") {
                        pause()
                        forgetLease()
                    } else {
                        accept(owner, response, sent)
                    }
                } else if (queueId() != null && wantsPlayback()) {
                    // A device can return online while an ordinary local track is already playing.
                    pause()
                    start()
                } else {
                    showConflict(request(owner))
                }
            }
        }
    }

    private fun Lease?.validFor(owner: ClientEventBinding): Boolean =
        this != null && this.owner == owner && deadline > now()

    private fun accept(owner: ClientEventBinding, result: OnlinePlaybackReply?, sent: Long): Boolean {
        if (result?.state != "granted" || owner != binding()) return false
        val id = result.leaseId ?: return false
        val duration = result.leaseMs?.takeIf { it in 1_000..60_000 } ?: return false
        // Subtract a margin and start at send time so a delayed response cannot extend playback.
        val next = Lease(owner, id, sent + duration - 350)
        if (!next.validFor(owner)) return false
        lease = next
        expiry?.cancel()
        expiry = scope.launch {
            delay((next.deadline - now()).coerceAtLeast(0))
            if (lease != next) return@launch
            if (binding() == owner && requiresAuthorization() && wantsPlayback()) {
                pause()
                update(ui.copy(error = "connection"))
            }
            forgetLease()
        }
        return true
    }

    private suspend fun release(saveCheckpoint: Boolean = true) {
        val previous = lease ?: return
        forgetLease()
        val details = if (saveCheckpoint && binding() == previous.owner && queueId() != null) readCheckpoint() else null
        request(previous.owner, "release", previous.id, details)
    }

    private suspend fun readCheckpoint(): OnlinePlaybackCheckpoint? = try {
        checkpoint()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private fun forgetLease() {
        lease = null
        expiry?.cancel()
        expiry = null
    }

    private fun showConflict(response: OnlinePlaybackReply?) {
        when (response?.state) {
            "busy", "pending" -> update(ui.copy(otherDevice = response.deviceName ?: "", error = ui.error))
            "idle", "local" -> update(ui.copy(otherDevice = null))
        }
    }

    private fun update(value: OnlinePlaybackUi) {
        if (ui == value) return
        ui = value
        publish(value)
    }

    private suspend fun request(
        owner: ClientEventBinding,
        action: String? = null,
        leaseId: String? = null,
        details: OnlinePlaybackCheckpoint? = null,
    ): OnlinePlaybackReply? = try {
        withTimeoutOrNull(3_500) { call(owner, action, leaseId, details) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: ServerFeatureHttpException) {
        if (error.status == 404) unsupported = owner
        null
    } catch (_: Exception) {
        null
    }
}
