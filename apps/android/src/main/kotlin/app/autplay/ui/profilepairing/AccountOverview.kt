package app.autplay.ui.profilepairing

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.application.profilepairing.AdmissionState
import app.autplay.application.profilepairing.PairingConnectionFailure
import app.autplay.application.profilepairing.PairingFailure
import app.autplay.application.profilepairing.PairingState
import app.autplay.application.profilepairing.isUnavailableStatus
import app.autplay.application.publicaccess.PublicAccountRegistrationState
import app.autplay.application.sync.SyncStatus
import app.autplay.ui.AutPlayIcon
import app.autplay.ui.AutPlayPlatformIcon
import app.autplay.ui.AutPlayTokens
import app.autplay.ui.PreferenceSurface
import java.text.DateFormat
import java.util.Date

internal enum class AccountConnection(@StringRes val title: Int, val warning: Boolean = false) {
    LOCAL(R.string.account_overview_local),
    CONNECTED(R.string.profile_connection_connected),
    UNVERIFIED(R.string.account_overview_unverified),
    INCOMPLETE(R.string.account_overview_incomplete),
    OFFLINE(R.string.account_overview_offline, true),
    SIGN_IN(R.string.account_overview_sign_in, true),
    ATTENTION(R.string.profile_connection_attention, true),
}

private fun SyncStatus.requiresSignIn() =
    lastErrorCode == "SESSION_REQUIRED" || lastErrorCode == "SYNC_HTTP_401" || lastErrorCode == "SYNC_HTTP_403"

// SERVER_UNAVAILABLE is also the runtime fallback for malformed responses and failed TLS checks.
private fun ProfilePairingUiState.unavailableConnection(): AccountConnection {
    val issue = connectionIssue ?: return AccountConnection.OFFLINE
    val status = issue.status
    return when {
        status == 401 || status == 403 -> AccountConnection.SIGN_IN
        status != null && status !in 200..299 ->
            if (status.isUnavailableStatus()) AccountConnection.OFFLINE else AccountConnection.ATTENTION
        issue.failure == PairingConnectionFailure.DNS || issue.failure == PairingConnectionFailure.TIMEOUT ||
            issue.failure == PairingConnectionFailure.TRANSPORT -> AccountConnection.OFFLINE
        else -> AccountConnection.ATTENTION
    }
}

