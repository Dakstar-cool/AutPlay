package app.autplay.ui.profilepairing

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.application.profilepairing.ServerChangeCandidate
import app.autplay.application.portableaccount.PortableAccountStatus
import app.autplay.application.portableaccount.PortableAccountCrypto
import app.autplay.application.social.normalizeSocialPublicId
import app.autplay.ui.AccountPasswordField
import app.autplay.ui.AutPlayIcon
import app.autplay.ui.PreferenceSection
import app.autplay.ui.SecureAccountWindow
import kotlinx.coroutines.launch

internal data class PortableAccountUiState(val status: PortableAccountStatus, val bound: Boolean,
    val trustedServer: Boolean, val suggestedId: String?, val recoveryFileReady: Boolean = false)
internal data class PortableAccountActions(
    val create: suspend (String, CharArray) -> Boolean = { _, password -> password.fill('\u0000'); false },
    val connect: suspend (String, CharArray, Boolean) -> Boolean = { _, password, _ -> password.fill('\u0000'); false },
    val removeEmptyLocalAccount: suspend (String, CharArray) -> Boolean = { _, _ -> false },
    val signOut: suspend () -> Boolean = { false },
    val revokeOtherDevice: suspend (app.autplay.domain.DeviceId, String, CharArray) -> Boolean = { _, _, _ -> false },
    val exportRecovery: () -> Unit = {}, val retry: () -> Unit = {},
    val importRecovery: () -> Unit = {}, val clearRecoveryFile: () -> Unit = {},
    val recover: suspend (String, CharArray, CharArray) -> Boolean = { _, _, _ -> false },
    val recoveryCode: suspend () -> CharArray? = { null },
    val acknowledgeCode: suspend (CharArray) -> Unit = {},
    val musicReset: MusicResetActions? = null,
    val prepareServerChange: suspend (String) -> ServerChangeCandidate? = { null },
    val switchServer: suspend (ServerChangeCandidate, String, CharArray) -> Boolean = { _, _, _ -> false },
    val switchServerWithoutLogout: suspend (ServerChangeCandidate, String, CharArray) -> Boolean = { _, _, _ -> false },
    val signOutDeferred: suspend (String, CharArray) -> Boolean = { _, _ -> false },
)

