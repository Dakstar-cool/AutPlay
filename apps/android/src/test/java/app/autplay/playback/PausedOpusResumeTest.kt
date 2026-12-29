package app.autplay.playback

import app.autplay.application.playback.OnlinePlaybackReply
import app.autplay.application.sync.ClientEventBinding
import app.autplay.domain.DeviceId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class PausedOpusResumeTest {
    private class Fixture(val scope: CoroutineScope) {
        private fun id(n: Long) = UUID(0, n).toString()
        val binding = ClientEventBinding(UserId(id(1)), DeviceId(id(2)), ServerProfileId(id(3)))
        var target: PausedOpusTarget? = PausedOpusTarget(
            PlaybackRecoveryOwner(1, "entry", id(3)), binding, "queue", "track", "original", 1, 1, 0,
        )
        val resume = PausedOpusResume(scope)
        val observer = CompletableDeferred<Unit>()
        val checking = CompletableDeferred<Unit>()
        val checked = CompletableDeferred<Boolean>()
        val acquiring = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<String>()
        var now = 0L
        var connected = false
        var checks = 0
        var grants = 0
        var local = false
        var idle = false
        var replacements = 0
        var busy = false
        var ignoreCancellation = false
        var positionMs = 3_500L
        var replacedAtMs: Long? = null
        var onSettle: () -> Unit = {}
        val events = mutableListOf<String>()
        val online = OnlinePlaybackDevice(scope, { target?.binding }, { target?.queue }, { connected },
            { now }, { false }, {}, { error("Unexpected default play") }, { null }, { _, _ -> false },
            { _, action, _, _ ->
                assertEquals("acquire", action)
                grants++
                acquiring.complete(Unit)
                OnlinePlaybackReply(reply.await(), "other", id(4), 12_000, null)
            }, { busy = it.otherDevice != null },
        )

        fun replace() {
            replacements++
            replacedAtMs = positionMs
            local = true
        }

        fun start(origin: ResumeOrigin) {
            resume.start(origin, online, { target }, {
                checks++
                checking.complete(Unit)
                if (ignoreCancellation) withContext(NonCancellable) { checked.await() } else checked.await()
            }, { local }, ::replace,
                { events += if (local) "prepare local" else "prepare Opus"; onSettle() },
                { events += if (local) "play local" else "play Opus" },
                { idle },
            )
        }

        fun pause() {
            resume.cancel()
            online.cancelStart()
            target = target?.copy(pause = 1)
        }
    }

    private fun exercise(block: suspend Fixture.() -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            withTimeout(3_000) { Fixture(scope).block() }
        } finally {
            scope.cancel()
        }
    }

    @Test fun standaloneSystemPrepareStillRunsWithoutStartingPlayback() = exercise {
        resume.deferSystemPrepare({ target }) { events += "standalone prepare" }
        yield()
        assertEquals(listOf("standalone prepare"), events)
    }

    @Test fun idleSystemPlaySelectsTheSourceAfterPermissionEvenWhenMedia3PreparesFirst() {
        for (result in listOf("busy", "granted")) for (cached in listOf(false, true)) exercise {
            idle = true
            connected = true
            resume.deferSystemPrepare({ target }) { events += "premature prepare" }
            start(ResumeOrigin.SYSTEM)
            checked.complete(cached)
            acquiring.await()
            assertTrue(events.isEmpty())
            reply.complete(result)
            yield()
            val source = if (cached) "local" else "Opus"
            val expected = if (result == "busy") emptyList() else listOf("prepare $source", "play $source")
            assertEquals(expected, events)
        }
    }

    @Test fun navigationRevokesTheAcquireWithoutShowingAConflictOrKeepingALease() {
        for (result in listOf("busy", "granted")) exercise {
            connected = true
            checked.complete(true)
            start(ResumeOrigin.ACTION_RESUME)
            acquiring.await()
            target = target?.copy(track = "next")
            resume.cancel()
            reply.complete(result)
            yield()
            yield()
            assertFalse(online.awaitingAuthorization)
            assertTrue(online.needsPlaybackGrant())
            assertFalse(busy)
            assertTrue(events.isEmpty())
        }
    }

    @Test fun actionPlayBeatsTheRoomObserver() = delayedObserver(ResumeOrigin.ACTION_RESUME)
    @Test fun systemPlayBeatsTheRoomObserver() = delayedObserver(ResumeOrigin.SYSTEM)

    private fun delayedObserver(origin: ResumeOrigin) = exercise {
        val watch = scope.launch {
            observer.await()
            if (!local && events.isEmpty()) replace()
        }
        yield()
        checked.complete(true)
        start(origin)
        yield()
        observer.complete(Unit)
        watch.join()
        assertEquals(listOf("play local"), events.filter { it.startsWith("play") })
        assertFalse("Opus must not be prepared first", events.contains("prepare Opus"))
        assertEquals(1, checks)
        assertEquals(1, replacements)
        assertEquals(0, grants)
    }

    @Test fun busyDoesNotPrepareTheOldOpusOrPlay() = exercise {
        connected = true
        checked.complete(true)
        reply.complete("busy")
        start(ResumeOrigin.ACTION_RESUME)
        acquiring.await()
        yield()
        assertTrue(busy)
        assertEquals(emptyList<String>(), events)
    }

    @Test fun lateCacheReplyAfterPauseCannotAcquireOrPlay() = exercise {
        connected = true
        ignoreCancellation = true
        start(ResumeOrigin.SYSTEM)
        checking.await()
        pause()
        checked.complete(true)
        yield()
        assertEquals(0, replacements)
        assertEquals(0, grants)
        assertTrue(events.isEmpty())
    }

    @Test fun pauseAfterTheCheckCancelsPendingAuthorization() = exercise {
        connected = true
        checked.complete(true)
        start(ResumeOrigin.ACTION_RESUME)
        acquiring.await()
        pause()
        reply.complete("granted")
        yield()
        assertFalse(online.awaitingAuthorization)
        assertEquals(0, replacements)
        assertTrue(events.isEmpty())
    }

    @Test fun sameEntryUsesTheCurrentSeekPositionAtReplacement() = exercise {
        start(ResumeOrigin.ACTION_RESUME)
        checking.await()
        positionMs = 15_000L
        checked.complete(true)
        yield()
        assertEquals(15_000L, replacedAtMs)
        assertEquals(listOf("prepare local", "play local"), events)
    }

    @Test fun expiredGrantAtPreparationCannotStartPlayback() = exercise {
        connected = true
        checked.complete(true)
        reply.complete("granted")
        onSettle = { now = 12_000 }
        start(ResumeOrigin.SYSTEM)
        acquiring.await()
        yield()
        assertEquals(listOf("prepare local"), events)
        assertTrue(online.needsPlaybackGrant())
    }

    @Test fun observerWinsDuringLookupWithoutDuplicateReplacement() = exercise {
        start(ResumeOrigin.SYSTEM)
        checking.await()
        replace()
        checked.complete(true)
        yield()
        assertEquals(1, replacements)
        assertEquals(listOf("prepare local", "play local"), events)
    }

    @Test fun observerWinsWhileWaitingForGrantEvenIfInitialCheckMissed() = exercise {
        connected = true
        checked.complete(false)
        start(ResumeOrigin.ACTION_RESUME)
        acquiring.await()
        replace()
        reply.complete("granted")
        yield()
        assertEquals(1, replacements)
        assertEquals(listOf("prepare local", "play local"), events)
    }

    @Test fun twoTapsBeforeLookupCompletionCannotPlayTwice() = exercise {
        ignoreCancellation = true
        start(ResumeOrigin.SYSTEM)
        checking.await()
        start(ResumeOrigin.ACTION_RESUME)
        checked.complete(true)
        yield()
        assertEquals(1, replacements)
        assertEquals(listOf("prepare local", "play local"), events)
    }

    @Test fun cacheMissKeepsTheOriginalAuthorizedOpusPath() = exercise {
        connected = true
        checked.complete(false)
        reply.complete("granted")
        start(ResumeOrigin.ACTION_RESUME)
        acquiring.await()
        yield()
        assertEquals(0, replacements)
        assertEquals(listOf("prepare Opus", "play Opus"), events)
    }

    @Test fun expiredLeaseDuringLookupMustBeReacquired() = exercise {
        connected = true
        reply.complete("granted")
        online.start {}
        acquiring.await()
        yield()
        assertFalse(online.needsPlaybackGrant())
        start(ResumeOrigin.SYSTEM)
        checking.await()
        now = 12_000
        checked.complete(true)
        yield()
        yield()
        assertEquals(2, grants)
        assertEquals(listOf("prepare local", "play local"), events)
    }

    @Test fun validLeaseDoesNotAcquireAgain() = exercise {
        connected = true
        reply.complete("granted")
        online.start {}
        acquiring.await()
        yield()
        start(ResumeOrigin.SYSTEM)
        checking.await()
        checked.complete(true)
        yield()
        assertEquals(1, grants)
        assertEquals(listOf("prepare local", "play local"), events)
    }

    @Test fun targetMustMatchAfterLookupAndAgainAfterAuthorization() {
        val changes = listOf<(PausedOpusTarget) -> PausedOpusTarget?>(
            { null }, // voice request withdrawn or signed out
            { it.copy(binding = it.binding?.copy(deviceId = DeviceId(UUID(0, 9L).toString()))) },
            { it.copy(queue = "other") }, { it.copy(owner = it.owner.copy(entryId = "other")) },
            { it.copy(owner = it.owner.copy(generation = 2)) }, { it.copy(owner = it.owner.copy(profileId = "other")) },
            { it.copy(track = "other") }, { it.copy(original = "other") },
            { it.copy(selection = 2) }, { it.copy(restore = 2) }, { it.copy(pause = 1) },
        )
        for (change in changes) for (duringGrant in listOf(false, true)) exercise {
            connected = true
            start(ResumeOrigin.ACTION_RESUME)
            checking.await()
            if (duringGrant) {
                checked.complete(true)
                acquiring.await()
            }
            target = change(requireNotNull(target))
            checked.complete(true)
            reply.complete("granted")
            yield()
            yield()
            assertEquals(if (duringGrant) 1 else 0, grants)
            assertEquals(0, replacements)
            assertTrue(events.isEmpty())
        }
    }
}
