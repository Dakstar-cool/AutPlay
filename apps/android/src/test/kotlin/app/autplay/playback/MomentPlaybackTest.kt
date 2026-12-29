package app.autplay.playback

import app.autplay.data.local.MomentPlaylist
import org.junit.Assert.*
import org.junit.Test

class MomentPlaybackTest {
    private val local = "sha256:" + "a".repeat(64)
    private val vault = "vault:11111111-2222-4333-8444-555555555555"
    private val recording = PlaybackWindow(500, 140_000, 145_000)
    private val sets = MomentPlaylist("owner", "list", "Для подхода", "SETS", 45, 1)
    private val interval = sets.copy(mode = "INTERVAL")

    @Test fun previewCursorBelongsToOneRequestAndUsesAbsoluteRecordingTime() {
        val clip = MomentClip(local, 70_000, 105_000)
        val first = MomentStatus.Preview("owner", "ref", clip)
        val repeat = MomentStatus.Preview("owner", "ref", clip)
        assertNull(first.position.value)
        first.sample(900)
        assertEquals(70_900L, first.position.value)
        first.sample(900)
        assertEquals(70_900L, first.position.value)
        first.sample(100)
        assertEquals(70_100L, first.position.value)
        first.sample(Long.MAX_VALUE)
        assertEquals(105_000L, first.position.value)
        assertNull(repeat.position.value)
    }

    @Test fun delayedEndCallbackDoesNotAddTimeAfterTheClipHasStopped() {
        val clip = MomentClip(local, 70_000, 106_000)
        // M52 had 126–199 ms of excess per automatic end. Include both 15 s checkpoints.
        for (lag in 126L..199L) {
            val first = clip.observedInterval(15_000, 0, 15_000, 1f)
            val next = clip.observedInterval(15_000, 15_000, 30_000, 1f)
            val tail = clip.observedInterval(6_000 + lag, 30_000, 36_000, 1f)
            assertEquals(36_000L, first + next + tail)
            assertEquals(0L, clip.observedInterval(lag, 36_000, 36_000, 1f))
        }
        assertEquals(5_850L, clip.observedInterval(5_850, 30_000, 36_000, 1f))
        assertEquals(6_100L, clip.observedInterval(6_100, 30_000, 36_000, .98f))
    }

    @Test fun seekingWithinAMomentCountsReplayedAudioAndExcludesTheJump() {
        val clip = MomentClip(local, 70_000, 106_000)
        val beforeSeek = clip.observedInterval(20_000, 0, 20_000, 1f)
        assertEquals(46_000L, beforeSeek + clip.observedInterval(26_160, 10_000, 36_000, 1f))
        assertEquals(26_000L, beforeSeek + clip.observedInterval(6_160, 30_000, 36_000, 1f))
        assertEquals(0L, clip.observedInterval(20_000, 10_000, 10_000, 1f))
    }

    @Test fun recentSelectionNeverIncludesTheFutureOrTrimmedSilence() {
        assertNull(MomentClip.recent(local, recording, 500))
        assertEquals(MomentClip(local, 500, 5800), MomentClip.recent(local, recording, 5800))
        assertEquals(MomentClip(local, 110_000, 140_000), MomentClip.recent(local, recording, 145_000))
    }

    @Test fun absoluteRangeReplacesTheTrimExactlyOnceAndRejectsChangedSources() {
        for (version in listOf(local, vault)) {
            val clip = MomentClip(version, 70_000, 105_000)
            assertEquals(clip, MomentClip.decode(clip.encode()))
            assertEquals(PlaybackWindow(70_000, 105_000, 145_000, exactEnd = true), clip.window(version, null, recording))
            assertNull(clip.window(null, 145_000, null))
            assertNull(clip.window(version, 100_000, null))
            assertNull(clip.window(version, null, recording.copy(startMs = 71_000)))
            assertNull(clip.window(version, null, recording.copy(endMs = 104_000)))
        }
        assertNull(MomentClip(local, 1, 2000).window(vault, 3000, null))
        assertNull(MomentClip.decode("$local/3000/3000"))
        assertNull(MomentClip.decode("invalid/0/1"))
        assertNull(MomentClip.decode("$local/1/2/3"))
    }

    @Test fun noTimerForManualContinuousOrFinalItem() {
        val state = MomentTransitions()
        val manual = state.prepare(sets, "b", 50)!!
        assertNull(manual.deadline)
        assertFalse(state.expire(manual, "b", Long.MAX_VALUE))
        state.cancel()
        assertNull(state.prepare(sets.copy(mode = "CONTINUOUS"), "b", 50))
        assertNull(state.prepare(interval, null, 50))
        assertNull(state.pending)
    }

    @Test fun earlyPlayCancelReplacementAndRepeatedDeliveryCannotStartTwice() {
        val state = MomentTransitions()
        val first = state.prepare(interval, "b", 100)!!
        assertEquals(45_100L, first.deadline)
        assertFalse(state.expire(first, "b", 45_099))
        state.cancel()
        assertFalse(state.expire(first, "b", 45_100))
        val second = state.prepare(interval, "b", 100)!!
        assertFalse(state.expire(first, "b", 45_100))
        assertTrue(state.expire(second, "b", 45_100))
        assertFalse(state.expire(second, "b", 45_101))
        assertFalse(state.expire(state.prepare(interval, "b", 100)!!, "c", 45_101))
        assertNull(MomentTransitions().pending)
    }
}
