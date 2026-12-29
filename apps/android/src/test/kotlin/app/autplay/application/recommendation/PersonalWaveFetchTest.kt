package app.autplay.application.recommendation

import app.autplay.application.server.ServerFeatureHttpException
import app.autplay.application.server.ServerRecommendationResult
import app.autplay.data.security.SessionRequiredException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PersonalWaveFetchTest {
    @Test fun slowRankingCanUseVaultOnlyWhileConnected(): Unit = runBlocking {
        val fetch = PersonalWaveFetch.load { awaitCancellation() }
        assertNull(fetch.response)
        assertTrue(fetch.useVault(true))
        assertFalse(fetch.useVault(false))
    }

    @Test fun aTemporaryRankingFailureAllowsTheLibraryOnStartAndRefill(): Unit = runBlocking {
        for (refill in listOf(false, true)) {
            for (cause in listOf(IOException(), ServerFeatureHttpException.from(429, null),
                    ServerFeatureHttpException.from(503, null))) {
                val fetch = PersonalWaveFetch.load(refill) { throw cause }
                assertNull(fetch.response)
                assertTrue(fetch.useVault(true))
                assertFalse(fetch.useVault(false))
            }
        }
    }

    @Test fun losingAuthorityOrLeavingTheScreenCannotGrantStreaming(): Unit = runBlocking {
        for (refill in listOf(false, true)) {
            assertFalse(PersonalWaveFetch.load(refill) { throw SessionRequiredException() }.useVault(true))
            val cancel = CancellationException("screen closed")
            // Coroutine stack-trace recovery may copy exceptions across the timeout boundary.
            val cancelled = runCatching { PersonalWaveFetch.load(refill) { throw cancel } }.exceptionOrNull()
            assertTrue(cancelled is CancellationException)
            assertEquals(cancel.message, cancelled?.message)
        }
        for (cause in listOf(ServerFeatureHttpException.from(401, null), ServerFeatureHttpException.from(403, null),
                IllegalStateException("SERVER_PROFILE_NOT_ACTIVE"))) {
            assertFalse(PersonalWaveFetch.load(true) { throw cause }.useVault(true))
            val failure = runCatching { PersonalWaveFetch.load { throw cause } }.exceptionOrNull()
            assertEquals(cause.javaClass, failure?.javaClass)
            assertEquals(cause.message, failure?.message)
        }
        assertFalse(PersonalWaveFetch.local.useVault(true))
    }

    @Test fun anOnlineRankingSurvivesButCannotPlayAStreamAfterDisconnection(): Unit = runBlocking {
        val response = ServerRecommendationResult("request", "served", emptyList())
        val fetch = PersonalWaveFetch.load { response }
        assertSame(response, fetch.response)
        assertTrue(fetch.useVault(true))
        assertFalse(fetch.useVault(false))
    }
}
