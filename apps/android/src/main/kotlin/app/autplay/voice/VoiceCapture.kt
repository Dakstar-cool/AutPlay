package app.autplay.voice

import app.autplay.application.voice.VoiceSeries
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal const val COMMAND_CAPTURE_MS = 10_000L

internal fun captureRemainingMs(series: VoiceSeries?, waitingForWake: Boolean, start: Long, now: Long): Long {
    if (waitingForWake) return series?.remaining(now) ?: 0L
    val elapsed = now - start
    if (elapsed !in 0L..<COMMAND_CAPTURE_MS) return 0L
    return minOf(COMMAND_CAPTURE_MS - elapsed, series?.remaining(now) ?: COMMAND_CAPTURE_MS)
}

/**
 * The native wake decoder can block between reads. Stop independently on cancellation or
 * expiry, but keep the recorder allocated until both the reader and stop have returned.
 */
internal suspend fun <T> withVoiceCapture(
    authorize: suspend () -> Unit,
    remainingMs: () -> Long,
    start: () -> Unit,
    stop: () -> Unit,
    release: () -> Unit,
    read: suspend () -> T,
): T? {
    try {
        authorize()
        currentCoroutineContext().ensureActive()
        if (remainingMs() <= 0L) return null
        return coroutineScope {
            ensureActive()
            start()
            val watchdog = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    delay(remainingMs())
                } finally {
                    stop()
                }
            }
            try {
                ensureActive()
                if (remainingMs() <= 0L) null else read().takeIf { remainingMs() > 0L }
            } finally {
                watchdog.cancel()
            }
        }
    } finally {
        release()
    }
}