internal fun ProfilePairingUiState.accountConnection(firstBindReserved: Boolean): AccountConnection {
    if (portableAccount?.status?.pendingEnrollment == true) return AccountConnection.INCOMPLETE
    return when (val current = pairing) {
        is PairingState.Connected -> {
            // An authenticated response supersedes an older sync failure, as in the player.
            val failed = syncStatus?.takeIf {
                it.serverUnavailable && (it.lastAttemptAtMs ?: 0) > current.verifiedAtMs
            }
            when {
                failed == null -> AccountConnection.CONNECTED
                failed.requiresSignIn() -> AccountConnection.SIGN_IN
                else -> AccountConnection.OFFLINE
            }
        }
        is PairingState.Blocked -> when (current.code) {
            PairingFailure.SERVER_UNAVAILABLE -> unavailableConnection()
            PairingFailure.AUTH_ATTENTION_REQUIRED -> AccountConnection.SIGN_IN
            else -> AccountConnection.ATTENTION
        }
        PairingState.NotConnected, PairingState.Cancelled -> when (admission?.admission) {
            is AdmissionState.AwaitingComparison, is AdmissionState.Pending,
            is AdmissionState.Approved, is AdmissionState.Exchanging -> AccountConnection.INCOMPLETE
            null, AdmissionState.RequestReady, AdmissionState.Cancelled, AdmissionState.Connected -> when {
                firstBindReserved -> AccountConnection.INCOMPLETE
                publicAccountRegistration is PublicAccountRegistrationState.Blocked -> AccountConnection.ATTENTION
                portableAccount?.bound == true -> AccountConnection.UNVERIFIED
                else -> AccountConnection.LOCAL
            }
            else -> AccountConnection.ATTENTION
        }
        is PairingState.CheckingDiscovery, is PairingState.AwaitingTrust,
        is PairingState.AwaitingConfirmation, is PairingState.ExchangingInvitation -> AccountConnection.INCOMPLETE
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
    val account = state.portableAccount
    val status = account?.status
    val pending = status?.pendingEnrollment == true
    val connection = state.accountConnection(firstBindReserved)
    val connected = state.pairing as? PairingState.Connected
    val showSync = !pending && (connected != null || account?.bound == true)
    val colors = MaterialTheme.colorScheme
    PreferenceSurface(Modifier.testTag("account-overview")) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AutPlayPlatformIcon(
                    if (connection == AccountConnection.LOCAL) AutPlayIcon.Profile else AutPlayIcon.Server,
                    null, Modifier.size(24.dp), if (connection.warning) colors.error else colors.primary,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        stringResource(connection.title),
                        modifier = Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.titleMedium,
                        color = if (connection.warning) colors.error else colors.onSurface,
                    )
                    state.overviewOrigin()?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                    // Normally the account row below owns @ID. Its warning or setup prompt replaces it.
                    val login = status?.publicId ?: status?.serverPublicId
                    val setup = account?.bound == true && status?.serverPublicId != null && !status.serverCopyReady
                    val pendingPublicId = status?.pendingConnection?.publicId
                    when {
                        login != null && (pending || status?.recoveryUnsaved == true || setup) ->
                            Text("@$login", style = MaterialTheme.typography.bodyMedium)
                        pending && pendingPublicId != null ->
                            Text(stringResource(R.string.account_overview_pending_id, pendingPublicId), style = MaterialTheme.typography.bodyMedium)
                        connected != null && account == null ->
                            state.accountLabel?.let { Text(stringResource(R.string.profile_account_named, it)) }
                    }
                    if (!showSync && !pending) {
                        Text(stringResource(R.string.account_overview_sync_requires_server),
                            style = MaterialTheme.typography.bodySmall, color = AutPlayTokens.colors.mutedText)
                    }
                }
            }
            if (showSync) {
                HorizontalDivider(color = colors.onSurface.copy(alpha = .10f))
                AccountSyncRow(state, actions.openSync)
            }
            if (account != null) {
                // Keep one account header and the existing sign-out, recovery and pending-request flows.
                key(pending, connected?.snapshot?.bindingCommitId) {
                    PortableAccountCard(
                        account, actions.portableAccount, compact = compact,
                        serverAccountLabel = state.accountLabel ?: stringResource(R.string.account_overview_id_unavailable),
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

@Composable
private fun AccountSyncRow(state: ProfilePairingUiState, open: () -> Unit) {
    val sync = state.syncStatus
    val pending = sync?.pending ?: state.pendingSyncCount
    val attention = sync?.let { it.deadLetters + it.conflicts } ?: state.syncAttentionCount
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("account-overview-sync")
            .clickable(role = Role.Button, onClick = open).padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AutPlayPlatformIcon(AutPlayIcon.Sync, null, Modifier.size(24.dp), colors.primary)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(stringResource(R.string.profile_open_sync), style = MaterialTheme.typography.titleSmall)
            if (attention > 0) {
                Text(stringResource(R.string.sync_attention_count, attention),
                    style = MaterialTheme.typography.bodySmall, color = colors.error)
            }
            if (pending > 0) {
                Text(pluralStringResource(R.plurals.profile_sync_pending_count, pending, pending),
                    style = MaterialTheme.typography.bodySmall)
            }
            val showFailure = sync?.lastErrorCode != null && !(pending > 0 && sync.lastErrorCode == "PUSH_DRAIN_PENDING")
            if (showFailure || pending == 0 && attention == 0) {
                Text(syncSummary(sync), style = MaterialTheme.typography.bodySmall, color = AutPlayTokens.colors.mutedText)
            }
        }
        AutPlayPlatformIcon(AutPlayIcon.ChevronDown, null, Modifier.size(20.dp).rotate(-90f), AutPlayTokens.colors.mutedText)
    }
}

@Composable
private fun syncSummary(sync: SyncStatus?): String {
    val lastSuccess = sync?.lastSuccessAtMs
    return when {
        sync == null || sync.bootstrapState == "LOADING" || sync.bootstrapState == "NOT_BOUND" || sync.bootstrapState == "STANDALONE" ->
            stringResource(R.string.account_overview_sync_unknown)
        sync.requiresSignIn() -> stringResource(R.string.sync_failure_session)
        sync.lastErrorCode == "UPGRADE_REQUIRED" -> stringResource(R.string.sync_failure_upgrade)
        sync.lastErrorCode == "PUSH_DRAIN_PENDING" -> stringResource(R.string.sync_pending_changes)
        sync.lastErrorCode == "SNAPSHOT_RESTART_PENDING" -> stringResource(R.string.account_overview_refresh_library)
        sync.lastErrorCode != null -> stringResource(R.string.sync_last_attempt_failed)
        lastSuccess != null && lastSuccess > 0 -> {
            val locale = LocalResources.current.configuration.locales[0]
            val date = remember(locale, lastSuccess) {
                DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale).format(Date(lastSuccess))
            }
            stringResource(R.string.sync_last_success, date)
        }
        else -> stringResource(R.string.account_overview_sync_unknown)
    }
}
