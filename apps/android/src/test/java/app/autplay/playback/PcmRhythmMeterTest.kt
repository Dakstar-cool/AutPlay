package app.autplay.playback

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PcmRhythmMeterTest {
    private fun stereo(vararg tones: Int, rate: Int = 48_000): ByteBuffer {
        val frames = rate / 10
        val pcm = ByteBuffer.allocate(tones.size * frames * 4).order(ByteOrder.nativeOrder())
        for (hz in tones) repeat(frames) { i ->
            val sample = (16_000 * sin(i * 2 * PI * hz / rate)).toInt()
            pcm.putShort(sample.toShort()).putShort((-sample).toShort())
        }
        return pcm
    }

    @Test fun sevenBandsTrackTheAudibleWindowAndRespectNyquist() {
        for (rate in listOf(8000, 44100, 48000)) {
            val meter = PcmRhythmMeter(rate, 2)
            val tones = listOf(55, 120, 280, 720, 1750, 3300, 11000).filter { it < rate / 2 }
            meter.record(stereo(*tones.toIntArray(), rate = rate), 0, true)
            tones.indices.forEach { index ->
                val bands = requireNotNull(meter.atPosition(index * 100_000L)).bands
                assertEquals(7, bands.size)
                assertEquals(index, bands.indices.maxBy { bands[it] })
                assertTrue(bands[index] > .6f)
                if (rate == 8000) assertEquals(0f, bands.last())
            }
        }
    }

    @Test fun tonesFollowThePlayedHeadAcrossPartialWritesAndSeeks() {
        for (rate in listOf(8_000, 44_100, 48_000, 96_000)) {
            val meter = PcmRhythmMeter(rate, 2)
            val pcm = stereo(0, 80, 1000, 0, rate = rate)
            pcm.position(57)
            meter.record(pcm, 0, true)
            assertEquals(57, pcm.position())
            assertNull(meter.atPosition(0))
            pcm.position(pcm.capacity())
            meter.record(pcm, 57, true)
            assertEquals(pcm.capacity(), pcm.position())
            assertEquals(PlaybackPulse(), meter.atPosition(0))
            assertNull(meter.atPosition(99_999))
            val bass = requireNotNull(meter.atPosition(100_000))
            assertTrue(bass.bass > .6f && bass.mid < .03f)
            val mid = requireNotNull(meter.atPosition(200_000))
            assertTrue(mid.mid > .6f && mid.bass < .03f && mid.phase > bass.phase)
            val silence = requireNotNull(meter.atPosition(300_000))
            assertEquals(mid.phase, silence.phase)
            assertEquals(0f, silence.level)
            meter.reset()
            assertNull(meter.atPosition(0))
        }
    }

    @Test fun returningStartsAtTheSameAudibleWindowAsContinuousObservation() {
        val continuous = PcmRhythmMeter(48_000, 2)
        val resumed = PcmRhythmMeter(48_000, 2)
        val seekUs = 17_000_000L
        for ((i, tone) in listOf(80, 80, 0, 1000, 1000).withIndex()) {
            val head = i * 100_000L
            val window = stereo(tone)
            continuous.record(window, 0, true, seekUs + head)
            val watching = i == 0 || i == 4
            resumed.record(window, 0, watching, seekUs + head)
            val expected = requireNotNull(continuous.atPosition(head))
            if (watching) {
                assertEquals(expected, resumed.atPosition(head))
                assertEquals(((seekUs + head) / 1e6 * .22).toFloat(), expected.phase, .0001f)
            } else assertNull(resumed.atPosition(head))
        }
    }

    @Test fun queuedWindowsKeepTheirOwnTrackTimesAcrossAGaplessTransition() {
        val meter = PcmRhythmMeter(48_000, 2)
        meter.record(stereo(80), 0, true, 17_000_000L)
        meter.record(stereo(1000), 0, true, 0L)
        val outgoing = requireNotNull(meter.atPosition(0L))
        val incoming = requireNotNull(meter.atPosition(100_000L))
        assertTrue(outgoing.bass > .6f && incoming.mid > .6f)
        assertEquals(17f * .22f, outgoing.phase, .0001f)
        assertEquals(0f, incoming.phase, .0001f)
    }

    @Test fun aHiddenViewAndASeekDiscardPendingAnalysis() {
        val jobs = mutableListOf<Runnable>()
        val meter = PcmRhythmMeter(48_000, 2, Executor { jobs.add(it) })
        val pcm = stereo(80)
        meter.record(pcm, 0, false)
        assertTrue(jobs.isEmpty())
        meter.record(pcm, 0, true)
        meter.reset()
        jobs.single().run()
        assertNull(meter.atPosition(0))
        meter.record(stereo(1000), 0, true)
        jobs.last().run()
        assertTrue(requireNotNull(meter.atPosition(0)).mid > .6f)
    }
}
