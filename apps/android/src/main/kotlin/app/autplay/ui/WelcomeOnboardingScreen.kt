package app.autplay.ui

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.painterResource
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.autplay.EnrollmentQrScannerActivity
import app.autplay.QrScanPurpose
import app.autplay.R
import app.autplay.application.portableaccount.PendingAccountConnection
import app.autplay.application.portableaccount.PortableAccountCrypto
import app.autplay.application.profilepairing.OriginNormalizer
import app.autplay.application.social.normalizeSocialPublicId
import app.autplay.qrPurposeMismatch
import app.autplay.ui.profilepairing.QrActionLabel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class OnboardingStep { ChooseConnection, Local, SignIn, Register }

private fun enteredServerOrigin(input: String, allowUnsafeHttp: Boolean): String? =
    input.trim().takeIf { it.isNotEmpty() }?.let {
        signInServerOriginFromQr(if ("://" in it) it else "https://$it", allowUnsafeHttp)
    }

/** First-run account creation and existing-account sign-in. */
@Composable
public fun WelcomeOnboardingScreen(
    onComplete: suspend (UiDestination, String) -> Boolean,
    modifier: Modifier = Modifier,
    initialPublicId: String? = null,
    createAccount: (suspend (String, CharArray) -> Boolean)? = null,
    existingAccount: (suspend (String, String, CharArray) -> Boolean)? = null,
    newServerAccount: (suspend (String, String, CharArray) -> Boolean)? = null,
    onExitSignIn: () -> Unit = {},
    startWithSignIn: Boolean = false,
    initialServer: String? = null,
    onOfflineSignIn: (() -> Unit)? = null,
    serverSignInError: () -> String? = { null },
    serverConnectionIssue: () -> app.autplay.application.profilepairing.PairingConnectionIssue? = { null },
    allowUnsafeServerQr: Boolean = false,
    pendingEnrollment: Boolean = false,
    pendingConnection: PendingAccountConnection? = null,
    checkingConnection: Boolean = false,
    resumeConnection: (suspend (PendingAccountConnection) -> Boolean)? = null,
    savedPublicId: String? = null,
    continueServerAccount: (suspend (String, String, CharArray) -> Boolean)? = null,
    openSavedAccount: (suspend (String, CharArray) -> Boolean)? = null,
    onRecoverAccount: ((server: String?, publicId: String?, fromSignIn: Boolean) -> Unit)? = null,
    onConnectPhone: (() -> Unit)? = null,
    phoneContent: (@Composable (usePassword: () -> Unit) -> Unit)? = null,
    preferSignIn: Boolean = false,
    signInFooter: @Composable () -> Unit = {},
) {
    // Keep the submitting coroutine alive when the form is replaced by the journal or saved profile.
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    // Keep an edited host on rotation, but never save pasted credentials, queries or QR documents.
    val serverSaver = remember(allowUnsafeServerQr) {
        Saver<String, String>(
            save = { value -> value.takeIf { enteredServerOrigin(it, allowUnsafeServerQr) != null }.orEmpty() },
            restore = { it },
        )
    }
    var server by rememberSaveable(stateSaver = serverSaver) { mutableStateOf(initialServer.orEmpty()) }
    var saveFailed by rememberSaveable {
        mutableStateOf(pendingEnrollment || (checkingConnection || savedPublicId != null) && serverSignInError() != null)
    }
    BackHandler(enabled = saving) { /* Keep the in-flight account transaction on this screen. */ }
    if (pendingEnrollment) {
        SecureAccountWindow(true)
        LaunchedEffect(pendingConnection) {
            pendingConnection?.let { server = it.apiOrigin }
        }
        Column(
            modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState())
                .padding(horizontal = AutPlayTokens.dimensions.screenPadding, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.onboarding_connect_sona), style = MaterialTheme.typography.headlineMedium)
            if (pendingConnection == null) {
                Text(stringResource(R.string.portable_account_operation_failed), color = MaterialTheme.colorScheme.error)
                return@Column
            }
            Text("@${pendingConnection.publicId}", style = MaterialTheme.typography.titleMedium)
            Text(pendingConnection.apiOrigin)
            val checking = saving || checkingConnection
            if (checking && rememberInterfaceAnimationsEnabled()) LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(stringResource(when {
                checking -> R.string.profile_connection_checking
                serverSignInError() == "ACCOUNT_SERVER_IDENTITY_CHANGED" -> R.string.admission_identity_changed
                else -> R.string.portable_account_pending
            }), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            Button(
                enabled = !checking && resumeConnection != null, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                onClick = {
                    if (saving || checkingConnection || resumeConnection == null) return@Button
                    saving = true
                    scope.launch {
                        try { saveFailed = !resumeConnection(pendingConnection) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { saveFailed = true }
                        finally { saving = false }
                    }
                },
            ) { Text(stringResource(R.string.onboarding_check_connection)) }
        }
        return
    }
    var step by rememberSaveable(startWithSignIn) {
        mutableStateOf(when {
            startWithSignIn || ((preferSignIn || saveFailed) && existingAccount != null) -> OnboardingStep.SignIn
            existingAccount != null -> OnboardingStep.ChooseConnection
            else -> OnboardingStep.Local
        })
    }
    if (phoneContent != null) {
        SecureAccountWindow(true)
        Column(
            modifier.fillMaxSize().systemBarsPadding().imePadding().verticalScroll(rememberScrollState())
                .padding(horizontal = AutPlayTokens.dimensions.screenPadding, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            phoneContent { step = OnboardingStep.SignIn }
        }
        return
    }
    if (savedPublicId != null && continueServerAccount == null && !saving) {
        app.autplay.ui.profilepairing.AccountSignInScreen(
            publicId = savedPublicId,
            onForgotPassword = onRecoverAccount?.let { recover -> { recover(null, savedPublicId, true) } },
        ) { id, material ->
            openSavedAccount?.invoke(id, material) == true && onComplete(UiDestination.Home, id)
        }
        return
    }
    val continuing = savedPublicId != null && continueServerAccount != null
    // A cold start may skip the pending screen entirely if replay already returned expiry.
    var restoredOrigin by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(savedPublicId, initialServer) {
        if (continuing && initialServer != null && restoredOrigin != initialServer) {
            server = initialServer
            restoredOrigin = initialServer
        }
    }
    val choosingConnection = !continuing && !startWithSignIn && step == OnboardingStep.ChooseConnection
    val signingIn = continuing || startWithSignIn || step == OnboardingStep.SignIn
    val usesServer = signingIn || step == OnboardingStep.Register
    val canRegister = !continuing && !startWithSignIn && newServerAccount != null
    val creating = !signingIn && (step == OnboardingStep.Register || step == OnboardingStep.Local && createAccount != null)
    var serverQrError by rememberSaveable { mutableStateOf<Int?>(null) }
    var publicIdInput by rememberSaveable { mutableStateOf(initialPublicId.orEmpty()) }
    val signedOutId = if (startWithSignIn) initialPublicId?.let(::normalizeSocialPublicId) else null
    val owner = savedPublicId ?: signedOutId
    // Passwords must not enter saved instance state.
    var password by remember(owner) { mutableStateOf("") }
    var passwordConfirmation by remember(owner) { mutableStateOf("") }
    val publicId = normalizeSocialPublicId(owner ?: publicIdInput)
    var editingId by remember { mutableStateOf(false) }
    val invalidId = !editingId && publicIdInput.isNotEmpty() && publicId == null
    val passwordValid = !creating || remember(password) {
        val material = password.toCharArray()
        try { PortableAccountCrypto.validPassword(material) } finally { material.fill('\u0000') }
    }
    val passwordsMatch = !creating || password == passwordConfirmation
    val ready = publicId != null && (!usesServer || server.isNotBlank() && serverQrError == null) &&
        (usesServer || createAccount != null) &&
        (!signingIn || password.isNotEmpty()) && passwordValid && passwordsMatch
    fun clearPasswords() {
        password = ""
        passwordConfirmation = ""
    }
    fun changeServer(value: String) {
        if (value != server) {
            clearPasswords()
            onExitSignIn()
            server = value
        }
        serverQrError = null
        saveFailed = false
    }
    val context = LocalContext.current
    val qrScanner = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (usesServer && !saving && result.resultCode == Activity.RESULT_OK) {
            val payload = result.data?.getStringExtra(EnrollmentQrScannerActivity.EXTRA_PAYLOAD)
            result.data?.removeExtra(EnrollmentQrScannerActivity.EXTRA_PAYLOAD)
            val origin = signInServerOriginFromQr(payload, allowUnsafeServerQr)
            if (origin != null) changeServer(origin) else {
                serverQrError = payload?.let { qrPurposeMismatch(QrScanPurpose.Server, it) } ?: R.string.account_qr_invalid
            }
        }
    }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    SecureAccountWindow(creating || signingIn)

    fun leaveForm() {
        if (usesServer) onExitSignIn()
        focus.clearFocus()
        keyboard?.hide()
        clearPasswords()
        saveFailed = false
    }
    fun changeStep(next: OnboardingStep) {
        if (saving || step == next) return
        leaveForm()
        step = next
    }
    fun recover() {
        if (saving || onRecoverAccount == null) return
        val address = if (serverQrError == null) enteredServerOrigin(server, allowUnsafeServerQr) else null
        leaveForm()
        onRecoverAccount(address, publicId, signingIn)
    }
    val canChooseConnection = !continuing && existingAccount != null && !startWithSignIn
    BackHandler(enabled = canChooseConnection && !choosingConnection && !saving) {
        changeStep(OnboardingStep.ChooseConnection)
    }
    val offlineReady = continuing && password.isNotEmpty() && openSavedAccount != null
    fun submit(offline: Boolean = false) {
        val selectedId = publicId ?: return
        val canSubmit = if (offline) offlineReady else ready
        if (saving || !canSubmit) return
        saving = true
        saveFailed = false
        keyboard?.hide()
        focus.clearFocus()
        scope.launch {
            val material = password.toCharArray()
            try {
                val completed = if (offline) {
                    onExitSignIn()
                    openSavedAccount?.invoke(selectedId, material) == true && onComplete(UiDestination.Home, selectedId)
                } else if (continuing) {
                    continueServerAccount.invoke(server.trim(), selectedId, material)
                } else if (usesServer) {
                    val action = if (signingIn) existingAccount else newServerAccount
                    action?.invoke(server.trim(), selectedId, material) == true
                } else {
                    val created = createAccount?.invoke(selectedId, material) == true
                    created && onComplete(UiDestination.Home, selectedId)
                }
                saveFailed = !completed
                if (completed) clearPasswords()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                saveFailed = true
            } finally {
                material.fill('\u0000')
                saving = false
            }
        }
    }

    Column(
        modifier = modifier.fillMaxSize().systemBarsPadding().imePadding()
            .verticalScroll(key(step) { rememberScrollState() })
            .padding(horizontal = AutPlayTokens.dimensions.screenPadding, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.widthIn(max = 480.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) form@{
            AccountEntryHeading(
                title = when {
                    choosingConnection -> R.string.onboarding_welcome_title
                    startWithSignIn -> R.string.onboarding_sign_in_title
                    usesServer -> R.string.onboarding_sona_title
                    else -> R.string.onboarding_local_title
                },
                onBack = if (canChooseConnection && !choosingConnection) {
                    { changeStep(OnboardingStep.ChooseConnection) }
                } else null,
                enabled = !saving,
            )
            if (choosingConnection) {
                AccountEntryOption(R.string.onboarding_connect_sona, R.drawable.ic_autplay_server,
                    { changeStep(OnboardingStep.SignIn) }, R.string.account_start_server_detail, primary = true)
                if (canRegister) AccountEntryOption(R.string.account_register_direct, R.drawable.ic_account_qr,
                    { changeStep(OnboardingStep.Register) }, R.string.account_registration_detail)
                AccountEntryOption(R.string.onboarding_listen_offline, R.drawable.ic_autplay_phone_audio,
                    { changeStep(OnboardingStep.Local) }, R.string.account_start_local_detail)
                if (onConnectPhone != null || onRecoverAccount != null) {
                    Text(stringResource(R.string.account_start_existing), style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(top = 12.dp))
                }
                if (onConnectPhone != null) AccountEntryOption(
                    R.string.account_start_second_phone, R.drawable.ic_autplay_devices,
                    { leaveForm(); onConnectPhone() }, R.string.account_start_second_detail,
                )
                if (onRecoverAccount != null) AccountEntryOption(
                    R.string.account_start_recover, R.drawable.ic_autplay_lock, ::recover,
                )
                return@form
            }
            if (usesServer) {
                if (canRegister) AccountEntryModes(signingIn, enabled = !saving) { login ->
                    changeStep(if (login) OnboardingStep.SignIn else OnboardingStep.Register)
                }
                if (savedPublicId != null) {
                    Text(stringResource(R.string.onboarding_saved_profile, savedPublicId), style = MaterialTheme.typography.bodyMedium)
                } else if (signedOutId != null) {
                    Text(stringResource(R.string.account_start_saved, signedOutId), style = MaterialTheme.typography.titleMedium)
                }
                Text(stringResource(R.string.account_server_address_help), style = MaterialTheme.typography.bodyMedium)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = server,
                        onValueChange = { changeServer(it.take(2048)) },
                        label = { Text(stringResource(R.string.profile_server_origin)) }, enabled = !saving,
                        singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                        shape = RoundedCornerShape(16.dp), modifier = Modifier.weight(1f),
                    )
                    FilledTonalIconButton(
                        onClick = {
                            keyboard?.hide()
                            qrScanner.launch(EnrollmentQrScannerActivity.intent(context, QrScanPurpose.Server))
                        },
                        enabled = !saving, shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.padding(top = 6.dp).size(54.dp),
                    ) {
                        Icon(painterResource(R.drawable.ic_account_qr), stringResource(R.string.profile_scan_server_qr),
                            Modifier.size(26.dp))
                    }
                }
                serverQrError?.let { error ->
                    Text(stringResource(error), color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    if (server.isNotBlank()) TextButton(
                        onClick = { serverQrError = null }, enabled = !saving,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) { Text(stringResource(R.string.account_start_keep_address)) }
                }
                if (owner == null) Text(stringResource(if (signingIn) R.string.account_login_help else R.string.account_register_help),
                    style = MaterialTheme.typography.bodyMedium)
            } else Text(stringResource(R.string.account_start_local_id), style = MaterialTheme.typography.bodyMedium)
            if (owner == null) OutlinedTextField(
                value = publicIdInput,
                onValueChange = { publicIdInput = it.take(64); saveFailed = false },
                label = { Text(stringResource(R.string.portable_account_login)) },
                shape = RoundedCornerShape(16.dp),
                supportingText = if (invalidId) {
                    { Text(stringResource(R.string.account_start_id_rules)) }
                } else null,
                isError = invalidId,
                enabled = !saving, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Next),
                keyboardActions = KeyboardActions(onNext = { focus.moveFocus(FocusDirection.Down) }),
                modifier = Modifier.fillMaxWidth().onFocusChanged { editingId = it.isFocused },
            )
            if (creating || signingIn) key(step, owner) {
                AccountPasswordField(
                    value = password,
                    onValueChange = { password = it; saveFailed = false },
                    label = R.string.portable_account_password,
                    supportingText = if (!signingIn && password.isNotEmpty() && !passwordValid) {
                        { Text(stringResource(R.string.portable_account_password_rules)) }
                    } else null,
                    isError = !signingIn && password.isNotEmpty() && !passwordValid,
                    enabled = !saving,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password,
                        imeAction = if (signingIn) ImeAction.Done else ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { focus.moveFocus(FocusDirection.Down) }, onDone = { submit() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (!signingIn) AccountPasswordField(
                    value = passwordConfirmation,
                    onValueChange = { passwordConfirmation = it; saveFailed = false },
                    label = R.string.portable_account_password_repeat,
                    supportingText = if (passwordConfirmation.isNotEmpty() && !passwordsMatch) {
                        { Text(stringResource(R.string.onboarding_password_mismatch)) }
                    } else null,
                    isError = passwordConfirmation.isNotEmpty() && !passwordsMatch,
                    enabled = !saving,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { keyboard?.hide(); focus.clearFocus() }),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (saving) {
                if (rememberInterfaceAnimationsEnabled()) LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(stringResource(R.string.onboarding_saving), style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
            if (saveFailed) {
                val message = if (!usesServer) R.string.onboarding_save_failed else when (serverSignInError()) {
                    "ACCOUNT_CHALLENGE_EXPIRED", "ACCOUNT_RECEIPT_EXPIRED" ->
                        if (continuing) R.string.onboarding_saved_expired else R.string.portable_account_expired
                    "ACCOUNT_LIMIT_REACHED" -> if (continuing) R.string.onboarding_saved_limit else R.string.onboarding_account_limit
                    "PUBLIC_ID_UNAVAILABLE" -> if (continuing) R.string.onboarding_saved_conflict else R.string.onboarding_id_taken
                    "ACCOUNT_IDENTITY_CONFLICT", "ACCOUNT_ALREADY_EXISTS" ->
                        if (continuing) R.string.onboarding_saved_conflict else R.string.account_sign_in_mismatch
                    "ACCOUNT_SAVED_PASSWORD_INVALID", "ACCOUNT_AUTHENTICATION_FAILED" ->
                        if (continuing) R.string.account_offline_password_invalid else R.string.account_sign_in_check_credentials
                    "ACCOUNT_DEVICE_LIMIT_REACHED" -> R.string.self_pairing_limit
                    "FIRST_BIND_CEREMONY_BUSY", "ACCOUNT_CONNECTION_OUTCOME_PENDING" -> R.string.self_pairing_busy
                    "ACCOUNT_SERVER_IDENTITY_CHANGED" -> R.string.admission_identity_changed
                    "REGISTRATION_CLOSED" -> R.string.onboarding_registration_closed
                    "ACCOUNT_SERVER_UNAVAILABLE", "SERVER_UNAVAILABLE" -> R.string.settings_account_check_network
                    else -> R.string.portable_account_operation_failed
                }
                val diagnostic = serverConnectionIssue().takeIf { usesServer && message == R.string.portable_account_operation_failed }
                if (diagnostic == null) Text(stringResource(message), color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                else app.autplay.ui.profilepairing.PairingConnectionDiagnostic(diagnostic)
                if (message == R.string.self_pairing_limit) Text(stringResource(R.string.account_start_quota_help))
            }
            Button(onClick = { submit() }, enabled = !saving && ready, modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp)) {
                Text(stringResource(when {
                    continuing -> R.string.onboarding_continue_connection
                    startWithSignIn -> R.string.account_start_sign_in_sona
                    signingIn -> R.string.onboarding_login_submit
                    usesServer -> R.string.onboarding_create_on_server
                    else -> R.string.onboarding_continue_local
                }))
            }
            if (signingIn && onRecoverAccount != null) {
                TextButton(onClick = { recover() }, enabled = !saving, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.account_start_forgot))
                }
            }
            if (continuing) {
                OutlinedButton(onClick = { submit(offline = true) }, enabled = !saving && offlineReady,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.account_sign_in_offline))
                }
            } else if (signingIn) {
                if (onOfflineSignIn != null) {
                    OutlinedButton(
                        onClick = { leaveForm(); onOfflineSignIn() },
                        enabled = !saving, modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.account_sign_in_offline)) }
                }
                if (startWithSignIn && onConnectPhone != null) {
                    TextButton(onClick = { leaveForm(); onConnectPhone() }, enabled = !saving,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        QrActionLabel(R.string.account_start_second_phone)
                    }
                }
                if (!saving) signInFooter()
            }
        }
    }
}

internal fun signInServerOriginFromQr(payload: String?, allowUnsafeHttp: Boolean = false): String? =
    payload?.trim()?.takeIf { it.length in 2..2048 }?.let {
        runCatching { OriginNormalizer.normalize(it, allowUnsafeHttp) }.getOrNull()
    }
