package app.autplay.playback

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackWindowTest {
    private val hash = "ab".repeat(32)
    private fun data(start: String = "4000", end: String = "197841", duration: String = "212861") =
        Json.parseToJsonElement(
            """{"playback_window_v1":{"sha256":"$hash","audio_variant_id":"v","start_ms":$start,"end_ms":$end,"duration_ms":$duration}}""",
        ).jsonObject

    @Test fun matchesOnlyTheAcceptedSource() {
        val expected = PlaybackWindow(4000, 197841, 212861)
        assertEquals(expected, readPlaybackWindow(data(), "v", null))
        assertEquals(expected, readPlaybackWindow(data(), null, hash))
        assertNull(readPlaybackWindow(data(), "other", null))
        assertNull(readPlaybackWindow(data(), null, hash.reversed()))
        assertNull(readPlaybackWindow(data(), null, null))
        assertNull(readPlaybackWindow(null, "v", null))
    }

    @Test fun unsafeOrInvalidBoundsFallBackToOriginal() {
        for (invalid in listOf(
            data("-1"), data("true"), data("\"4000\""), data("30001"),
            data(end = "4000"), data(end = "212862"), data(end = "123000"),
            data("0", "212861"), data(duration = "3600001"),
        )) assertNull(readPlaybackWindow(invalid, "v", null))
        assertEquals(0L, readPlaybackWindow(data("0"), "v", null)?.startMs)
        assertEquals(212861L, readPlaybackWindow(data(end = "212861"), "v", null)?.endMs)
    }
}
