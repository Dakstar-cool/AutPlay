package app.autplay.ui.profilepairing

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import app.autplay.R
import app.autplay.application.accountrecovery.AccountDeletionSourceState
import app.autplay.application.accountrecovery.AccountRecoveryRecipientState
import app.autplay.application.profilepairing.AdmissionState
import app.autplay.application.profilepairing.DeviceSummary
import app.autplay.application.profilepairing.PairingFailure
import app.autplay.application.profilepairing.PairingState
import app.autplay.application.publicaccess.PublicAccountRegistrationState
import app.autplay.application.publicaccess.AccountInvitation
import app.autplay.application.publicaccess.OwnerProvisioningUiState
import app.autplay.application.selfpairing.SelfPairingRecipientState
import app.autplay.application.selfpairing.SelfPairingSourceState
import app.autplay.application.sync.SyncStatus
import app.autplay.ui.AccountPasswordField
import app.autplay.ui.AutPlayDialog
import app.autplay.ui.AutPlayIcon
import app.autplay.ui.AutPlayTokens
import app.autplay.ui.SecureAccountWindow
import app.autplay.ui.secureAccountInput
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** Presentation-only state. Commands are delegated to the application layer through [ProfilePairingActions]. */
internal data class ProfilePairingUiState(
    val pairing: PairingState,
    val serverLabel: String? = null,
    val accountLabel: String? = null,
    val deviceLabel: String? = null,
    val pendingSyncCount: Int = 0,
    val syncAttentionCount: Int = 0,
    val devices: List<DeviceSummary> = emptyList(),
    /** Runtime-owned trust gate; no enrollment bearer entry is rendered before trust confirmation. */
    val trustConfirmed: Boolean = false,
    val localDataChoiceRequired: Boolean = false,
    /** A bounded, personal-data-free review projection supplied by the application layer. */
    val localDataReview: LocalDataReviewUiState? = null,
    /** Authenticated runtime projection; UI must not infer administrative authority itself. */
    val invitationManagement: InvitationManagementUiState? = null,
    /** Application-owned in-flight action; prevents duplicate destructive commands. */
    val pendingRemoteAction: ProfileRemoteAction? = null,
    /** S1B approval state is independent from local library/playback state. */
    val admission: AdmissionUiState? = null,
    /** Volatile PA2 first-account ceremony; invitation bytes are never saveable or persisted here. */
    val publicAccountRegistration: PublicAccountRegistrationState? = null,
    /** Server-authorized OWNER projection; absent/unauthorized users see no management controls. */
    val ownerProvisioning: OwnerProvisioningUiState? = null,
    /** Exact S1B checkpoint availability; PA2 USER first-bind creates no trusted-key recovery path. */
    val canReenrollTrustedDevice: Boolean = false,
    val selfPairing: SelfPairingUiState? = null,
    val portableAccount: PortableAccountUiState? = null,
    val accountRecovery: AccountRecoveryUiState? = null,
    val accountDeletion: AccountDeletionUiState? = null,
    val connectionIssue: app.autplay.application.profilepairing.PairingConnectionIssue? = null,
    val unreachableServerOrigin: String? = null,
    /** Display only. Neither a saved address nor a sync failure authorizes deferred logout. */
    val boundServerOrigin: String? = null,
    val syncStatus: SyncStatus? = null,
)

internal data class PublicAccountTrustPresentation(
    val serverLabel: String,
    val fingerprint: String,
    val apiOrigin: String,
    val streamOrigin: String,
    val accountDisplayName: String,
    val accountRole: String,
    val expiresAt: String,
)

internal fun publicAccountTrustPresentation(
    state: PublicAccountRegistrationState.AwaitingTrust,
): PublicAccountTrustPresentation = PublicAccountTrustPresentation(
    serverLabel = state.serverLabel,
    fingerprint = state.fingerprint,
    apiOrigin = state.invitation.apiOrigin,
    streamOrigin = state.invitation.streamOrigin,
    accountDisplayName = state.invitation.accountDisplayName,
    accountRole = "USER",
    expiresAt = state.invitation.expiresAt.toString(),
)

internal fun publicRegistrationBlocksOrdinaryFirstBind(
    state: PublicAccountRegistrationState?,
): Boolean = when (state) {
    null, PublicAccountRegistrationState.Idle, PublicAccountRegistrationState.Connected -> false
    is PublicAccountRegistrationState.Blocked -> state.firstBindReserved
    else -> true
}

/** A safe local-intent row: it deliberately contains neither payloads nor server credentials. */
internal data class PendingLocalDataUiSummary(
    val localChangeId: String,
    val eventType: String,
    val occurredAtMs: Long,
)

/** Review work is application-owned; Compose only renders its supplied bounded projection. */
internal data class LocalDataReviewUiState(
    val items: List<PendingLocalDataUiSummary>,
    val applying: Boolean = false,
) {
    init {
        require(items.size <= MAX_ITEMS)
        require(items.map { it.localChangeId }.distinct().size == items.size)
    }

    companion object { const val MAX_ITEMS = 100 }
}

/** Volatile invitation-management projection. [createdSecret] must never be persisted or saveable. */
internal data class InvitationManagementUiState(
    val canCreate: Boolean,
    val minExpiryMinutes: Int,
    val maxExpiryMinutes: Int,
    val creating: Boolean = false,
    val createdSecret: String? = null,
    val cancelling: Boolean = false,
) {
    init {
        require(minExpiryMinutes in 1..maxExpiryMinutes)
        require(maxExpiryMinutes <= MAX_EXPIRY_MINUTES)
    }

    companion object { const val MAX_EXPIRY_MINUTES = 60 * 24 * 30 }
}

