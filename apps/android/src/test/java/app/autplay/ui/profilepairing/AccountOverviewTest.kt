package app.autplay.ui.profilepairing

import app.autplay.application.portableaccount.PendingAccountConnection
import app.autplay.application.portableaccount.PortableAccountStatus
import app.autplay.application.profilepairing.AdmissionState
import app.autplay.application.profilepairing.PairingConnectionFailure
import app.autplay.application.profilepairing.PairingConnectionIssue
import app.autplay.application.profilepairing.PairingFailure
import app.autplay.application.profilepairing.PairingState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AccountOverviewTest {
    private val saved = "https://saved.example.test"
    private val account = PortableAccountUiState(PortableAccountStatus(publicId = "listener"), true, false, null)
    private val local = ProfilePairingUiState(PairingState.NotConnected, boundServerOrigin = saved)

    @Test fun savedAddressRequiresABindingAndDoesNotProveConnectivity() {
        val unbound = local.copy(portableAccount = account.copy(bound = false))
        assertEquals(AccountConnection.LOCAL, unbound.accountConnection(false))
        assertNull(unbound.overviewOrigin())
        val bound = local.copy(portableAccount = account)
        assertEquals(AccountConnection.UNVERIFIED, bound.accountConnection(false))
        assertEquals(saved, bound.overviewOrigin())
        assertNull(bound.unreachableServerOrigin)
        assertEquals(AccountConnection.INCOMPLETE, local.accountConnection(firstBindReserved = true))
        assertEquals(AccountConnection.ATTENTION, local.copy(
            admission = AdmissionUiState(AdmissionState.IdentityChanged),
        ).accountConnection(false))
    }

    @Test fun pendingEnrollmentNeverBorrowsAnotherAddressOrShowsAnUnrelatedFailure() {
        val status = account.status.copy(pendingEnrollment = true)
        val pending = local.copy(
            pairing = PairingState.Blocked(PairingFailure.AUTH_ATTENTION_REQUIRED),
            portableAccount = account.copy(status = status),
            unreachableServerOrigin = "https://previous.example.test",
        )
        assertEquals(AccountConnection.INCOMPLETE, pending.accountConnection(false))
        assertNull(pending.overviewOrigin())
        val request = PendingAccountConnection("https://requested.example.test", "listener", null)
        assertEquals(request.apiOrigin, pending.copy(
            portableAccount = account.copy(status = status.copy(pendingConnection = request)),
        ).overviewOrigin())
    }

    @Test fun unavailableFallbackDistinguishesTransportFromTrustAndAuthenticationProblems() {
        val blocked = local.copy(pairing = PairingState.Blocked(PairingFailure.SERVER_UNAVAILABLE))
        fun connection(failure: PairingConnectionFailure, status: Int? = null) =
            blocked.copy(connectionIssue = PairingConnectionIssue(failure, "fixture", status)).accountConnection(false)

        assertEquals(AccountConnection.OFFLINE, connection(PairingConnectionFailure.DNS))
        assertEquals(AccountConnection.OFFLINE, connection(PairingConnectionFailure.TIMEOUT, 200))
        assertEquals(AccountConnection.OFFLINE, connection(PairingConnectionFailure.HTTP, 503))
        assertEquals(AccountConnection.SIGN_IN, connection(PairingConnectionFailure.HTTP, 401))
        assertEquals(AccountConnection.ATTENTION, connection(PairingConnectionFailure.HTTP, 404))
        assertEquals(AccountConnection.ATTENTION, connection(PairingConnectionFailure.TLS))
        assertEquals(AccountConnection.ATTENTION, connection(PairingConnectionFailure.RESPONSE, 200))
    }
}
