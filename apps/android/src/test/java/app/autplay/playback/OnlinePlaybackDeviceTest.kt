package app.autplay.playback

import app.autplay.application.playback.OnlinePlaybackCheckpoint
import app.autplay.application.playback.OnlinePlaybackReply
import app.autplay.application.playback.PortablePlaybackEntry
import app.autplay.application.sync.ClientEventBinding
import app.autplay.domain.DeviceId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class OnlinePlaybackDeviceTest {
    @Test fun transferWaitsForPauseAndKeepsTheLastQueuePosition() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val first = binding(1)
            val second = binding(2)
            val entryId = uuid(10)
            val queue = OnlinePlaybackCheckpoint(listOf(
                PortablePlaybackEntry(entryId, uuid(11), uuid(12), "Track", "Artist"),
            ), entryId, 86_000)
            val startedHere = CompletableDeferred<Unit>()
            val busy = CompletableDeferred<Unit>()
            val paused = CompletableDeferred<Unit>()
            val resumedThere = CompletableDeferred<OnlinePlaybackCheckpoint>()
            var grantedTo: ClientEventBinding? = null
            var requesting = false
            var firstPlaying = false
            var restored: OnlinePlaybackCheckpoint? = null
            var last: OnlinePlaybackCheckpoint? = null
            fun reply(state: String) = OnlinePlaybackReply(state, "Phone", uuid(3), 12_000, last)

            suspend fun call(owner: ClientEventBinding, action: String?, token: String?,
                checkpoint: OnlinePlaybackCheckpoint?): OnlinePlaybackReply = when (action) {
                "acquire" -> {
                    if (grantedTo == null) {
                        grantedTo = owner
                        last = checkpoint
                        reply("granted")
                    } else reply("busy")
                }
                "checkpoint" -> if (requesting) reply("yield") else reply("granted")
                "release" -> {
                    assertEquals(first, owner)
                    assertEquals(uuid(3), token)
                    assertFalse(firstPlaying)
                    last = checkpoint
                    grantedTo = null
                    reply("idle")
                }
                "transfer" -> if (grantedTo == first) {
                    requesting = true
                    reply("pending")
                } else {
                    grantedTo = owner
                    reply("granted")
                }
                else -> reply("idle")
            }

            val from = OnlinePlaybackDevice(scope, { first }, { uuid(20) }, { true },
                System::currentTimeMillis, { firstPlaying },
                { firstPlaying = false; paused.complete(Unit) },
                { firstPlaying = true; startedHere.complete(Unit) },
                { if (firstPlaying) queue.copy(positionMs = 80_000) else queue },
                { _, _ -> false }, ::call, {},
            )
            val to = OnlinePlaybackDevice(scope, { second }, { uuid(21) }, { true },
                System::currentTimeMillis, { false }, {},
                { resumedThere.complete(requireNotNull(restored)) }, { null },
                { received, _ -> restored = received; true }, ::call,
                { if (it.otherDevice != null && !it.transferring) busy.complete(Unit) },
            )
            scope.launch { from.monitor() }
            from.start()
            withTimeout(3_000) { startedHere.await() }
            to.start()
            withTimeout(3_000) { busy.await() }
            assertTrue(firstPlaying)
            to.transfer()
            assertEquals(queue, withTimeout(6_000) { resumedThere.await() })
            assertTrue(paused.isCompleted)
            assertFalse(firstPlaying)
            assertEquals(second, grantedTo)
        } finally {
            scope.cancel()
        }
    }

    @Test fun offlinePlaybackNeverNeedsTheAccountLease() = runBlocking {
        var played = false
        val owner = binding(1)
        val device = OnlinePlaybackDevice(this, { owner }, { uuid(20) }, { false },
            System::currentTimeMillis, { played }, {}, { played = true }, { null },
            { _, _ -> false }, { _, _, _, _ -> error("Offline player contacted Sona") }, {},
        )
        device.start()
        assertTrue(played)
    }

    private fun binding(device: Long) =
        ClientEventBinding(UserId(uuid(50)), DeviceId(uuid(device)), ServerProfileId(uuid(51)))

    private fun uuid(value: Long) = UUID(0, value).toString()
}
