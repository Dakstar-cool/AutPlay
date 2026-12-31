package app.autplay.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class StreamReadersTest {
    @Test fun readersProtectTheSameResourceEvenAcrossSpanChanges() {
        val registry = StreamReaders()
        val keys = mutableSetOf("playing", "idle", "prefetch")
        fun clear() = keys.toList().forEach { key -> registry.removeIfIdle(key) { keys.remove(it) } }
        registry.acquire("playing")
        registry.acquire("playing")
        registry.acquire("prefetch")
        clear()
        assertEquals(setOf("playing", "prefetch"), keys)
        registry.release("playing")
        registry.release("prefetch")
        clear()
        assertEquals(setOf("playing"), keys)
        registry.release("playing")
        clear()
        clear()
        assertEquals(emptySet<String>(), keys)
    }
}
