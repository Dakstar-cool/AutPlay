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
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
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

    @Test fun unavailableTransferDoesNotReplaceTheRemoteCheckpointWithTheIdleLocalQueue() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val source = OnlinePlaybackCheckpoint(listOf(
                PortablePlaybackEntry(uuid(10), uuid(11), uuid(12), "Source", "Artist"),
            ), uuid(10), 14_000, waveMode = "GENERAL", genre = "calm")
            val local = source.copy(positionMs = 900, genre = "rock")
            var saved = source
            var available = false
            val failed = CompletableDeferred<Unit>()
            val resumed = CompletableDeferred<Unit>()
            val received = mutableListOf<OnlinePlaybackCheckpoint>()
            val player = OnlinePlaybackDevice(scope, { binding(2) }, { uuid(20) }, { true },
                System::currentTimeMillis, { false }, {}, { resumed.complete(Unit) }, { local },
                { checkpoint, _ -> received += checkpoint; available },
                { _, action, _, checkpoint ->
                    when (action) {
                        "transfer" -> OnlinePlaybackReply("granted", null, uuid(3), 12_000, saved)
                        "release" -> {
                            if (checkpoint != null) saved = checkpoint
                            OnlinePlaybackReply("idle", null, null, null, null)
                        }
                        else -> error("unexpected command")
                    }
                },
                { if (!it.transferring && it.error == "track") failed.complete(Unit) },
            )
            player.transfer()
            withTimeout(3_000) { failed.await() }
            assertFalse(resumed.isCompleted)
            assertEquals(source, saved)
            available = true
            player.transfer()
            withTimeout(3_000) { resumed.await() }
            assertEquals(listOf(source, source), received)
        } finally { scope.cancel() }
    }

    @Test fun cancelAndDeniedStartEachReleaseAuthorizationWithoutPlaying() = runBlocking {
        val changes = mutableListOf<Boolean>()
        val entered = CompletableDeferred<Unit>()
        val denied = CompletableDeferred<Unit>()
        var conflict: String? = null
        var starts = 0
        lateinit var device: OnlinePlaybackDevice
        device = OnlinePlaybackDevice(this, { binding(1) }, { uuid(20) }, { true },
            System::currentTimeMillis, { false }, {}, { starts++ }, { null }, { _, _ -> false },
            { _, action, _, _ ->
                assertEquals("acquire", action)
                if (entered.complete(Unit)) awaitCancellation()
                OnlinePlaybackReply("busy", "Other phone", null, null, null)
            },
            { conflict = it.otherDevice },
            authorizationChanged = {
                changes += device.awaitingAuthorization
                if (!device.awaitingAuthorization && conflict != null) denied.complete(Unit)
            },
        )
        assertFalse(device.awaitingAuthorization)
        device.start()
        assertTrue(device.awaitingAuthorization)
        withTimeout(2_000) { entered.await() }
        device.cancelStart()
        device.cancelStart()
        assertFalse(device.awaitingAuthorization)
        assertEquals(listOf(true, false), changes)

        device.start()
        assertTrue(device.awaitingAuthorization)
        withTimeout(2_000) { denied.await() }
        assertEquals("Other phone", conflict)
        assertFalse(device.awaitingAuthorization)
        assertEquals(listOf(true, false, true, false), changes)
        assertEquals(0, starts)
    }

    @Test fun disconnectWhileCancellingAnAcquireCannotFallBackToLateOfflinePlay() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        var connected = true
        var starts = 0
        val device = OnlinePlaybackDevice(this, { binding(1) }, { uuid(20) }, { connected },
            System::currentTimeMillis, { false }, {}, { starts++ }, { null }, { _, _ -> false },
            { _, _, _, _ ->
                entered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                    throw java.io.IOException("socket closed")
                }
            }, {},
        )
        device.start()
        withTimeout(2_000) { entered.await() }
        connected = false
        device.cancelStart()
        withTimeout(2_000) { cancelled.await() }
        yield()
        assertEquals(0, starts)
        device.start()
        assertEquals(1, starts)
    }

    @Test fun rapidRestartsKeepAuthorizationPendingUntilOnlyTheLatestStartPlays() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val events = mutableListOf<String>()
            val first = CompletableDeferred<Unit>()
            val replacement = CompletableDeferred<Unit>()
            val grant = CompletableDeferred<Unit>()
            val released = CompletableDeferred<Unit>()
            var calls = 0
            lateinit var device: OnlinePlaybackDevice
            device = OnlinePlaybackDevice(scope, { binding(1) }, { uuid(20) }, { true },
                System::currentTimeMillis, { false }, {}, { events += "play" }, { null }, { _, _ -> false },
                { _, _, _, _ ->
                    calls++
                    if (first.complete(Unit)) awaitCancellation()
                    replacement.complete(Unit)
                    grant.await()
                    OnlinePlaybackReply("granted", null, uuid(3), 12_000, null)
                }, {},
                authorizationChanged = {
                    if (device.awaitingAuthorization) events += "waiting" else {
                        events += "released"
                        released.complete(Unit)
                    }
                },
            )
            device.start { events += "obsolete" }
            withTimeout(2_000) { first.await() }
            // Replace both an in-flight call and its queued successor before that successor can run.
            device.start { events += "superseded" }
            device.start()
            withTimeout(2_000) { replacement.await() }
            yield() // Let completion callbacks from both cancelled jobs run while the new call is held.
            assertTrue(device.awaitingAuthorization)
            assertEquals(listOf("waiting"), events)
            grant.complete(Unit)
            withTimeout(2_000) { released.await() }
            assertFalse(device.awaitingAuthorization)
            assertEquals(listOf("waiting", "play", "released"), events)
            assertEquals(2, calls)
        } finally { scope.cancel() }
    }

    @Test fun onlyAnUnexpiredGrantForThisOwnerAllowsDirectSessionResume() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            var owner = binding(1)
            var now = 100L
            var starts = 0
            var requests = 0
            val granted = CompletableDeferred<Unit>()
            val device = OnlinePlaybackDevice(scope, { owner }, { uuid(20) }, { true },
                { now }, { false }, {}, { starts++; granted.complete(Unit) }, { null }, { _, _ -> false },
                { _, _, _, _ ->
                    requests++
                    OnlinePlaybackReply("granted", null, uuid(3), 12_000, null)
                }, {},
            )
            assertTrue(device.needsPlaybackGrant())
            device.start()
            withTimeout(2_000) { granted.await() }
            assertTrue(device.requiresAuthorization())
            assertFalse(device.needsPlaybackGrant())
            owner = binding(2)
            assertTrue(device.needsPlaybackGrant())
            owner = binding(1)
            now = 11_749L
            assertFalse(device.needsPlaybackGrant())
            now++
            assertTrue(device.needsPlaybackGrant())
            assertEquals(1, starts)
            assertEquals(1, requests)
        } finally { scope.cancel() }
    }

    @Test fun lossOfNetworkDuringCheckpointResumesOnlyTheCurrentSelection() = runBlocking {
        for (superseded in listOf(false, true)) {
            val owner = binding(1)
            var connected = true
            var current = true
            var started = 0
            val reading = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val device = OnlinePlaybackDevice(this, { owner }, { uuid(20) }, { connected },
                System::currentTimeMillis, { false }, {}, { error("Unexpected default play") },
                { reading.complete(Unit); release.await(); null }, { _, _ -> false },
                { _, _, _, _ -> error("Disconnected player contacted Sona") }, {})
            val attempt = checkNotNull(device.startWhile({ current }) { started++ })
            withTimeout(2_000) { reading.await() }
            connected = false
            current = !superseded
            release.complete(Unit)
            attempt.join()
            assertEquals(if (superseded) 0 else 1, started)
        }
    }

    @Test fun offlinePlaybackNeverNeedsTheAccountLease() = runBlocking {
        var played = false
        val owner = binding(1)
        val device = OnlinePlaybackDevice(this, { owner }, { uuid(20) }, { false },
            System::currentTimeMillis, { played }, {}, { played = true }, { null },
            { _, _ -> false }, { _, _, _, _ -> error("Offline player contacted Sona") }, {},
        )
        assertFalse(device.needsPlaybackGrant())
        device.start()
        assertTrue(played)
    }

    private fun binding(device: Long) =
        ClientEventBinding(UserId(uuid(50)), DeviceId(uuid(device)), ServerProfileId(uuid(51)))

    private fun uuid(value: Long) = UUID(0, value).toString()
}
