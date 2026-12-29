package app.autplay.ui

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.application.recommendation.HomeWheelTags
import app.autplay.application.recommendation.MueWheel
import app.autplay.application.recommendation.NamedWaveMix

private fun Map<String, PulseSign>.librarySign(id: String): PulseSign? = when (NamedWaveMix.available[id]) {
    NamedWaveMix.Groove -> get("groovy")
    // Keep the calm palette, with an open book to distinguish the mix from its base theme.
    NamedWaveMix.Reading -> get("calm")?.copy(
        path = "M12 6Q7 3 2 5V19Q7 17 12 20Q17 17 22 19V5Q17 3 12 6V20",
        accent = get("focus")?.tint,
        detail = "M5 9Q7 8.5 9 10M5 13Q7 12.5 9 14M15 10Q17 8.5 19 9M15 14Q17 12.5 19 13",
    )
    null -> get(MueWheel.sign(id)) ?: HomeWheelTags.family(id)?.let { get(MueWheel.sign(it)) }
}

@Composable
internal fun LibraryWaveRow(
    id: String, title: String, signs: Map<String, PulseSign>, lockReason: String?, onPlay: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < .5f
    val sign = remember(id, signs) { signs.librarySign(id) }
    val tone = sign?.tint?.wheelTone(dark) ?: colors.primary
    val press = remember { MutableInteractionSource() }
    // The title and play glyph form one touch target and one TalkBack action.
    val action = if (lockReason == null) Modifier.clickable(
        interactionSource = press,
        indication = LocalIndication.current,
        role = Role.Button,
        onClickLabel = stringResource(R.string.action_play),
        onClick = onPlay,
    ) else Modifier.semantics(mergeDescendants = true) {
        role = Role.Button
        disabled()
        stateDescription = lockReason
    }
    Row(
        modifier = Modifier.fillMaxWidth().testTag("wave-search-$id")
            .clip(RoundedCornerShape(AutPlayTokens.dimensions.compactRadius))
            .background(AutPlayTokens.colors.raisedSurface)
            .then(action)
            .padding(start = 10.dp, top = 8.dp, end = 12.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(40.dp).background(tone.copy(alpha = .10f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            PulseSymbol(sign, tone, Modifier.size(24.dp))
        }
        Text(title, Modifier.weight(1f), color = colors.onSurface, style = MaterialTheme.typography.titleMedium)
        if (lockReason == null) {
            Box(
                Modifier.size(32.dp).background(colors.primaryFixedDim, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                AutPlayPlatformIcon(AutPlayIcon.Play, null, Modifier.size(20.dp).playbackPress(press), colors.onPrimaryFixed)
            }
        }
    }
}
