package app.autplay

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.autplay.application.profilepairing.PairingState
import app.autplay.application.social.FriendshipStatus
import app.autplay.application.social.PublicIdRegistrationState
import app.autplay.application.social.RoomInvitationStatus
import app.autplay.ui.AutPlayIcon
import app.autplay.ui.AutPlayPlatformIcon
import app.autplay.ui.AutPlayTokens
import app.autplay.ui.PreferenceSurface
import app.autplay.ui.settings.SettingsNavigationRow
import app.autplay.ui.settings.SettingsPageSurface
import app.autplay.ui.profilepairing.publicRegistrationBlocksOrdinaryFirstBind
import app.autplay.ui.profilepairing.ProfilePairingUiState
import app.autplay.application.publicaccess.PublicAccountRegistrationState
import app.autplay.ui.social.SocialPanel
import app.autplay.ui.social.ProfileIdentityCard
import app.autplay.ui.UiDestination

@androidx.annotation.StringRes
internal fun settingsAccountSummary(profile: ProfilePairingUiState, linked: Boolean): Int = when {
    profileRequiresConnectionAttention(profile) -> R.string.settings_account_attention
    linked -> R.string.settings_account_linked
    else -> R.string.settings_account_local_summary
}

internal fun profileRequiresConnectionAttention(profile: ProfilePairingUiState): Boolean {
    val account = profile.portableAccount?.status
    return account?.pendingEnrollment == true || account?.recoveryUnsaved == true ||
        profile.pairing is PairingState.AwaitingTrust || profile.pairing is PairingState.AwaitingConfirmation ||
        profile.pairing is PairingState.Blocked ||
        publicRegistrationBlocksOrdinaryFirstBind(profile.publicAccountRegistration) ||
        profile.publicAccountRegistration is PublicAccountRegistrationState.Blocked ||
        profile.localDataChoiceRequired || profile.localDataReview != null ||
        profile.admission?.admission?.let {
            it !in listOf(
                app.autplay.application.profilepairing.AdmissionState.RequestReady,
                app.autplay.application.profilepairing.AdmissionState.Connected,
                app.autplay.application.profilepairing.AdmissionState.Cancelled,
            )
        } == true ||
        profile.invitationManagement?.createdSecret != null || profile.ownerProvisioning?.shownInvitation != null
}

internal fun LegacySecondaryRouteState.profileDisplayName(): String? {
    val publicId = social.publicIdRegistration
    val account = profilePairing.accountLabel?.takeIf { isProfileBound && !settings.accountSignedOut && it.isNotBlank() }
    return when (publicId) {
        is PublicIdRegistrationState.Confirmed -> account ?: publicId.publicId
        is PublicIdRegistrationState.Pending -> publicId.publicId
        is PublicIdRegistrationState.Conflict -> account
        PublicIdRegistrationState.Missing -> account ?: settings.pendingPublicId
    } ?: profilePairing.portableAccount?.status?.publicId
}

@Composable
internal fun UserProfileScreen(state: LegacySecondaryRouteState, actions: LegacySecondaryRouteActions) {
    val profile = state.profilePairing
    val connected = profile.pairing is PairingState.Connected
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ProfileIdentityCard(state.settings, state.social, actions.social, state.socialAvailable, state.profileDisplayName(),
            onEditAvatar = { actions.navigate(UiDestination.SettingsAvatar) })
        PreferenceSurface {
            Column {
                SettingsNavigationRow(UiDestination.Statistics, actions.navigate)
                SettingsNavigationRow(UiDestination.PrivacyAndData, actions.navigate)
            }
        }
        val snapshot = state.social.snapshot
        val incoming = snapshot.friends.count { it.status == FriendshipStatus.PENDING_INBOUND } +
            snapshot.receivedInvitations.count { it.status == RoomInvitationStatus.PENDING }
        val summary = if (state.socialAvailable && incoming > 0) {
            stringResource(R.string.profile_friends_incoming, incoming)
        } else null
        SettingsPageSurface {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                AutPlayPlatformIcon(AutPlayIcon.Wave, null, Modifier.size(24.dp), MaterialTheme.colorScheme.primary)
                Text(stringResource(R.string.profile_friends), Modifier.semantics { heading() },
                    style = MaterialTheme.typography.titleMedium)
            }
            if (summary != null) Text(summary, style = MaterialTheme.typography.bodyMedium, color = AutPlayTokens.colors.mutedText)
            if (state.socialAvailable) {
                SocialPanel(state.social, actions.social)
            } else {
                Text(
                    stringResource(if (state.isProfileBound && !state.settings.accountSignedOut)
                        R.string.profile_friends_unavailable else R.string.profile_friends_local),
                    color = AutPlayTokens.colors.mutedText,
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedButton(
                    onClick = { actions.navigate(UiDestination.SettingsAccount) },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.settings_account_devices)) }
            }
        }
        if (connected && app.autplay.ui.LocalDeveloperMode.current) {
            SonaCollectionStatistics(state.settings, state.trainingConsent)
        }
    }
}
