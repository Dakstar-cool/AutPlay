package app.autplay.playback

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MomentWaveformTest {
    @Test fun trimIsAbsoluteAndEndIsExclusiveAcrossBuffers() {
        val bins = MomentBins(PlaybackWindow(2, 6, 8), 4)
        bins.add(pcm16(32000, 32000, 0, 1000, -2000), 0, 1000, 1, false)
        bins.add(pcm16(4000, 32000, 32000), 5000, 1000, 1, false)
        assertArrayEquals(floatArrayOf(0f, .25f, .5f, 1f), bins.levels(), .0001f)
    }

    @Test fun stereoFramesShareOneTimeAndOppositePhasesStayAudible() {
        val bins = MomentBins(PlaybackWindow(0, 2, 2), 2)
        val pcm = ByteBuffer.allocate(16).order(ByteOrder.nativeOrder())
        pcm.putFloat(.25f).putFloat(-.25f).putFloat(-.5f).putFloat(.5f)
        pcm.flip()
        bins.add(pcm, 0, 1000, 2, true)
        assertArrayEquals(floatArrayOf(.5f, 1f), bins.levels(), .0001f)
    }

    @Test fun noSamplesAndRecordedSilenceAreDifferent() {
        val bins = MomentBins(PlaybackWindow(0, 2, 2), 2)
        assertNull(bins.levels())
        bins.add(pcm16(0, 0), 0, 1000, 1, false)
        assertArrayEquals(floatArrayOf(0f, 0f), bins.levels(), 0f)
    }

    private fun pcm16(vararg values: Int): ByteBuffer =
        ByteBuffer.allocate(values.size * 2).order(ByteOrder.nativeOrder()).apply {
            for (value in values) putShort(value.toShort())
            flip()
        }
}
