package app.autplay

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.autplay.application.profilepairing.PairingState
import app.autplay.application.publicaccess.PublicAccountRegistrationState
import app.autplay.application.selfpairing.SelfPairingBindingIntent
import app.autplay.application.selfpairing.SelfPairingRecipientRuntime
import app.autplay.application.selfpairing.SelfPairingRecipientState
import app.autplay.application.selfpairing.SelfPairingSourceRuntime
import app.autplay.application.selfpairing.SelfPairingSourceState
import app.autplay.application.social.SocialResult
import app.autplay.application.social.normalizeSocialPublicId
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.NonSecretSettingsStore
import app.autplay.data.settings.VerifiedProfileLogin
import app.autplay.data.settings.profileBindingKey
import app.autplay.domain.ServerProfileId
import app.autplay.ui.profilepairing.SelfPairingActions
import app.autplay.ui.profilepairing.SelfPairingCard
import app.autplay.ui.profilepairing.SelfPairingUiState
import app.autplay.ui.profilepairing.publicRegistrationBlocksOrdinaryFirstBind
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal data class MainSelfPairingUi(val state: SelfPairingUiState, val actions: SelfPairingActions)

/** Called only after the recipient verified both the persisted session and the device key. */
internal suspend fun completePhoneOnboarding(
    store: NonSecretSettingsStore,
    intent: SelfPairingBindingIntent,
    ownPublicId: suspend (ServerProfileId) -> SocialResult<String?>,
) {
    val before = store.settings.first()
    require(before.matchesPhoneBinding(intent)) { "SELF_PAIRING_BINDING_PENDING" }
    if (hasCompletedOnboarding(before)) return
    // The approval label is a display name. Only a response authenticated by this
    // binding can establish the public ID, including for accounts without a passport.
    val id = when (val result = ownPublicId(requireNotNull(before.activeServerProfileId))) {
        is SocialResult.Success -> result.value ?: error("SELF_PAIRING_ID_REQUIRED")
        is SocialResult.Failure -> error("SELF_PAIRING_ID_PENDING")
    }
    require(normalizeSocialPublicId(id) == id) { "SELF_PAIRING_ID_PENDING" }
    store.mutate { current ->
        require(current.matchesPhoneBinding(intent) && current.deviceId == before.deviceId &&
            current.m5Binding?.sessionFamilyId == before.m5Binding?.sessionFamilyId) { "SELF_PAIRING_BINDING_PENDING" }
        require(current.portableAccountId == null || current.pendingPublicId == id) { "ACCOUNT_IDENTITY_CONFLICT" }
        current.copy(onboardingRevision = ONBOARDING_REVISION, pendingPublicId = id,
            verifiedProfileLogin = VerifiedProfileLogin(id, requireNotNull(current.profileBindingKey())))
    }
}

private fun NonSecretSettings.matchesPhoneBinding(intent: SelfPairingBindingIntent): Boolean {
    val binding = m5Binding ?: return false
    return !accountSignedOut && onboardingRegistrationOrigin == null &&
        binding.bindingCommitId == intent.bindingCommitId && binding.deviceKeyAlias == intent.keyAlias &&
        binding.serverInstanceId == intent.identity.serverInstanceId && binding.identityEpoch == intent.identity.epoch &&
        binding.identityThumbprintSha256 == intent.identity.thumbprint &&
        activeServerProfileId?.value == binding.serverInstanceId && activeUserId?.value == intent.confirmedAccountId &&
        (portableAccountId == null || portableAccountId == intent.confirmedAccountId) && deviceId != null &&
        serverBaseUrl == intent.identity.apiOrigin && streamBaseUrl == intent.identity.streamOrigin
}

@Composable
internal fun FirstRunPhone(ui: MainSelfPairingUi, usePassword: () -> Unit) {
    val recipient = ui.state.recipient
    val canLeave = recipient is SelfPairingRecipientState.AwaitingTrust ||
        recipient is SelfPairingRecipientState.Finished ||
        recipient is SelfPairingRecipientState.Blocked && !recipient.pending
    BackHandler(enabled = canLeave) { ui.actions.dismissRecipient() }
    // A previous source operation must not expose another account's QR at sign-in.
    SelfPairingCard(ui.state.copy(source = SelfPairingSourceState.Idle, canAddPhone = false), ui.actions)
    if (canLeave) {
        OutlinedButton(
            onClick = { ui.actions.dismissRecipient(); usePassword() },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text(stringResource(R.string.account_start_use_password)) }
    }
}

