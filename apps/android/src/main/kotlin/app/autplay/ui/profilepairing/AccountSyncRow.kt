package app.autplay.ui.profilepairing

import android.text.format.DateUtils
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.application.portableaccount.ProfileLoadFailure
import app.autplay.application.profilepairing.PairingState
import app.autplay.application.sync.SyncStatus
import app.autplay.application.sync.SyncWorkState
import app.autplay.ui.AutPlayIcon
import app.autplay.ui.AutPlayPlatformIcon
import app.autplay.ui.AutPlayTokens
import java.text.DateFormat
import java.util.Date

internal fun SyncStatus.canStartSync(connection: AccountConnection): Boolean =
    connection != AccountConnection.SIGN_IN && connection != AccountConnection.ACCESS_DENIED &&
        connection != AccountConnection.TRUST_ERROR && work != SyncWorkState.QUEUED &&
        work != SyncWorkState.RUNNING && (networkAvailable || work != SyncWorkState.RETRY)

@StringRes
internal fun SyncStatus.syncMessage(connection: AccountConnection): Int? = when {
    enqueueFailed -> R.string.account_sync_enqueue_failed
    work == SyncWorkState.RUNNING && accountWork == SyncWorkState.RUNNING -> R.string.account_sync_both
    work == SyncWorkState.RUNNING -> R.string.account_sync_running
    work == SyncWorkState.QUEUED -> if (networkAvailable) R.string.account_sync_queued else R.string.account_sync_waiting_network
    sessionRequired || connection == AccountConnection.SIGN_IN -> R.string.sync_failure_session
    accessDenied -> R.string.account_sync_permission
    trustError -> R.string.account_sync_untrusted
    journalMismatch -> R.string.account_sync_journal_mismatch
    lastErrorCode == "UPGRADE_REQUIRED" -> R.string.sync_failure_upgrade
    lastErrorCode == "SNAPSHOT_RESTART_PENDING" -> R.string.account_overview_refresh_library
    work == SyncWorkState.RETRY && !networkAvailable -> R.string.account_sync_waiting_network
    work == SyncWorkState.RETRY && serverUnavailable -> R.string.account_sync_server_retry
    work == SyncWorkState.RETRY -> R.string.account_sync_retry
    serverUnavailable -> R.string.sync_failure_network
    lastErrorCode == "SYNC_PAGE_STALLED" -> R.string.account_sync_stalled
    timedOut || lastErrorCode == "NETWORK_INTERRUPTED" -> R.string.account_sync_delay
    lastErrorCode == "PUSH_DRAIN_PENDING" -> if (pending == 0) R.string.sync_pending_changes else null
    work == SyncWorkState.FAILED || lastErrorCode != null -> R.string.sync_last_attempt_failed
    bootstrapState == "LOADING" -> R.string.account_sync_loading
    lastSuccessAtMs == null && lastAttemptAtMs == null -> R.string.sync_not_run_yet
    lastSuccessAtMs == null || lastSuccessAtMs <= 0 -> R.string.account_overview_sync_unknown
    bootstrapState == "READY" && (lastAttemptAtMs ?: 0L) <= lastSuccessAtMs &&
        connection == AccountConnection.CONNECTED && networkAvailable &&
        pending == 0 && deadLetters == 0 && conflicts == 0 && accountWork == SyncWorkState.IDLE ->
        R.string.account_sync_current
    else -> null
}

@StringRes
internal fun SyncWorkState.accountTransferMessage(): Int? = when (this) {
    SyncWorkState.IDLE -> null
    SyncWorkState.QUEUED -> R.string.account_transfer_queued
    SyncWorkState.RUNNING -> R.string.account_transfer_running
    SyncWorkState.RETRY -> R.string.account_transfer_retry
    SyncWorkState.FAILED -> R.string.account_transfer_failed
}

@Composable
internal fun AccountSyncRow(
    state: ProfilePairingUiState,
    actions: ProfilePairingActions,
    connection: AccountConnection,
) {
    val sync = state.syncStatus
    val pending = sync?.pending ?: state.pendingSyncCount
    val attention = sync?.let { it.deadLetters + it.conflicts } ?: state.syncAttentionCount
    val colors = MaterialTheme.colorScheme
    val enabled = sync?.canStartSync(connection) ?: !connection.warning
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("account-overview-sync")
            .semantics { liveRegion = LiveRegionMode.Polite }
            .clickable(
                enabled = enabled, role = Role.Button,
                onClickLabel = stringResource(R.string.account_sync_action), onClick = actions.syncNow,
            )
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(stringResource(R.string.profile_open_sync), style = MaterialTheme.typography.titleSmall)
            val message = if (sync == null) R.string.sync_not_run_yet else sync.syncMessage(connection)
                ?.takeUnless { it == R.string.account_sync_current && state.portableAccount?.status?.profileFailure != null }
            if (message != null) Text(stringResource(message), style = MaterialTheme.typography.bodyMedium)
            if (attention > 0) {
                Text(stringResource(R.string.sync_attention_count, attention),
                    style = MaterialTheme.typography.bodySmall, color = colors.error)
            }
            if (pending > 0) {
                Text(pluralStringResource(R.plurals.profile_sync_pending_count, pending, pending),
                    style = MaterialTheme.typography.bodySmall)
            }
            sync?.accountWork?.accountTransferMessage()?.takeUnless { message == R.string.account_sync_both }?.let {
                Text(stringResource(it), style = MaterialTheme.typography.bodySmall,
                    color = if (sync.accountWork == SyncWorkState.FAILED) colors.error else colors.onSurface)
            }
            sync?.lastSuccessAtMs?.takeIf { it > 0 }?.let {
                Text(lastSyncLabel(it), style = MaterialTheme.typography.bodySmall, color = AutPlayTokens.colors.mutedText)
            }
        }
        AutPlayPlatformIcon(
            AutPlayIcon.Sync, null, Modifier.size(24.dp),
            if (enabled) colors.primary else AutPlayTokens.colors.mutedText,
        )
    }
    if (attention > 0) {
        TextButton(onClick = actions.openSync, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(stringResource(if (sync?.conflicts == 0) R.string.account_sync_details else R.string.account_sync_review))
        }
    }
    val verify = when (connection) {
        AccountConnection.SIGN_IN -> R.string.account_sync_verify_session
        AccountConnection.ACCESS_DENIED, AccountConnection.TRUST_ERROR -> R.string.server_check_connection
        else -> null
    }
    if (verify != null && state.pairing is PairingState.Connected) {
        TextButton(
            enabled = !state.accessBusy,
            onClick = {
                actions.retry()
                when (state.portableAccount?.status?.profileFailure) {
                    ProfileLoadFailure.SESSION_REQUIRED, ProfileLoadFailure.DENIED, ProfileLoadFailure.TRUST ->
                        actions.portableAccount.refreshProfile()
                    else -> Unit
                }
            },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text(stringResource(verify)) }
    }
}

@Composable
private fun lastSyncLabel(completedAtMs: Long): String {
    val locale = LocalResources.current.configuration.locales[0]
    val today = DateUtils.isToday(completedAtMs)
    // Keep seconds for consecutive checks within a minute. Only the completed worker supplies this time.
    val date = remember(locale, today, completedAtMs) {
        val format = if (today) DateFormat.getTimeInstance(DateFormat.MEDIUM, locale)
        else DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale)
        format.format(Date(completedAtMs))
    }
    return stringResource(if (today) R.string.account_sync_today else R.string.sync_last_success, date)
}
