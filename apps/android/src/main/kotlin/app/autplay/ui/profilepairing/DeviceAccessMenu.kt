package app.autplay.ui.profilepairing

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.ui.AutPlayIcon
import app.autplay.ui.AutPlayPlatformIcon
import app.autplay.ui.AutPlayTokens
import app.autplay.ui.rememberInterfaceAnimationsEnabled

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DeviceAccessMenu(
    compact: Boolean,
    phone: String?,
    busy: Boolean,
    requestConfirmation: (ProfileRemoteAction) -> Unit,
) {
    val title = stringResource(R.string.device_access_manage)
    var open by remember(compact, phone) { mutableStateOf(!compact) }
    if (!compact) {
        DeviceAccessRow(title, "profile-manage-access", open) { open = !open }
        // The current phone is already named immediately above the inline controls.
        if (open) AccessOptions(null, busy, requestConfirmation)
        return
    }

    Column {
        AccessDivider()
        Row(
            Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("profile-manage-access")
                .clickable(role = Role.Button) { open = true },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AutPlayPlatformIcon(AutPlayIcon.Privacy, null, Modifier.size(20.dp), MaterialTheme.colorScheme.error)
            Column(Modifier.weight(1f).padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.device_access_manage_hint),
                    style = MaterialTheme.typography.bodySmall, color = AutPlayTokens.colors.mutedText)
            }
            AccessArrow()
        }
    }
    if (!open) return
    val density = LocalDensity.current
    val sheet = if (rememberInterfaceAnimationsEnabled()) {
        rememberModalBottomSheetState(skipPartiallyExpanded = true)
    } else remember(density) {
        SheetState(
            skipPartiallyExpanded = true,
            positionalThreshold = { with(density) { 56.dp.toPx() } },
            velocityThreshold = { with(density) { 125.dp.toPx() } },
            initialValue = SheetValue.Expanded,
        )
    }
    ModalBottomSheet(
        onDismissRequest = { open = false },
        sheetState = sheet,
        containerColor = AutPlayTokens.colors.raisedSurface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        tonalElevation = 0.dp,
        modifier = Modifier.testTag("profile-access-sheet"),
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 20.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                IconButton(onClick = { open = false }, modifier = Modifier.size(48.dp)) {
                    AutPlayPlatformIcon(AutPlayIcon.Close, stringResource(R.string.music_close),
                        Modifier.size(24.dp), AutPlayTokens.colors.mutedText)
                }
            }
            AccessOptions(phone, busy, requestConfirmation)
        }
    }
}

@Composable
private fun AccessOptions(
    phone: String?,
    busy: Boolean,
    onClick: (ProfileRemoteAction) -> Unit,
) {
    AccessHeading(if (phone.isNullOrBlank()) stringResource(R.string.device_access_here)
        else stringResource(R.string.device_this_phone, phone))
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface) {
        AccessOption(ProfileRemoteAction.REVOKE_CURRENT_DEVICE, busy, onClick)
    }
    AccessHeading(stringResource(R.string.device_access_everywhere))
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface) {
        AccessOption(ProfileRemoteAction.LOGOUT_ALL, busy, onClick)
    }
}

@Composable
private fun AccessHeading(title: String) {
    Text(title, Modifier.padding(top = 16.dp, bottom = 8.dp).semantics { heading() },
        color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)
}

@Composable
private fun AccessDivider() {
    HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = .10f))
}

@Composable
private fun AccessOption(action: ProfileRemoteAction, busy: Boolean, onClick: (ProfileRemoteAction) -> Unit) {
    val tint = MaterialTheme.colorScheme.error
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .clickable(enabled = !busy, role = Role.Button) { onClick(action) }
            .alpha(if (busy) .5f else 1f).padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(36.dp).background(tint.copy(alpha = .12f), MaterialTheme.shapes.medium),
            contentAlignment = Alignment.Center) {
            Icon(painterResource(action.icon), null, Modifier.size(21.dp), tint)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(action.title), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(action.summary), style = MaterialTheme.typography.bodySmall, color = AutPlayTokens.colors.mutedText)
        }
        AccessArrow()
    }
}

@Composable
private fun AccessArrow() {
    AutPlayPlatformIcon(AutPlayIcon.ChevronDown, null, Modifier.size(18.dp).rotate(-90f), AutPlayTokens.colors.mutedText)
}