internal enum class ExistingLocalDataChoice { KEEP_ON_PHONE, REVIEW_AND_CONNECT, CANCEL }
internal enum class ProfileRemoteAction(
    @StringRes val title: Int,
    @StringRes val summary: Int,
    @DrawableRes val icon: Int,
    @StringRes val confirmTitle: Int,
    @StringRes val confirmBody: Int,
    @StringRes val confirmButton: Int,
) {
    LOGOUT_CURRENT(
        R.string.account_sign_out, R.string.account_sign_out_server, R.drawable.ic_access_exit,
        R.string.profile_confirm_logout_title, R.string.profile_confirm_logout_body, R.string.device_access_confirm_logout,
    ),
    LOGOUT_ALL(
        R.string.profile_logout_all, R.string.device_access_logout_all, R.drawable.ic_autplay_devices,
        R.string.profile_confirm_logout_all_title, R.string.profile_confirm_logout_all_body, R.string.device_access_confirm_logout_all,
    ),
    REVOKE_CURRENT_DEVICE(
        R.string.profile_revoke_device, R.string.device_access_revoke, R.drawable.ic_access_revoke,
        R.string.profile_confirm_revoke_title, R.string.profile_confirm_revoke_body, R.string.device_access_confirm_unlink,
    ),
}

/** UI callbacks only; they may start application-owned work but Compose never performs I/O itself. */
internal data class ProfilePairingActions(
    val portableAccount: PortableAccountActions = PortableAccountActions(),
    val startDiscovery: (String) -> Unit = {},
    val scanServerQr: () -> Unit = {},
    val confirmTrust: () -> Unit = {},
    val cancelPairing: () -> Unit = {},
    val exchangeInvitation: (String) -> Unit = {},
    val scanEnrollmentInvitation: () -> Unit = {},
    val chooseLocalData: (ExistingLocalDataChoice) -> Unit = {},
    val reviewLocalData: () -> Unit = {},
    val cancelLocalDataReview: () -> Unit = {},
    val applyLocalDataSelection: (List<String>) -> Unit = {},
    val createInvitation: (Int) -> Unit = {},
    val cancelCreatedInvitation: () -> Unit = {},
    val dismissCreatedInvitation: () -> Unit = {},
    val retry: () -> Unit = {},
    val syncNow: () -> Unit = {},
    val openSync: () -> Unit = {},
    val performRemoteAction: (ProfileRemoteAction) -> Unit = {},
    val confirmRemoteAction: suspend (ProfileRemoteAction, String, CharArray) -> Boolean = { _, _, password -> password.fill('\u0000'); false },
    val reenrollTrustedDevice: () -> Unit = {},
    val redeemPublicAccountInvitation: (String) -> Unit = {},
    val pickPublicAccountInvitation: () -> Unit = {},
    val scanPublicAccountInvitation: () -> Unit = {},
    val confirmPublicAccountTrust: () -> Unit = {},
    val confirmPublicAccountRegistration: () -> Unit = {},
    val cancelPublicAccountRegistration: () -> Unit = {},
    val refreshOwnerProvisioning: () -> Unit = {},
    val createOwnerAccountInvitation: (String, Int) -> Unit = { _, _ -> },
    val cancelOwnerAccountInvitation: (String) -> Unit = {},
    val disableProvisionedAccount: (String) -> Unit = {},
    val dismissOwnerAccountInvitation: () -> Unit = {},
    val shareOwnerAccountInvitation: (AccountInvitation) -> Unit = {},
    val admission: AdmissionActions = AdmissionActions(),
    val selfPairing: SelfPairingActions = SelfPairingActions(),
    val accountRecovery: AccountRecoveryActions = AccountRecoveryActions(),
    val accountDeletion: AccountDeletionActions = AccountDeletionActions(),
)

@Composable
internal fun ProfilePairingScreen(
    state: ProfilePairingUiState,
    actions: ProfilePairingActions,
    modifier: Modifier = Modifier,
    showHero: Boolean = true,
) {
    AccountPages(state, modifier) { page ->
        ProfilePairingPage(state, actions, showHero, page)
    }
}

