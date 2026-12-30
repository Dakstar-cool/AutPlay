package app.autplay.ui

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class OnboardingStep { ChooseConnection, Local, SignIn, Register }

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
    signInFooter: @Composable () -> Unit = {},
) {
    // Keep the submitting coroutine alive when the form is replaced by the journal or saved profile.
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var server by rememberSaveable { mutableStateOf(initialServer.orEmpty()) }
    var saveFailed by rememberSaveable { mutableStateOf(pendingEnrollment || checkingConnection && serverSignInError() != null) }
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
    if (savedPublicId != null && continueServerAccount == null && !saving) {
        app.autplay.ui.profilepairing.AccountSignInScreen(publicId = savedPublicId) { id, material ->
            openSavedAccount?.invoke(id, material) == true && onComplete(UiDestination.Home, id)
        }
        return
    }
    val continuing = savedPublicId != null && continueServerAccount != null
    // A cold start may skip the pending screen entirely if replay already returned expiry.
    LaunchedEffect(savedPublicId, initialServer) {
        if (continuing && initialServer != null) server = initialServer
    }
    var step by rememberSaveable(startWithSignIn) {
        mutableStateOf(when {
            startWithSignIn || (saveFailed && existingAccount != null) -> OnboardingStep.SignIn
            existingAccount != null -> OnboardingStep.ChooseConnection
            else -> OnboardingStep.Local
        })
    }
    val choosingConnection = !continuing && !startWithSignIn && step == OnboardingStep.ChooseConnection
    val signingIn = continuing || startWithSignIn || step == OnboardingStep.SignIn
    val usesServer = signingIn || step == OnboardingStep.Register
    val canRegister = !continuing && !startWithSignIn && newServerAccount != null
    val creating = !signingIn && (step == OnboardingStep.Register || step == OnboardingStep.Local && createAccount != null)
    var invalidServerQr by rememberSaveable { mutableStateOf(false) }
    var publicIdInput by rememberSaveable { mutableStateOf(initialPublicId.orEmpty()) }
    // Passwords must not enter saved instance state.
    var password by remember(savedPublicId) { mutableStateOf("") }
    var passwordConfirmation by remember(savedPublicId) { mutableStateOf("") }
    val publicId = normalizeSocialPublicId(savedPublicId ?: publicIdInput)
    val passwordValid = !creating || PortableAccountCrypto.validPassword(password.toCharArray())
    val passwordsMatch = !creating || password == passwordConfirmation
    val ready = publicId != null && (!usesServer || server.isNotBlank()) &&
        (!signingIn || password.isNotEmpty()) && passwordValid && passwordsMatch
    val context = LocalContext.current
    val qrScanner = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val payload = result.data?.getStringExtra(EnrollmentQrScannerActivity.EXTRA_PAYLOAD)
            val origin = signInServerOriginFromQr(payload, allowUnsafeServerQr)
            invalidServerQr = origin == null
            if (origin != null) {
                onExitSignIn()
                saveFailed = false
                server = origin
            }
        }
    }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    SecureAccountWindow(creating || signingIn)

    fun changeStep(next: OnboardingStep) {
        if (saving || step == next) return
        if (usesServer) onExitSignIn()
        focus.clearFocus()
        keyboard?.hide()
        password = ""
        passwordConfirmation = ""
        invalidServerQr = false
        saveFailed = false
        step = next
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
                    val created = createAccount?.invoke(selectedId, material) ?: true
                    created && onComplete(UiDestination.Home, selectedId)
                }
                saveFailed = !completed
                if (completed) {
                    password = ""
                    passwordConfirmation = ""
                }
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
            .verticalScroll(rememberScrollState())
            .padding(horizontal = AutPlayTokens.dimensions.screenPadding, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(when {
            choosingConnection -> R.string.onboarding_welcome_title
            startWithSignIn -> R.string.onboarding_sign_in_title
            usesServer -> R.string.onboarding_connect_sona
            else -> R.string.onboarding_local_title
        }), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        if (choosingConnection) {
            Text(stringResource(R.string.onboarding_connection_choice), style = MaterialTheme.typography.bodyLarge)
            Button(onClick = { changeStep(OnboardingStep.SignIn) }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.onboarding_connect_sona))
            }
            OutlinedButton(onClick = { changeStep(OnboardingStep.Local) }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.onboarding_listen_offline))
            }
            return@Column
        }
        if (usesServer) {
            if (savedPublicId != null) {
                Text(stringResource(R.string.onboarding_saved_profile, savedPublicId), style = MaterialTheme.typography.bodyMedium)
            } else {
                Text(stringResource(if (canRegister) R.string.onboarding_server_hint else R.string.account_sign_in_hint),
                    style = MaterialTheme.typography.bodyMedium)
            }
            OutlinedButton(
                onClick = {
                    keyboard?.hide()
                    qrScanner.launch(EnrollmentQrScannerActivity.intent(context, QrScanPurpose.Server))
                },
                enabled = !saving, modifier = Modifier.fillMaxWidth(),
            ) { app.autplay.ui.profilepairing.QrActionLabel(R.string.profile_scan_server_qr) }
            OutlinedTextField(
                value = server,
                onValueChange = { server = it.take(2048); invalidServerQr = false; saveFailed = false },
                label = { Text(stringResource(R.string.profile_server_origin)) }, enabled = !saving,
                singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth(),
            )
            if (invalidServerQr) Text(stringResource(R.string.account_qr_invalid), color = MaterialTheme.colorScheme.error)
            if (canRegister) {
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    SegmentedButton(
                        selected = signingIn, onClick = { changeStep(OnboardingStep.SignIn) },
                        shape = SegmentedButtonDefaults.itemShape(0, 2), enabled = !saving,
                    ) { Text(stringResource(R.string.onboarding_sign_in_mode)) }
                    SegmentedButton(
                        selected = !signingIn, onClick = { changeStep(OnboardingStep.Register) },
                        shape = SegmentedButtonDefaults.itemShape(1, 2), enabled = !saving,
                    ) { Text(stringResource(R.string.portable_account_create)) }
                }
            }
        } else Text(stringResource(R.string.onboarding_welcome_body), style = MaterialTheme.typography.bodyLarge)
        if (!continuing) OutlinedTextField(
            value = publicIdInput,
            onValueChange = { publicIdInput = it.take(64); saveFailed = false },
            label = { Text(stringResource(R.string.ui_friends_refresh_public_id_label)) },
            supportingText = { Text(stringResource(R.string.ui_friends_refresh_public_id_rules)) },
            isError = publicIdInput.isNotBlank() && publicId == null,
            enabled = !saving, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Next),
            keyboardActions = KeyboardActions(onNext = { focus.moveFocus(FocusDirection.Down) }),
            modifier = Modifier.fillMaxWidth(),
        )
        if (creating || signingIn) {
            AccountPasswordField(
                value = password,
                onValueChange = { password = it.take(256); saveFailed = false },
                label = R.string.portable_account_password,
                supportingText = { if (!signingIn) Text(stringResource(if (password.isNotEmpty() && !passwordValid)
                    R.string.onboarding_password_invalid else R.string.portable_account_password_rules)) },
                isError = !signingIn && password.isNotEmpty() && !passwordValid,
                enabled = !saving,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password,
                    imeAction = if (signingIn) ImeAction.Done else ImeAction.Next),
                keyboardActions = KeyboardActions(onNext = { focus.moveFocus(FocusDirection.Down) }, onDone = { submit() }),
                modifier = Modifier.fillMaxWidth(),
            )
            if (!signingIn) AccountPasswordField(
                value = passwordConfirmation,
                onValueChange = { passwordConfirmation = it.take(256); saveFailed = false },
                label = R.string.portable_account_password_repeat,
                supportingText = {
                    if (passwordConfirmation.isNotEmpty() && !passwordsMatch)
                        Text(stringResource(R.string.onboarding_password_mismatch))
                },
                isError = passwordConfirmation.isNotEmpty() && !passwordsMatch,
                enabled = !saving,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { keyboard?.hide(); focus.clearFocus() }),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (!usesServer) Text(stringResource(R.string.onboarding_local_note), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (!ready && !offlineReady && !saving) {
            Text(stringResource(R.string.onboarding_required_fields), style = MaterialTheme.typography.bodySmall)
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
                "REGISTRATION_CLOSED" -> R.string.onboarding_registration_closed
                else -> R.string.portable_account_operation_failed
            }
            val diagnostic = serverConnectionIssue().takeIf { usesServer && message == R.string.portable_account_operation_failed }
            if (diagnostic == null) Text(stringResource(message), color = MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            else app.autplay.ui.profilepairing.PairingConnectionDiagnostic(diagnostic)
        }
        Button(onClick = { submit() }, enabled = !saving && ready, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(stringResource(when {
                continuing -> R.string.onboarding_continue_connection
                signingIn -> R.string.portable_account_sign_in
                usesServer -> R.string.onboarding_create_on_server
                else -> R.string.onboarding_continue_local
            }))
        }
        if (continuing) {
            OutlinedButton(onClick = { submit(offline = true) }, enabled = !saving && offlineReady,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(stringResource(R.string.account_sign_in_offline))
            }
        } else if (signingIn) {
            if (onOfflineSignIn != null) {
                OutlinedButton(
                    onClick = { onExitSignIn(); onOfflineSignIn() },
                    enabled = !saving, modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.account_sign_in_offline)) }
            }
            if (!saving) signInFooter()
        }
        if (canChooseConnection) {
            OutlinedButton(onClick = { changeStep(OnboardingStep.ChooseConnection) }, enabled = !saving, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.onboarding_change_connection))
            }
        }
    }
}

internal fun signInServerOriginFromQr(payload: String?, allowUnsafeHttp: Boolean = false): String? =
    payload?.trim()?.takeIf { it.length in 2..2048 }?.let {
        runCatching { OriginNormalizer.normalize(it, allowUnsafeHttp) }.getOrNull()
    }
