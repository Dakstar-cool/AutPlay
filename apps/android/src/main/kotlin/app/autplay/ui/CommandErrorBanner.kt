package app.autplay.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.autplay.R

/** Shared by every scaffold; stable diagnostic codes never reach the user-facing text. */
@Composable
internal fun CommandErrorBanner(errorCode: String?, onDismiss: () -> Unit) {
    if (errorCode == null) return
    Snackbar(
        modifier = Modifier.padding(12.dp).testTag("command-error")
            .semantics { liveRegion = LiveRegionMode.Polite },
        action = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_dismiss_error)) }
        },
    ) {
        Text(stringResource(when (errorCode) {
            "MY_WAVE_EMPTY" -> R.string.home_my_wave_empty
            "UNFAMILIAR_WAVE_EMPTY" -> R.string.home_unfamiliar_wave_empty
            "UNFAMILIAR_WAVE_UNAVAILABLE" -> R.string.home_unfamiliar_wave_unavailable
            "LIBRARY_WAVE_EMPTY" -> R.string.library_wave_empty
            "WHEEL_MIX_EMPTY" -> R.string.home_wheel_unavailable
            "MY_WAVE_SYNCING" -> R.string.home_my_wave_syncing
            "NO_AUDIO_SOURCE" -> R.string.player_source_unavailable
            "PLAYER_ALBUM_UNAVAILABLE" -> R.string.player_track_album_unavailable
            else -> R.string.action_failed_friendly
        }))
    }
}
