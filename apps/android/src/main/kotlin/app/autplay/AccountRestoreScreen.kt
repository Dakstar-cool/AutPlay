package app.autplay

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.autplay.application.portableaccount.PendingAccountRotation
import app.autplay.data.settings.NonSecretSettings
import app.autplay.ui.SecureAccountWindow
import app.autplay.ui.rememberInterfaceAnimationsEnabled
import kotlinx.coroutines.launch

internal data class AccountRestoreResult(val server: String?, val publicId: String, val propagation: Boolean = false)

internal sealed interface RestorePage {
    data class Entry(val server: String?, val publicId: String?, val fromProfile: Boolean = false) : RestorePage
    data class Copy(val code: Boolean, val result: AccountRestoreResult? = null) : RestorePage
}

/** Owned above onboarding and profile navigation. Never save a password, grant, code, URI or file. */
internal class AccountRestoreState {
    var page by mutableStateOf<RestorePage?>(null)
        private set
    private var offeredKey: String? = null
    val open: (server: String?, publicId: String?) -> Unit = { server, publicId ->
        page = RestorePage.Entry(server, publicId)
    }

    fun openProfile(server: String?, publicId: String?) {
        page = RestorePage.Entry(server, publicId, fromProfile = true)
    }

    fun offerFileAfterCreation(key: String) {
        if (page == null && key != offeredKey) {
            offeredKey = key
            showCopy(code = false)
        }
    }

    fun showCopy(code: Boolean) { page = RestorePage.Copy(code) }

    fun restored(result: AccountRestoreResult) { page = RestorePage.Copy(false, result) }

    fun close(key: String?) {
        if (page is RestorePage.Copy) offeredKey = key
        page = null
    }
}

/** Mount before either sign-in form and Home whenever MainPortableAccountUi.showRestore is true. */
@Composable
internal fun AccountRestoreScreen(
    account: MainPortableAccountUi,
    settings: NonSecretSettings,
    allowUnsafeServerQr: Boolean = false,
    onReturnToSignIn: (server: String?, publicId: String?) -> Unit,
) {
    SecureAccountWindow(true)
    val navigation = account.restore
    val status = account.state.status
    val pending = status.pendingRotation
    val page = navigation.page
    val scope = rememberCoroutineScope()
    var retrying by remember { mutableStateOf(false) }
    fun close() {
        navigation.close(settings.portableAccountKeyThumbprint)
        when (page) {
            is RestorePage.Entry -> if (!page.fromProfile) onReturnToSignIn(page.server, page.publicId)
            is RestorePage.Copy -> page.result?.let { onReturnToSignIn(it.server, it.publicId) }
            null -> Unit
        }
    }
    val modifier = Modifier.fillMaxSize().systemBarsPadding().imePadding()
    key(page, pending) {
        Column(
            modifier.verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            when {
                pending != null -> {
                    val working = retrying || status.busy || status.refreshing
                    BackHandler(enabled = working) {}
                    PendingRestore(pending, working, status.error) {
                        if (working || retrying) return@PendingRestore
                        // Keep this host mounted even when the journal disappears during the retry.
                        if (navigation.page == null) navigation.open(pending.apiOrigin, pending.publicId)
                        retrying = true
                        scope.launch {
                            try {
                                if (account.runtime.resumeRotation(pending)) {
                                    navigation.restored(AccountRestoreResult(pending.apiOrigin, pending.publicId, pending.propagation))
                                }
                            } finally { retrying = false }
                        }
                    }
                }
                page is RestorePage.Copy -> key(settings.portableAccountKeyThumbprint, settings.accountSignedOut,
                    settings.m5Binding?.bindingCommitId) { AccountRestoreCopy(account, page, ::close) }
                page is RestorePage.Entry -> AccountRestoreForm(account, settings, page, allowUnsafeServerQr, ::close)
            }
        }
    }
}

@Composable
private fun PendingRestore(target: PendingAccountRotation, working: Boolean, error: String?, retry: () -> Unit) {
    Text(stringResource(R.string.account_restore_pending_title), style = MaterialTheme.typography.headlineMedium)
    Text("@${target.publicId}", style = MaterialTheme.typography.titleMedium)
    Text(target.apiOrigin)
    Text(stringResource(if (target.propagation) R.string.account_restore_propagation_pending else R.string.account_restore_pending))
    if (working) RestoreProgress() else if (error == "ACCOUNT_SERVER_IDENTITY_CHANGED" ||
        error == "ACCOUNT_CONTEXT_CHANGED" || error == "FIRST_BIND_CEREMONY_BUSY") RestoreMessage(restoreError(error))
    Button(onClick = retry, enabled = !working, modifier = restoreButton) {
        Text(stringResource(R.string.account_restore_retry))
    }
}

internal val restoreButton = Modifier.fillMaxWidth().heightIn(min = 48.dp)

@Composable
internal fun RestoreMessage(message: Int, error: Boolean = true) {
    Text(stringResource(message), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
}

@Composable
internal fun RestoreProgress() {
    RestoreMessage(R.string.account_restore_working, error = false)
    if (rememberInterfaceAnimationsEnabled()) LinearProgressIndicator(Modifier.fillMaxWidth())
}

internal fun restoreError(code: String?): Int = when (code) {
    "ACCOUNT_RECOVERY_FILE_INVALID", "ACCOUNT_RECOVERY_INVALID" -> R.string.account_restore_bad_file
    "ACCOUNT_RECOVERY_CODE_INVALID" -> R.string.account_restore_bad_code
    "ACCOUNT_IDENTITY_CONFLICT", "ACCOUNT_SERVER_ROOT_OUTDATED" -> R.string.account_restore_wrong_owner
    "ACCOUNT_RECOVERY_DOCUMENT_REQUIRED", "ACCOUNT_AUTHENTICATION_FAILED" -> R.string.account_restore_no_document
    "ACCOUNT_SECRET_UNAVAILABLE" -> R.string.account_restore_missing_owner
    "ACCOUNT_SERVER_ADDRESS_INVALID" -> R.string.account_restore_address_invalid
    "ACCOUNT_SERVER_TRUST_REQUIRED", "ACCOUNT_SERVER_ROTATION_REQUIRED" -> R.string.account_restore_need_server
    "ACCOUNT_SERVER_IDENTITY_CHANGED", "IDENTITY_CHANGED" -> R.string.account_restore_identity_changed
    "ACCOUNT_CONTEXT_CHANGED", "FIRST_BIND_CEREMONY_BUSY" -> R.string.account_restore_context_changed
    "ACCOUNT_CHALLENGE_EXPIRED" -> R.string.account_restore_expired
    "ACCOUNT_RECOVERY_HISTORY_FULL" -> R.string.portable_account_history_full
    "ACCOUNT_PASSWORD_INVALID" -> R.string.portable_account_password_rules
    "ACCOUNT_SERVER_UNAVAILABLE", "SERVER_UNAVAILABLE", "ACCOUNT_OPERATION_FAILED" -> R.string.account_restore_unavailable
    else -> R.string.account_restore_failed
}
