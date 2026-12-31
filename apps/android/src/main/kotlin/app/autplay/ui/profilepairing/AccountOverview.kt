package app.autplay.ui.profilepairing

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.application.profilepairing.AdmissionState
import app.autplay.application.profilepairing.PairingFailure
import app.autplay.application.profilepairing.PairingState
import app.autplay.application.publicaccess.PublicAccountRegistrationState
import app.autplay.ui.AutPlayIcon
import app.autplay.ui.AutPlayIconButton
import app.autplay.ui.AutPlayPlatformIcon
import app.autplay.ui.AutPlayTokens
import app.autplay.ui.PreferenceSurface
import app.autplay.ui.player.VerifiedServerConnection
import app.autplay.ui.player.verifiedServerConnection

internal enum class AccountConnection(@StringRes val title: Int, val warning: Boolean = false) {
    LOCAL(R.string.account_overview_local),
    CONNECTED(R.string.profile_connection_connected),
    CHECKING(R.string.profile_connection_checking),
    UNVERIFIED(R.string.account_overview_unverified),
    INCOMPLETE(R.string.account_overview_incomplete),
    OFFLINE(R.string.account_overview_offline, true),
    SIGN_IN(R.string.account_overview_sign_in, true),
    ACCESS_DENIED(R.string.account_sync_denied, true),
    TRUST_ERROR(R.string.account_sync_trust_error, true),
    ATTENTION(R.string.profile_connection_attention, true),
}

private fun ProfilePairingUiState.boundAccountConnection() = when (
    verifiedServerConnection(pairing, syncStatus, connectionIssue, portableAccount?.status?.profileFailure)
) {
    VerifiedServerConnection.CONNECTED ->
        if (syncStatus?.journalMismatch == true) AccountConnection.ATTENTION else AccountConnection.CONNECTED
    VerifiedServerConnection.CHECKING -> AccountConnection.CHECKING
    VerifiedServerConnection.OFFLINE -> AccountConnection.OFFLINE
    VerifiedServerConnection.SIGN_IN -> AccountConnection.SIGN_IN
    VerifiedServerConnection.ACCESS_DENIED -> AccountConnection.ACCESS_DENIED
    VerifiedServerConnection.TRUST_ERROR -> AccountConnection.TRUST_ERROR
    VerifiedServerConnection.ATTENTION -> AccountConnection.ATTENTION
}

internal fun ProfilePairingUiState.accountConnection(firstBindReserved: Boolean): AccountConnection {
    if (portableAccount?.status?.pendingEnrollment == true) return AccountConnection.INCOMPLETE
    return when (pairing) {
        is PairingState.Connected, is PairingState.Blocked -> boundAccountConnection()
        is PairingState.ExchangingInvitation ->
            if (pairing.recheckingBinding) boundAccountConnection() else AccountConnection.INCOMPLETE
        PairingState.NotConnected, PairingState.Cancelled -> when (admission?.admission) {
            AdmissionState.Requesting, is AdmissionState.AwaitingComparison, is AdmissionState.Pending,
            is AdmissionState.Approved, is AdmissionState.Exchanging -> AccountConnection.INCOMPLETE
            null, AdmissionState.RequestReady, AdmissionState.Cancelled, AdmissionState.Connected -> when {
                firstBindReserved -> AccountConnection.INCOMPLETE
                publicAccountRegistration is PublicAccountRegistrationState.Blocked -> AccountConnection.ATTENTION
                portableAccount?.bound == true && syncStatus?.networkAvailable == false -> AccountConnection.OFFLINE
                portableAccount?.bound == true -> AccountConnection.UNVERIFIED
                else -> AccountConnection.LOCAL
            }
            else -> AccountConnection.ATTENTION
        }
        is PairingState.CheckingDiscovery, is PairingState.AwaitingTrust,
        is PairingState.AwaitingConfirmation -> AccountConnection.INCOMPLETE
    }
}

internal fun ProfilePairingUiState.overviewOrigin(): String? {
    val status = portableAccount?.status
    if (status?.pendingEnrollment == true) return status.pendingConnection?.apiOrigin
    val saved = boundServerOrigin?.takeIf { portableAccount?.bound == true }
    return when (val current = pairing) {
        is PairingState.Connected -> current.snapshot.apiOrigin
        is PairingState.Blocked -> unreachableServerOrigin?.takeIf { current.code == PairingFailure.SERVER_UNAVAILABLE } ?: saved
        is PairingState.CheckingDiscovery -> current.snapshot.apiOrigin
        is PairingState.ExchangingInvitation -> current.snapshot.apiOrigin
        // The trust and confirmation panels already show the origin alongside its fingerprint.
        is PairingState.AwaitingTrust, is PairingState.AwaitingConfirmation -> null
        PairingState.NotConnected, PairingState.Cancelled -> saved
    }
}

