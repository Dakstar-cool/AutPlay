package app.autplay

import app.autplay.application.server.ServerFeatureHttpException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtistCataloguePrefetchTest {
    @Test fun overloadStopsSpeculativeRequestsForTheCurrentTrack() = runBlocking {
        for (status in listOf(429, 503)) {
            val failure = ServerFeatureHttpException.from(status, null)
            var requests = 0
            val result = runCatching {
                artistPrefetchRequest<Unit> { requests++; throw failure }
                artistPrefetchRequest { requests++ }
            }
            assertSame(failure, result.exceptionOrNull())
            assertEquals(1, requests)
        }
    }

    @Test fun missingPageAllowsFallbackAndTrackChangesStillCancelWork() = runBlocking {
        assertNull(artistPrefetchRequest<Unit> { throw ServerFeatureHttpException.from(404, null) })
        assertEquals("next", artistPrefetchRequest { "next" })
        val cancelled = CancellationException("track changed")
        val result = runCatching { artistPrefetchRequest<Unit> { throw cancelled } }
        assertTrue(result.exceptionOrNull() is CancellationException)
    }
}
