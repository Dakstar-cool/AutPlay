package app.autplay.ui.settings

import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.application.storage.StorageResult
import app.autplay.application.storage.appStorage
import app.autplay.ui.AutPlayDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

private enum class StorageOperation { Measure, Clear }

@Composable
internal fun StorageSettings() {
    val context = LocalContext.current.applicationContext
    StoragePage { clear -> appStorage(context, clear) }
}

@Composable
internal fun StoragePage(run: suspend (Boolean) -> StorageResult) {
    var result by remember { mutableStateOf<StorageResult?>(null) }
    var operation by remember { mutableStateOf<StorageOperation?>(StorageOperation.Measure) }
    var confirm by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val request = operation
    val busy = request != null
    LaunchedEffect(request) {
        if (request == null) return@LaunchedEffect
        failed = false
        try {
            result = run(request == StorageOperation.Clear)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Clearing may have removed files before the final inventory failed.
            if (request == StorageOperation.Clear) result = null
            failed = true
        } finally {
            operation = null
        }
    }
    val context = LocalContext.current
    fun size(bytes: Long?) = bytes?.let { Formatter.formatShortFileSize(context, it) } ?: "—"
    val current = result
    val usage = current?.usage
    val status = when {
        request == StorageOperation.Clear -> stringResource(R.string.storage_clearing)
        busy -> null
        failed -> stringResource(R.string.storage_error)
        current?.freed != null -> stringResource(
            if (current.partial) R.string.storage_partial else R.string.storage_freed, size(current.freed))
        else -> null
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SettingsPageSurface(stringResource(R.string.storage_used)) {
            // Reserve the same rows while the first inventory is running.
            Text(size(usage?.total), style = MaterialTheme.typography.headlineMedium)
            Box(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)) {
                if (usage != null) {
                    val fraction = (usage.cache.toDouble() / usage.total.coerceAtLeast(1)).toFloat().coerceIn(0f, 1f)
                    Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).background(MaterialTheme.colorScheme.primary))
                }
            }
            Text(
                if (usage?.cache == 0L) stringResource(R.string.storage_empty)
                else stringResource(R.string.storage_cache_total, size(usage?.cache)),
                color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleMedium,
            )
            SettingsHint(stringResource(R.string.storage_scope))
            Button(
                onClick = { confirm = true },
                enabled = !busy && !failed && usage != null && usage.cache > 0,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("storage-clear"),
            ) { Text(stringResource(R.string.storage_clear)) }
            OutlinedButton(
                onClick = { operation = StorageOperation.Measure }, enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("storage-refresh"),
            ) {
                var showProgress by remember(request) { mutableStateOf(false) }
                if (request == StorageOperation.Measure) {
                    LaunchedEffect(Unit) { delay(400); showProgress = true }
                }
                Text(stringResource(if (showProgress) R.string.storage_measuring else R.string.action_refresh),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
            if (status != null) Text(status, Modifier.testTag("storage-status").semantics {
                liveRegion = LiveRegionMode.Polite
            }, style = MaterialTheme.typography.bodyMedium, color = if (failed) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurface)
        }
        SettingsPageSurface(stringResource(R.string.storage_temporary)) {
            StorageRow(R.string.storage_streams, size(usage?.streams))
            StorageRow(R.string.storage_covers, size(usage?.covers))
            StorageRow(R.string.storage_portraits, size(usage?.portraits))
            SettingsHint(stringResource(R.string.storage_temporary_hint))
        }
        SettingsPageSurface(stringResource(R.string.storage_kept)) {
            StorageRow(R.string.storage_music, size(usage?.downloads))
            StorageRow(R.string.storage_saved_covers, size(usage?.savedArtwork))
            StorageRow(R.string.storage_databases, size(usage?.databases))
            StorageRow(R.string.storage_voice, size(usage?.voice))
            StorageRow(R.string.storage_updates, size(usage?.updates))
            StorageRow(R.string.storage_apk, size(usage?.app))
            StorageRow(R.string.storage_other, size(usage?.other))
            SettingsHint(stringResource(R.string.storage_kept_hint))
        }
    }
    if (confirm && usage != null) AutPlayDialog(
        onDismissRequest = { confirm = false },
        title = { Text(stringResource(R.string.storage_confirm_title)) },
        text = { Text(stringResource(R.string.storage_confirm_body, size(usage.cache)),
            Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = {
            TextButton(onClick = {
                if (confirm) {
                    confirm = false
                    operation = StorageOperation.Clear
                }
            }, modifier = Modifier.testTag("storage-confirm")) { Text(stringResource(R.string.storage_clear)) }
        },
        dismissButton = {
            TextButton(onClick = { confirm = false }, modifier = Modifier.testTag("storage-cancel")) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@Composable
private fun StorageRow(@StringRes label: Int, value: String) {
    val modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}
    if (LocalDensity.current.fontScale > 1.3f) {
        Column(modifier) {
            Text(stringResource(label), style = MaterialTheme.typography.bodyMedium)
            Text(value, style = MaterialTheme.typography.titleSmall)
        }
    } else {
        Row(modifier, horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(label), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Text(value, style = MaterialTheme.typography.titleSmall)
        }
    }
}
