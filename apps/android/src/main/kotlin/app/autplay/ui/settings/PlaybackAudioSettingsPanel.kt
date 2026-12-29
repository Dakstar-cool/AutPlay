package app.autplay.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.data.settings.EqualizerPreset
import app.autplay.data.settings.PlaybackAudioSettings
import app.autplay.ui.AutPlayTokens
import kotlin.math.roundToInt

@Composable
internal fun PlaybackAudioSettingsPanel(
    settings: PlaybackAudioSettings,
    onUpdate: ((PlaybackAudioSettings) -> PlaybackAudioSettings) -> Unit,
) {
    val gainMode = when (settings.replayGainMode) {
        "TRACK", "ALBUM" -> settings.replayGainMode
        else -> "OFF"
    }
    SettingsPageSurface(title = stringResource(R.string.settings_replay_gain)) {
        SettingsOptions(
            options = listOf("OFF", "TRACK", "ALBUM"),
            selected = gainMode,
            tag = { "replay-gain-$it" },
            label = { mode -> stringResource(when (mode) {
                "TRACK" -> R.string.settings_gain_track
                "ALBUM" -> R.string.settings_gain_album
                else -> R.string.settings_gain_off
            }) },
        ) { mode -> onUpdate { it.copy(replayGainMode = mode) } }
        if (gainMode != "OFF") {
            SettingsHint(stringResource(R.string.settings_gain_tags_help))
            AudioLevelSlider(stringResource(R.string.settings_gain_preamp), "replay-gain-preamp", settings.preampDb) { value ->
                onUpdate { it.copy(preampDb = value) }
            }
            SettingsSwitchRow(
                label = stringResource(R.string.settings_gain_protection),
                checked = settings.preventClipping,
                modifier = Modifier.testTag("replay-gain-protection"),
            ) { enabled -> onUpdate { it.copy(preventClipping = enabled) } }
        }
    }
    SettingsPageSurface {
        SettingsSwitchRow(
            label = stringResource(R.string.settings_equalizer),
            checked = settings.equalizerEnabled,
            modifier = Modifier.testTag("equalizer-enabled"),
        ) { enabled -> onUpdate { it.copy(equalizerEnabled = enabled) } }
        if (settings.equalizerEnabled) EqualizerControls(settings.equalizerBandsDb, onUpdate)
    }
}

@Composable
private fun AudioChoice(label: String, tag: String, selected: Boolean, onClick: () -> Unit) {
    val accent = MaterialTheme.colorScheme.primary
    val fill = if (selected) accent.copy(alpha = .14f) else MaterialTheme.colorScheme.onSurface.copy(alpha = .06f)
    Box(
        Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).testTag(tag).clip(MaterialTheme.shapes.medium)
            .selectable(selected, role = Role.RadioButton, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            modifier = Modifier.background(fill, CircleShape)
                .then(if (selected) Modifier.border(1.dp, accent.copy(alpha = .55f), CircleShape) else Modifier)
                .padding(8.dp),
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) accent else AutPlayTokens.colors.mutedText,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EqualizerControls(
    bandsDb: List<Int>,
    onUpdate: ((PlaybackAudioSettings) -> PlaybackAudioSettings) -> Unit,
) {
    var draft by remember(bandsDb) { mutableStateOf(bandsDb) }
    val preset = EqualizerPreset.entries.firstOrNull { it.bandsDb == draft }
    val curve = stringResource(preset?.labelRes() ?: R.string.settings_equalizer_custom)
    FlowRow(
        Modifier.fillMaxWidth().selectableGroup().semantics { stateDescription = curve },
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        EqualizerPreset.entries.forEach { option ->
            AudioChoice(
                label = stringResource(option.labelRes()),
                tag = "equalizer-preset-${option.name.lowercase(java.util.Locale.ROOT)}",
                selected = preset == option,
                onClick = {
                    draft = option.bandsDb
                    onUpdate { it.copy(equalizerBandsDb = option.bandsDb) }
                },
            )
        }
    }
    fun preview(index: Int, db: Int) {
        draft = draft.toMutableList().apply { set(index, db) }
    }
    fun commit(index: Int, value: Int) {
        preview(index, value)
        onUpdate { current ->
            current.copy(equalizerBandsDb = current.equalizerBandsDb.toMutableList().apply { set(index, value) })
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Keep full-size controls when five accessible targets or their labels would overlap.
        if (maxWidth >= 48.dp * bandsDb.size * LocalDensity.current.fontScale.coerceAtLeast(1f)) {
            EqualizerGraph(draft, ::preview, ::commit)
        } else {
            Column {
                PlaybackAudioSettings.BAND_FREQUENCIES_HZ.forEachIndexed { index, frequency ->
                    AudioLevelSlider(
                        stringResource(R.string.settings_equalizer_band, frequency),
                        "equalizer-band-$index", bandsDb[index], onPreview = { preview(index, it) },
                    ) { commit(index, it) }
                }
            }
        }
    }
    SettingsHint(stringResource(R.string.settings_equalizer_headroom))
    OutlinedButton(
        onClick = {
            draft = EqualizerPreset.Flat.bandsDb
            onUpdate { it.copy(equalizerBandsDb = EqualizerPreset.Flat.bandsDb) }
        },
        enabled = draft != EqualizerPreset.Flat.bandsDb,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("equalizer-reset"),
    ) { Text(stringResource(R.string.settings_equalizer_reset)) }
}

private fun EqualizerPreset.labelRes(): Int = when (this) {
    EqualizerPreset.Flat -> R.string.settings_equalizer_flat
    EqualizerPreset.Bass -> R.string.settings_equalizer_bass
    EqualizerPreset.Vocal -> R.string.settings_equalizer_vocal
    EqualizerPreset.Warm -> R.string.settings_equalizer_warm
    EqualizerPreset.Night -> R.string.settings_equalizer_night
}

@Composable
private fun AudioLevelSlider(
    label: String,
    tag: String,
    value: Int,
    onPreview: (Int) -> Unit = {},
    onChange: (Int) -> Unit,
) {
    var draft by remember(value) { mutableFloatStateOf(value.toFloat()) }
    val level = stringResource(R.string.settings_audio_level_db, draft.roundToInt())
    Column {
        Text(stringResource(R.string.settings_audio_db, label, level), style = MaterialTheme.typography.bodyMedium)
        Slider(
            value = draft,
            onValueChange = { draft = it; onPreview(it.roundToInt()) },
            onValueChangeFinished = { onChange(draft.roundToInt()) },
            colors = SliderDefaults.colors(inactiveTrackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = .14f)),
            valueRange = -12f..12f,
            steps = 23,
            modifier = Modifier.fillMaxWidth().testTag(tag).semantics {
                contentDescription = label
                stateDescription = level
            },
        )
    }
}