@Composable
internal fun PortableAccountCard(
    state: PortableAccountUiState,
    actions: PortableAccountActions,
    compact: Boolean = false,
    serverAccountLabel: String? = null,
    signOutOrigin: String? = null,
    signOutPending: Boolean = false,
    endSession: (suspend (String, CharArray) -> Boolean)? = null,
) {
    val status = state.status
    // The sign-out and server change dialogs own these failures and retries.
    val cardError = status.error?.takeUnless {
        it == "ACCOUNT_SERVER_LOGOUT_UNCONFIRMED" || it == "ACCOUNT_SERVER_PREVIEW_EXPIRED" ||
            it == "ACCOUNT_PREVIOUS_SERVER_UNAVAILABLE" || it == "ACCOUNT_DEFERRED_LOGOUT_UNAVAILABLE" ||
            it == "ACCOUNT_SIGN_OUT_SERVER_UNAVAILABLE"
    }
    val scope = rememberCoroutineScope()
    val knownLogin = status.publicId ?: status.serverPublicId
    var login by remember(knownLogin, state.suggestedId) { mutableStateOf(knownLogin ?: state.suggestedId.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var repeated by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var recoveryMode by remember { mutableStateOf(false) }
    var recoveryCode by remember { mutableStateOf("") }
    var exportedCode by remember(status.recoveryUnsaved) { mutableStateOf("") }
    var showSignOut by remember(state.bound, status.publicId, serverAccountLabel, endSession != null, signOutOrigin) {
        mutableStateOf(false)
    }
    val hasAccount = status.publicId != null
    val setupServerPassword = state.bound && status.serverPublicId != null && !status.serverCopyReady
    val needsPassword = setupServerPassword || !state.bound && (!hasAccount || state.trustedServer)
    if (showSignOut) AccountSignOutDialog(
        bound = state.bound,
        publicId = status.publicId,
        endSession = endSession,
        serverOrigin = signOutOrigin,
        signOutDeferred = actions.signOutDeferred,
        error = status.error,
        recoveryUnsaved = status.recoveryUnsaved,
        onDismiss = { showSignOut = false },
        onConfirm = actions.signOut,
        needsServerPasswordSetup = setupServerPassword,
    )
    val buttonSize = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    PreferenceSection(
        title = stringResource(R.string.portable_account_title),
        icon = AutPlayIcon.Profile,
        summary = when {
            status.pendingEnrollment -> null
            status.recoveryUnsaved -> stringResource(R.string.profile_recovery_required)
            setupServerPassword -> stringResource(R.string.account_setup_sign_in)
            knownLogin != null -> "@$knownLogin"
            state.bound -> serverAccountLabel ?: stringResource(R.string.profile_connection_connected)
            !state.trustedServer -> stringResource(R.string.portable_account_summary)
            else -> null
        },
        initiallyExpanded = status.recoveryUnsaved || !compact && (!hasAccount || state.trustedServer),
        forceExpanded = status.pendingEnrollment || working || status.busy || recoveryMode ||
            needsPassword && (setupServerPassword || state.trustedServer) || failed || cardError != null,
        onCollapse = {
            password = ""
            repeated = ""
            recoveryCode = ""
            exportedCode = ""
        },
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (status.recoveryUnsaved) {
                Text(stringResource(R.string.portable_account_recovery_unsaved))
                OutlinedButton(modifier = buttonSize, onClick = actions.exportRecovery, enabled = !working && !status.busy) { Text(stringResource(R.string.portable_account_save_recovery)) }
                OutlinedButton(modifier = buttonSize, onClick = {
                    working = true
                    scope.launch {
                        try {
                            val code = actions.recoveryCode()
                            try { exportedCode = code?.concatToString().orEmpty() } finally { code?.fill('\u0000') }
                        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                        catch (_: Exception) { failed = true }
                        finally { working = false }
                    }
                }, enabled = !working && !status.busy) { Text(stringResource(R.string.portable_account_show_code)) }
                if (exportedCode.isNotEmpty()) {
                    SecureAccountWindow(true)
                    Text(exportedCode, style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(R.string.portable_account_code_notice))
                    OutlinedButton(modifier = buttonSize, onClick = {
                        val code = exportedCode.toCharArray()
                        exportedCode = ""; working = true
                        scope.launch {
                            try { actions.acknowledgeCode(code) }
                            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                            catch (_: Exception) { failed = true }
                            finally { code.fill('\u0000'); working = false }
                        }
                    }) { Text(stringResource(R.string.portable_account_code_saved)) }
                }
            }
            if (status.pendingEnrollment) {
                Text(stringResource(if (status.busy) R.string.profile_connection_checking else R.string.portable_account_pending),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                Button(onClick = actions.retry, enabled = !working && !status.busy,
                    modifier = buttonSize) { Text(stringResource(R.string.profile_retry)) }
            } else if (needsPassword && !recoveryMode) {
                if (setupServerPassword) Text(stringResource(R.string.account_setup_sign_in_hint))
                OutlinedTextField(value = login, onValueChange = { login = it.take(24) }, enabled = !working && knownLogin == null,
                    label = { Text(stringResource(R.string.portable_account_login)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                AccountPasswordField(value = password, onValueChange = { password = it.take(256) },
                    label = R.string.portable_account_password, enabled = !working, modifier = Modifier.fillMaxWidth())
                if (!hasAccount) {
                    Text(stringResource(R.string.portable_account_password_rules), style = MaterialTheme.typography.bodySmall,
                        color = app.autplay.ui.AutPlayTokens.colors.mutedText)
                    AccountPasswordField(value = repeated, onValueChange = { repeated = it.take(256) },
                        label = R.string.portable_account_password_repeat, enabled = !working, modifier = Modifier.fillMaxWidth())
                }
                fun submit(connect: Boolean, register: Boolean) {
                    val material = password.toCharArray()
                    password = ""; repeated = ""; working = true; failed = false
                    scope.launch {
                        try { failed = !(if (connect) actions.connect(login, material, register) else actions.create(login, material)) }
                        finally { material.fill('\u0000'); working = false }
                    }
                }
                if (!hasAccount || state.bound) Button(modifier = buttonSize, enabled = !working && !status.busy && normalizeSocialPublicId(login) != null &&
                    (hasAccount || password == repeated && PortableAccountCrypto.validPassword(password.toCharArray())), onClick = { submit(false, false) }) {
                    Text(stringResource(if (setupServerPassword) R.string.account_setup_sign_in else R.string.portable_account_create))
                }
                if (!state.bound && state.trustedServer) Button(modifier = buttonSize, enabled = !working && !status.busy && normalizeSocialPublicId(login) != null && password.isNotEmpty(), onClick = { submit(true, hasAccount) }) {
                    Text(stringResource(if (hasAccount) R.string.portable_account_connect else R.string.portable_account_sign_in))
                }
            }
            if ((hasAccount || state.bound) && !status.pendingEnrollment) {
                AccountSignOutButton(enabled = !working && !status.busy && !status.refreshing && !signOutPending) {
                    showSignOut = true
                }
                actions.musicReset?.let { MusicResetControl(it, enabled = !working && !status.busy) }
            }
            if (!hasAccount && !state.bound && !status.pendingEnrollment) {
                OutlinedButton(modifier = buttonSize, onClick = {
                    recoveryMode = !recoveryMode; password = ""; repeated = ""; recoveryCode = ""
                    actions.clearRecoveryFile()
                }, enabled = !working && !status.busy) { Text(stringResource(if (recoveryMode) R.string.portable_account_cancel_recovery else R.string.portable_account_recover)) }
                if (recoveryMode) {
                    SecureAccountWindow(true)
                    Text(stringResource(R.string.portable_account_recovery_scope))
                    OutlinedButton(modifier = buttonSize, onClick = actions.importRecovery, enabled = !working && !status.busy) {
                        Text(stringResource(if (state.recoveryFileReady) R.string.portable_account_file_ready else R.string.portable_account_import_file))
                    }
                    if (!state.recoveryFileReady) {
                        OutlinedTextField(value = login, onValueChange = { login = it.take(24) }, enabled = !working,
                            label = { Text(stringResource(R.string.portable_account_login)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(value = recoveryCode, onValueChange = { recoveryCode = it.take(43) }, enabled = !working,
                            label = { Text(stringResource(R.string.portable_account_recovery_code)) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                            visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                    }
                    OutlinedTextField(value = password, onValueChange = { password = it.take(256) }, enabled = !working,
                        label = { Text(stringResource(R.string.portable_account_new_password)) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                        visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                    OutlinedTextField(value = repeated, onValueChange = { repeated = it.take(256) }, enabled = !working,
                        label = { Text(stringResource(R.string.portable_account_password_repeat)) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                        visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                    val localRecovery = status.offlineRecoveryAllowed || (!hasAccount && state.recoveryFileReady && !state.trustedServer && !state.bound)
                    if (localRecovery) Text(stringResource(R.string.portable_account_recovery_local))
                    else if (!state.trustedServer && !state.bound) Text(stringResource(R.string.portable_account_recovery_trust))
                    Button(modifier = buttonSize, enabled = !working && !status.busy && (state.trustedServer || state.bound || localRecovery) && password == repeated &&
                        PortableAccountCrypto.validPassword(password.toCharArray()) &&
                        (state.recoveryFileReady || recoveryCode.length == 43 && normalizeSocialPublicId(login) != null), onClick = {
                        val material = password.toCharArray(); val code = recoveryCode.toCharArray()
                        password = ""; repeated = ""; recoveryCode = ""; working = true; failed = false
                        scope.launch {
                            try { failed = !actions.recover(login, code, material); if (!failed) recoveryMode = false }
                            finally { material.fill('\u0000'); code.fill('\u0000'); working = false }
                        }
                    }) { Text(stringResource(if (localRecovery) R.string.portable_account_restore_local else R.string.portable_account_reset)) }
                }
            }
            if (failed || cardError != null) {
                val message = when (cardError) {
                    "ACCOUNT_CHALLENGE_EXPIRED", "ACCOUNT_RECEIPT_EXPIRED" -> R.string.portable_account_expired
                    "ACCOUNT_DEVICE_LIMIT_REACHED" -> R.string.self_pairing_limit
                    "ACCOUNT_RECOVERY_HISTORY_FULL" -> R.string.portable_account_history_full
                    "ACCOUNT_ROOT_TRANSITION_UNAVAILABLE" -> R.string.portable_account_transition_unavailable
                    else -> if (status.pendingEnrollment) null else R.string.portable_account_operation_failed
                }
                if (message != null) Text(stringResource(message), color = MaterialTheme.colorScheme.error)
            }
        }
    }
}