/** Connects the account screen to the durable, existing device-pairing ceremony. */
@Composable
internal fun rememberSelfPairingUi(
    source: SelfPairingSourceRuntime,
    recipient: SelfPairingRecipientRuntime,
    pairing: PairingState,
    registration: PublicAccountRegistrationState,
    bound: Boolean,
    onboardingComplete: Boolean,
    externallyBlocked: Boolean = false,
): MainSelfPairingUi {
    val scope = rememberCoroutineScope()
    val sourceState by source.state.collectAsState()
    val recipientState by recipient.state.collectAsState()
    LaunchedEffect(source, recipient, onboardingComplete) {
        if (onboardingComplete) {
            recipient.resume()
            source.resume()
        }
    }
    LaunchedEffect(bound, recipientState) {
        if (!bound && recipientState == SelfPairingRecipientState.Connected) recipient.dismiss()
    }
    val canAdd = (pairing as? PairingState.Connected)?.capabilities?.supportedOperations
        ?.contains("self_device_pairing") == true
    val canScan = !bound && !externallyBlocked && !publicRegistrationBlocksOrdinaryFirstBind(registration) &&
        (pairing is PairingState.NotConnected || pairing is PairingState.Cancelled)
    val scanPhone = rememberPhoneQrScanner(canScan && recipientState == SelfPairingRecipientState.Idle, recipient::inspectQr)
    return MainSelfPairingUi(
        SelfPairingUiState(sourceState, recipientState, canAddPhone = canAdd, canScan = canScan,
            unsupported = bound && pairing is PairingState.Connected && !canAdd),
        SelfPairingActions(
            start = { scope.launch { source.start() } },
            scan = scanPhone,
            trust = { scope.launch { recipient.confirmTrust() } },
            confirmAccount = { account -> scope.launch { recipient.confirmAccount(account) } },
            decide = { action, code -> scope.launch { source.decide(action, code) } },
            retrySource = { scope.launch { source.resume() } },
            retryRecipient = { scope.launch { recipient.resume() } },
            dismissSource = { scope.launch { source.dismiss() } },
            dismissRecipient = { scope.launch { recipient.dismiss() } },
            poll = {
                if (source.state.value is SelfPairingSourceState.Ready) source.poll()
                if (recipient.state.value !in listOf(SelfPairingRecipientState.Idle, SelfPairingRecipientState.Connected)) recipient.poll()
                val sourceFailure = source.state.value as? SelfPairingSourceState.Blocked
                val recipientFailure = recipient.state.value as? SelfPairingRecipientState.Blocked
                if (sourceFailure != null || recipientFailure != null) 15 else 2
            },
        ),
    )
}

/** Re-register above the startup branches. Only the fact of launching the camera is saveable. */
@Composable
internal fun rememberPhoneQrScanner(enabled: Boolean, inspect: suspend (ByteArray) -> Unit): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var awaitingCamera by rememberSaveable { mutableStateOf(false) }
    val scanner = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val accept = awaitingCamera && enabled && result.resultCode == Activity.RESULT_OK
        awaitingCamera = false
        val payload = if (accept) result.data?.getStringExtra(EnrollmentQrScannerActivity.EXTRA_PAYLOAD) else null
        result.data?.removeExtra(EnrollmentQrScannerActivity.EXTRA_PAYLOAD)
        if (accept) scope.launch {
            val bytes = payload?.takeIf { it.length in 2..4096 }?.toByteArray(Charsets.UTF_8) ?: byteArrayOf()
            try { inspect(bytes) } finally { bytes.fill(0) }
        }
    }
    return {
        if (!awaitingCamera && enabled) {
            awaitingCamera = true
            scanner.launch(EnrollmentQrScannerActivity.intent(context, QrScanPurpose.Phone))
        }
    }
}
