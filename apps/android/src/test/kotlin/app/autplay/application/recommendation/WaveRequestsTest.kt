package app.autplay.application.recommendation

import app.autplay.domain.ServerProfileId
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WaveRequestsTest {
    private val profile = ServerProfileId("11111111-1111-4111-8111-111111111111")
    private val other = ServerProfileId("22222222-2222-4222-8222-222222222222")

    @Test fun packWaitsForEveryActiveWaveOnItsProfileOnly(): Unit = runBlocking {
        withTimeout(3_000) {
            val result = CompletableDeferred<String>()
            val wave = async(start = CoroutineStart.UNDISPATCHED) { WaveRequests.run(profile) { result.await() } }
            val refill = async(start = CoroutineStart.UNDISPATCHED) { WaveRequests.run(profile) { awaitCancellation() } }
            val pack = async(start = CoroutineStart.UNDISPATCHED) { WaveRequests.awaitIdle(profile) }
            assertFalse(pack.isCompleted)
            WaveRequests.awaitIdle(other)
            result.complete("ready")
            assertEquals("ready", wave.await())
            assertFalse(pack.isCompleted)
            refill.cancelAndJoin()
            pack.await()
            WaveRequests.awaitIdle(profile)
        }
    }

    @Test fun cancellingBackgroundWorkDoesNotCancelPlaybackAndFailureReleasesTheSlot(): Unit = runBlocking {
        withTimeout(3_000) {
            val wave = async(start = CoroutineStart.UNDISPATCHED) {
                WaveRequests.run(profile) {
                    val pack = async(start = CoroutineStart.UNDISPATCHED) { WaveRequests.awaitIdle(profile) }
                    pack.cancelAndJoin()
                    assertTrue(pack.isCancelled)
                    "playing"
                }
            }
            assertEquals("playing", wave.await())
            val failed = runCatching { WaveRequests.run(profile) { throw IOException() } }
            assertTrue(failed.exceptionOrNull() is IOException)
            WaveRequests.awaitIdle(profile)
        }
    }
}
