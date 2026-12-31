package app.autplay.ui.profilepairing

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.ui.AccountPasswordField
import app.autplay.ui.AutPlayDialog
import app.autplay.ui.SecureAccountWindow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun AccountSignInScreen(
    publicId: String,
    onBackToServer: (() -> Unit)? = null,
    onForgotPassword: (() -> Unit)? = null,
    signIn: suspend (String, CharArray) -> Boolean,
) {
    SecureAccountWindow(true)
    val focus = LocalFocusManager.current
    var password by remember(publicId) { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failed by remember(publicId) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun leave(action: () -> Unit) {
        if (busy) return
        focus.clearFocus()
        password = ""
        failed = false
        action()
    }
    fun submit() {
        if (busy || password.isEmpty()) return
        focus.clearFocus()
        busy = true
        failed = false
        scope.launch {
            val material = password.toCharArray()
            password = ""
            try { failed = !signIn(publicId, material) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { failed = true }
            finally { material.fill('\u0000'); busy = false }
        }
    }
    BackHandler(enabled = busy || onBackToServer != null) { onBackToServer?.let { leave(it) } }
    Column(
        Modifier.fillMaxSize().systemBarsPadding().imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        app.autplay.ui.AccountEntryHeading(R.string.account_sign_in_offline)
        Text("@$publicId", style = MaterialTheme.typography.titleMedium)
        AccountPasswordField(
            password, { password = it; failed = false }, R.string.portable_account_password,
            modifier = Modifier.fillMaxWidth(), enabled = !busy, isError = failed,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { submit() }),
        )
        if (failed) Text(stringResource(R.string.account_offline_password_invalid), color = MaterialTheme.colorScheme.error,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        Button(
            enabled = !busy && password.isNotEmpty(), modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
            onClick = { submit() },
        ) { Text(stringResource(R.string.account_sign_in)) }
        if (onForgotPassword != null) {
            TextButton(onClick = { leave(onForgotPassword) }, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(stringResource(R.string.account_start_forgot))
            }
        }
        if (onBackToServer != null) {
            TextButton(onClick = { leave(onBackToServer) }, enabled = !busy) { Text(stringResource(R.string.account_sign_in_server)) }
        }
    }
}

@Composable
internal fun AccountSignOutButton(enabled: Boolean, onClick: () -> Unit) {
    val action = ProfileRemoteAction.LOGOUT_CURRENT
    OutlinedButton(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Icon(painterResource(action.icon), null, Modifier.size(20.dp))
        Text(stringResource(action.title), Modifier.padding(start = 10.dp))
    }
}

private enum class SignOutMode { Server, Deferred, Local }

@Composable
internal fun AccountSignOutDialog(
    recoveryUnsaved: Boolean,
    onDismiss: () -> Unit,
    onConfirm: suspend () -> Boolean,
    needsServerPasswordSetup: Boolean = false,
    bound: Boolean = false,
    publicId: String? = null,
    endSession: (suspend (String, CharArray) -> Boolean)? = null,
    serverOrigin: String? = null,
    signOutDeferred: suspend (String, CharArray) -> Boolean = { _, _ -> false },
    error: String? = null,
) {
    val action = ProfileRemoteAction.LOGOUT_CURRENT
    val canDefer = bound && publicId != null && serverOrigin != null
    var mode by remember {
        mutableStateOf(when {
            endSession != null -> SignOutMode.Server
            canDefer -> SignOutMode.Deferred
            else -> SignOutMode.Local
        })
    }
    val warnLocal = bound && mode == SignOutMode.Local
    val needsPassword = mode != SignOutMode.Local && publicId != null
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    // Never use a stale error from a previous dialog as permission to defer sign-out.
    val offerDeferred = canDefer && mode == SignOutMode.Server && failed &&
        error == "ACCOUNT_SIGN_OUT_SERVER_UNAVAILABLE"
    AutPlayDialog(
        secure = needsPassword,
        adjustForIme = needsPassword,
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(when {
            mode == SignOutMode.Deferred -> R.string.account_sign_out_deferred_title
            warnLocal -> R.string.account_sign_out_local_title
            else -> action.confirmTitle
        })) },
        text = {
            val scroll = key(mode, offerDeferred) { rememberScrollState() }
            Column(Modifier.verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(when {
                    mode == SignOutMode.Deferred -> stringResource(R.string.account_sign_out_deferred_warning, requireNotNull(serverOrigin))
                    offerDeferred -> stringResource(R.string.account_sign_out_unavailable)
                    mode == SignOutMode.Server -> stringResource(action.summary)
                    warnLocal -> stringResource(R.string.account_sign_out_local_warning)
                    else -> stringResource(R.string.account_sign_out_explanation)
                }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                if (recoveryUnsaved) Text(stringResource(R.string.portable_account_recovery_unsaved))
                if (needsServerPasswordSetup) Text(stringResource(R.string.account_sign_out_setup_hint))
                if (offerDeferred) OutlinedButton(
                    enabled = !busy,
                    onClick = {
                        password = ""
                        failed = false
                        mode = SignOutMode.Deferred
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text(stringResource(R.string.account_sign_out_defer)) }
                if (needsPassword) AccountPasswordField(
                    value = password, onValueChange = { password = it; failed = false },
                    label = R.string.portable_account_password, enabled = !busy, modifier = Modifier.fillMaxWidth(),
                    supportingText = { Text("@$publicId") },
                )
                if (failed && !offerDeferred) Text(
                    stringResource(when {
                        mode == SignOutMode.Local -> R.string.account_sign_out_failed
                        error == "ACCOUNT_AUTHENTICATION_FAILED" -> R.string.account_offline_password_invalid
                        error == "ACCOUNT_DEFERRED_LOGOUT_UNAVAILABLE" -> R.string.account_sign_out_defer_failed
                        mode == SignOutMode.Deferred -> R.string.account_sign_out_failed
                        else -> R.string.account_sign_out_unconfirmed
                    }),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.error,
                )
                // Legacy accounts have no local signing key for a future server request.
                if (mode == SignOutMode.Server && publicId == null) TextButton(
                    enabled = !busy,
                    onClick = {
                        password = ""
                        failed = false
                        mode = SignOutMode.Local
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text(stringResource(R.string.account_sign_out_offline_help)) }
            }
        },
        confirmButton = {
            val focus = LocalFocusManager.current
            Button(
                enabled = !busy && (!needsPassword || password.isNotEmpty()),
                modifier = Modifier.testTag("account-sign-out-confirm").heightIn(min = 48.dp),
                onClick = {
                    if (busy) return@Button
                    focus.clearFocus()
                    busy = true
                    failed = false
                    val material = password.toCharArray()
                    password = ""
                    scope.launch {
                        try {
                            val done = when (mode) {
                                SignOutMode.Server -> requireNotNull(endSession)(publicId.orEmpty(), material)
                                SignOutMode.Deferred -> signOutDeferred(requireNotNull(publicId), material)
                                SignOutMode.Local -> onConfirm()
                            }
                            if (done) onDismiss() else failed = true
                        } finally {
                            material.fill('\u0000')
                            busy = false
                        }
                    }
                },
            ) { Text(stringResource(when {
                busy -> R.string.device_access_working
                warnLocal || mode == SignOutMode.Deferred -> R.string.account_sign_out_local_confirm
                else -> action.confirmButton
            })) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.profile_cancel))
            }
        },
    )
}
