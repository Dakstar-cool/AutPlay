package app.autplay.ui.profilepairing

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import app.autplay.R
import app.autplay.application.sync.MusicResetStatus
import app.autplay.ui.AutPlayDialog
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal data class MusicResetActions(
    val status: suspend () -> MusicResetStatus,
    val reset: suspend (operation: String, expected: String?) -> Unit,
)

@Composable
internal fun MusicResetControl(actions: MusicResetActions, enabled: Boolean) {
    var show by remember { mutableStateOf(false) }
    var completed by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { show = true; completed = false }, enabled = enabled,
        modifier = Modifier.testTag("music-reset-open")) {
        Text(stringResource(R.string.music_reset_open), color = MaterialTheme.colorScheme.error)
    }
    if (completed) Text(stringResource(R.string.music_reset_complete))
    if (show) MusicResetConfirmation(actions, onDismiss = { show = false }, onComplete = {
        show = false
        completed = true
    })
}

@Composable
private fun MusicResetConfirmation(actions: MusicResetActions, onDismiss: () -> Unit, onComplete: () -> Unit) {
    var step by remember { mutableIntStateOf(1) }
    var attempt by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf<MusicResetStatus?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val operation = remember { UUID.randomUUID().toString() }
    val currentActions by rememberUpdatedState(actions)
    val scope = rememberCoroutineScope()
    LaunchedEffect(attempt) {
        try {
            failed = false
            status = currentActions.status()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }
    val warning = when (step) {
        1 -> R.string.music_reset_warning_data
        2 -> R.string.music_reset_warning_devices
        else -> R.string.music_reset_warning_final
    }
    AutPlayDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.music_reset_confirmation_title, step)) },
        text = {
            androidx.compose.foundation.layout.Column {
                Text(stringResource(warning))
                if (status?.pending == true) Text(stringResource(R.string.music_reset_pending))
                if (busy) Text(stringResource(R.string.music_reset_running))
                if (failed) Text(stringResource(R.string.music_reset_failed), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && (status?.pending == false || failed && status == null),
                modifier = Modifier.testTag("music-reset-confirm"),
                onClick = {
                    val current = status
                    if (current == null) attempt++
                    else if (step < 3) step++
                    else {
                        busy = true
                        failed = false
                        scope.launch {
                            try {
                                currentActions.reset(operation, current.id)
                                onComplete()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                failed = true
                            } finally {
                                busy = false
                            }
                        }
                    }
                },
            ) {
                Text(stringResource(when {
                    status == null && failed -> R.string.profile_retry
                    step == 3 -> R.string.music_reset_confirm
                    else -> R.string.music_reset_continue
                }), color = if (step == 3 && !busy) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy, modifier = Modifier.testTag("music-reset-cancel")) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}
