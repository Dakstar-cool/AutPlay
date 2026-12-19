package app.autplay.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.PathParser
import app.autplay.application.recommendation.HomeWheelMix
import org.junit.Assert.*
import org.junit.Test

class PulseWheelArtTest {
    private val signs = loadPulseSigns(true)
    private val lunar = "dreamy+meditation+genre:hip_hop"

    @Test fun localizedArtMatchesTheFullQAMatrix() {
        val english = loadPulseSigns(false)
        assertEquals(335, signs.size)
        assertEquals(77, signs.keys.count { '+' !in it })
        assertEquals(97, signs.keys.count { k -> k.count { it == '+' } == 1 })
        assertEquals(161, signs.keys.count { k -> k.count { it == '+' } == 2 })
        assertEquals(128, signs.values.count { it.detail != null && it.accent != null })
        assertEquals(signs.keys, english.keys)
        val sign = signs.getValue(lunar)
        assertEquals("Лунный бит", sign.title)
        assertEquals("Lunar Beat", english.getValue(lunar).title)
        assertEquals(Color(0xFFFB89F2), sign.tint)
        assertEquals(Color(0xFFFFC661), sign.accent)
        for (symbol in signs.values) {
            assertTrue(PathParser().parsePathString(symbol.path).toNodes().isNotEmpty())
            symbol.detail?.let { assertTrue(PathParser().parsePathString(it).toNodes().isNotEmpty()) }
        }
    }

    @Test fun uniqueCompositeBelongsToOneCardAndUnknownOrAmbiguousUsesBase() {
        fun mix(id: String, vararg keys: String) = HomeWheelMix(id, null, setOf("one", "two"), pulseKeys = keys.toSet())
        val choices = listOf("calm", "sleep", "pop", "hip_hop", "tag:unlisted")
        val triple = "calm+sleep+genre:pop"
        val shared = choices.associateWith { mix(it, triple, "calm+sleep") }
        val picks = signs.wheelSymbols(choices, shared)
        assertEquals(triple, picks["pop"]?.key)
        assertEquals("sleep", picks["sleep"]?.key)
        assertEquals("calm", picks["calm"]?.key)
        assertNull(picks["tag:unlisted"])
        val conflict = mapOf("hip_hop" to mix("hip_hop", lunar, "calm+sleep+genre:hip_hop"))
        assertEquals("genre:hip_hop", signs.wheelSymbols(choices, conflict)["hip_hop"]?.key)
        assertEquals("genre:hip_hop", signs.wheelSymbols(choices, emptyMap())["hip_hop"]?.key)
    }
}