@Composable
private fun ProfilePairingPage(
    state: ProfilePairingUiState,
    actions: ProfilePairingActions,
    showHero: Boolean,
    page: AccountPage,
) {
    val pages = requireNotNull(LocalAccountNavigationHost.current)
    val home = page == AccountPage.Home
    var origin by rememberSaveable { mutableStateOf("") }
    // An enrollment bearer is deliberately not saveable: process recreation must require a fresh entry.
    var invitation by remember { mutableStateOf("") }
    var publicInvitationDocument by remember { mutableStateOf("") }
    val publicFirstBindReserved = publicRegistrationBlocksOrdinaryFirstBind(
        state.publicAccountRegistration,
    ) || selfPairingBlocksFirstBind(state.selfPairing) || accountRecoveryBlocksFirstBind(state.accountRecovery) ||
        accountDeletionBlocksFirstBind(state.accountDeletion)

    SecureAccountWindow(requiresSecureProfileWindow(state, publicInvitationDocument.isNotEmpty()))

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(if (showHero || state.pairing is PairingState.Connected) 16.dp else 12.dp),
    ) {
        val pending = state.portableAccount?.status?.pendingEnrollment == true
        if (home || page == AccountPage.Account || page == AccountPage.Server ||
            page == AccountPage.Connect && state.trustConfirmed) {
            AccountOverview(state, actions, compact = !showHero, firstBindReserved = publicFirstBindReserved)
        }
        // Only the saved request can resolve this attempt. Ordinary discovery and its Retry
        // would either be rejected by the first-bind gate or leave the request unresolved.
        if (pending) return@Column
        if (page == AccountPage.RecoveryCode || page == AccountPage.CancellationCode) {
            val cancellation = page == AccountPage.CancellationCode
            val recovery = if (cancellation) actions.accountDeletion.cancellation else actions.accountRecovery
            app.autplay.ui.PreferenceSurface {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(if (cancellation) R.string.deletion_cancel_description else R.string.recovery_description))
                    ManualRecoveryEntry(recovery, pages::back)
                }
            }
            return@Column
        }
        if (home) state.selfPairing?.let { phones ->
            if (!showHero && phones.canScan != phones.canAddPhone &&
                phones.source == SelfPairingSourceState.Idle && phones.recipient == SelfPairingRecipientState.Idle
            ) {
                PhoneQrAction(
                    scan = phones.canScan,
                    onClick = if (phones.canScan) actions.selfPairing.scan else actions.selfPairing.start,
                )
            } else SelfPairingCard(phones, actions.selfPairing)
        }
        val deviceInvitation = state.invitationManagement?.takeIf { it.canCreate }
        val connected = state.pairing is PairingState.Connected
        // Rechecking a saved binding is already visible in the overview and cannot be cancelled like a new invitation.
        val rechecking = (state.pairing as? PairingState.ExchangingInvitation)?.recheckingBinding == true
        val pairingPage = page == AccountPage.Connect || page == AccountPage.Methods ||
            page == AccountPage.Devices || page == AccountPage.Device || page == AccountPage.Access
        if ((home || pairingPage) && !publicFirstBindReserved && !rechecking) AccountSection(
            page = if (connected) AccountPage.Devices else AccountPage.Connect,
            title = stringResource(when {
                connected -> R.string.profile_connected_devices
                showHero -> R.string.profile_connect_optional
                state.pairing == PairingState.NotConnected || state.pairing == PairingState.Cancelled ->
                    R.string.onboarding_connect_sona
                else -> R.string.server_connection_section
            }),
            icon = if (connected) AutPlayIcon.Devices else AutPlayIcon.Server,
            summary = when (state.pairing) {
                PairingState.NotConnected, PairingState.Cancelled -> stringResource(R.string.profile_connect_optional_summary)
                else -> null
            },
            inline = showHero || when (state.pairing) {
                PairingState.NotConnected, PairingState.Cancelled -> false
                is PairingState.Connected -> false
                else -> true
            } || when (state.admission?.admission) {
                null, AdmissionState.RequestReady, AdmissionState.Connected, AdmissionState.Cancelled -> false
                else -> true
            },
        ) {
            when (val pairing = state.pairing) {
                PairingState.NotConnected, PairingState.Cancelled -> {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        OutlinedButton(
                            onClick = actions.scanServerQr,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                        ) { QrActionLabel(R.string.profile_scan_server_qr) }
                        OutlinedTextField(
                            value = origin,
                            onValueChange = { origin = it.take(2048) },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text(stringResource(R.string.profile_server_origin)) },
                            supportingText = { Text(stringResource(R.string.profile_server_origin_hint)) },
                            singleLine = true,
                        )
                        Button(
                            enabled = origin.isNotBlank(),
                            onClick = { actions.startDiscovery(origin.trim()) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 52.dp)
                                .semantics { role = Role.Button },
                        ) { Text(stringResource(R.string.profile_check_server)) }
                        if (showHero) Text(
                            stringResource(R.string.profile_local_body),
                            style = MaterialTheme.typography.bodySmall,
                            color = AutPlayTokens.colors.mutedText,
                        )
                    }
                }
                is PairingState.CheckingDiscovery -> PairingProgress(R.string.profile_connection_checking, actions.cancelPairing)
                is PairingState.AwaitingTrust -> {
                    if (!state.trustConfirmed || state.portableAccount == null || page == AccountPage.Methods) {
                        Text(if (state.trustConfirmed) pairing.snapshot.apiOrigin else stringResource(R.string.profile_connection_trust),
                            style = MaterialTheme.typography.titleMedium)
                    }
                    if (!state.trustConfirmed) Text(stringResource(R.string.profile_trust_explanation))
                    state.serverLabel?.let { Text(stringResource(R.string.profile_server_named, it)) }
                    if (!state.trustConfirmed) TrustEvidence(pairing.snapshot)
                    if (!state.trustConfirmed) Button(onClick = actions.confirmTrust) { Text(stringResource(R.string.profile_trust_server)) }
                    OutlinedButton(onClick = { invitation = ""; actions.cancelPairing() }) { Text(stringResource(R.string.profile_cancel)) }
                }
                is PairingState.AwaitingConfirmation -> {
                    Text(
                        stringResource(R.string.profile_connection_confirm),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    state.serverLabel?.let { Text(stringResource(R.string.profile_server_named, it)) }
                    TrustEvidence(pairing.snapshot)
                    state.accountLabel?.let { Text(stringResource(R.string.profile_account_named, it)) }
                    if (state.devices.none { it.current }) state.deviceLabel?.let { Text(stringResource(R.string.profile_device_named, it)) }
                    Text(stringResource(R.string.profile_confirm_before_exchange))
                    OutlinedButton(onClick = actions.cancelPairing) {
                        Text(stringResource(R.string.profile_cancel))
                    }
                }
                is PairingState.ExchangingInvitation -> PairingProgress(R.string.profile_connection_exchanging, actions.cancelPairing)
                is PairingState.Connected -> ConnectedProfile(state, actions, compact = !showHero)
                is PairingState.Blocked -> {
                    val diagnostic = state.connectionIssue
                    if (diagnostic == null) Text(stringResource(pairing.code.failureStringRes()))
                    else PairingConnectionDiagnostic(diagnostic)
                    Text(stringResource(R.string.profile_local_data_preserved))
                    Button(onClick = actions.retry) { Text(stringResource(R.string.profile_retry)) }
                    val origin = state.unreachableServerOrigin
                    val account = state.portableAccount?.takeIf { it.bound }
                    val login = account?.status?.publicId
                    if (pairing.code == PairingFailure.SERVER_UNAVAILABLE && origin != null && account != null && login != null) {
                        key(origin, login) {
                            ServerChangeControl(
                                currentOrigin = origin, login = login,
                                busy = state.accessBusy,
                                error = account.status.error, actions = actions.portableAccount, unreachable = true,
                            )
                        }
                    } else OutlinedButton(onClick = actions.cancelPairing) { Text(stringResource(R.string.profile_cancel)) }
                }
            }
            val trusted = state.pairing is PairingState.AwaitingTrust && state.trustConfirmed
            val hasPasswordOption = trusted && state.portableAccount != null
            val inAdmission = state.admission.blocksPasswordEntry()
            val alternatives = page == AccountPage.Methods
            if (hasPasswordOption && !inAdmission && !alternatives) {
                val title = stringResource(R.string.account_show_alternatives)
                OutlinedButton(onClick = { pages.open(AccountPage.Methods, title) },
                    enabled = !state.accessBusy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(title)
                }
            }
            if (state.portableAccount == null || inAdmission || trusted && alternatives) {
                state.admission?.let {
                    val panel = if (trusted && it.admission == AdmissionState.Cancelled) AdmissionUiState() else it
                    AdmissionPanel(panel, actions.admission)
                    if (hasPasswordOption && inAdmission && it.admission !is AdmissionState.Exchanging &&
                        it.admission != AdmissionState.Requesting && it.admission != AdmissionState.IdentityChanged) {
                        OutlinedButton(onClick = { invitation = ""; if (alternatives) pages.back(); actions.admission.usePassword() },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text(stringResource(R.string.account_back_to_password))
                        }
                    }
                }
            }

            if (trusted && !inAdmission && (!hasPasswordOption || alternatives)) {
                Button(onClick = actions.scanEnrollmentInvitation, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    QrActionLabel(R.string.profile_scan_invitation_qr)
                }
                OutlinedTextField(
                    value = invitation,
                    onValueChange = { invitation = it.take(4096) },
                    modifier = Modifier.fillMaxWidth().secureAccountInput(invitation.isNotEmpty()),
                    label = { Text(stringResource(R.string.profile_enrollment_invitation)) },
                    supportingText = { Text(stringResource(R.string.profile_invitation_hint)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
                Text(stringResource(R.string.profile_invitation_sensitive_warning))
                Button(enabled = invitation.isNotBlank(), onClick = {
                    actions.exchangeInvitation(invitation)
                    invitation = ""
                }) {
                    Text(stringResource(R.string.profile_connect_device))
                }
            }
        }
        if ((home || page == AccountPage.Invite) && deviceInvitation != null)
            InvitationManagement(deviceInvitation, actions, compact = !showHero)
        if (home) state.accountRecovery?.let { AccountRecoveryCard(it, actions.accountRecovery) }
        if (home || page == AccountPage.Join) state.publicAccountRegistration?.takeIf { state.pairing is PairingState.NotConnected &&
            state.portableAccount?.status?.publicId == null &&
            !selfPairingBlocksFirstBind(state.selfPairing) && !accountRecoveryBlocksFirstBind(state.accountRecovery) &&
            !accountDeletionBlocksFirstBind(state.accountDeletion) }?.let { registration ->
            PublicAccountRegistrationPanel(
                state = registration,
                compact = !showHero,
                invitationDocument = publicInvitationDocument,
                onInvitationDocumentChanged = { publicInvitationDocument = it.take(16_384) },
                onImport = {
                    actions.redeemPublicAccountInvitation(publicInvitationDocument)
                    publicInvitationDocument = ""
                },
                onPickDocument = actions.pickPublicAccountInvitation,
                onScanQr = actions.scanPublicAccountInvitation,
                onConfirmTrust = actions.confirmPublicAccountTrust,
                onConfirmRegistration = actions.confirmPublicAccountRegistration,
                onCancel = {
                    publicInvitationDocument = ""
                    actions.cancelPublicAccountRegistration()
                },
            )
        }
        if (home || page == AccountPage.Owner) state.ownerProvisioning?.takeIf { it.available }?.let { owner ->
            OwnerProvisioningPanel(owner, actions, compact = !showHero)
        }
        if (home) state.accountDeletion?.let { AccountDeletionCard(it, actions.accountDeletion) }
    }

    if (state.pairing is PairingState.AwaitingConfirmation && state.localDataChoiceRequired && state.localDataReview == null) {
        ExistingLocalDataChoiceDialog(
            onChoice = actions.chooseLocalData,
            onReview = actions.reviewLocalData,
        )
    }

    state.localDataReview?.let { review ->
        LocalDataReviewDialog(
            review = review,
            onCancel = actions.cancelLocalDataReview,
            onApply = actions.applyLocalDataSelection,
        )
    }
}

