package app.autplay.application.recommendation

import app.autplay.application.server.ServerFeatureHttpException
import app.autplay.application.server.ServerRecommendationResult
import app.autplay.data.security.SessionRequiredException
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PersonalWaveFetchTest {
    // The local JUnit target has no coroutines-test dependency. Drive only withTimeout's timer.
    @OptIn(InternalCoroutinesApi::class)
    private class Deadline : CoroutineDispatcher(), Delay {
        private var remaining = 0L
        private var timeout: Runnable? = null

        override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()

        override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) =
            error("Unexpected delay")

        override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle {
            check(timeout == null)
            remaining = timeMillis
            timeout = block
            return DisposableHandle { timeout = null }
        }

        fun advanceBy(millis: Long) {
            val task = checkNotNull(timeout)
            remaining -= millis
            if (remaining <= 0) task.run()
        }
    }

    @Test fun rankingDeadlinesApplyToStartAndRefillWithoutReplacingTheResult(): Unit = runBlocking {
        for (refill in listOf(false, true)) {
            for (unfamiliar in listOf(false, true)) {
                val timer = Deadline()
                var cancelled = false
                val pending = async(timer) {
                    PersonalWaveFetch.load(continuation = refill, unfamiliarOnly = unfamiliar) {
                        try { awaitCancellation() } finally { cancelled = true }
                    }
                }
                timer.advanceBy(if (unfamiliar) 14_999 else 3_999)
                assertFalse(pending.isCompleted)
                timer.advanceBy(1)
                assertTrue(pending.isCompleted)
                assertTrue(cancelled)
                val fetch = pending.await()
                assertNull(fetch.response)
                if (!unfamiliar) assertTrue(fetch.useVault(true))
                assertFalse(fetch.useVault(false))
            }
        }
    }

    @Test fun unfamiliarStartAndRefillAcceptTheOriginalRankingAfterTenSeconds(): Unit = runBlocking {
        for (refill in listOf(false, true)) {
            val timer = Deadline()
            val ranking = CompletableDeferred<ServerRecommendationResult>()
            val pending = async(timer) {
                PersonalWaveFetch.load(continuation = refill, unfamiliarOnly = true) { ranking.await() }
            }
            timer.advanceBy(10_001)
            assertFalse(pending.isCompleted)
            val response = ServerRecommendationResult("unfamiliar", "served", emptyList())
            ranking.complete(response)
            assertSame(response, pending.await().response)
        }
    }

    @Test fun cancellingAnUnfamiliarRequestInterruptsTheFetchImmediately(): Unit = runBlocking {
        for (refill in listOf(false, true)) {
            val timer = Deadline()
            var stopped = false
            val pending = async(timer) {
                PersonalWaveFetch.load(continuation = refill, unfamiliarOnly = true) {
                    try { awaitCancellation() } finally { stopped = true }
                }
            }
            timer.advanceBy(4_001)
            assertFalse(stopped)
            pending.cancel()
            assertTrue(stopped)
            assertTrue(pending.isCancelled)
        }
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
