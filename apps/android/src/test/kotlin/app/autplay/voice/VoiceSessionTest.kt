package app.autplay.voice

import app.autplay.application.voice.SpeechWindow
import app.autplay.application.voice.SpeechWindow.State
import app.autplay.application.voice.VoiceSeries
import app.autplay.application.voice.compactSpeech
import app.autplay.application.voice.prepareSpeech
import app.autplay.application.voice.CAPTURE_LIMIT
import app.autplay.application.voice.LEAD_IN
import org.junit.Assert.*
import org.junit.Test

class VoiceSessionTest {
    private val quiet = ShortArray(320)
    private val speech = ShortArray(320) { -950 }
    private val wake = "слушай плеер"
    private val confident = listOf(.9, 1.0)

    @Test fun noCommitAtAnInternalPauseEvenAfterAValidPrefix() {
        for (pause in listOf(25, 100, 150, 159)) {
            val window = SpeechWindow()
            repeat(15) { assertEquals(State.Listening, window.accept(speech)) }
            repeat(pause) { assertEquals(State.Listening, window.accept(quiet)) }
            repeat(17) { assertEquals(State.Listening, window.accept(speech)) }
            repeat(159) { assertEquals(State.Listening, window.accept(quiet)) }
            assertEquals(State.Complete, window.accept(quiet))
        }
    }

    @Test fun explicitFinishStopsEvenWithMusicButCannotBypassSpeechOrTimeLimits() {
        val window = SpeechWindow()
        assertEquals(State.Silence, SpeechWindow().accept(quiet, true))
        assertEquals(State.Silence, SpeechWindow().accept(speech, true))
        repeat(50) { assertEquals(State.Listening, window.accept(speech)) }
        assertEquals(State.Complete, window.accept(speech, true))
        val clipped = SpeechWindow()
        repeat(499) { clipped.accept(speech) }
        assertEquals(State.Truncated, clipped.accept(quiet, true))
    }

    @Test fun compactionPreservesQuietEdgesAndAllSoftSyllables() {
        val frames = List(80) { it + 1 } + listOf(81, -500) + List(10) { 0 } +
            listOf(-81) + List(160) { 12 }
        val pcm = ShortArray(frames.size * 320) { frames[it / 320].toShort() }
        val expected = frames.take(12) + frames.subList(67, 93) + List(25) { 12 }
        val length = compactSpeech(pcm, pcm.size)
        assertEquals(expected.size * 320, length)
        assertArrayEquals(ShortArray(length) { expected[it / 320].toShort() }, pcm.copyOf(length))
        assertTrue(pcm.drop(length).all { it.toInt() == 0 })
    }

    @Test fun onsetPaddingPreservesFirstSyllableAndUsesExistingQuietFrames() {
        val samples = ShortArray(CAPTURE_LIMIT + LEAD_IN)
        assertEquals(0, prepareSpeech(samples, 0))
        for (leading in listOf(0, 320, LEAD_IN, LEAD_IN + 320)) {
            samples.fill(0)
            samples.fill(-721, leading, CAPTURE_LIMIT)
            samples[leading] = 123
            val start = maxOf(leading, LEAD_IN)
            val end = prepareSpeech(samples, CAPTURE_LIMIT)
            assertEquals(CAPTURE_LIMIT + start - leading, end)
            assertTrue(samples.take(start).all { it.toInt() == 0 })
            assertEquals(123, samples[start].toInt())
            assertEquals(-721, samples[end - 1].toInt())
        }
    }

    @Test fun wakeMustBeExactFinalAndCannotAuthorizeTwoCommands() {
        val series = VoiceSeries()
        assertFalse(series.acceptFinal(wake, confident, 0))
        assertTrue(series.startWaiting(50))
        for (text in listOf("", "плеер", "слушай", "не слушай плеер", "слушай плеер громче", "слушай плеер плеер")) {
            assertFalse(series.acceptFinal(text, confident, 200))
        }
        for (scores in listOf(listOf(.899, 1.0), listOf(1.0, .899), listOf(Double.NaN, 1.0),
                listOf(1.0), listOf(1.0, .94, .94))) {
            assertFalse(series.acceptFinal(wake, scores, 250))
        }
        assertTrue(series.acceptFinal(wake, confident, 300))
        assertFalse(series.acceptFinal(wake, confident, 301))
        assertFalse(series.startWaiting(302))
        assertTrue(series.startCommand(303))
        assertFalse(series.startCommand(304))
        assertTrue(series.startWaiting(5000))
        assertTrue(series.acceptFinal(wake, confident, 6000))
        assertTrue(series.startCommand(6001))
        assertTrue(series.startWaiting(18000))
        assertEquals(12050L, series.remaining(18000))
        assertTrue(series.open(30049))
        assertEquals(1L, series.remaining(30049))
        assertEquals(0L, series.remaining(30050))
        assertFalse(series.acceptFinal(wake, confident, 30050))
        assertFalse(series.startWaiting(30051))
    }

    @Test fun closeAndTimeoutDuringCommandAreTerminal() {
        val stopped = VoiceSeries()
        stopped.startWaiting(0)
        stopped.close()
        assertFalse(stopped.acceptFinal(wake, confident, 1))
        assertFalse(stopped.startWaiting(2))
        val expired = VoiceSeries()
        expired.startWaiting(0)
        assertTrue(expired.acceptFinal(wake, confident, 29999))
        assertTrue(expired.startCommand(29999))
        assertFalse(expired.open(30000))
        assertFalse(expired.startWaiting(30001))
    }

    @Test fun delayedCaptureNeedsALiveUnusedWake() {
        val series = VoiceSeries()
        assertFalse(series.startCommand(0))
        assertTrue(series.startWaiting(10))
        assertFalse(series.startCommand(11))
        assertTrue(series.acceptFinal(wake, confident, 12))
        assertFalse(series.startCommand(30010))
        assertFalse(series.startCommand(13))
        assertFalse(series.startWaiting(14))
        val canceled = VoiceSeries()
        canceled.startWaiting(10)
        canceled.acceptFinal(wake, confident, 11)
        canceled.close()
        assertFalse(canceled.startCommand(12))
        assertEquals(0L, canceled.remaining(12))
    }
}
