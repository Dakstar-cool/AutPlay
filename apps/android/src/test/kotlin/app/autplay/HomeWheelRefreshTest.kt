package app.autplay

import app.autplay.application.recommendation.HomeWheelSuggestions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeWheelRefreshTest {
    @Test fun artistCacheWritesAllowFirstResultAndOneCatchUpWithLatestInput(): Unit = runBlocking {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val updates = flow {
            emit(0)
            started.await()
            for (page in 1..100) emit(page)
            finish.complete(Unit)
        }
        val shown = mutableListOf<Double?>()
        withTimeout(5_000) {
            collectHomeWheelSuggestions(flowOf(true), updates, load = { _, page ->
                started.complete(Unit)
                finish.await()
                HomeWheelSuggestions(weights = mapOf("rock" to page.toDouble()))
            }) { shown += it.weights["rock"] }
        }
        assertEquals(listOf(0.0, 100.0), shown)
    }

    @Test fun expiryRefreshesWithoutAnotherWriteAndNewInputReplacesTheTimer(): Unit = runBlocking {
        val updates = MutableStateFlow(1)
        val passes = mutableListOf<Int>()
        val done = CompletableDeferred<Unit>()
        val job = launch {
            collectHomeWheelSuggestions(flowOf(false), updates, load = { _, input ->
                passes += input
                when (passes.size) {
                    1 -> HomeWheelSuggestions(packExpiresAtMs = 0)
                    2 -> HomeWheelSuggestions(historyRefreshAtMs = 0)
                    else -> HomeWheelSuggestions(packExpiresAtMs = System.currentTimeMillis() + 60_000)
                }
            }) {
                if (passes.size == 3) updates.value = 2
                if (passes.size == 4) done.complete(Unit)
            }
        }
        withTimeout(5_000) { done.await() }
        job.cancelAndJoin()
        assertEquals(listOf(1, 1, 1, 2), passes)
    }

    @Test fun failedReadDropsStaleMixesAndNextChangeCanRestoreThem(): Unit = runBlocking {
        val updates = MutableStateFlow(1)
        val restored = CompletableDeferred<Unit>()
        val shown = mutableListOf<HomeWheelSuggestions>()
        val ranked = HomeWheelSuggestions(weights = mapOf("rock" to 1.0))
        val job = launch {
            collectHomeWheelSuggestions(flowOf(true), updates, load = { _, input ->
                if (input == 2) error("Read failed")
                ranked
            }) {
                shown += it
                if (shown.size == 3) restored.complete(Unit) else updates.value++
            }
        }
        withTimeout(5_000) { restored.await() }
        job.cancelAndJoin()
        assertEquals(listOf(ranked, HomeWheelSuggestions(), ranked), shown)
    }

    @Test fun losingVaultAccessCancelsOnlineRankingAndRejectsLateResults(): Unit = runBlocking {
        val connection = MutableStateFlow(true)
        val started = CompletableDeferred<Unit>()
        val offline = CompletableDeferred<Unit>()
        val shown = mutableListOf<HomeWheelSuggestions>()
        val local = HomeWheelSuggestions(weights = mapOf("pop" to 2.0))
        val job = launch {
            collectHomeWheelSuggestions(connection, flowOf(Unit), load = { online, _ ->
                if (online) {
                    started.complete(Unit)
                    try {
                        awaitCancellation()
                    } catch (_: CancellationException) {
                        // A late read returned even though the network changed.
                        HomeWheelSuggestions(weights = mapOf("rock" to 1.0))
                    }
                } else local
            }) {
                shown += it
                if (it == local) offline.complete(Unit)
            }
        }
        withTimeout(5_000) {
            started.await()
            connection.value = false
            offline.await()
        }
        job.cancelAndJoin()
        assertEquals(listOf(local), shown)
    }

    @Test fun leavingTheProfileCancelsRunningAndQueuedWorkWithoutClearingTheNextWheel(): Unit = runBlocking {
        val started = CompletableDeferred<Unit>()
        val queued = CompletableDeferred<Unit>()
        val updates = flow {
            emit(1)
            started.await()
            emit(2)
            queued.complete(Unit)
        }
        val passes = mutableListOf<Int>()
        val shown = mutableListOf<HomeWheelSuggestions>()
        val job = launch {
            collectHomeWheelSuggestions(flowOf(true), updates, load = { _, input ->
                passes += input
                started.complete(Unit)
                awaitCancellation()
            }) { shown += it }
        }
        withTimeout(5_000) { queued.await() }
        job.cancelAndJoin()
        assertEquals(listOf(1), passes)
        assertTrue(shown.isEmpty())
    }
}