internal fun requiresSecureProfileWindow(
    state: ProfilePairingUiState,
    hasTypedPublicInvitation: Boolean = false,
): Boolean {
    val source = state.selfPairing?.source as? SelfPairingSourceState.Ready
    fun pendingCommit(recovery: AccountRecoveryUiState?) =
        (recovery?.recipient as? AccountRecoveryRecipientState.Blocked)?.commitPending == true

    // A completed or unavailable pairing is just a status. Input fields and dialogs protect themselves.
    return source?.qrPayload != null || source?.status?.state == "CLAIMED" ||
        state.selfPairing?.recipient is SelfPairingRecipientState.WaitingForApproval ||
        (state.selfPairing?.recipient as? SelfPairingRecipientState.Blocked)?.pending == true ||
        state.admission?.admission is AdmissionState.AwaitingComparison ||
        state.ownerProvisioning?.let { it.available && it.shownInvitation != null } == true ||
        (state.accountDeletion?.source as? AccountDeletionSourceState.Blocked)?.pending == true ||
        pendingCommit(state.accountRecovery) || pendingCommit(state.accountDeletion?.cancellation) ||
        hasTypedPublicInvitation || state.publicAccountRegistration is PublicAccountRegistrationState.Importing
}

@Composable
private fun PublicAccountRegistrationPanel(
    compact: Boolean,
    state: PublicAccountRegistrationState,
    invitationDocument: String,
    onInvitationDocumentChanged: (String) -> Unit,
    onImport: () -> Unit,
    onPickDocument: () -> Unit,
    onScanQr: () -> Unit,
    onConfirmTrust: () -> Unit,
    onConfirmRegistration: () -> Unit,
    onCancel: () -> Unit,
) {
    AccountSection(
        page = AccountPage.Join,
        title = stringResource(R.string.profile_join_server),
        icon = AutPlayIcon.Invitation,
        summary = if (state == PublicAccountRegistrationState.Idle) stringResource(R.string.profile_invite_methods) else null,
        inline = !compact || state != PublicAccountRegistrationState.Idle,
    ) {
        when (state) {
            PublicAccountRegistrationState.Idle,
            is PublicAccountRegistrationState.Blocked,
            -> {
                if (state is PublicAccountRegistrationState.Blocked) {
                    Text(stringResource(R.string.profile_registration_failed), color = MaterialTheme.colorScheme.error)
                    if (app.autplay.ui.LocalDeveloperMode.current) Text(state.code)
                }
                val buttonSize = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                OutlinedButton(onClick = onScanQr, modifier = buttonSize) { QrActionLabel(R.string.profile_account_scan_qr) }
                OutlinedButton(onClick = onPickDocument, modifier = buttonSize) { Text(stringResource(R.string.profile_account_open_file)) }
                app.autplay.ui.settings.SettingsHint(stringResource(R.string.profile_account_invite_hint))
                OutlinedTextField(
                    value = invitationDocument,
                    onValueChange = onInvitationDocumentChanged,
                    modifier = Modifier.fillMaxWidth().secureAccountInput(invitationDocument.isNotEmpty()),
                    label = { Text(stringResource(R.string.profile_account_invite_document)) },
                    supportingText = { Text(stringResource(R.string.profile_account_invite_manual_hint)) },
                    visualTransformation = PasswordVisualTransformation(),
                )
                Button(
                    enabled = invitationDocument.isNotBlank(),
                    onClick = onImport,
                    modifier = buttonSize,
                ) {
                    Text(stringResource(R.string.profile_account_check_invite))
                }
            }
            PublicAccountRegistrationState.Importing,
            is PublicAccountRegistrationState.CheckingDiscovery,
            -> PairingProgress(R.string.profile_connection_checking, onCancel)
            is PublicAccountRegistrationState.AwaitingTrust -> {
                val trust = publicAccountTrustPresentation(state)
                Text(stringResource(R.string.profile_account_verify_server))
                Text(stringResource(R.string.profile_server_named, trust.serverLabel))
                Text(stringResource(R.string.profile_trust_fingerprint, trust.fingerprint))
                Text(stringResource(R.string.profile_trust_api_origin, trust.apiOrigin))
                Text(stringResource(R.string.profile_trust_stream_origin, trust.streamOrigin))
                Text(stringResource(R.string.profile_account_named, trust.accountDisplayName))
                Text(stringResource(R.string.profile_account_role_user))
                Text(stringResource(R.string.profile_account_invite_expires, trust.expiresAt))
                Button(onClick = onConfirmTrust) { Text(stringResource(R.string.profile_trust_server)) }
                OutlinedButton(onClick = onCancel) { Text(stringResource(R.string.profile_cancel)) }
            }
            is PublicAccountRegistrationState.AwaitingConfirmation -> {
                Text(stringResource(R.string.profile_account_create_confirm, state.invitation.accountDisplayName))
                Text(stringResource(R.string.profile_first_device_note))
                Button(onClick = onConfirmRegistration) { Text(stringResource(R.string.profile_account_create_connect)) }
                OutlinedButton(onClick = onCancel) { Text(stringResource(R.string.profile_cancel)) }
            }
            PublicAccountRegistrationState.Redeeming -> {
                Text(stringResource(R.string.profile_connection_exchanging), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.profile_connecting_note))
            }
            PublicAccountRegistrationState.Connected -> Text(stringResource(R.string.recovery_account_created))
        }
    }
}

