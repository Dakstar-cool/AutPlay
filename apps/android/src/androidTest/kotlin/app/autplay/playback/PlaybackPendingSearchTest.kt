package app.autplay.playback

import android.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.AutPlayRuntime
import app.autplay.application.server.ServerFeatureHttpException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@UnstableApi
@RunWith(AndroidJUnit4::class)
class PlaybackPendingSearchTest {
    @Test fun manualTransitionsDuringSearchSuccessFailureAndRetry() = exercise(automatic = false)

    @Test fun automaticTransitionsDuringSearchSuccessFailureAndRetry() = exercise(automatic = true)

    private fun exercise(automatic: Boolean) = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = PlaybackServiceLifecycleTest.Fixture(4)
        val probe = PendingPlaybackProbe(fixture)
        val replies = listOf(Reply(200), Reply(503), Reply(200, held = false))
        val calls = AtomicInteger()
        val mode = if (automatic) "automatic" else "manual"
        try {
            fixture.vaultServer(object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method != "POST" || request.path != "$SEARCH_PATH?limit=25") {
                        return MockResponse().setResponseCode(404)
                    }
                    val reply = replies.getOrNull(calls.getAndIncrement()) ?: return MockResponse().setResponseCode(409)
                    val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                    if (body["query"]?.jsonPrimitive?.content != QUERY ||
                        body["operation_id"]?.jsonPrimitive?.content != reply.operationId
                    ) return MockResponse().setResponseCode(400)
                    reply.arrived.countDown()
                    if (!reply.release.await(15, TimeUnit.SECONDS)) return MockResponse().setResponseCode(504)
                    if (reply.status != 200) return MockResponse().setResponseCode(reply.status)
                    return MockResponse().setBody(
                        """{"contract_version":"internet-music-v1","search_id":"${reply.searchId}","candidates":[]}"""
                    )
                }
            }, setOf(SEARCH_PATH))
            fixture.start(List(fixture.tracks.size) { "readable" }) { probe.seed() }
            probe.attach()
            val server = AutPlayRuntime.serverFeatures(context, fixture.binding())
            suspend fun search(reply: Reply): Int = try {
                val result = server.searchInternetMusic(QUERY, reply.operationId)
                assertEquals("response belongs to this search", reply.searchId, result.id)
                200
            } catch (failure: ServerFeatureHttpException) {
                failure.status
            }

            suspend fun verify(index: Int, stage: String) {
                Log.i(TAG, "$mode entry=$index $stage")
                probe.verify(index)
            }

            verify(0, "before search")
            for (index in 0..1) {
                val reply = replies[index]
                val pending = async(Dispatchers.IO) { search(reply) }
                try {
                    assertTrue("search must reach the server", reply.arrived.await(5, TimeUnit.SECONDS))
                    verify(index, "awaiting HTTP ${reply.status} before transition")
                    assertFalse("search ended before transition", pending.isCompleted)
                    probe.advance(automatic)
                    verify(index + 1, "awaiting HTTP ${reply.status} after transition")
                    assertFalse("search ended before progress on the next entry", pending.isCompleted)
                } finally {
                    reply.release.countDown()
                }
                assertEquals(reply.status, pending.await())
                verify(index + 1, "received HTTP ${reply.status}")
            }
            assertEquals(200, search(replies.last()))
            verify(2, "retry succeeded")
            probe.advance(automatic)
            verify(3, "next transition after retry")
            assertEquals(replies.size, calls.get())
        } finally {
            replies.forEach { it.release.countDown() }
            probe.close()
        }
    }

    private class Reply(val status: Int, held: Boolean = true) {
        val operationId = UUID.randomUUID().toString()
        val searchId = UUID.randomUUID().toString()
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(if (held) 1 else 0)
    }

    private companion object {
        const val TAG = "AutPlayPendingSearch"
        const val SEARCH_PATH = "/api/v1/music/internet/search"
        const val QUERY = "Fixture ensemble"
    }
}
