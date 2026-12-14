package app.autplay

import app.autplay.domain.LocalId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest

/** Separate the two refills by the recording IDs the player actually sent. */
internal class WaveExitReplies(
    private val named: List<String>,
    private val late: String,
    private val personal: List<String>,
    private val continuation: List<String>,
) {
    val started = CountDownLatch(1)
    val release = CountDownLatch(1)
    val answered = CountDownLatch(1)
    val continuationRequest = LocalId.random().value

    fun respond(request: RecordedRequest): MockResponse {
        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
        val excluded = body["exclude_recording_ids"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet()
        return when {
            "wave_session" in body -> ranking(personal)
            excluded == named.toSet() -> {
                started.countDown()
                if (!release.await(4, TimeUnit.SECONDS)) return MockResponse().setResponseCode(503)
                ranking(listOf(late)).also { answered.countDown() }
            }
            excluded == personal.toSet() -> ranking(continuation, continuationRequest)
            else -> MockResponse().setResponseCode(503)
        }
    }

    private fun ranking(recordings: List<String>, requestId: String = LocalId.random().value): MockResponse {
        val body = buildJsonObject {
            put("recommendation_request_id", requestId)
            put("replay", "served")
            put("items", buildJsonArray {
                recordings.forEachIndexed { index, recording ->
                    add(buildJsonObject {
                        put("recommendation_request_id", requestId)
                        put("recording_id", recording)
                        put("source_rank", index + 1)
                        put("score", 1.0)
                        put("reason_code", "BASELINE")
                        put("section", "recommendations")
                    })
                }
            })
        }
        return MockResponse().setHeader("Content-Type", "application/json").setBody(body.toString())
    }
}
