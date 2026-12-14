package app.autplay.playback

import java.io.IOException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext

/** Only optional network work waits here. Stream reads, controls and cache reads never wait. */
internal class PlaybackNetworkPriority : AbstractCoroutineContextElement(Key) {
    private val buffering = MutableStateFlow(false)

    fun update(streamRequested: Boolean, ready: Boolean, bufferedMs: Long, remainingMs: Long?) {
        val target = remainingMs?.coerceIn(0L, RESERVE_MS) ?: RESERVE_MS
        buffering.value = streamRequested && (!ready || bufferedMs < target)
    }

    /** A seek can start while the active profile is being checked. Validate again after it. */
    suspend fun awaitAudio(validate: suspend () -> Unit = {}) {
        do {
            buffering.first { !it }
            validate()
            currentCoroutineContext().ensureActive()
        } while (buffering.value)
    }

    /** Carry the same priority into each HTTP attempt, including catalogue retries. */
    suspend fun <T> afterAudio(block: suspend () -> T): T = withContext(this) {
        awaitAudio()
        block()
    }

    /** Only for a cancellable image GET. Each restart must validate the current profile again. */
    suspend fun <T : Any> readArtwork(validate: suspend () -> Unit, read: suspend () -> T): T {
        repeat(MAX_ARTWORK_ATTEMPTS) {
            awaitAudio(validate)
            val image = coroutineScope {
                val needsAudio = async(start = CoroutineStart.UNDISPATCHED) { buffering.first { it } }
                val request = async { if (buffering.value) null else read() }
                try {
                    select<T?> {
                        request.onAwait { it }
                        needsAudio.onAwait { null }
                    }
                } finally {
                    needsAudio.cancel()
                    request.cancel()
                }
            }
            if (image != null) return image
        }
        throw IOException("ARTWORK_INTERRUPTED_BY_PLAYBACK")
    }

    companion object Key : CoroutineContext.Key<PlaybackNetworkPriority> {
        private const val MAX_ARTWORK_ATTEMPTS = 3
        private const val RESERVE_MS = 5_000L
        val current = PlaybackNetworkPriority()
    }
}
