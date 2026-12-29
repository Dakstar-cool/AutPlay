package app.autplay

import app.autplay.application.profilepairing.AdmissionState
import app.autplay.application.profilepairing.PairingState
import app.autplay.application.portableaccount.PortableAccountStatus
import app.autplay.application.publicaccess.PublicAccountRegistrationState
import app.autplay.ui.profilepairing.AdmissionUiState
import app.autplay.ui.profilepairing.PortableAccountUiState
import app.autplay.ui.profilepairing.ProfilePairingUiState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UserProfilePresentationTest {
    @Test fun pendingEnrollmentAndUnsavedRecoveryTakePriorityOverConnectionStatus() {
        val saved = PortableAccountStatus(publicId = "fixture_user", recoveryUnsaved = false)
        val account = PortableAccountUiState(saved, false, false, null)
        val profile = ProfilePairingUiState(PairingState.NotConnected, portableAccount = account)
        assertFalse(profileRequiresConnectionAttention(profile))
        for (status in listOf(saved.copy(pendingEnrollment = true), saved.copy(recoveryUnsaved = true))) {
            val pending = profile.copy(portableAccount = account.copy(status = status))
            org.junit.Assert.assertEquals(R.string.settings_account_attention, settingsAccountSummary(pending, linked = true))
        }
    }

    @Test fun savedBindingIsShownWhileTheLivePairingSessionIsBeingRestored() {
        val idle = ProfilePairingUiState(PairingState.NotConnected)
        org.junit.Assert.assertEquals(R.string.settings_account_linked, settingsAccountSummary(idle, linked = true))
        org.junit.Assert.assertEquals(R.string.settings_account_local_summary, settingsAccountSummary(idle, linked = false))
        val attention = idle.copy(localDataChoiceRequired = true)
        org.junit.Assert.assertEquals(R.string.settings_account_attention, settingsAccountSummary(attention, linked = true))
    }

    @Test fun failedInvitationKeepsItsRecoveryVisibleAfterImporting() {
        val initial = ProfilePairingUiState(PairingState.NotConnected, publicAccountRegistration = PublicAccountRegistrationState.Importing)
        assertTrue(profileRequiresConnectionAttention(initial))
        assertTrue(profileRequiresConnectionAttention(initial.copy(publicAccountRegistration = PublicAccountRegistrationState.Blocked("INVALID_INVITATION", firstBindReserved = false))))
    }

    @Test fun idleConnectionControlsStayCollapsedForOrdinaryProfileUse() {
        val initial = ProfilePairingUiState(PairingState.NotConnected, admission = AdmissionUiState(AdmissionState.RequestReady))
        assertFalse(profileRequiresConnectionAttention(initial))
        assertFalse(profileRequiresConnectionAttention(initial.copy(admission = AdmissionUiState(AdmissionState.Connected))))
    }
}