@Composable
private fun OwnerProvisioningPanel(
    state: OwnerProvisioningUiState,
    actions: ProfilePairingActions,
    compact: Boolean,
) {
    var displayName by rememberSaveable { mutableStateOf("") }
    AccountSection(
        page = AccountPage.Owner,
        title = stringResource(R.string.profile_owner_invite_friends),
        icon = AutPlayIcon.Invitation,
        inline = !compact || state.busy || state.shownInvitation != null || state.errorCode != null,
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            app.autplay.ui.settings.SettingsHint(stringResource(R.string.profile_invite_friend_note))
            state.errorCode?.let {
                Text(stringResource(R.string.action_failed_friendly), color = MaterialTheme.colorScheme.error)
                if (app.autplay.ui.LocalDeveloperMode.current) Text(it)
            }
            OutlinedTextField(
                value = displayName,
                onValueChange = { displayName = it.take(120) },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.profile_owner_friend_name)) },
                singleLine = true,
            )
            androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    enabled = !state.busy && displayName.isNotBlank(),
                    onClick = {
                        actions.createOwnerAccountInvitation(displayName, 1_800)
                        displayName = ""
                    },
                ) { Text(stringResource(R.string.profile_owner_create_invite)) }
                OutlinedButton(enabled = !state.busy, onClick = actions.refreshOwnerProvisioning) {
                    Text(stringResource(R.string.profile_stats_refresh))
                }
            }
            state.invitations.forEach { invitation ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("${invitation.displayName} · ${accountStatusLabel(invitation.state)}", modifier = Modifier.weight(1f))
                    if (invitation.state == "ACTIVE") {
                        OutlinedButton(
                            enabled = !state.busy,
                            onClick = { actions.cancelOwnerAccountInvitation(invitation.invitationId) },
                        ) { Text(stringResource(R.string.profile_cancel)) }
                    }
                }
            }
            state.accounts.forEach { account ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("${account.displayName} · ${accountStatusLabel(account.status)}", modifier = Modifier.weight(1f))
                    if (account.status == "ACTIVE") {
                        OutlinedButton(
                            enabled = !state.busy,
                            onClick = { actions.disableProvisionedAccount(account.userId) },
                        ) { Text(stringResource(R.string.profile_owner_disable_account)) }
                    }
                }
            }
            state.shownInvitation?.let { invitation ->
                val document = remember(invitation.invitationId) { invitation.toDocumentJson() }
                Text(stringResource(R.string.profile_owner_invite_once))
                InvitationQrCode(document)
                androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = { actions.shareOwnerAccountInvitation(invitation) }) { Text(stringResource(R.string.profile_owner_share_invite)) }
                    OutlinedButton(onClick = actions.dismissOwnerAccountInvitation) { Text(stringResource(R.string.profile_done)) }
                }
            }
        }
    }
}

