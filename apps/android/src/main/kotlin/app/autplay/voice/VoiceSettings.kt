package app.autplay.voice

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import app.autplay.R
import app.autplay.data.settings.PlayerControls
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.ui.settings.SettingsHint
import app.autplay.ui.settings.SettingsPageSurface
import app.autplay.ui.settings.SettingsSwitchRow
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

    if (failed) {
        Text(stringResource(R.string.voice_settings_error), color = MaterialTheme.colorScheme.error)
        return
    }
    val current = controls ?: return
    if (!voiceOnly) {
        val label = stringResource(R.string.voice_level)
        val volume = current.volume
        var percent by remember(volume.percent, saveError) { mutableFloatStateOf(volume.percent.toFloat()) }
        SettingsPageSurface(title = stringResource(R.string.voice_setting_value, label, percent.roundToInt())) {
            val colors = MaterialTheme.colorScheme
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Slider(
                    value = percent,
                    onValueChange = { percent = it },
                    valueRange = 0f..100f,
                    modifier = Modifier.weight(1f).testTag("voice-level").semantics { contentDescription = label },
                    colors = SliderDefaults.colors(inactiveTrackColor = colors.onSurface.copy(alpha = .14f)),
                    onValueChangeFinished = {
                        val target = percent.roundToInt()
                        update { it.copy(volume = it.volume.copy(percent = target)) }
                    },
                )
                IconToggleButton(
                    checked = volume.muted,
                    onCheckedChange = { muted -> update { it.copy(volume = it.volume.copy(muted = muted)) } },
                    modifier = Modifier.size(48.dp).testTag("voice-mute"),
                    colors = IconButtonDefaults.iconToggleButtonColors(
                        containerColor = colors.primary.copy(alpha = .10f),
                        contentColor = colors.primary,
                        checkedContainerColor = colors.primary.copy(alpha = .20f),
                        checkedContentColor = colors.primary,
                    ),
                ) {
                    Icon(
                        painterResource(if (volume.muted) R.drawable.ic_settings_volume_off else R.drawable.ic_settings_volume_on),
                        contentDescription = stringResource(R.string.voice_mute),
                    )
                }
            }
        }
    }
    val options: @Composable () -> Unit = {
        SettingsSwitchRow(stringResource(R.string.voice_mic), current.voiceEnabled, Modifier.testTag("voice-enabled")) { enabled ->
            update { it.copy(voiceEnabled = enabled) }
        }
        if (voiceOnly || current.voiceEnabled) {
            SettingsSwitchRow(
                label = stringResource(R.string.voice_series_label),
                checked = current.seriesEnabled,
                modifier = Modifier.testTag("voice-series"),
                enabled = current.voiceEnabled,
            ) { enabled -> update { it.copy(seriesEnabled = enabled) } }
        }
        SettingsHint(stringResource(if (current.seriesEnabled) R.string.voice_series_hint else R.string.voice_hint))
        if (saveError) Text(stringResource(R.string.voice_save_error), color = MaterialTheme.colorScheme.error)
    }
    if (voiceOnly) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            options()
        }
    } else {
        SettingsPageSurface(content = options)
    }
}
