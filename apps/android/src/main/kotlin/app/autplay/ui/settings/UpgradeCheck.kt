package app.autplay.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.data.local.ProfileUpgradeCheck
import app.autplay.ui.AutPlayDialog
import app.autplay.ui.AutPlayTheme

/** An explicit first launch can request this prompt. Only a tap starts the local check. */
internal const val REQUEST_UPGRADE_CHECK = "app.autplay.action.REQUEST_UPGRADE_CHECK"

@Composable
internal fun UpgradeCheckPrompt(enable: () -> Boolean, open: () -> Unit, cancel: () -> Unit) {
    var unavailable by remember { mutableStateOf(false) }
    AutPlayTheme {
        AutPlayDialog(
            onDismissRequest = cancel,
            secure = true,
            title = { Text(stringResource(R.string.upgrade_check_title)) },
            text = {
                Text(
                    stringResource(if (unavailable) R.string.upgrade_check_late else R.string.upgrade_check_prompt),
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    if (unavailable || enable()) open() else unavailable = true
                }) {
                    Text(stringResource(if (unavailable) R.string.upgrade_check_open else R.string.upgrade_check_start))
                }
            },
            dismissButton = {
                TextButton(onClick = cancel) { Text(stringResource(R.string.upgrade_check_cancel)) }
            },
        )
    }
}

@Composable
internal fun UpgradeCheckResults(status: ProfileUpgradeCheck.Status, stop: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.upgrade_check_title), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.upgrade_check_local))
        for ((label, step) in listOf(
            R.string.upgrade_check_migration to status.migration,
            R.string.upgrade_check_queue to status.queue,
            R.string.upgrade_check_history to status.history,
            R.string.upgrade_check_sync to status.sync,
            R.string.upgrade_check_repeat to status.repeatSync,
            R.string.upgrade_check_extension to status.extension,
        )) {
            val result = when (step) {
                ProfileUpgradeCheck.Step.WAITING -> R.string.upgrade_check_waiting
                ProfileUpgradeCheck.Step.MATCH -> R.string.upgrade_check_match
                ProfileUpgradeCheck.Step.UNAVAILABLE -> R.string.upgrade_check_unavailable
                ProfileUpgradeCheck.Step.INCONCLUSIVE -> R.string.upgrade_check_inconclusive
            }
            Text(stringResource(R.string.upgrade_check_row, stringResource(label), stringResource(result)))
        }
        OutlinedButton(onClick = stop, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.upgrade_check_stop))
        }
    }
}
