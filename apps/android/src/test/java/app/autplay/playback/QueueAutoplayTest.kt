package app.autplay.playback

import app.autplay.application.playback.QueueSelectionCommit
import app.autplay.data.local.entity.QueueSnapshotEntity
import app.autplay.domain.LocalId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class QueueAutoplayTest {
    private enum class Delay { ACTIVATE, RESTORE }

    @Test fun pauseWhileActivatingFavorites() = delayedPause(7_009, Delay.ACTIVATE)
    @Test fun pauseWhileRestoringFavorites() = delayedPause(7_009, Delay.RESTORE)
    @Test fun pauseWhileActivatingShortQueue() = delayedPause(2, Delay.ACTIVATE)
    @Test fun pauseWhileRestoringShortQueue() = delayedPause(2, Delay.RESTORE)

    private fun delayedPause(size: Int, delay: Delay) = runBlocking {
        val autoplay = QueueAutoplay()
        val snapshot = LocalId.random()
        val entries = List(size) { index -> PlaybackQueueEntry(LocalId.random(), LocalId.random(), index.toLong()) }
        val selected = size / 2
        val queue = PlaybackQueueSnapshot(snapshot, entries, entries[selected].queueEntryId, 3_500)
        val blocked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        suspend fun checkpoint(at: Delay) {
            if (at != delay) return
            blocked.complete(Unit)
            release.await()
        }
        lateinit var restored: QueueRestore
        val plays = mutableListOf<LocalId>()
        val online = offlineDevice { plays.add(restored.items[restored.currentIndex].queueEntryId) }
        val job = launch {
            val requested = autoplay.issue()
            val commit = QueueSelectionCommit(
                transaction = { block -> block() }, active = { null }, snapshot = { null },
                save = { error("Pause must not roll back an unchanged selection") },
            )
            val command = autoplay.activateSelected(commit, snapshot, requested, { true }) {
                checkpoint(Delay.ACTIVATE)
            }
            if (delay == Delay.ACTIVATE) assertEquals(PlaybackCommand.PrepareQueue(snapshot), command)
            else assertEquals(snapshot, (command as PlaybackCommand.StartQueue).queueSnapshotId)
            checkpoint(Delay.RESTORE)
            restored = QueueMediaItemMapper.restore(queue)
            if (command is PlaybackCommand.StartQueue) {
                autoplay.afterRestore(checkNotNull(command.autoplayOrder), current = true, online)
            }
        }
        blocked.await()
        autoplay.pause(online)
        release.complete(Unit)
        job.join()
        assertEquals(entries.map { it.queueEntryId }, restored.items.map { it.queueEntryId })
        assertEquals(selected, restored.currentIndex)
        assertEquals(3_500L, restored.currentPositionMs)
        assertEquals("late starts before explicit play", 0, plays.size)
        online.start()
        assertEquals(listOf(entries[selected].queueEntryId), plays)
    }

    @Test fun delayedPauseDeliveryRevokesOnlyTheOlderIntent() = runBlocking {
        val autoplay = QueueAutoplay()
        var starts = 0
        val online = offlineDevice { starts++ }
        val older = autoplay.issue()
        val pause = autoplay.issue()
        val newer = autoplay.issue()
        autoplay.pause(online, pause)
        autoplay.afterRestore(older, current = true, online)
        assertEquals(0, starts)
        autoplay.afterRestore(newer, current = true, online)
        assertEquals(1, starts)
    }

    @Test fun olderRestoreCannotStartReplacementAndNewPlayStillWorks() = runBlocking {
        val autoplay = QueueAutoplay()
        var starts = 0
        val online = offlineDevice { starts++ }
        autoplay.pause(online)
        val next = LocalId.random()
        val revision = autoplay.issue()
        assertEquals(PlaybackCommand.StartQueue(next, autoplayOrder = revision), autoplay.commandFor(next, revision))
        autoplay.afterRestore(revision, current = false, online)
        assertEquals(0, starts)
        autoplay.afterRestore(revision, current = true, online)
        assertEquals(1, starts)
    }

    @Test fun rejectedReplacementWhileWritingDoesNotLeaveACommittedGhostQueue() =
        replaceDuringActivation(afterCommit = false, acceptReplacement = false)

    @Test fun replacedSelectionCannotDispatchEvenAfterRoomCommit() =
        replaceDuringActivation(afterCommit = true, acceptReplacement = false)

    @Test fun acceptedReplacementCannotBeRolledBackByOldCompletion() =
        replaceDuringActivation(afterCommit = true, acceptReplacement = true)

    private fun replaceDuringActivation(afterCommit: Boolean, acceptReplacement: Boolean) = runBlocking {
        val autoplay = QueueAutoplay()
        val original = LocalId.random()
        val a = LocalId.random()
        val b = LocalId.random()
        fun row(id: LocalId) = QueueSnapshotEntity(id.value, "LIBRARY", null, null, 3_500L,
            "OFF", "OFF", null, null, true, "ACTIVE", 1, 1)
        val rows = mutableMapOf(original.value to row(original))
        fun activate(id: LocalId) {
            rows.replaceAll { _, value -> value.copy(isActive = false, activeSlot = null) }
            rows[id.value] = row(id)
        }
        var player = original
        var selected = a
        val commands = mutableListOf<PlaybackCommand>()
        val blocked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        suspend fun checkpoint() {
            blocked.complete(Unit)
            release.await()
        }
        var writes = 0
        val commit = QueueSelectionCommit(
            transaction = { block ->
                val before = rows.toMap()
                try {
                    block()
                } catch (failure: Throwable) {
                    rows.clear()
                    rows.putAll(before)
                    throw failure
                }
                if (afterCommit && writes++ == 0) checkpoint()
            },
            active = { rows.values.singleOrNull { it.isActive } },
            snapshot = { rows[it] },
            save = { rows[it.queueSnapshotId] = it },
        )
        val first = launch {
            val command = autoplay.activateSelected(commit, a, autoplay.issue(), { selected == a }) {
                activate(a)
                if (!afterCommit) checkpoint()
            }
            if (command != null) commands.add(command)
        }
        blocked.await()
        selected = b
        // A missing audio source for B returns before activating or dispatching B.
        if (acceptReplacement) {
            activate(b)
            player = b
        } else if (afterCommit) {
            // The old player is still live and may checkpoint after A's commit.
            rows[original.value] = rows.getValue(original.value).copy(currentPositionMs = 8_000L)
        }
        release.complete(Unit)
        first.join()
        assertTrue("revoked A dispatched $commands", commands.isEmpty())
        val durable = rows.values.single { it.isActive }
        assertEquals(player.value, durable.queueSnapshotId)
        assertEquals("ACTIVE", durable.activeSlot)
        if (!afterCommit) assertFalse(rows.containsKey(a.value))
        if (afterCommit && !acceptReplacement) assertEquals(8_000L, durable.currentPositionMs)
    }

    @Test fun pauseDuringRecommendationOrWavePreparationRevokesThePendingStart() = runBlocking {
        val autoplay = QueueAutoplay()
        val snapshot = LocalId.random()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var starts = 0
        val online = offlineDevice { starts++ }
        val startCommand = autoplay.pendingSelection()
        val job = launch {
            entered.complete(Unit)
            release.await()
            val command = startCommand(snapshot)
            if (command is PlaybackCommand.StartQueue) {
                autoplay.afterRestore(autoplay.orderFor(command), current = true, online)
            } else assertEquals(PlaybackCommand.PrepareQueue(snapshot), command)
        }
        entered.await()
        autoplay.pause(online)
        release.complete(Unit)
        job.join()
        assertEquals(0, starts)
        online.start()
        assertEquals(1, starts)
    }

    @Test fun delayedPauseDeliveryStillPrecedesTheNextExplicitWaveSelection() = runBlocking {
        val autoplay = QueueAutoplay()
        val snapshot = LocalId.random()
        val start = autoplay.pendingSelection()
        val pauseOrder = autoplay.orderFor(PlaybackCommand.Pause)
        val older = start(snapshot)
        assertTrue(older is PlaybackCommand.StartQueue)
        var starts = 0
        val online = offlineDevice { starts++ }
        autoplay.pause(online, pauseOrder)
        autoplay.afterRestore(autoplay.orderFor(older), current = true, online)
        assertEquals(0, starts)
        val next = autoplay.pendingSelection()(LocalId.random())
        assertTrue(next is PlaybackCommand.StartQueue)
        autoplay.afterRestore(autoplay.orderFor(next), current = true, online)
        assertEquals(1, starts)
    }

    @Test fun alreadySupersededSelectionNeverBeginsWriting() = runBlocking {
        val commit = QueueSelectionCommit(
            transaction = { block -> block() }, active = { error("stale read") },
            snapshot = { error("stale lookup") }, save = { error("stale update") },
        )
        val autoplay = QueueAutoplay()
        assertNull(autoplay.activateSelected(commit, LocalId.random(), autoplay.issue(), { false }) {
            error("stale write")
        })
    }

    private fun CoroutineScope.offlineDevice(play: () -> Unit) = OnlinePlaybackDevice(
        scope = this, binding = { null }, queueId = { "queue" }, connected = { false },
        now = { 0L }, wantsPlayback = { false }, pause = {}, play = play,
        checkpoint = { null }, applyCheckpoint = { _, _ -> false },
        call = { _, _, _, _ -> error("Offline start requested a grant") }, publish = {},
    )
}
