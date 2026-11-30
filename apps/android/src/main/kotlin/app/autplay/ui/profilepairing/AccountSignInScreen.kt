package app.autplay.ui.profilepairing

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.ui.AccountPasswordField
import app.autplay.ui.SecureAccountWindow
import kotlinx.coroutines.launch

@Composable
internal fun AccountSignInScreen(
    publicId: String,
    onBackToServer: (() -> Unit)? = null,
    signIn: suspend (String, CharArray) -> Boolean,
) {
    SecureAccountWindow(true)
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    BackHandler(enabled = onBackToServer != null) { if (!busy) onBackToServer?.invoke() }
    Column(
        Modifier.fillMaxSize().systemBarsPadding().imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(stringResource(R.string.account_sign_in_offline), style = MaterialTheme.typography.headlineMedium)
        Text("@$publicId")
        AccountPasswordField(
            password, { password = it.take(256); failed = false }, R.string.portable_account_password,
            modifier = Modifier.fillMaxWidth(), enabled = !busy,
        )
        if (failed) Text(stringResource(R.string.account_offline_password_invalid), color = MaterialTheme.colorScheme.error)
        Button(
            enabled = !busy && password.isNotEmpty(), modifier = Modifier.fillMaxWidth(),
            onClick = {
                val material = password.toCharArray()
                password = ""
                busy = true
                failed = false
                scope.launch {
                    try { failed = !signIn(publicId, material) }
                    finally { material.fill('\u0000'); busy = false }
                }
            },
        ) { Text(stringResource(R.string.account_sign_in)) }
        if (onBackToServer != null) {
            TextButton(onClick = onBackToServer, enabled = !busy) { Text(stringResource(R.string.account_sign_in_server)) }
        }
    }
}

@Composable
internal fun AccountSignOutDialog(
    recoveryUnsaved: Boolean,
    onDismiss: () -> Unit,
    onConfirm: suspend () -> Boolean,
    needsServerPasswordSetup: Boolean = false,
) {
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.account_sign_out)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.account_sign_out_explanation))
                if (recoveryUnsaved) Text(stringResource(R.string.portable_account_recovery_unsaved))
                if (needsServerPasswordSetup) Text(stringResource(R.string.account_sign_out_setup_hint))
                if (failed) Text(stringResource(R.string.account_sign_out_failed), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    busy = true
                    failed = false
                    scope.launch {
                        try { if (onConfirm()) onDismiss() else failed = true }
                        finally { busy = false }
                    }
                },
            ) { Text(stringResource(R.string.account_sign_out)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.profile_cancel)) }
        },
    )
}
