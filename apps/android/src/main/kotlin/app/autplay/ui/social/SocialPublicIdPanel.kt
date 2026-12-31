package app.autplay.ui.social

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.application.social.PublicIdRegistrationState
import app.autplay.application.social.SocialRuntimeState
import app.autplay.application.social.normalizeSocialPublicId
import app.autplay.application.social.publicIdOrNull
import app.autplay.data.settings.NonSecretSettings
import app.autplay.ui.AutPlayTokens
import app.autplay.ui.PreferenceSurface
import app.autplay.ui.settings.SettingsProfileAvatar

@Composable
internal fun ProfileIdentityCard(
    settings: NonSecretSettings,
    state: SocialRuntimeState,
    actions: SocialActions,
    serverAvailable: Boolean,
    name: String?,
    onEditAvatar: () -> Unit,
) = key(settings.activeServerProfileId, settings.activeUserId, settings.portableAccountId, settings.accountSignedOut) {
    val registration = state.publicIdRegistration
    val confirmed = (registration as? PublicIdRegistrationState.Confirmed)?.publicId
    val conflict = registration is PublicIdRegistrationState.Conflict
    val initial = registration.publicIdOrNull().orEmpty()
    val error = state.publicIdErrorCode
    var editing by rememberSaveable(initial, conflict) { mutableStateOf(conflict) }
    LaunchedEffect(error) { if (error != null) editing = true }
    val accent = MaterialTheme.colorScheme.primary
    PreferenceSurface {
        Column(
            Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(accent.copy(alpha = .13f), Color.Transparent)))
                .padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            ProfilePortrait(settings, onEditAvatar)
            val title = when {
                confirmed != null && (name.isNullOrBlank() || name.removePrefix("@") == confirmed) -> "@$confirmed"
                !name.isNullOrBlank() -> name
                else -> stringResource(R.string.ui_friends_refresh_my_id)
            }
            Text(title, Modifier.padding(top = 8.dp).semantics { heading() },
                style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
            if (confirmed != null) {
                val caption = if (title == "@$confirmed") stringResource(R.string.ui_friends_refresh_id_confirmed) else "@$confirmed"
                Text(caption, Modifier.padding(top = 4.dp, bottom = 10.dp), style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center, color = AutPlayTokens.colors.mutedText)
            } else {
                TextButton(
                    onClick = { editing = !editing },
                    enabled = !state.publicIdLoading,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("profile-edit-id"),
                ) {
                    Text(stringResource(when {
                        editing -> R.string.profile_cancel
                        serverAvailable -> R.string.profile_edit_public_id
                        initial.isBlank() -> R.string.profile_choose_name
                        else -> R.string.profile_change_name
                    }))
                }
                if (editing) PublicIdEditor(initial, conflict, serverAvailable, state.publicIdLoading, actions.submitPublicId)
            }
            if (state.publicIdLoading) Text(
                stringResource(R.string.ui_friends_refresh_id_checking),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (error != null) {
                Text(
                    stringResource(when (error) {
                        "rate_limited" -> R.string.ui_friends_refresh_rate_limited
                        "auth_attention_required" -> R.string.social_error_reconnect
                        "public_id_invalid", "request_validation_failed" -> R.string.ui_friends_refresh_public_id_rules
                        else -> R.string.ui_friends_refresh_id_connection_required
                    }),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

@Composable
private fun ProfilePortrait(settings: NonSecretSettings, onEditAvatar: () -> Unit) {
    val color = MaterialTheme.colorScheme.primary
    Box(Modifier.fillMaxWidth().height(96.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.matchParentSize()) {
            val bars = listOf(10, 22, 38, 24, 52, 34, 16, 26, 11, 6)
            val step = (center.x - 56.dp.toPx()) / bars.size
            if (step < 4.dp.toPx()) return@Canvas
            bars.forEachIndexed { index, length ->
                val x = center.x - step * (bars.size - index - .5f)
                val half = length.dp.toPx() / 2
                val tint = color.copy(alpha = .53f - index * .045f)
                for (side in listOf(-1, 1)) {
                    drawLine(tint, Offset(center.x + side * x, center.y - half), Offset(center.x + side * x, center.y + half),
                        3.dp.toPx(), StrokeCap.Round)
                }
            }
        }
        SettingsProfileAvatar(settings, Modifier.size(92.dp), onEdit = onEditAvatar)
    }
}

@Composable
private fun PublicIdEditor(
    initial: String,
    conflict: Boolean,
    serverAvailable: Boolean,
    loading: Boolean,
    submit: (String) -> Unit,
) {
    var input by rememberSaveable(initial) { mutableStateOf(initial) }
    val normalized = normalizeSocialPublicId(input)
    val taken = conflict && normalized == initial
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = input,
            onValueChange = { input = it.take(64) },
            label = { Text(stringResource(R.string.ui_friends_refresh_public_id_label)) },
            supportingText = { Text(stringResource(R.string.ui_friends_refresh_public_id_rules)) },
            isError = taken || input.isNotBlank() && normalized == null,
            enabled = !loading,
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            stringResource(if (taken) R.string.ui_friends_refresh_id_conflict else R.string.ui_friends_refresh_id_pending),
            color = if (taken) MaterialTheme.colorScheme.error else AutPlayTokens.colors.mutedText,
            style = MaterialTheme.typography.bodyMedium,
        )
        Button(
            onClick = { normalized?.let(submit) },
            enabled = normalized != null && !loading && !taken && (serverAvailable || normalized != initial),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("profile-save-id"),
        ) { Text(stringResource(if (serverAvailable) R.string.ui_friends_refresh_register_id else R.string.ui_friends_refresh_save_id)) }
    }
}
