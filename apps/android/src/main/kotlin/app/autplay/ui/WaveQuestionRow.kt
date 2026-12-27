package app.autplay.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.autplay.R
import app.autplay.application.recommendation.AudibleWaveTrack
import app.autplay.application.recommendation.WaveAnswerQueue
import app.autplay.application.recommendation.WavePrompt
import app.autplay.application.recommendation.WaveQuestions
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.WaveFit
import app.autplay.playback.PlaybackRuntimeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun WaveQuestionRow(
    db: AutPlayDatabase,
    track: AudibleWaveTrack,
    queue: WaveAnswerQueue? = null,
    current: () -> Boolean,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    key(db, track, lifecycle, queue) {
        val active by rememberUpdatedState(current)
        fun playing() = lifecycle.currentStateFlow.value == Lifecycle.State.RESUMED && active() &&
            AudibleWaveTrack.from(track.profile, PlaybackRuntimeState.state.value) == track
        val scope = rememberCoroutineScope()
        var prompt by remember { mutableStateOf<WavePrompt?>(null) }
        var visible by remember { mutableStateOf(false) }
        var expanded by remember { mutableStateOf(false) }
        var saving by remember { mutableStateOf(false) }
        var failed by remember { mutableStateOf(false) }
        LaunchedEffect(lifecycle) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                try {
                    db.invalidationTracker.createFlow("wave_question", "wave_suitability", "user_track_ref",
                        "user_track_preference", "tombstone", "aggregate_redirect", "queue_entry").collect {
                        prompt = WaveQuestions.current(db, track)?.takeIf { playing() }
                        if (prompt == null) expanded = false
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // This optional read must not interrupt playback if the profile closes.
                } finally {
                    prompt = null
                    visible = false
                    expanded = false
                }
            }
        }
        val value = prompt
        val label = value?.let { homeWaveGenreLabel(it.slot.theme) }
        if (value != null && label != null) {
            LaunchedEffect(visible, value.slot.shownAtMs) {
                if (visible && value.slot.shownAtMs == null) {
                    try {
                        prompt = WaveQuestions.show(db, track, ::playing)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Optional prompts must never delay or interrupt playback.
                        prompt = null
                    }
                }
            }

            fun commit(choice: WaveFit?, dismiss: Boolean = false) {
                if (saving || !playing()) return
                saving = true
                failed = false
                scope.launch {
                    try {
                        prompt = WaveQuestions.save(db, track, value, choice, dismiss, ::playing, queue)
                        expanded = false
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        failed = true
                    } finally {
                        saving = false
                    }
                }
            }

            val question = stringResource(R.string.wave_fit_question, label)
            val choice = value.answer?.choice
            TextButton(
                enabled = !saving && value.slot.shownAtMs != null,
                onClick = { expanded = true },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .onVisibilityChanged(minFractionVisible = 0.5f) { visible = it }
                    .testTag("wave-fit-open"),
            ) {
                Text(if (choice == null) question else
                    stringResource(R.string.wave_fit_edit, label, stringResource(choice.label())),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }

            if (expanded) {
                AlertDialog(
                    onDismissRequest = { commit(null, dismiss = true) },
                    title = { Text(question) },
                    text = {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            for (answer in WaveFit.entries) {
                                TextButton(
                                    onClick = { commit(answer) }, enabled = !saving,
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                        .semantics { selected = choice == answer }.testTag("wave-fit-${answer.name}"),
                                ) { Text(stringResource(answer.label())) }
                            }
                            if (choice != null) {
                                TextButton(onClick = { commit(null) }, enabled = !saving,
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("wave-fit-clear")) {
                                    Text(stringResource(R.string.wave_fit_clear))
                                }
                            }
                            if (failed) {
                                Text(stringResource(R.string.wave_fit_error), color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { commit(null, dismiss = true) }, enabled = !saving,
                            modifier = Modifier.heightIn(min = 48.dp).testTag("wave-fit-close")) {
                            Text(stringResource(R.string.wave_fit_close))
                        }
                    },
                )
            }
        }
    }
}

internal fun WaveFit.label() = when (this) {
    WaveFit.STRONG -> R.string.wave_fit_strong
    WaveFit.PARTIAL -> R.string.wave_fit_partial
    WaveFit.NO -> R.string.wave_fit_no
    WaveFit.UNSURE -> R.string.wave_fit_unsure
}
