package app.autplay

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import app.autplay.application.profilepairing.PairingState
import app.autplay.application.social.FriendshipStatus
import app.autplay.application.social.RoomInvitationStatus
import app.autplay.ui.AutPlayIcon
import app.autplay.ui.AutPlayTokens
import app.autplay.ui.PreferenceSection
import app.autplay.ui.profilepairing.publicRegistrationBlocksOrdinaryFirstBind
import app.autplay.ui.profilepairing.ProfilePairingUiState
import app.autplay.application.publicaccess.PublicAccountRegistrationState
import app.autplay.ui.social.SocialPanel
import app.autplay.ui.social.SocialPublicIdPanel
import app.autplay.ui.UiDestination

@androidx.annotation.StringRes
internal fun settingsAccountSummary(profile: ProfilePairingUiState, linked: Boolean): Int = when {
    profileRequiresConnectionAttention(profile) -> R.string.settings_account_attention
    linked -> R.string.settings_account_linked
    else -> R.string.settings_account_local_summary
}

internal fun profileRequiresConnectionAttention(profile: ProfilePairingUiState): Boolean {
    return profile.pairing is PairingState.AwaitingTrust || profile.pairing is PairingState.AwaitingConfirmation ||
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

@Composable
internal fun UserProfileScreen(state: LegacySecondaryRouteState, actions: LegacySecondaryRouteActions) {
    val profile = state.profilePairing
    val connected = profile.pairing is PairingState.Connected
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(AutPlayTokens.dimensions.sectionSpacing)) {
        val snapshot = state.social.snapshot
        val incoming = snapshot.friends.count { it.status == FriendshipStatus.PENDING_INBOUND } +
            snapshot.receivedInvitations.count { it.status == RoomInvitationStatus.PENDING }
        val summary = if (state.socialAvailable && incoming > 0) {
            stringResource(R.string.profile_friends_incoming, incoming)
        } else stringResource(R.string.profile_friends_summary)
        PreferenceSection(stringResource(R.string.profile_friends), AutPlayIcon.Wave, summary) {
            if (state.socialAvailable) {
                SocialPanel(state.social, actions.social)
            } else {
                Text(stringResource(R.string.profile_friends_local), color = AutPlayTokens.colors.mutedText)
                SocialPublicIdPanel(state.social, actions.social, serverAvailable = false)
            }
        }
        OutlinedButton(
            onClick = { actions.navigate(UiDestination.Statistics) },
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.statistics_title)) }
        if (connected && app.autplay.ui.LocalDeveloperMode.current) {
            SonaCollectionStatistics(state.settings, state.trainingConsent)
        }
    }
}