@Composable
private fun TrustEvidence(snapshot: app.autplay.application.profilepairing.PairingFlowSnapshot) {
    Text(stringResource(R.string.profile_confirmed_origin, snapshot.apiOrigin))
    Text(
        stringResource(
            R.string.profile_identity_fingerprint,
            snapshot.expectedIdentityThumbprintSha256.chunked(4).joinToString(" "),
        ),
    )
}

@Composable
private fun ExistingLocalDataChoiceDialog(
    onChoice: (ExistingLocalDataChoice) -> Unit,
    onReview: () -> Unit,
) {
    AutPlayDialog(
        onDismissRequest = { onChoice(ExistingLocalDataChoice.CANCEL) },
        title = { Text(stringResource(R.string.profile_local_data_choice_title)) },
        text = { Text(stringResource(R.string.profile_local_data_choice_body)) },
        confirmButton = {
            Button(onClick = onReview) {
                Text(stringResource(R.string.profile_review_and_connect))
            }
        },
        dismissButton = {
            Column {
                OutlinedButton(onClick = { onChoice(ExistingLocalDataChoice.KEEP_ON_PHONE) }) {
                    Text(stringResource(R.string.profile_keep_on_phone))
                }
                OutlinedButton(onClick = { onChoice(ExistingLocalDataChoice.CANCEL) }) {
                    Text(stringResource(R.string.profile_cancel))
                }
            }
        },
    )
}

@Composable
private fun LocalDataReviewDialog(
    review: LocalDataReviewUiState,
    onCancel: () -> Unit,
    onApply: (List<String>) -> Unit,
) {
    var selectedIds by remember(review.items) { mutableStateOf(emptySet<String>()) }
    var confirmationSelection by remember(review.items) { mutableStateOf<List<String>?>(null) }
    var applyRequested by remember(review.items) { mutableStateOf(false) }
    var observedRuntimeApply by remember(review.items) { mutableStateOf(false) }
    LaunchedEffect(review.applying) {
        if (review.applying) {
            observedRuntimeApply = true
        } else if (observedRuntimeApply) {
            // The application reports terminal success/failure by clearing its pending state.
            applyRequested = false
            observedRuntimeApply = false
        }
    }
    val applying = review.applying || applyRequested

    AutPlayDialog(
        onDismissRequest = { if (!applying) onCancel() },
        title = { Text(stringResource(R.string.profile_local_data_review_title)) },
        text = {
            Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.profile_local_data_review_body))
                review.items.forEach { item ->
                    val selected = item.localChangeId in selectedIds
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth().testTag("profile-local-change-${item.localChangeId}"),
                        enabled = !applying,
                        onClick = {
                            selectedIds = if (selected) selectedIds - item.localChangeId else selectedIds + item.localChangeId
                        },
                    ) {
                        val stateLabel = if (selected) R.string.profile_local_data_selected else R.string.profile_local_data_not_selected
                        val label = stringResource(when (item.eventType) {
                            "USER_TRACK_PREFERENCE_SET" -> R.string.profile_change_preference
                            "LISTENING_EVENT_RECORDED" -> R.string.nav_history
                            "PLAYLIST_CREATED", "PLAYLIST_METADATA_PATCHED", "PLAYLIST_ENTRY_UPSERTED", "PLAYLIST_ENTRY_MOVED" -> R.string.nav_playlists
                            else -> R.string.profile_change_library
                        })
                        val date = java.text.DateFormat.getDateTimeInstance().format(java.util.Date(item.occurredAtMs))
                        Text("$label · $date · ${stringResource(stateLabel)}")
                        if (app.autplay.ui.LocalDeveloperMode.current) Text(item.eventType)
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = selectedIds.isNotEmpty() && !applying,
                onClick = { confirmationSelection = selectedIds.toList() },
            ) { Text(stringResource(R.string.profile_apply_selected_changes)) }
        },
        dismissButton = {
            OutlinedButton(enabled = !applying, onClick = onCancel) { Text(stringResource(R.string.profile_cancel)) }
        },
    )

    confirmationSelection?.let { selection ->
        AutPlayDialog(
            onDismissRequest = { if (!applying) confirmationSelection = null },
            title = { Text(stringResource(R.string.profile_apply_local_data_title)) },
            text = {
                Text(
                    pluralStringResource(
                        R.plurals.profile_apply_local_data_body,
                        selection.size,
                        selection.size,
                    ),
                )
            },
            confirmButton = {
                Button(
                    enabled = !applying,
                    onClick = {
                        applyRequested = true
                        confirmationSelection = null
                        onApply(selection)
                    },
                ) { Text(stringResource(R.string.profile_apply)) }
            },
            dismissButton = {
                OutlinedButton(enabled = !applying, onClick = { confirmationSelection = null }) {
                    Text(stringResource(R.string.profile_cancel))
                }
            },
        )
    }
}

