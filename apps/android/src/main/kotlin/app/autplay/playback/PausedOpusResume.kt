package app.autplay.playback

import app.autplay.application.sync.ClientEventBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

internal enum class ResumeOrigin { ACTION_RESUME, SYSTEM }

internal data class PausedOpusTarget(
    val owner: PlaybackRecoveryOwner,
    val binding: ClientEventBinding?,
    val queue: String,
    val track: String,
    val original: String,
    val selection: Long,
    val restore: Long,
    val pause: Long,
)

/** Only explicit resumes of paused personal Opus items enter this path. All player calls
 * stay on its looper. The resolver owns the IO dispatcher for its one-shot cache check. */
internal class PausedOpusResume(private val scope: CoroutineScope) {
    private var lookup: Job? = null
    private var grant: Job? = null
    private var revision = 0L

    // Media3 invokes prepare() immediately before play() on an idle player. Give
    // play() the chance to take over, without discarding a standalone prepare().
    fun deferSystemPrepare(target: () -> PausedOpusTarget?, prepare: () -> Unit) {
        val expected = target() ?: return
        val ticket = revision
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            yield()
            if (ticket == revision && lookup?.isActive != true && grant?.isActive != true &&
                target() == expected) prepare()
        }
    }

    fun start(
        origin: ResumeOrigin,
        online: OnlinePlaybackDevice,
        target: () -> PausedOpusTarget?,
        hasOriginal: suspend () -> Boolean,
        downloaded: () -> Boolean,
        replace: () -> Unit,
        settle: () -> Unit,
        play: () -> Unit,
        idle: () -> Boolean,
    ) {
        cancel()
        val expected = target() ?: return
        val ticket = revision
        fun current() = ticket == revision && target() == expected

        // A previous acquire must not start this occurrence while the new check is suspended.
        if (online.awaitingAuthorization) online.cancelStart()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val available = try {
                    hasOriginal()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                if (!isActive || !current()) return@launch
                // Decide about the lease only now. An existing grant could expire during IO.
                grant = online.startWhile(::current) granted@{
                    if (!current()) return@granted
                    // The Room observer can install this same original during either wait.
                    if (available && !downloaded()) replace()
                    if (!current()) return@granted
                    if (origin == ResumeOrigin.ACTION_RESUME || downloaded() || idle()) settle()
                    if (current() && !online.needsPlaybackGrant()) play()
                }
            } finally {
                if (ticket == revision) lookup = null
            }
        }
        lookup = job
        job.start()
    }

    fun cancel() {
        revision++
        lookup?.cancel()
        lookup = null
        grant?.cancel()
        grant = null
    }
}
