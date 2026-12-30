package app.autplay.ui.profilepairing

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.autplay.EnrollmentQrScannerActivity
import app.autplay.QrScanPurpose
import app.autplay.R
import app.autplay.application.profilepairing.ServerChangeCandidate
import app.autplay.ui.AccountPasswordField
import app.autplay.ui.AutPlayDialog
import app.autplay.ui.signInServerOriginFromQr
import kotlinx.coroutines.launch

@Composable
internal fun ServerChangeControl(
    currentOrigin: String,
    login: String,
    busy: Boolean,
    error: String?,
    actions: PortableAccountActions,
    unreachable: Boolean = false,
) {
    var changing by remember(currentOrigin, login, unreachable) { mutableStateOf(false) }
    if (unreachable) {
        OutlinedButton(
            onClick = { changing = true },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text(stringResource(R.string.server_change)) }
    } else Box {
        var expanded by remember(currentOrigin, login) { mutableStateOf(false) }
        IconButton(
            onClick = { expanded = true },
            enabled = !busy,
            modifier = Modifier.size(48.dp).testTag("account-server-menu"),
        ) {
            Icon(painterResource(R.drawable.ic_autplay_more_vertical), stringResource(R.string.account_server_actions))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.server_change)) },
                enabled = !busy,
                onClick = { expanded = false; changing = true },
            )
        }
    }
    if (changing) ServerChangeDialog(currentOrigin, login, error, actions, unreachable, busy) { changing = false }
}

@Composable
private fun ServerChangeDialog(
    currentOrigin: String,
    login: String,
    error: String?,
    actions: PortableAccountActions,
    unreachable: Boolean,
    accessBusy: Boolean,
    dismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var address by remember { mutableStateOf("") }
    var candidate by remember { mutableStateOf<ServerChangeCandidate?>(null) }
    var password by remember { mutableStateOf("") }
    var withoutLogout by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<Int?>(null) }
    val enabled = !busy && !accessBusy
    val scanner = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK && !busy && candidate == null) {
            val origin = signInServerOriginFromQr(
                result.data?.getStringExtra(EnrollmentQrScannerActivity.EXTRA_PAYLOAD),
                allowUnsafeHttp = app.autplay.BuildConfig.DEBUG,
            )
            if (origin != null) address = origin
            failure = if (origin == null) R.string.account_qr_invalid else null
        }
    }
    val target = candidate
    // An error left by another operation must not enable an offline change.
    val offerOffline = enabled && !withoutLogout && failure == R.string.server_change_failed &&
        error == "ACCOUNT_PREVIOUS_SERVER_UNAVAILABLE"
    // A verified candidate belongs to one session. Never replay it after the runtime rejects it.
    LaunchedEffect(failure, error) {
        if (failure == R.string.server_change_failed && error == "ACCOUNT_SERVER_PREVIEW_EXPIRED") {
            candidate = null
            password = ""
            withoutLogout = false
            failure = R.string.server_change_expired
        }
    }
    // Recreate the window before drawing a password field, and reset the scroll position for each step.
    key(target, withoutLogout) {
        AutPlayDialog(
            secure = target != null,
            adjustForIme = true,
            onDismissRequest = { if (!busy) dismiss() },
            title = {
                Text(stringResource(when {
                    target == null -> R.string.server_change_title
                    withoutLogout -> R.string.server_change_without_logout_title
                    else -> R.string.server_change_confirm
                }))
            },
            text = {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(
                        if (unreachable) R.string.server_change_unreachable_origin else R.string.server_change_current,
                        currentOrigin,
                    ))
                    if (target == null) {
                        val focus = LocalFocusManager.current
                        OutlinedTextField(
                            value = address,
                            onValueChange = { address = it.take(2048); failure = null },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text(stringResource(R.string.server_change_address)) },
                            enabled = enabled,
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        )
                        OutlinedButton(
                            enabled = enabled,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            onClick = {
                                focus.clearFocus()
                                scanner.launch(EnrollmentQrScannerActivity.intent(context, QrScanPurpose.Server))
                            },
                        ) { QrActionLabel(R.string.profile_scan_server_qr) }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(stringResource(R.string.server_change_verified), style = MaterialTheme.typography.labelLarge)
                            Text(target.apiOrigin, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                        }
                        if (target.streamOrigin != target.apiOrigin) Text(stringResource(R.string.server_change_stream, target.streamOrigin))
                        when {
                            withoutLogout -> Text(stringResource(R.string.server_change_without_logout_warning))
                            offerOffline -> {
                                Text(
                                    stringResource(R.string.server_change_previous_unavailable),
                                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                )
                                OutlinedButton(
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                    onClick = {
                                        password = ""
                                        failure = null
                                        withoutLogout = true
                                    },
                                ) { Text(stringResource(R.string.server_change_without_logout)) }
                            }
                            else -> Text(stringResource(R.string.server_change_explanation))
                        }
                        AccountPasswordField(
                            value = password, onValueChange = { password = it; failure = null },
                            label = R.string.portable_account_password, enabled = enabled, modifier = Modifier.fillMaxWidth(),
                            supportingText = { Text("@$login") },
                        )
                    }
                    val message = when {
                        busy && target == null -> R.string.profile_connection_checking
                        busy && withoutLogout -> R.string.server_change_switching
                        busy -> R.string.server_change_ending_session
                        offerOffline -> null
                        failure == R.string.server_change_failed -> when (error) {
                            "ACCOUNT_AUTHENTICATION_FAILED" -> R.string.account_offline_password_invalid
                            "ACCOUNT_SERVER_LOGOUT_UNCONFIRMED" -> R.string.server_change_logout_unconfirmed
                            "ACCOUNT_DEFERRED_LOGOUT_UNAVAILABLE" -> R.string.server_change_defer_failed
                            else -> R.string.server_change_failed
                        }
                        else -> failure
                    }
                    if (message != null) Text(
                        stringResource(message),
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        color = if (busy) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                    )
                }
            },
            confirmButton = {
                val focus = LocalFocusManager.current
                Button(
                    enabled = enabled && (if (target == null) address.isNotBlank() else password.isNotEmpty()),
                    modifier = Modifier.testTag("server-change-confirm").heightIn(min = 48.dp),
                    onClick = {
                        if (busy) return@Button
                        focus.clearFocus()
                        busy = true
                        failure = null
                        scope.launch {
                            try {
                                if (target == null) {
                                    val origin = address.trim()
                                    if (origin.trimEnd('/') == currentOrigin.trimEnd('/') ||
                                        "https://$origin".trimEnd('/') == currentOrigin.trimEnd('/')) {
                                        failure = R.string.server_change_same
                                    } else {
                                        candidate = actions.prepareServerChange(origin)
                                        if (candidate == null) failure = R.string.server_change_unavailable
                                        else withoutLogout = unreachable
                                    }
                                } else {
                                    val material = password.toCharArray()
                                    password = ""
                                    try {
                                        val change = if (withoutLogout) actions.switchServerWithoutLogout else actions.switchServer
                                        if (change(target, login, material)) dismiss()
                                        else failure = R.string.server_change_failed
                                    } finally { material.fill('\u0000') }
                                }
                            } finally { busy = false }
                        }
                    },
                ) { Text(stringResource(if (target == null) R.string.server_change_check else R.string.server_change_continue)) }
            },
            dismissButton = {
                TextButton(onClick = dismiss, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.profile_cancel))
                }
            },
        )
    }
}