@Composable
private fun InvitationManagement(
    state: InvitationManagementUiState,
    actions: ProfilePairingActions,
    compact: Boolean,
) {
    var expiryInput by remember(state.minExpiryMinutes, state.maxExpiryMinutes) {
        mutableStateOf(state.minExpiryMinutes.toString())
    }
    val expiry = expiryInput.toIntOrNull()
    val validExpiry = expiry?.takeIf { it in state.minExpiryMinutes..state.maxExpiryMinutes }
    val busy = state.creating || state.cancelling

    AccountSection(
        page = AccountPage.Invite,
        title = stringResource(R.string.profile_invitation_management_title),
        icon = AutPlayIcon.Invitation,
        summary = stringResource(R.string.profile_device_invite_summary),
        modifier = Modifier.testTag("profile-invitation-management"),
        inline = !compact || busy || state.createdSecret != null,
    ) {
        app.autplay.ui.settings.SettingsHint(stringResource(R.string.profile_invitation_management_body))
        OutlinedTextField(
            value = expiryInput,
            onValueChange = { expiryInput = it.filter(Char::isDigit).take(6) },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.profile_invitation_expiry_minutes)) },
            supportingText = {
                Text(stringResource(R.string.profile_invitation_expiry_bounds, state.minExpiryMinutes, state.maxExpiryMinutes))
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
        Button(enabled = validExpiry != null && !busy, onClick = { actions.createInvitation(requireNotNull(validExpiry)) },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(stringResource(R.string.profile_create_invitation))
        }
    }

    state.createdSecret?.let { secret ->
        var showManualSecret by remember(secret) { mutableStateOf(false) }
        AutPlayDialog(
            secure = true,
            onDismissRequest = { if (!busy) actions.dismissCreatedInvitation() },
            title = { Text(stringResource(R.string.profile_invitation_created_title)) },
            text = {
                Column(
                    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    InvitationQrCode(secret)
                    Text(stringResource(R.string.profile_invitation_qr_scan_hint))
                    OutlinedButton(onClick = { showManualSecret = !showManualSecret }) {
                        Text(stringResource(if (showManualSecret) R.string.profile_hide_manual_invitation else R.string.profile_show_manual_invitation))
                    }
                    if (showManualSecret) {
                        val secretDescription = stringResource(R.string.profile_invitation_secret_description)
                        // The fallback is non-selectable; enrollment bearers must not enter the clipboard.
                        Text(
                            text = secret,
                            modifier = Modifier.clearAndSetSemantics {
                                contentDescription = secretDescription
                            },
                        )
                    }
                    Text(stringResource(R.string.profile_invitation_created_warning))
                }
            },
            confirmButton = {
                Button(enabled = !busy, onClick = actions.dismissCreatedInvitation) {
                    Text(stringResource(R.string.profile_done))
                }
            },
            dismissButton = {
                OutlinedButton(enabled = !busy, onClick = actions.cancelCreatedInvitation) {
                    Text(stringResource(R.string.profile_cancel_invitation))
                }
            },
        )
    }
}


@Composable
private fun PairingProgress(message: Int, onCancel: () -> Unit) {
    Text(stringResource(message), style = MaterialTheme.typography.titleMedium)
    Text(stringResource(R.string.profile_local_data_preserved))
    OutlinedButton(onClick = onCancel) { Text(stringResource(R.string.profile_cancel)) }
}

