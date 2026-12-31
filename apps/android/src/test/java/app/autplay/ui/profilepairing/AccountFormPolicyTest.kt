package app.autplay.ui.profilepairing

import app.autplay.R
import app.autplay.application.profilepairing.AdmissionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountFormPolicyTest {
    @Test fun passwordIsAvailableOnlyOutsideConflictingAdmission() {
        assertFalse(AdmissionUiState().blocksPasswordEntry())
        assertFalse(AdmissionUiState(AdmissionState.Cancelled).blocksPasswordEntry())
        assertTrue(AdmissionUiState(AdmissionState.Requesting).blocksPasswordEntry())
        assertTrue(AdmissionUiState(AdmissionState.Unavailable).blocksPasswordEntry())
        assertTrue(AdmissionUiState(AdmissionState.IdentityChanged).blocksPasswordEntry())
    }

    @Test fun onlyActualOwnerConflictUsesOwnerConflictMessage() {
        assertEquals(R.string.account_link_conflict, accountCardError("ACCOUNT_IDENTITY_CONFLICT", true, false))
        assertEquals(R.string.onboarding_id_taken, accountCardError("PUBLIC_ID_UNAVAILABLE", false, false))
        assertEquals(R.string.account_offline_password_invalid, accountCardError("ACCOUNT_AUTHENTICATION_FAILED", true, false))
        assertEquals(R.string.account_sign_in_check_credentials, accountCardError("ACCOUNT_AUTHENTICATION_FAILED", false, false))
        assertEquals(R.string.self_pairing_busy, accountCardError("FIRST_BIND_CEREMONY_BUSY", true, false))
        assertEquals(R.string.settings_account_check_network, accountCardError("SERVER_UNAVAILABLE", true, false))
        assertNull(accountCardError("SERVER_UNAVAILABLE", true, true))
    }
}
