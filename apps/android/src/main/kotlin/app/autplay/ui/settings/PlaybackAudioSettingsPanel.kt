package app.autplay.ui.settings

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.data.settings.EqualizerPreset
import app.autplay.data.settings.PlaybackAudioSettings
import kotlin.math.roundToInt

@Composable
internal fun PlaybackAudioSettingsPanel(
    settings: PlaybackAudioSettings,
    onUpdate: ((PlaybackAudioSettings) -> PlaybackAudioSettings) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HorizontalDivider()
        Text(stringResource(R.string.settings_replay_gain), style = MaterialTheme.typography.titleSmall)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("OFF" to R.string.settings_gain_off, "TRACK" to R.string.settings_gain_track,
                "ALBUM" to R.string.settings_gain_album).forEach { (mode, label) ->
                FilterChip(
                    selected = if (mode == "OFF") settings.replayGainMode !in setOf("TRACK", "ALBUM") else settings.replayGainMode == mode,
                    onClick = { onUpdate { it.copy(replayGainMode = mode) } },
                    label = { Text(stringResource(label)) },
                    modifier = Modifier.weight(1f).testTag("replay-gain-$mode"),
                )
            }
        }
        Text(stringResource(R.string.settings_gain_tags_help), style = MaterialTheme.typography.bodySmall)
        AudioLevelSlider(stringResource(R.string.settings_gain_preamp), "replay-gain-preamp", settings.preampDb,
            enabled = settings.replayGainMode in setOf("TRACK", "ALBUM")) { value -> onUpdate { it.copy(preampDb = value) } }
        AudioSwitch(stringResource(R.string.settings_gain_protection), "replay-gain-protection", settings.preventClipping) {
            enabled -> onUpdate { it.copy(preventClipping = enabled) }
        }
        HorizontalDivider()
        AudioSwitch(stringResource(R.string.settings_equalizer), "equalizer-enabled", settings.equalizerEnabled) {
            enabled -> onUpdate { it.copy(equalizerEnabled = enabled) }
        }
        if (settings.equalizerEnabled) EqualizerControls(settings.equalizerBandsDb, onUpdate)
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
    Text(
        stringResource(preset?.labelRes() ?: R.string.settings_equalizer_custom),
        style = MaterialTheme.typography.titleMedium,
    )
    EqualizerCurve(draft)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        EqualizerPreset.entries.forEach { option ->
            FilterChip(
                selected = preset == option,
                onClick = {
                    draft = option.bandsDb
                    onUpdate { it.copy(equalizerBandsDb = option.bandsDb) }
                },
                label = { Text(stringResource(option.labelRes())) },
                modifier = Modifier.testTag("equalizer-preset-${option.name.lowercase(java.util.Locale.ROOT)}"),
            )
        }
    }
    Text(stringResource(R.string.settings_equalizer_headroom), style = MaterialTheme.typography.bodySmall)
    PlaybackAudioSettings.BAND_FREQUENCIES_HZ.forEachIndexed { index, frequency ->
        AudioLevelSlider(
            stringResource(R.string.settings_equalizer_band, frequency),
            "equalizer-band-$index",
            bandsDb[index],
            onPreview = { db -> draft = draft.toMutableList().apply { set(index, db) } },
        ) { value ->
            onUpdate { current ->
                current.copy(equalizerBandsDb = current.equalizerBandsDb.toMutableList().apply { set(index, value) })
            }
        }
    }
    OutlinedButton(
        onClick = {
            draft = EqualizerPreset.Flat.bandsDb
            onUpdate { it.copy(equalizerBandsDb = EqualizerPreset.Flat.bandsDb) }
        },
        enabled = draft != EqualizerPreset.Flat.bandsDb,
        modifier = Modifier.fillMaxWidth().testTag("equalizer-reset"),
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
private fun EqualizerCurve(bandsDb: List<Int>) {
    val accent = MaterialTheme.colorScheme.primary
    val reference = MaterialTheme.colorScheme.outlineVariant
    Canvas(Modifier.fillMaxWidth().height(80.dp)) {
        val padding = 6.dp.toPx()
        val points = bandsDb.mapIndexed { index, gain ->
            val x = padding + (size.width - 2 * padding) * index / bandsDb.lastIndex
            val y = padding + (size.height - 2 * padding) * (12 - gain) / 24
            Offset(x, y)
        }
        drawLine(reference, Offset(0f, center.y), Offset(size.width, center.y), 1.dp.toPx())
        val curve = Path().apply {
            moveTo(points.first().x, points.first().y)
            points.drop(1).forEach { lineTo(it.x, it.y) }
        }
        drawPath(curve, accent, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round))
        points.forEach { drawCircle(accent, radius = 3.dp.toPx(), center = it) }
    }
}

@Composable
private fun AudioSwitch(label: String, tag: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange, modifier = Modifier.testTag(tag).semantics { contentDescription = label })
    }
}

@Composable
private fun AudioLevelSlider(
    label: String,
    tag: String,
    value: Int,
    enabled: Boolean = true,
    onPreview: (Int) -> Unit = {},
    onChange: (Int) -> Unit,
) {
    var draft by remember(value) { mutableFloatStateOf(value.toFloat()) }
    Text(stringResource(R.string.settings_audio_db, label, draft.roundToInt()))
    Slider(value = draft, onValueChange = { draft = it; onPreview(it.roundToInt()) }, onValueChangeFinished = { onChange(draft.roundToInt()) },
        valueRange = -12f..12f, steps = 23, enabled = enabled,
        modifier = Modifier.fillMaxWidth().testTag(tag).semantics { contentDescription = label })
}
