package app.autplay.playback

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackNetworkPriorityTest {
    @Test fun interruptedArtworkRechecksTheProfileAndDiscardsPartialBytes() = runBlocking {
        val priority = PlaybackNetworkPriority()
        withTimeout(3_000) {
            var checks = 0
            var reads = 0
            val stopped = CompletableDeferred<Unit>()
            val cover = async {
                priority.readArtwork({ checks++ }) {
                    if (++reads == 1) {
                        try {
                            priority.update(true, false, 0, null)
                            awaitCancellation()
                        } finally {
                            stopped.complete(Unit)
                        }
                    }
                    "complete"
                }
            }
            stopped.await()
            assertFalse(cover.isCompleted)
            priority.update(true, true, 5_000, null)
            assertEquals("complete", cover.await())
            assertEquals(2, checks)
            assertEquals(2, reads)
        }
    }

    @Test fun cancelledArtworkDoesNotRestartAndHttpErrorsAreNotRetried() = runBlocking {
        val priority = PlaybackNetworkPriority()
        withTimeout(3_000) {
            val started = CompletableDeferred<Unit>()
            var reads = 0
            val obsolete = async {
                priority.readArtwork<Unit>({}) {
                    reads++
                    started.complete(Unit)
                    awaitCancellation()
                }
            }
            started.await()
            obsolete.cancelAndJoin()
            assertTrue(obsolete.isCancelled)
            val failure = IOException("HTTP 503")
            val result = runCatching {
                priority.readArtwork<Unit>({}) {
                    reads++
                    throw failure
                }
            }
            val reported = result.exceptionOrNull()
            assertTrue(reported is IOException)
            assertEquals(failure.message, reported?.message)
            assertEquals(2, reads)
        }
    }

    @Test fun recurrentBufferingBoundsImageRedownloads() = runBlocking {
        val priority = PlaybackNetworkPriority()
        withTimeout(3_000) {
            var reads = 0
            val result = runCatching {
                priority.readArtwork<Unit>({}) {
                    reads++
                    try {
                        priority.update(true, false, 0, null)
                        awaitCancellation()
                    } finally {
                        priority.update(false, false, 0, null)
                    }
                }
            }
            assertTrue(result.exceptionOrNull() is IOException)
            assertEquals(3, reads)
        }
    }

    @Test fun seekDuringValidationRechecksOwnerAndDropsCancelledCover() = runBlocking {
        val priority = PlaybackNetworkPriority()
        withTimeout(3_000) {
            var checks = 0
            val metadata = async(start = CoroutineStart.UNDISPATCHED) {
                priority.awaitAudio {
                    if (++checks == 1) priority.update(true, false, 0, null)
                }
            }
            assertFalse(metadata.isCompleted)
            var staleReads = 0
            val obsolete = async(start = CoroutineStart.UNDISPATCHED) {
                priority.afterAudio { staleReads++ }
            }
            obsolete.cancelAndJoin()
            priority.update(true, true, 4_999, null)
            assertFalse(metadata.isCompleted)
            priority.update(true, true, 5_000, null)
            metadata.await()
            assertEquals(2, checks)
            assertEquals(0, staleReads)
        }
    }

    @Test fun startupSeekAndPauseReleaseDeferredArtwork() = runBlocking {
        val priority = PlaybackNetworkPriority()
        withTimeout(3_000) {
            priority.awaitAudio()
            priority.update(true, false, 8_000, null)
            val cover = async(start = CoroutineStart.UNDISPATCHED) { priority.awaitAudio() }
            assertFalse(cover.isCompleted)
            priority.update(true, true, 5_000, null)
            cover.await()
            priority.update(true, true, 500, 60_000)
            val afterSeek = async(start = CoroutineStart.UNDISPATCHED) { priority.awaitAudio() }
            assertFalse(afterSeek.isCompleted)
            priority.update(false, false, 0, null)
            afterSeek.await()
            priority.update(true, true, 900, 900)
            priority.awaitAudio()
        }
    }
}
