package app.autplay

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import app.autplay.application.portableaccount.PortableAccountCrypto
import app.autplay.application.portableaccount.RestoreDestination
import app.autplay.application.profilepairing.PairingFlowSnapshot
import app.autplay.application.social.normalizeSocialPublicId
import app.autplay.data.settings.NonSecretSettings
import app.autplay.ui.AccountPasswordField
import app.autplay.ui.profilepairing.QrActionLabel
import app.autplay.ui.signInServerOriginFromQr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A selection is consumed once. A failed replacement must also forget the previous archive. */
internal class RestoreFileSelection {
    private var bytes: ByteArray? = null
    var publicId by mutableStateOf<String?>(null)
        private set

    fun replace(id: String, data: ByteArray) {
        clear()
        bytes = data.copyOf()
        publicId = id
    }

    fun take(): ByteArray? = bytes.also { bytes = null; publicId = null }
    fun clear() { take()?.fill(0) }
}

internal fun validRestorePassword(value: String): Boolean {
    val password = value.toCharArray()
    return try { PortableAccountCrypto.validPassword(password) } finally { password.fill('\u0000') }
}

@Composable
internal fun AccountRestoreForm(
    account: MainPortableAccountUi,
    settings: NonSecretSettings,
    entry: RestorePage.Entry,
    allowUnsafeServerQr: Boolean,
    onCancel: () -> Unit,
) {
    val runtime = account.runtime
    val status = account.state.status
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val file = remember { RestoreFileSelection() }
    val pinned = status.publicId ?: settings.pendingPublicId ?: status.serverPublicId
    val bound = settings.activeServerProfileId != null
    val empty = !bound && pinned == null && settings.portableAccountId == null && settings.activeUserId == null &&
        settings.signedInDeviceKeys.isEmpty() && settings.onboardingRegistrationOrigin == null
    var useCode by remember { mutableStateOf(false) }
    var login by remember { mutableStateOf(entry.publicId.orEmpty()) }
    var code by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var repeated by remember { mutableStateOf("") }
    var address by remember { mutableStateOf(entry.server.orEmpty()) }
    var useServer by remember { mutableStateOf(!entry.server.isNullOrBlank()) }
    var review by remember { mutableStateOf<PairingFlowSnapshot?>(null) }
    var confirmed by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(restoreError(status.error).takeIf { status.error == "ACCOUNT_CHALLENGE_EXPIRED" }) }
    val busy = working || status.busy || status.refreshing
    val canUseLocal = !bound && (status.offlineRecoveryAllowed || empty && !useCode)
    val online = !canUseLocal || useServer
    val displayedId = pinned ?: file.publicId ?: login
    val publicId = normalizeSocialPublicId(displayedId)
    val validPassword = remember(password) { validRestorePassword(password) }

    fun clearInput() {
        file.clear()
        code = ""
        password = ""
        repeated = ""
    }
    fun resetServer() {
        runtime.leaveRestoreServer()
        password = ""
        repeated = ""
        review = null
        confirmed = false
        error = null
    }
    DisposableEffect(runtime) {
        onDispose {
            clearInput()
            runtime.leaveRestoreServer()
        }
    }
    BackHandler { if (!working && !busy) onCancel() }

    val importFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) {
            clearInput()
            working = false
        } else scope.launch {
            var bytes: ByteArray? = null
            try {
                val id = withContext(Dispatchers.IO) {
                    val data = requireNotNull(context.contentResolver.openInputStream(uri)).use(::readBoundedPortableRecoveryBytes)
                    bytes = data
                    runtime.store.inspectRecoveryFile(data)
                }
                if (pinned != null && id != pinned) error = R.string.account_restore_wrong_owner
                else file.replace(id, requireNotNull(bytes))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                clearInput()
                error = when (failure.message) {
                    "ACCOUNT_IDENTITY_CONFLICT", "ACCOUNT_SECRET_UNAVAILABLE" -> restoreError(failure.message)
                    else -> R.string.account_restore_bad_file
                }
            } finally { bytes?.fill(0); working = false }
        }
    }
    val scan = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        working = false
        if (result.resultCode == Activity.RESULT_OK) {
            val payload = result.data?.getStringExtra(EnrollmentQrScannerActivity.EXTRA_PAYLOAD)
            val origin = signInServerOriginFromQr(payload, allowUnsafeServerQr)
            if (origin != null) address = origin else { clearInput(); error = R.string.account_qr_invalid }
        } else clearInput()
    }

    Text(stringResource(R.string.portable_account_recover), style = MaterialTheme.typography.headlineMedium)
    Text(stringResource(R.string.account_restore_intro))
    OutlinedButton(modifier = restoreButton, enabled = !busy, onClick = {
        if (working) return@OutlinedButton
        clearInput()
        useCode = false
        error = null
        working = true
        try { importFile.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }
        catch (_: Exception) { working = false; error = R.string.account_restore_picker_failed }
    }) {
        Text(stringResource(if (file.publicId == null) R.string.portable_account_import_file else R.string.portable_account_file_ready))
    }
    if (!useCode) OutlinedButton(modifier = restoreButton, enabled = !busy, onClick = {
        clearInput()
        useCode = true
        if (!status.offlineRecoveryAllowed) useServer = true
        error = null
    }) { Text(stringResource(R.string.account_restore_use_code)) }

    if (pinned != null || file.publicId != null) {
        Text("@$displayedId", style = MaterialTheme.typography.titleMedium)
    } else if (useCode) {
        OutlinedTextField(value = login, onValueChange = { login = it.take(64); error = null },
            enabled = !busy, label = { Text(stringResource(R.string.portable_account_login)) },
            modifier = Modifier.fillMaxWidth(), singleLine = true,
            isError = login.isNotEmpty() && publicId == null)
        if (login.isNotEmpty() && publicId == null) RestoreMessage(R.string.account_restore_id_invalid)
    }
    if (useCode) {
        AccountPasswordField(code, { code = it.take(44); error = null }, R.string.portable_account_recovery_code,
            modifier = Modifier.fillMaxWidth(), enabled = !busy)
        Text(stringResource(R.string.account_restore_code_help))
    }

    val reviewed = review
    val binding = settings.m5Binding
    val destination = when {
        !online -> RestoreDestination.Local
        bound && binding != null && settings.serverBaseUrl != null ->
            RestoreDestination.Bound(settings.serverBaseUrl, binding.bindingCommitId)
        !bound && reviewed != null && confirmed -> RestoreDestination.Server(reviewed)
        else -> null
    }
    val origin = if (bound) settings.serverBaseUrl else reviewed?.apiOrigin
    if (!bound && canUseLocal) {
        OutlinedButton(modifier = restoreButton, enabled = !busy, onClick = {
            resetServer()
            useServer = !useServer
        }) { Text(stringResource(if (useServer) R.string.account_restore_choose_local else R.string.account_restore_choose_server)) }
    }
    if (!online) {
        Text(stringResource(R.string.portable_account_recovery_local))
    } else if (bound) {
        Text(stringResource(R.string.account_restore_bound))
        if (destination == null) RestoreMessage(R.string.account_restore_missing_owner)
    } else {
        Text(stringResource(R.string.account_restore_server_help))
        OutlinedButton(modifier = restoreButton, enabled = !busy, onClick = {
            if (working) return@OutlinedButton
            resetServer()
            address = ""
            code = ""
            working = true
            try { scan.launch(EnrollmentQrScannerActivity.intent(context, QrScanPurpose.Server)) }
            catch (_: Exception) { clearInput(); working = false; error = R.string.account_qr_invalid }
        }) { QrActionLabel(R.string.profile_scan_server_qr) }
        OutlinedTextField(value = address, onValueChange = { resetServer(); address = it.take(2048) },
            label = { Text(stringResource(R.string.profile_server_origin)) }, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), enabled = !busy, singleLine = true)
        if (reviewed == null) {
            OutlinedButton(modifier = restoreButton, enabled = !busy && address.isNotBlank(), onClick = {
                if (working) return@OutlinedButton
                working = true
                error = null
                focus.clearFocus()
                scope.launch {
                    try {
                        review = runtime.reviewRestoreServer(address.trim())
                        if (review == null) { clearInput(); error = R.string.account_restore_unavailable }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) { clearInput(); error = restoreError(failure.message) }
                    finally { working = false }
                }
            }) { Text(stringResource(R.string.account_restore_check_server)) }
        } else if (!confirmed) {
            Text(stringResource(R.string.account_restore_review))
            Text(listOf(reviewed.apiOrigin, reviewed.streamOrigin).distinct().joinToString("\n"))
            Text(reviewed.expectedIdentityThumbprintSha256, style = MaterialTheme.typography.bodySmall)
            OutlinedButton(modifier = restoreButton, enabled = !busy, onClick = {
                confirmed = runtime.confirmRestoreServer(reviewed)
                if (!confirmed) { clearInput(); resetServer(); error = R.string.account_restore_context_changed }
            }) { Text(stringResource(R.string.profile_trust_server)) }
        }
    }

    if (online && origin != null && destination != null) Text(stringResource(R.string.account_restore_scope, origin))
    if (destination != null && (useCode || file.publicId != null)) {
        AccountPasswordField(password, { password = it; error = null }, R.string.portable_account_new_password,
            enabled = !busy, modifier = Modifier.fillMaxWidth(), isError = password.isNotEmpty() && !validPassword)
        if (password.isNotEmpty() && !validPassword) RestoreMessage(R.string.portable_account_password_rules)
        AccountPasswordField(repeated, { repeated = it; error = null }, R.string.portable_account_password_repeat,
            enabled = !busy, modifier = Modifier.fillMaxWidth(), isError = repeated.isNotEmpty() && repeated != password)
        if (repeated.isNotEmpty() && repeated != password) RestoreMessage(R.string.account_restore_mismatch)
        val ready = !busy && !status.pendingEnrollment && publicId != null && validPassword && password == repeated &&
            (if (useCode) code.length == 43 else file.publicId == publicId)
        Button(modifier = restoreButton, enabled = ready, onClick = {
            if (working || !ready) return@Button
            focus.clearFocus()
            working = true
            error = null
            val archive = file.take()
            val material = password.toCharArray()
            val secret = code.toCharArray()
            clearInput()
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    if (runtime.recover(publicId, secret, archive, material, destination)) {
                        account.restore.restored(AccountRestoreResult(if (online) origin else null, publicId))
                    } else {
                        if (!bound && online) resetServer()
                        error = restoreError(runtime.state.value.error)
                    }
                } finally {
                    material.fill('\u0000'); secret.fill('\u0000'); archive?.fill(0)
                    working = false
                }
            }
        }) { Text(stringResource(if (online) R.string.portable_account_reset else R.string.portable_account_restore_local)) }
    }
    if (busy) RestoreProgress() else error?.let { RestoreMessage(it) }
    TextButton(onClick = onCancel, enabled = !busy, modifier = restoreButton) {
        Text(stringResource(if (entry.fromProfile) R.string.profile_cancel else R.string.account_restore_return))
    }
}