@Composable
private fun ConnectedProfile(
    state: ProfilePairingUiState,
    actions: ProfilePairingActions,
    compact: Boolean,
) {
    val publicId = state.portableAccount?.status?.publicId
    val busy = state.accessBusy
    val current = state.devices.firstOrNull { it.current }
    val phone = current?.label ?: state.deviceLabel
    val page = LocalAccountNavigationHost.current?.page
    val list = page != AccountPage.Access && page != AccountPage.Device
    key(state.pairing, publicId, state.legacySession, state.accountLabel, phone) {
        var pending by remember { mutableStateOf<ProfileRemoteAction?>(null) }
        var selected by remember(state.devices) { mutableStateOf<DeviceSummary?>(null) }
        if (list && current == null) {
            CurrentPhoneSummary(phone)
        }
        if (state.devices.isNotEmpty() && page != AccountPage.Access) {
            AccountDevices(
                devices = state.devices,
                canRevoke = publicId != null,
                busy = busy,
                onRevoke = { selected = it },
            )
        }
        if (list && state.canReenrollTrustedDevice) {
            OutlinedButton(
                enabled = !busy,
                onClick = actions.reenrollTrustedDevice,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text(stringResource(R.string.profile_reenroll_device)) }
        }
        // A server-only presentation has no account card to host the sign-out button.
        if (list && state.portableAccount == null) {
            AccountSignOutButton(enabled = !busy) { pending = ProfileRemoteAction.LOGOUT_CURRENT }
        }
        if (!state.legacySession && page != AccountPage.Device) DeviceAccessMenu(
            compact = compact, phone = phone, busy = busy, requestConfirmation = { pending = it },
        )

        val other = selected
        val action = if (other != null) ProfileRemoteAction.REVOKE_CURRENT_DEVICE else pending
        if (action != null) ProfileActionConfirmation(
            action = action,
            accountLabel = state.accountLabel,
            deviceLabel = when {
                other != null -> deviceRegistrationLabel(other)
                action == ProfileRemoteAction.LOGOUT_ALL -> null
                else -> phone
            },
            accessBusy = busy,
            error = state.portableAccount?.status?.error,
            onDismiss = { selected = null; pending = null },
            onConfirm = { login, password ->
                if (other != null) {
                    actions.portableAccount.revokeOtherDevice(other.deviceId, login, password).also { if (it) selected = null }
                } else {
                    actions.confirmRemoteAction(action, login, password).also { if (it) pending = null }
                }
            },
            otherDevice = other != null,
        )
    }
}

internal val ProfilePairingUiState.accessBusy: Boolean
    get() = pendingRemoteAction != null || portableAccount?.status?.busy == true ||
        portableAccount?.status?.refreshing == true || admission?.admission is AdmissionState.Exchanging

// Only a known account without a portable identity supports session-only logout.
private val ProfilePairingUiState.legacySession: Boolean
    get() = portableAccount != null && portableAccount.status.publicId == null

@Composable
private fun ProfileActionConfirmation(
    action: ProfileRemoteAction,
    accountLabel: String?,
    deviceLabel: String?,
    accessBusy: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onConfirm: suspend (String, CharArray) -> Boolean,
    otherDevice: Boolean,
) {
    var login by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val enabled = !busy && !accessBusy
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    AutPlayDialog(
        secure = true,
        adjustForIme = true,
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(if (otherDevice) R.string.device_disconnect else action.confirmTitle)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(if (otherDevice) R.string.device_disconnect_explanation else action.confirmBody))
                accountLabel?.let { Text(stringResource(R.string.profile_account_named, it)) }
                deviceLabel?.let { Text(if (otherDevice) it else stringResource(R.string.profile_device_named, it)) }
                if (!otherDevice) Text(stringResource(R.string.profile_local_data_preserved))
                OutlinedTextField(
                    value = login, onValueChange = { login = it.take(24); failed = false },
                    label = { Text(stringResource(R.string.portable_account_login)) },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    singleLine = true, enabled = enabled, modifier = Modifier.fillMaxWidth(),
                )
                AccountPasswordField(
                    value = password, onValueChange = { password = it; failed = false },
                    label = R.string.portable_account_password, enabled = enabled, modifier = Modifier.fillMaxWidth(),
                )
                if (failed) Text(
                    stringResource(when (error) {
                        "ACCOUNT_AUTHENTICATION_FAILED" -> R.string.device_access_credentials
                        "ACCOUNT_EXIT_UNAVAILABLE" -> R.string.device_access_check_result
                        else -> R.string.device_access_unconfirmed
                    }),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        confirmButton = {
            val focus = LocalFocusManager.current
            Button(
                enabled = enabled && login.isNotBlank() && password.isNotEmpty(),
                modifier = Modifier.heightIn(min = 48.dp),
                onClick = {
                    if (busy) return@Button
                    focus.clearFocus()
                    busy = true
                    val material = password.toCharArray()
                    password = ""
                    scope.launch {
                        try { failed = !onConfirm(login, material) } finally { material.fill('\u0000'); busy = false }
                    }
                },
            ) {
                Text(stringResource(when {
                    busy -> R.string.device_access_working
                    otherDevice -> R.string.device_access_confirm_revoke
                    else -> action.confirmButton
                }))
            }
        },
        dismissButton = {
            OutlinedButton(enabled = !busy, onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.profile_cancel))
            }
        },
    )
}

private fun PairingFailure.failureStringRes(): Int = when (this) {
    PairingFailure.SERVER_UNAVAILABLE -> R.string.account_overview_check_network
    PairingFailure.AUTH_ATTENTION_REQUIRED -> R.string.profile_auth_attention
    PairingFailure.INCOMPATIBLE_API_MAJOR, PairingFailure.CAPABILITY_ROLLBACK_DETECTED -> R.string.profile_incompatible
    PairingFailure.SERVER_IDENTITY_CHANGED -> R.string.profile_identity_changed
    PairingFailure.STALE_FLOW_GENERATION -> R.string.profile_flow_replaced
}

@Composable
private fun accountStatusLabel(value: String): String = if (app.autplay.ui.LocalDeveloperMode.current) value else stringResource(
    when (value) {
        "ACTIVE" -> R.string.profile_status_active
        "EXPIRED" -> R.string.profile_status_expired
        "CANCELLED" -> R.string.profile_status_cancelled
        "REDEEMED", "CONSUMED" -> R.string.profile_status_used
        "DISABLED" -> R.string.profile_status_disabled
        else -> R.string.profile_status_unavailable
    },
)
