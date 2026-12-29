package app.autplay.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.autplay.R
import app.autplay.application.recommendation.WaveAnswerConflict
import app.autplay.application.recommendation.WaveAnswerExchange
import app.autplay.application.recommendation.WaveAnswerQueue
import app.autplay.application.recommendation.WaveAnswerSession
import app.autplay.application.recommendation.WaveAnswerTarget
import app.autplay.application.recommendation.WaveConflictAction
import app.autplay.application.recommendation.WaveQuestions
import app.autplay.application.recommendation.matchesWaveTarget
import app.autplay.application.sync.WaveAnswerAuthority
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.network.OkHttpWaveAnswerTransport
import app.autplay.data.settings.NonSecretSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class WaveConflictKey(
    val target: WaveAnswerTarget, val revision: Long, val localEventId: String, val remoteEventId: String,
) {
    override fun toString() = "WaveConflictKey(<redacted>)"
}

/** Per queue and foreground visit. The IO scan and UI callbacks can overlap. */
internal class WaveConflictDeferrals {
    private val deferred = mutableSetOf<WaveConflictKey>()

    @Synchronized fun defer(key: WaveConflictKey) { deferred.add(key) }
    @Synchronized fun allows(key: WaveConflictKey) = key !in deferred
    @Synchronized fun onResume() { deferred.clear() }
}

private class AnswerConflict(
    val session: WaveAnswerSession, val key: WaveConflictKey,
    val track: String, val pair: WaveAnswerConflict,
) {
    val local get() = pair.local.choice
    val remote get() = pair.remote.mutation.choice
}

/** A dismissed conflict stays in Room. Never silently resolve one by device time or by retry. */
private suspend fun nextConflict(
    db: AutPlayDatabase, queue: WaveAnswerQueue, exchange: WaveAnswerExchange,
    start: WaveAnswerSession, postponed: WaveConflictDeferrals,
): AnswerConflict? {
    val profile = start.binding.profileId.toString()
    for (target in queue.targets(start)) {
        val other = queue.conflict(start, target) ?: continue
        val local = queue.local(start, target) ?: continue
        val key = WaveConflictKey(target, other.revision, local.eventId, other.mutation.eventId)
        if (!postponed.allows(key)) continue
        val ref = db.waveAnswerQueueDao().tracks(profile, target.serverRecordingId)
            .firstOrNull { it.matchesWaveTarget(profile, target) } ?: continue
        val label = listOfNotNull(ref.rawArtist, ref.rawTitle).filter { it.isNotBlank() }.joinToString(" — ")
        val pair = WaveAnswerConflict(local, other)
        if (label.isBlank() || !exchange.review(start, pair, WaveConflictAction.SHOW)) continue
        return AnswerConflict(start, key, label, pair)
    }
    return null
}

@Composable
internal fun WaveAnswerDelivery(
    db: AutPlayDatabase, authority: WaveAnswerAuthority, queue: WaveAnswerQueue, expected: NonSecretSettings,
) {
    val origin = expected.serverBaseUrl ?: return
    val binding = expected.m5Binding ?: return
    if (!WaveQuestions.pilot || expected.accountSignedOut) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val exchange = remember(origin, authority, queue) {
        WaveAnswerExchange(queue, OkHttpWaveAnswerTransport(
            origin.trimEnd('/') + "/api/v1", authority::current, authority::access,
        ))
    }
    var question by remember(queue, binding) { mutableStateOf<AnswerConflict?>(null) }
    val postponed = remember(queue, lifecycle) { WaveConflictDeferrals() }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { postponed.onResume() }
    var busy by remember(queue, binding) { mutableStateOf(false) }
    val changed = remember(lifecycle, exchange, binding) { Channel<Unit>(Channel.CONFLATED) }
    DisposableEffect(changed) { onDispose { changed.close() } }
    LaunchedEffect(lifecycle, exchange, binding) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            launch {
                db.invalidationTracker.createFlow("wave_answer_queue").collect { changed.trySend(Unit) }
            }
            try {
                var refresh = true
                while (isActive) {
                    try {
                        val candidate = withContext(Dispatchers.IO) {
                            val key = authority.current() ?: return@withContext null
                            if (key.sessionId != binding.sessionId) return@withContext null
                            val parents = authority.parents(key) ?: return@withContext null
                            if (parents.isNotEmpty() && !queue.rotate(parents, key)) return@withContext null
                            if (parents.size > 1) authority.queueCommitted(key)
                            val start = exchange.synchronize(key, refresh) ?: return@withContext null
                            nextConflict(db, queue, exchange, start, postponed)
                        }
                        // The user may have pressed Later after this scan selected the same row.
                        question = candidate?.takeIf { postponed.allows(it.key) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Transient network or storage failure leaves the event pending for a later pass.
                        question = null
                    }
                    delay(1_500)
                    refresh = withTimeoutOrNull(60_000) { changed.receive() } == null
                }
            } finally {
                question = null
            }
        }
    }

    val item = question ?: return
    val context = LocalContext.current
    val theme = homeWaveGenreLabel(item.key.target.theme) ?: return
    if (binding.sessionId != item.session.binding.sessionId) return
    fun later() {
        if (busy || question?.key != item.key || lifecycle.currentState != Lifecycle.State.RESUMED) return
        postponed.defer(item.key)
        question = null
        changed.trySend(Unit)
    }
    fun resolve(keep: Boolean) {
        if (busy || question?.key != item.key || lifecycle.currentState != Lifecycle.State.RESUMED) return
        busy = true
        scope.launch {
            val applied = try {
                val action = if (keep) WaveConflictAction.KEEP_LOCAL else WaveConflictAction.ACCEPT_REMOTE
                withContext(Dispatchers.IO) { exchange.review(item.session, item.pair, action) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            } finally {
                busy = false
            }
            if (question?.key == item.key) {
                question = null
                if (!applied) {
                    // A stale conflict or expired session must be revalidated before another choice.
                    if (lifecycle.currentState == Lifecycle.State.RESUMED) {
                        Toast.makeText(context, R.string.wave_fit_error, Toast.LENGTH_SHORT).show()
                    }
                    changed.trySend(Unit)
                }
            }
        }
    }
    AlertDialog(
        onDismissRequest = ::later,
        title = { Text(stringResource(R.string.wave_fit_conflict_title, theme)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(item.track)
                Text(stringResource(R.string.wave_fit_this_device, stringResource(item.local?.label()
                    ?: R.string.wave_fit_removed)))
                Text(stringResource(R.string.wave_fit_other_device, stringResource(item.remote?.label()
                    ?: R.string.wave_fit_removed)))
                TextButton(onClick = ::later, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.wave_fit_later))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { resolve(true) }, enabled = !busy,
                modifier = Modifier.heightIn(min = 48.dp).testTag("wave-fit-keep-local")) {
                Text(stringResource(R.string.wave_fit_keep_this))
            }
        },
        dismissButton = {
            TextButton(onClick = { resolve(false) }, enabled = !busy,
                modifier = Modifier.heightIn(min = 48.dp).testTag("wave-fit-accept-remote")) {
                Text(stringResource(R.string.wave_fit_use_other))
            }
        },
    )
}