@Composable
internal fun AccountOverview(
    state: ProfilePairingUiState,
    actions: ProfilePairingActions,
    compact: Boolean,
    firstBindReserved: Boolean,
) {
    val pages = LocalAccountNavigationHost.current
    val serverPage = pages?.page == AccountPage.Server
    val home = pages == null || pages.page == AccountPage.Home
    val account = state.portableAccount
    val status = account?.status
    val pending = status?.pendingEnrollment == true
    val connection = state.accountConnection(firstBindReserved)
    val connected = state.pairing as? PairingState.Connected
    val showSync = !pending && (connected != null || account?.bound == true)
    val colors = MaterialTheme.colorScheme
    PreferenceSurface(Modifier.testTag("account-overview")) {
        Column(Modifier.fillMaxWidth()) {
            if (home || serverPage) Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AutPlayPlatformIcon(
                    if (connection == AccountConnection.LOCAL) AutPlayIcon.Profile else AutPlayIcon.Server,
                    null, Modifier.size(24.dp), if (connection.warning) colors.error else colors.primary,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    val login = status?.displayPublicId
                    val pendingPublicId = status?.pendingConnection?.publicId
                    val accountTitle = when {
                        login != null -> "@$login"
                        pending && pendingPublicId != null -> stringResource(R.string.account_overview_pending_id, pendingPublicId)
                        account?.bound == true && !pending && status?.profileFailure == null ->
                            stringResource(R.string.account_profile_loading)
                        connected != null && account == null ->
                            state.accountLabel?.let { stringResource(R.string.profile_account_named, it) }
                        else -> null
                    }
                    if (accountTitle != null) Text(
                        accountTitle, style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite },
                    )
                    Text(
                        stringResource(connection.title),
                        modifier = Modifier.semantics {
                            if (accountTitle == null) heading()
                            liveRegion = LiveRegionMode.Polite
                        },
                        style = if (accountTitle == null) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
                        color = if (connection.warning) colors.error else colors.onSurface,
                    )
                    state.overviewOrigin()?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                    if (!showSync && !pending) {
                        Text(stringResource(R.string.account_overview_sync_requires_server),
                            style = MaterialTheme.typography.bodySmall, color = AutPlayTokens.colors.mutedText)
                    }
                }
                // A verified display name alone cannot authorize a server change.
                val localLogin = account?.takeIf { it.bound }?.status?.publicId
                if (home && !pending && !firstBindReserved && connected != null && localLogin != null) {
                    val title = stringResource(R.string.server_connection_section)
                    AutPlayIconButton(AutPlayIcon.Settings, R.string.account_server_actions,
                        onClick = { pages?.open(AccountPage.Server, title) },
                        modifier = Modifier.testTag("account-server-menu"), enabled = !state.accessBusy)
                }
            }
            if (serverPage && connected != null && account?.bound == true && !firstBindReserved) {
                val snapshot = connected.snapshot
                val login = account.status.publicId
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    state.serverLabel?.let { Text(stringResource(R.string.profile_server_named, it)) }
                    if (snapshot.streamOrigin != snapshot.apiOrigin)
                        Text(stringResource(R.string.server_change_stream, snapshot.streamOrigin))
                    if (login != null) key(snapshot.serverProfileId, snapshot.bindingCommitId, login) {
                        ServerChangeControl(
                            currentOrigin = snapshot.apiOrigin, login = login,
                            busy = state.accessBusy, error = status?.error, actions = actions.portableAccount,
                        )
                    }
                }
            }
            if (home && showSync) {
                HorizontalDivider(color = colors.onSurface.copy(alpha = .10f))
                AccountSyncRow(state, actions, connection)
            }
            if (!serverPage && account != null) {
                // Keep one account header and the existing sign-out, recovery and pending-request flows.
                key(pending, connected?.snapshot?.bindingCommitId) {
                    PortableAccountCard(
                        account, actions.portableAccount, compact = compact,
                        admissionInProgress = state.admission.blocksPasswordEntry(),
                        serverOrigin = (state.pairing as? PairingState.AwaitingTrust)?.snapshot?.apiOrigin,
                        showLoginInSummary = false,
                        signOutOrigin = when (val pairing = state.pairing) {
                            is PairingState.Connected -> pairing.snapshot.apiOrigin
                            is PairingState.Blocked -> state.unreachableServerOrigin
                                ?.takeIf { pairing.code == PairingFailure.SERVER_UNAVAILABLE }
                            else -> null
                        },
                        signOutPending = state.pendingRemoteAction != null ||
                            state.admission?.admission is AdmissionState.Exchanging ||
                            state.pairing is PairingState.ExchangingInvitation,
                        endSession = if (account.bound && connected != null) {
                            { login, password -> actions.confirmRemoteAction(ProfileRemoteAction.LOGOUT_CURRENT, login, password) }
                        } else null,
                    )
                }
            }
        }
    }
}
