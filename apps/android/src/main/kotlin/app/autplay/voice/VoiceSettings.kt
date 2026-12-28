package app.autplay.voice

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import app.autplay.R
import app.autplay.data.settings.PlayerControls
import app.autplay.data.settings.applicationNonSecretSettingsStore
import java.io.IOException
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

@Composable
internal fun VoiceSettings(voiceOnly: Boolean = false) {
    val context = LocalContext.current
    val store = remember(context) { applicationNonSecretSettingsStore(context) }
    val scope = LocalLifecycleOwner.current.lifecycleScope
    var failed by remember(store) { mutableStateOf(false) }
    var saveError by remember(store) { mutableStateOf(false) }
    val controls by produceState<PlayerControls?>(null, store) {
        try {
            store.playerControls.collect { value = it }
        } catch (_: IOException) {
            failed = true
        }
    }

    fun update(transform: (PlayerControls) -> PlayerControls) {
        scope.launch {
            saveError = try {
                store.editPlayerControls(transform)
                false
            } catch (_: IOException) {
                true
            }
        }
    }

    // The full settings page already scrolls. Only the player dialog needs its own scroll state.
    val modifier = if (voiceOnly) Modifier.verticalScroll(rememberScrollState()) else Modifier
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (failed) {
            Text(stringResource(R.string.voice_settings_error))
            return@Column
        }
        val current = controls ?: return@Column
        if (!voiceOnly) {
            Text(stringResource(R.string.voice_settings), style = MaterialTheme.typography.titleMedium)
            val label = stringResource(R.string.voice_level)
            val volume = current.volume
            var percent by remember(volume.percent, saveError) { mutableFloatStateOf(volume.percent.toFloat()) }
            Text(stringResource(R.string.voice_setting_value, label, percent.roundToInt()))
            Slider(
                value = percent,
                onValueChange = { percent = it },
                valueRange = 0f..100f,
                modifier = Modifier.testTag("voice-level").semantics { contentDescription = label },
                onValueChangeFinished = {
                    val target = percent.roundToInt()
                    update { it.copy(volume = it.volume.copy(percent = target)) }
                },
            )
            VoiceSwitch(stringResource(R.string.voice_mute), "voice-mute", volume.muted) { muted ->
                update { it.copy(volume = it.volume.copy(muted = muted)) }
            }
        }
        VoiceSwitch(stringResource(R.string.voice_mic), "voice-enabled", current.voiceEnabled) { enabled ->
            update { it.copy(voiceEnabled = enabled) }
        }
        VoiceSwitch(
            stringResource(R.string.voice_series_label), "voice-series", current.seriesEnabled,
            enabled = current.voiceEnabled,
        ) { enabled ->
            update { it.copy(seriesEnabled = enabled) }
        }
        Text(
            stringResource(if (current.seriesEnabled) R.string.voice_series_hint else R.string.voice_hint),
            style = MaterialTheme.typography.bodySmall,
        )
        if (saveError) Text(stringResource(R.string.voice_save_error), color = MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun VoiceSwitch(
    label: String,
    tag: String,
    checked: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag(tag)
            .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, enabled = enabled, onCheckedChange = null)
    }
}
