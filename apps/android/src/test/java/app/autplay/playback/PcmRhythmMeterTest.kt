package app.autplay.playback

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PcmRhythmMeterTest {
    @Test fun pulsesFollowThePlayedWindowAcrossPartialWritesAndSeeks() {
        val meter = PcmRhythmMeter(sampleRate = 1000, channels = 2)
        val pcm = ByteBuffer.allocate(240).order(ByteOrder.nativeOrder())
        repeat(60) { frame ->
            val sample = if (frame in 20 until 40) 17000.toShort() else 0.toShort()
            pcm.putShort(sample).putShort((-sample).toShort())
        }
        // Split a frame across writes. Measuring must not reposition the PCM buffer.
        pcm.position(57)
        meter.record(pcm, start = 0, measure = true)
        assertEquals(57, pcm.position())
        assertNull(meter.atPosition(0))
        pcm.position(240)
        meter.record(pcm, start = 57, measure = true)
        assertEquals(240, pcm.position())

        assertEquals(PlaybackPulse(), meter.atPosition(0))
        assertNull(meter.atPosition(19_999))
        val pulse = requireNotNull(meter.atPosition(20_000))
        assertTrue(pulse.level > .4f && pulse.attack > .8f)
        assertNotEquals(pulse.phase, 0f)
        val tail = requireNotNull(meter.atPosition(40_000))
        assertTrue(tail.level < pulse.level && tail.attack < pulse.attack)
        meter.reset()
        assertNull(meter.atPosition(0))
        assertNull(meter.atPosition(40_000))
    }

    @Test fun observingPlaybackDoesNotReuseWindowsWrittenOffScreen() {
        val meter = PcmRhythmMeter(sampleRate = 1000, channels = 1)
        val pcm = ByteBuffer.allocate(120).order(ByteOrder.nativeOrder())
        repeat(60) { pcm.putShort(17000.toShort()) }
        pcm.position(40)
        meter.record(pcm, start = 0, measure = true)
        pcm.position(80)
        meter.record(pcm, start = 40, measure = false)
        pcm.position(120)
        meter.record(pcm, start = 80, measure = true)
        assertEquals(PlaybackPulse(), meter.atPosition(0))
        assertTrue(requireNotNull(meter.atPosition(40_000)).attack > .8f)
    }
}
