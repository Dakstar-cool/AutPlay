package app.autplay.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.autplay.R

internal val LocalDeveloperMode = staticCompositionLocalOf { false }

@Composable
internal fun PreferenceSurface(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    // Let the same artwork tint as the library show through each group.
    val fill = if (colors.background.luminance() > .5f) colors.surface.copy(alpha = .76f)
        else colors.onSurface.copy(alpha = .065f)
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = fill,
        contentColor = colors.onSurface,
        content = content,
    )
}

@Composable
internal fun PreferenceSection(
    title: String,
    icon: AutPlayIcon,
    summary: String? = null,
    initiallyExpanded: Boolean = false,
    forceExpanded: Boolean = false,
    onCollapse: () -> Unit = {},
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    var opened by rememberSaveable(initiallyExpanded) { mutableStateOf(initiallyExpanded) }
    val expanded = forceExpanded || opened
    val sectionState = stringResource(if (expanded) R.string.section_expanded else R.string.section_collapsed)
    val toggle = if (forceExpanded) Modifier else Modifier.clickable(role = Role.Button) {
        opened = !opened
        if (!opened) onCollapse()
    }.semantics { stateDescription = sectionState }
    PreferenceSurface(modifier) {
        Column {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 60.dp).then(toggle).padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                AutPlayPlatformIcon(icon, null, Modifier.size(24.dp), MaterialTheme.colorScheme.primary)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                    summary?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = AutPlayTokens.colors.mutedText) }
                }
                if (!forceExpanded) AutPlayPlatformIcon(AutPlayIcon.ChevronDown, null,
                    Modifier.size(20.dp).rotate(if (expanded) 180f else 0f), AutPlayTokens.colors.mutedText)
            }
            if (expanded) Column(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) { content() }
        }
    }
}
