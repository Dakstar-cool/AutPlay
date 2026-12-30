package app.autplay

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import app.autplay.application.portableaccount.PortableAccountStore
import app.autplay.application.portableaccount.PortableRecoveryFile
import app.autplay.ui.AccountPasswordField
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun AccountRestoreCopy(account: MainPortableAccountUi, page: RestorePage.Copy, onClose: () -> Unit) {
    val runtime = account.runtime
    val status = account.state.status
    val result = page.result
    val publicId = result?.publicId ?: status.publicId
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val resolver = LocalContext.current.contentResolver
    var password by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var grant by remember { mutableStateOf<PortableAccountStore.CopyGrant?>(null) }
    var working by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    val canSave = !saved && status.recoveryUnsaved && result?.propagation != true
    val busy = working || status.busy || status.refreshing
    BackHandler { if (!working) onClose() }
    DisposableEffect(runtime) { onDispose { password = ""; code = ""; grant = null } }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val permission = grant
        grant = null
        if (uri == null || permission == null) {
            working = false
        } else scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val readBack = runtime.store.withRecoveryCopy(permission) { bytes ->
                        requireNotNull(resolver.openOutputStream(uri, "wt")).use { out ->
                            out.write(bytes)
                            out.flush()
                        }
                        val read = requireNotNull(resolver.openInputStream(uri)).use(::readBoundedPortableRecoveryBytes)
                        if (!java.security.MessageDigest.isEqual(bytes, read)) {
                            read.fill(0)
                            throw IllegalStateException("ACCOUNT_RECOVERY_SAVE_FAILED")
                        }
                        read
                    }
                    try { runtime.acknowledgeRecoveryCopy(readBack) } finally { readBack.fill(0) }
                }
                saved = true
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = R.string.account_restore_write_failed }
            finally { working = false }
        }
    }

    Text(stringResource(when {
        result?.propagation == true -> R.string.account_restore_propagated
        result != null -> R.string.account_restore_success
        page.code -> R.string.portable_account_show_code
        else -> R.string.account_restore_save_title
    }), style = MaterialTheme.typography.headlineMedium)
    if (publicId != null) Text("@$publicId", style = MaterialTheme.typography.titleMedium)
    if (result != null) {
        result.server?.let { Text(it) }
        Text(stringResource(if (result.propagation) R.string.account_restore_login_again else R.string.account_restore_login_new))
    }
    when {
        saved -> RestoreMessage(R.string.account_restore_saved, error = false)
        code.isNotEmpty() -> {
            Text(code, style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.portable_account_code_notice))
        }
        canSave -> {
            Text(stringResource(if (page.code) R.string.account_restore_code_unlock else R.string.account_restore_save_help))
            AccountPasswordField(password, { password = it.take(256); error = null }, R.string.portable_account_password,
                enabled = !busy, modifier = Modifier.fillMaxWidth())
            Button(enabled = !busy && !status.pendingEnrollment && password.isNotEmpty() && publicId != null,
                modifier = restoreButton, onClick = {
                    if (working || publicId == null) return@Button
                    focus.clearFocus()
                    val material = password.toCharArray()
                    password = ""
                    working = true
                    error = null
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            val permission = withContext(Dispatchers.IO) { runtime.store.authorizeCopy(publicId, material) }
                            if (page.code) {
                                code = withContext(Dispatchers.IO) {
                                    runtime.store.withRecoveryCopy(permission) { bytes ->
                                        PortableRecoveryFile.parse(bytes).use {
                                            Base64.getUrlEncoder().withoutPadding().encodeToString(it.code)
                                        }
                                    }
                                }
                            } else {
                                grant = permission
                                try { export.launch("autplay-recovery.json") }
                                catch (_: Exception) { grant = null; error = R.string.account_restore_picker_failed }
                            }
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) {
                            error = if (failure.message == "ACCOUNT_AUTHENTICATION_FAILED") R.string.account_offline_password_invalid
                                else R.string.account_restore_copy_failed
                        } finally {
                            material.fill('\u0000')
                            if (grant == null) working = false
                        }
                    }
                }) { Text(stringResource(if (page.code) R.string.portable_account_show_code else R.string.account_restore_save)) }
        }
    }
    if (working) RestoreProgress() else error?.let { RestoreMessage(it) }
    OutlinedButton(enabled = !working, onClick = onClose, modifier = restoreButton) {
        Text(stringResource(when {
            code.isNotEmpty() -> R.string.portable_account_code_saved
            canSave && !page.code -> R.string.account_restore_later
            result != null -> R.string.account_restore_return
            else -> R.string.account_restore_close
        }))
    }
}
