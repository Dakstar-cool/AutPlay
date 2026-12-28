package app.autplay.playback

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackStartupTest {
    @Test fun baselineRetainsEagerFactoryAndSerialOrder() = runBlocking {
        val events = mutableListOf<String>()
        val factory = startupResource(defer = false) { events.add("factory") }
        assertTrue(factory.isInitialized())
        val (bytes, source) = preparePlaybackSource(
            overlap = false,
            artwork = { events.add("cover"); null },
            resolve = { events.add("resolve"); "local" },
        )
        assertEquals(listOf("factory", "cover", "resolve"), events)
        assertEquals(null, bytes)
        assertEquals("local", source)
    }

    @Test fun unusedEconomyFactoryIsNotBuiltAndFirstUseIsShared() {
        var calls = 0
        val factory = startupResource(defer = true) { calls++; Any() }
        assertFalse(factory.isInitialized())
        assertEquals(0, calls)
        assertSame(factory.value, factory.value)
        assertEquals(1, calls)
    }

    @Test fun coverAndSourceCanStartWithoutWaitingForEachOther() = runBlocking {
        val coverStarted = CompletableDeferred<Unit>()
        val sourceStarted = CompletableDeferred<Unit>()
        val (bytes, source) = withTimeout(5_000) {
            preparePlaybackSource(
                overlap = true,
                artwork = {
                    coverStarted.complete(Unit)
                    sourceStarted.await()
                    byteArrayOf(1, 2)
                },
                resolve = {
                    sourceStarted.complete(Unit)
                    coverStarted.await()
                    "stream"
                },
            )
        }
        assertArrayEquals(byteArrayOf(1, 2), bytes)
        assertEquals("stream", source)
    }

    @Test fun queueReplacementCancelsBothOperations() = runBlocking {
        val started = List(2) { CompletableDeferred<Unit>() }
        val finished = mutableSetOf<Int>()
        suspend fun pending(index: Int): Nothing = try {
            started[index].complete(Unit)
            awaitCancellation()
        } finally {
            finished.add(index)
        }
        withTimeout(5_000) {
            val load = async { preparePlaybackSource<Unit>(true, { pending(0) }, { pending(1) }) }
            started.forEach { it.await() }
            load.cancelAndJoin()
            assertTrue(load.isCancelled)
            assertEquals(setOf(0, 1), finished)
        }
    }
}
