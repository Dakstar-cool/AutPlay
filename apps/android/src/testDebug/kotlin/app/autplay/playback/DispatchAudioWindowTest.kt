package app.autplay.playback

import org.junit.Assert.*
import org.junit.Test

class DispatchAudioWindowTest {
    @Test fun noZeroForMissingSeekOrLateEvents() {
        val sample = DispatchAudioWindow(1000, 100000)
        sample.advancing(990)
        sample.underrun(980)
        assertFalse(sample.playing)
        sample.advancing(1245)
        sample.seekRequested(3000)
        sample.advancing(3020)
        assertFalse(sample.complete)
        assertNull(sample.sample(3100, 102100))
        sample.seekApplied(3090)
        sample.advancing(3080)
        assertFalse(sample.complete)
        sample.advancing(3123)
        sample.advancing(3200)
        assertTrue(sample.complete)
        assertEquals("0", sample.sample(3300, 102300)?.get("underruns").toString())
        sample.underrun(3250)
        val ready = requireNotNull(sample.sample(3400, 102400))
        assertEquals(setOf("sampled_at", "first_audio_ms", "seek_ms", "underruns"), ready.keys)
        assertEquals("245", ready["first_audio_ms"].toString())
        assertEquals("123", ready["seek_ms"].toString())
        assertEquals("1", ready["underruns"].toString())
        assertEquals(ready, sample.sample(4000, 103000))
        println("QA_AUDIO_WINDOW=$ready")
        assertNull(sample.sample(61000, 160000))
        assertNull(sample.sample(3400, 110000))
    }
}
