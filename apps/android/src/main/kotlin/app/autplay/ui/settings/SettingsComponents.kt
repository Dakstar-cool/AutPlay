package app.autplay.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.ui.AutPlayTokens
import app.autplay.ui.PreferenceSurface

@Composable
internal fun SettingsPageSurface(title: String? = null, content: @Composable () -> Unit) {
    PreferenceSurface {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (title != null) {
                Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            }
            content()
        }
    }
}

@Composable
internal fun SettingsHint(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = AutPlayTokens.colors.mutedText)
}

@Composable
internal fun SettingsSwitchRow(
    label: String,
    checked: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    stateDescriptionText: String? = null,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
            .semantics {
                contentDescription = label
                stateDescriptionText?.let { stateDescription = it }
            },
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyLarge,
            color = if (enabled) MaterialTheme.colorScheme.onSurface else AutPlayTokens.colors.mutedText,
        )
        val ink = MaterialTheme.colorScheme.onSurface
        Switch(
            checked = checked, enabled = enabled, onCheckedChange = null,
            colors = SwitchDefaults.colors(
                uncheckedTrackColor = ink.copy(alpha = .09f),
                uncheckedBorderColor = ink.copy(alpha = .46f),
                uncheckedThumbColor = ink.copy(alpha = .68f),
            ),
        )
    }
}

@Composable
internal fun MeteredDownloadsSwitch(checked: Boolean, onChange: (Boolean) -> Unit) {
    SettingsSwitchRow(stringResource(R.string.settings_metered_downloads), checked, onCheckedChange = onChange)
}

@Composable
internal fun <T> SettingsOptions(
    options: List<T>,
    selected: T,
    tag: (T) -> String,
    label: @Composable (T) -> String,
    onSelect: (T) -> Unit,
) {
    BoxWithConstraints(
        Modifier.fillMaxWidth().selectableGroup()
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = .06f), MaterialTheme.shapes.medium)
            .padding(4.dp),
    ) {
        val option: @Composable (T, Modifier) -> Unit = { item, size ->
            val active = item == selected
            Box(
                size.heightIn(min = 48.dp).clip(MaterialTheme.shapes.small)
                    .background(if (active) MaterialTheme.colorScheme.primary else Color.Transparent)
                    .testTag(tag(item)).selectable(active, role = Role.RadioButton) { onSelect(item) }
                    .padding(horizontal = 6.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label(item), style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center,
                    color = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                )
            }
        }
        if (maxWidth < 226.dp * LocalDensity.current.fontScale) {
            Column { options.forEach { option(it, Modifier.fillMaxWidth()) } }
        } else {
            Row { options.forEach { option(it, Modifier.weight(1f)) } }
        }
    }
}
