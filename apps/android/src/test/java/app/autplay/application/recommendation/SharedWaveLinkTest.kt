package app.autplay.application.recommendation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SharedWaveLinkTest {
    private val id = "7afe927b-84cf-4fd9-ae61-77ea8d35ce28"
    private val open = "/api/v1/social/wave-shares/open/$id"

    @Test
    fun acceptsBrowserAndAppLinksAsLocators() {
        assertEquals(id, SharedWaveLink.parse("https://music.example.test$open"))
        assertEquals(id, SharedWaveLink.parse("http://192.168.1.2:8787$open"))
        assertEquals(id, SharedWaveLink.parse("autplay://wave-share/$id"))
    }

    @Test
    fun rejectsAmbiguousAndEncodedLinks() {
        listOf(
            "autplay://wave-share/$id?origin=https://other.test",
            "autplay://friend-wave/$id",
            "autplay://wave-share:1234/$id",
            "autplay://wave-share//$id",
            "https://music.example.test$open/extra",
            "https://username@music.example.test$open",
            "https://music.example.test/prefix$open",
            "autplay://wave-share/%37afe927b-84cf-4fd9-ae61-77ea8d35ce28",
            "file://music.example.test$open",
        ).forEach { assertNull(it, SharedWaveLink.parse(it)) }
    }
}
