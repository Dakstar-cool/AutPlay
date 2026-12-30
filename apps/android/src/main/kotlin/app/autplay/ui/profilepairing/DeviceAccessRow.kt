package app.autplay.ui.profilepairing

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.application.profilepairing.DeviceSummary
import app.autplay.domain.DeviceId
import app.autplay.ui.AutPlayIcon
import app.autplay.ui.AutPlayPlatformIcon
import app.autplay.ui.AutPlayTokens
import app.autplay.ui.settings.SettingsHint
import java.text.DateFormat
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Date

private const val DEVICE_PREVIEW_LIMIT = 4

/** A connection can be verified before the server provides any registration or session details. */
@Composable
internal fun CurrentPhoneSummary(label: String?) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        DeviceIcon(current = true)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                if (label.isNullOrBlank()) stringResource(R.string.device_access_here)
                else stringResource(R.string.device_this_phone, label),
                style = MaterialTheme.typography.titleSmall,
            )
            Text(stringResource(R.string.device_access_details_unavailable),
                style = MaterialTheme.typography.bodySmall, color = AutPlayTokens.colors.mutedText)
        }
    }
}

@Composable
private fun DeviceIcon(current: Boolean) {
    val tint = if (current) MaterialTheme.colorScheme.primary else AutPlayTokens.colors.mutedText
    Box(
        Modifier.size(36.dp).background(tint.copy(alpha = .12f), MaterialTheme.shapes.medium),
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(R.drawable.ic_autplay_mobile), null, Modifier.size(22.dp), tint)
    }
}

@Composable
private fun registrationDate(device: DeviceSummary): String? {
    val locale = LocalResources.current.configuration.locales[0]
    return remember(device.registered, locale) {
        device.registered?.let { date ->
            runCatching {
                LocalDate.parse(date).format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale))
            }.getOrNull()
        }
    }
}

@Composable
internal fun deviceRegistrationLabel(device: DeviceSummary): String =
    listOfNotNull(device.label, registrationDate(device), device.deviceId.value.takeLast(6)).joinToString(" · ")

@Composable
internal fun AccountDevices(
    devices: List<DeviceSummary>,
    canRevoke: Boolean,
    busy: Boolean,
    onRevoke: (DeviceSummary) -> Unit,
) {
    val ordered = remember(devices) {
        devices.sortedWith(compareByDescending<DeviceSummary> { it.current }.thenByDescending { it.lastSeenAtMs })
    }
    val names = remember(devices) { devices.groupingBy { it.label }.eachCount() }
    var expandedId by remember { mutableStateOf<DeviceId?>(null) }
    var showAll by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        val visible = if (showAll) ordered else ordered.take(DEVICE_PREVIEW_LIMIT)
        visible.forEach { device ->
            key(device.deviceId) {
                val duplicate = names.getValue(device.label) > 1
                val title = when {
                    device.current -> stringResource(R.string.device_this_phone, device.label)
                    duplicate -> deviceRegistrationLabel(device)
                    else -> device.label
                }
                val sessions = when (val count = device.authorizationCount) {
                    null -> stringResource(R.string.device_sessions_unavailable)
                    0 -> stringResource(R.string.device_no_sessions)
                    else -> pluralStringResource(R.plurals.device_active_sessions, count, count)
                }
                val expanded = expandedId == device.deviceId
                DeviceAccessRow(
                    title, "profile-device", expanded, subtitle = sessions, current = device.current,
                ) { expandedId = if (expanded) null else device.deviceId }
                if (expanded) {
                    DeviceDetails(device, duplicate, canRevoke && !device.current, busy) { onRevoke(device) }
                }
            }
        }
        if (ordered.size > DEVICE_PREVIEW_LIMIT) {
            TextButton(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                onClick = {
                    expandedId = null
                    showAll = !showAll
                },
            ) {
                Text(if (showAll) stringResource(R.string.device_show_fewer)
                    else stringResource(R.string.device_show_all, ordered.size))
            }
        }
    }
}

@Composable
private fun DeviceDetails(
    device: DeviceSummary,
    duplicate: Boolean,
    canRevoke: Boolean,
    busy: Boolean,
    onRevoke: () -> Unit,
) {
    val locale = LocalResources.current.configuration.locales[0]
    Column(
        Modifier.fillMaxWidth().padding(bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        device.lastSeenAtMs?.takeIf { it > 0 }?.let { time ->
            val date = remember(locale, time) {
                DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale).format(Date(time))
            }
            Text(stringResource(R.string.device_last_seen, date), style = MaterialTheme.typography.bodyMedium)
        }
        if (!duplicate || device.current) registrationDate(device)?.let { date ->
            Text(stringResource(R.string.device_registered, date), style = MaterialTheme.typography.bodyMedium)
        }
        if (duplicate) SettingsHint(stringResource(R.string.device_same_name_hint))
        SettingsHint(stringResource(if (device.authorizationCount == 0) R.string.device_no_sessions_hint
            else R.string.profile_authorizations_explained))
        if (canRevoke) {
            OutlinedButton(
                onClick = onRevoke, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
                Text(stringResource(R.string.device_disconnect))
            }
        }
    }
}

@Composable
internal fun DeviceAccessRow(
    title: String,
    tag: String,
    expanded: Boolean,
    subtitle: String? = null,
    current: Boolean = false,
    toggle: () -> Unit,
) {
    val state = stringResource(if (expanded) R.string.section_expanded else R.string.section_collapsed)
    Column(Modifier.fillMaxWidth()) {
        HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = .10f))
        Surface(
            onClick = toggle,
            color = Color.Transparent,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(tag).semantics {
                heading()
                stateDescription = state
            },
        ) {
            Row(
                Modifier.padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (subtitle != null) DeviceIcon(current)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(title, style = MaterialTheme.typography.titleSmall)
                    subtitle?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = AutPlayTokens.colors.mutedText)
                    }
                }
                AutPlayPlatformIcon(
                    AutPlayIcon.ChevronDown, null, Modifier.size(20.dp).rotate(if (expanded) 180f else 0f),
                    AutPlayTokens.colors.mutedText,
                )
            }
        }
    }
}
