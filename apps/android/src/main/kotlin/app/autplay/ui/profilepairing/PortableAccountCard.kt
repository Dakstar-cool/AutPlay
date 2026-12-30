package app.autplay.ui.profilepairing

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.application.profilepairing.ServerChangeCandidate
import app.autplay.application.portableaccount.PortableAccountStatus
import app.autplay.application.portableaccount.ProfileLoadFailure
import app.autplay.validRestorePassword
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
    val openRestore: (() -> Unit)? = null,
    val openRecoveryCode: (() -> Unit)? = null,
    val refreshProfile: () -> Unit = {},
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
    showLoginInSummary: Boolean = true,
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
    if (state.bound && !status.pendingEnrollment && status.profileFailure != null) {
        ProfileLoadWarning(status.profileFailure, status.refreshing, status.busy, actions.refreshProfile)
    }
    PreferenceSection(
        title = stringResource(R.string.portable_account_title),
        icon = AutPlayIcon.Profile,
        summary = when {
            status.pendingEnrollment -> null
            status.recoveryUnsaved -> stringResource(R.string.profile_recovery_required)
            setupServerPassword -> stringResource(R.string.account_setup_sign_in)
            !showLoginInSummary -> null
            knownLogin != null -> "@$knownLogin"
            state.bound -> serverAccountLabel ?: stringResource(R.string.profile_connection_connected)
            !state.trustedServer -> stringResource(R.string.portable_account_summary)
            else -> null
        },
        initiallyExpanded = status.recoveryUnsaved || !compact && (!hasAccount || state.trustedServer),
        forceExpanded = status.pendingEnrollment || working || status.busy ||
            needsPassword && (setupServerPassword || state.trustedServer) || failed || cardError != null,
        onCollapse = {
            password = ""
            repeated = ""
            exportedCode = ""
        },
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (status.recoveryUnsaved && !status.pendingEnrollment) {
                Text(stringResource(R.string.portable_account_recovery_unsaved))
                OutlinedButton(modifier = buttonSize, onClick = actions.exportRecovery, enabled = !working && !status.busy) { Text(stringResource(R.string.portable_account_save_recovery)) }
                OutlinedButton(modifier = buttonSize, onClick = {
                    actions.openRecoveryCode?.let { open -> open(); return@OutlinedButton }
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
            } else if (needsPassword) {
                if (setupServerPassword) Text(stringResource(R.string.account_setup_sign_in_hint))
                if (showLoginInSummary || !setupServerPassword) OutlinedTextField(
                    value = login, onValueChange = { login = it.take(24) }, enabled = !working && knownLogin == null,
                    label = { Text(stringResource(R.string.portable_account_login)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                AccountPasswordField(value = password, onValueChange = { password = it },
                    label = R.string.portable_account_password, enabled = !working, modifier = Modifier.fillMaxWidth())
                if (!hasAccount) {
                    if (password.isNotEmpty() && !validRestorePassword(password)) {
                        Text(stringResource(R.string.portable_account_password_rules), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error)
                    }
                    AccountPasswordField(value = repeated, onValueChange = { repeated = it },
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
                    (hasAccount || password == repeated && validRestorePassword(password)), onClick = { submit(false, false) }) {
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
            if (!status.pendingEnrollment && actions.openRestore != null) {
                OutlinedButton(modifier = buttonSize, onClick = {
                    password = ""; repeated = ""; exportedCode = ""
                    actions.openRestore.invoke()
                }, enabled = !working && !status.busy && !status.refreshing && !signOutPending) {
                    Text(stringResource(R.string.portable_account_recover))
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

@Composable
private fun ProfileLoadWarning(failure: ProfileLoadFailure, refreshing: Boolean, busy: Boolean, retry: () -> Unit) {
    val message = when (failure) {
        ProfileLoadFailure.TEMPORARY -> R.string.account_profile_delayed
        ProfileLoadFailure.SESSION_REQUIRED -> R.string.account_profile_session
        ProfileLoadFailure.DENIED -> R.string.account_profile_denied
        ProfileLoadFailure.OWNER_MISMATCH -> R.string.account_profile_mismatch
        ProfileLoadFailure.INVALID_RESPONSE -> R.string.account_profile_invalid
        ProfileLoadFailure.TRUST -> R.string.account_profile_trust
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(if (refreshing) R.string.account_profile_refreshing else message),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (failure == ProfileLoadFailure.TEMPORARY || failure == ProfileLoadFailure.INVALID_RESPONSE) {
            OutlinedButton(onClick = retry, enabled = !refreshing && !busy,
                modifier = Modifier.heightIn(min = 48.dp).testTag("account-profile-refresh")) {
                Text(stringResource(R.string.account_profile_refresh))
            }
        }
    }
}
