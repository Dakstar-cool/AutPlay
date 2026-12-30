package app.autplay.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.data.settings.NonSecretSettings
import app.autplay.ui.AutPlayIcon
import app.autplay.ui.AutPlayPlatformIcon
import app.autplay.ui.AutPlayTokens
import app.autplay.ui.PreferenceSurface
import app.autplay.ui.UiDestination
import app.autplay.voice.RecommendationExclusions

@Composable
internal fun SettingsHome(
    settings: NonSecretSettings,
    profileName: String?,
    accountSummary: String,
    editArtistChoices: (() -> Unit)?,
    onNavigate: (UiDestination) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        PreferenceSurface {
            Column {
                Row(
                    Modifier.fillMaxWidth().background(Brush.horizontalGradient(
                        listOf(MaterialTheme.colorScheme.primary.copy(alpha = .14f), Color.Transparent),
                    )).padding(start = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SettingsProfileAvatar(settings)
                    Row(
                        Modifier.weight(1f).heightIn(min = 88.dp).testTag("settings-row-profile")
                            .clickable(role = Role.Button) { onNavigate(UiDestination.Profile) }
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                profileName?.takeIf { it.isNotBlank() } ?: stringResource(R.string.nav_profile),
                                style = MaterialTheme.typography.titleLarge,
                                modifier = Modifier.semantics { heading() },
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            SettingsCaption(stringResource(R.string.settings_profile_summary))
                        }
                        SettingsChevron()
                    }
                }
                SettingsNavigationRow(UiDestination.SettingsAccount, onNavigate, summary = accountSummary)
            }
        }
        PreferenceSurface {
            Column {
                SettingsNavigationRow(UiDestination.SettingsPlayback, onNavigate)
                if (editArtistChoices != null || !settings.accountSignedOut) {
                    RecommendationRows(settings, editArtistChoices)
                }
                SettingsNavigationRow(UiDestination.SettingsMusic, onNavigate)
                SettingsNavigationRow(
                    UiDestination.Downloads,
                    onNavigate,
                    summary = stringResource(if (settings.downloadOnMeteredNetwork) R.string.settings_mobile_allowed
                        else R.string.settings_mobile_disabled),
                    title = stringResource(R.string.settings_downloads_network),
                )
                SettingsNavigationRow(UiDestination.SettingsStorage, onNavigate)
            }
        }
        PreferenceSurface {
            Column {
                SettingsNavigationRow(UiDestination.SettingsAppearance, onNavigate)
                SettingsNavigationRow(UiDestination.PrivacyAndData, onNavigate)
                SettingsNavigationRow(UiDestination.SettingsAbout, onNavigate)
            }
        }
    }
}

@Composable
private fun RecommendationRows(settings: NonSecretSettings, editArtistChoices: (() -> Unit)?) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val state = stringResource(if (expanded) R.string.section_expanded else R.string.section_collapsed)
    SettingsRow(
        title = stringResource(R.string.settings_recommendations),
        icon = AutPlayIcon.CollectionWave,
        modifier = Modifier.testTag("settings-recommendations").semantics { stateDescription = state },
        expanded = expanded,
        onClick = { expanded = !expanded },
    )
    if (expanded) {
        if (editArtistChoices != null) {
            SettingsRow(
                title = stringResource(R.string.settings_edit_artist_choices),
                modifier = Modifier.testTag("settings-edit-artists"),
                onClick = editArtistChoices,
            )
        }
        if (!settings.accountSignedOut) {
            RecommendationExclusions(settings) { title, open ->
                SettingsRow(title, modifier = Modifier.testTag("recommendation-exclusions"), onClick = open)
            }
        }
    }
}

@Composable
internal fun SettingsNavigationRow(
    destination: UiDestination,
    onNavigate: (UiDestination) -> Unit,
    summary: String? = null,
    title: String = stringResource(destination.labelRes),
) {
    SettingsRow(
        title = title,
        modifier = Modifier.testTag("settings-row-${destination.route}"),
        summary = summary,
        icon = destination.icon,
        onClick = { onNavigate(destination) },
    )
}

@Composable
private fun SettingsRow(
    title: String,
    modifier: Modifier = Modifier,
    summary: String? = null,
    icon: AutPlayIcon? = null,
    expanded: Boolean? = null,
    onClick: () -> Unit,
) {
    Row(
        modifier.fillMaxWidth().heightIn(min = if (icon == null) 48.dp else 60.dp)
            .then(if (icon == null) Modifier.background(MaterialTheme.colorScheme.primary.copy(alpha = .055f)) else Modifier)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = if (icon == null) 52.dp else 16.dp, end = 14.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (icon != null) {
            AutPlayPlatformIcon(icon, null, Modifier.size(24.dp), MaterialTheme.colorScheme.primary)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = if (icon == null) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.titleMedium)
            if (summary != null) SettingsCaption(summary)
        }
        SettingsChevron(expanded)
    }
}

@Composable
private fun SettingsCaption(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = AutPlayTokens.colors.mutedText)
}

@Composable
private fun SettingsChevron(expanded: Boolean? = null) {
    val rotation = when (expanded) { null -> -90f; true -> 180f; false -> 0f }
    AutPlayPlatformIcon(AutPlayIcon.ChevronDown, null, Modifier.size(18.dp).rotate(rotation), AutPlayTokens.colors.mutedText)
}
