package app.autplay.playback

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.abs

/** One bounded QA start and seek. Do not refresh its timestamp on export or retry. */
internal class DispatchAudioWindow(private val started: Long, private val wallMs: Long) {
    private var first: Long? = null
    private var seek: Long? = null
    private var resumed: Long? = null
    private var discontinuity: Long? = null
    private var failures = 0

    val playing get() = first != null
    val complete get() = resumed != null

    fun seekRequested(at: Long) {
        check(seek == null && at >= requireNotNull(first))
        seek = at
    }

    fun seekApplied(at: Long) {
        val sent = seek ?: return
        if (at >= sent && discontinuity == null) discontinuity = at
    }

    fun advancing(at: Long) {
        if (at < started) return
        if (first == null) first = at
        val applied = discontinuity ?: return
        if (resumed == null && at >= applied) resumed = at
    }

    fun underrun(at: Long) {
        if (at >= started) failures++
    }

    fun sample(now: Long, wallNow: Long): JsonObject? {
        val onset = first ?: return null
        val request = seek ?: return null
        val restart = resumed ?: return null
        if (now < restart || now - started !in 0L until 60_000L ||
            abs((wallNow - wallMs) - (now - started)) > 1_000L) return null
        return buildJsonObject {
            put("sampled_at", wallMs / 1000.0)
            put("first_audio_ms", onset - started)
            put("seek_ms", restart - request)
            put("underruns", failures)
        }
    }
}
