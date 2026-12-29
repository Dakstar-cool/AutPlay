package app.autplay.voice

import app.autplay.application.voice.VoiceSeries
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class VoiceCaptureTest {
    @Test fun noWakeWithoutASeriesAndNoExtraTimeForTheLastCommand() {
        assertEquals(0L, captureRemainingMs(null, true, 0, 0))
        assertEquals(10_000L, captureRemainingMs(null, false, 10, 10))
        assertEquals(0L, captureRemainingMs(null, false, 10, 9))
        assertEquals(0L, captureRemainingMs(null, false, 10, 10_010))
        val series = VoiceSeries()
        assertTrue(series.startWaiting(50))
        assertEquals(30_000L, captureRemainingMs(series, true, 50, 50))
        assertTrue(series.acceptFinal("слушай плеер", listOf(.9, .9), 28_000))
        assertTrue(series.startCommand(28_050))
        assertEquals(2_000L, captureRemainingMs(series, false, 28_050, 28_050))
        assertEquals(0L, captureRemainingMs(series, false, 28_050, 30_050))
        series.close()
        assertEquals(0L, captureRemainingMs(series, true, 50, 60))
    }

    private class Recorder {
        val events = CopyOnWriteArrayList<String>()
        val stopped = CompletableDeferred<Unit>()
        @Volatile var remaining = 30_000L

        suspend fun record(
            authorize: suspend () -> Unit = {},
            failAt: String? = null,
            read: suspend () -> String = { "accepted" },
        ) = withVoiceCapture(
            authorize = { events += "check"; authorize() },
            remainingMs = { remaining },
            start = { events += "start"; check(failAt != "start") },
            stop = { events += "stop"; stopped.complete(Unit); check(failAt != "stop") },
            release = { events += "release" },
            read = { events += "read"; check(failAt != "read"); read() },
        )
    }

    @Test fun expiredDeniedOrCancelledDuringSetupNeverStart() = runBlocking {
        val expired = Recorder()
        assertNull(expired.record(authorize = { expired.remaining = 0 }))
        val denied = Recorder()
        val error = runCatching { denied.record(authorize = { throw SecurityException() }) }.exceptionOrNull()
        assertTrue(error is SecurityException)
        val cancelled = Recorder()
        val checking = CompletableDeferred<Unit>()
        val job = launch {
            cancelled.record(authorize = { checking.complete(Unit); kotlinx.coroutines.awaitCancellation() })
        }
        checking.await()
        job.cancelAndJoin()
        listOf(expired, denied, cancelled).forEach {
            assertEquals(listOf("check", "release"), it.events)
        }
    }

    @Test fun onlyAnInTimeResultSurvivesAndReleaseIsLastEvenOnFailure() = runBlocking {
        val expected = listOf("check", "start", "read", "stop", "release")
        val success = Recorder()
        assertEquals("accepted", success.record())
        assertEquals(expected, success.events)
        val late = Recorder()
        assertNull(late.record { late.remaining = 0; "late" })
        assertEquals(expected, late.events)
        for (stage in listOf("start", "read", "stop")) {
            val failing = Recorder()
            val failure = runCatching { failing.record(failAt = stage) }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertEquals(if (stage == "start") listOf("check", "start", "release") else expected, failing.events)
        }
    }

    @Test fun cancellationStopsBeforeBlockedDecoderReturnsAndReleasesAfterwards() = runBlocking {
        val recorder = Recorder()
        val decoding = CompletableDeferred<Unit>()
        val resume = CountDownLatch(1)
        val job = launch(Dispatchers.IO) {
            recorder.record {
                decoding.complete(Unit)
                check(resume.await(10, TimeUnit.SECONDS))
                "late"
            }
        }
        try {
            withTimeout(5_000) {
                decoding.await()
                job.cancel()
                recorder.stopped.await()
            }
            assertEquals(listOf("check", "start", "read", "stop"), recorder.events)
        } finally {
            resume.countDown()
            job.cancelAndJoin()
        }
        assertEquals(listOf("check", "start", "read", "stop", "release"), recorder.events)
    }

    @Test fun watchdogStopsEvenWithoutAnotherReadOrUserCancellation() = runBlocking {
        val recorder = Recorder().apply { remaining = 10L }
        val result = async {
            recorder.record {
                recorder.stopped.await()
                recorder.remaining = 0L
                "expired"
            }
        }
        assertNull(withTimeout(5_000) { result.await() })
        assertEquals(listOf("check", "start", "read", "stop", "release"), recorder.events)
    }
}
