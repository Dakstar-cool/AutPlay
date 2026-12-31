package app.autplay.ui.profilepairing

import app.autplay.R
import app.autplay.application.portableaccount.PendingAccountConnection
import app.autplay.application.portableaccount.PortableAccountStatus
import app.autplay.application.profilepairing.AdmissionState
import app.autplay.application.profilepairing.PairingConnectionFailure
import app.autplay.application.profilepairing.PairingConnectionIssue
import app.autplay.application.profilepairing.PairingFailure
import app.autplay.application.profilepairing.PairingState
import app.autplay.application.sync.SyncStatus
import app.autplay.application.sync.SyncWorkState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
        assertEquals(AccountConnection.OFFLINE, bound.copy(
            syncStatus = SyncStatus(0, 0, 0, null, "LOADING", networkAvailable = false),
        ).accountConnection(false))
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
        assertEquals(AccountConnection.ACCESS_DENIED, connection(PairingConnectionFailure.HTTP, 403))
        assertEquals(AccountConnection.ATTENTION, connection(PairingConnectionFailure.HTTP, 404))
        assertEquals(AccountConnection.TRUST_ERROR, connection(PairingConnectionFailure.TLS))
        assertEquals(AccountConnection.ATTENTION, connection(PairingConnectionFailure.RESPONSE, 200))
    }

    @Test fun queuedAndRunningWorkDoNotAllowAnotherRequestButABackedOffRetryCanBeAccelerated() {
        val connected = AccountConnection.CONNECTED
        val empty = SyncStatus(0, 0, 0, null, "READY")
        assertEquals(R.string.sync_not_run_yet, empty.syncMessage(connected))
        assertTrue(empty.canStartSync(connected))
        val queued = empty.copy(work = SyncWorkState.QUEUED)
        assertEquals(R.string.account_sync_queued, queued.syncMessage(connected))
        assertFalse(queued.canStartSync(connected))
        val running = queued.copy(work = SyncWorkState.RUNNING)
        assertEquals(R.string.account_sync_both, running.copy(accountWork = SyncWorkState.RUNNING).syncMessage(connected))
        assertEquals(R.string.account_sync_running, running.syncMessage(connected))
        assertFalse(running.canStartSync(connected))
        val outage = running.copy(work = SyncWorkState.RETRY, lastErrorCode = "SYNC_HTTP_503")
        assertEquals(R.string.account_sync_server_retry, outage.syncMessage(AccountConnection.OFFLINE))
        assertTrue(outage.canStartSync(AccountConnection.OFFLINE))
        val stalled = running.copy(work = SyncWorkState.FAILED, lastErrorCode = "SYNC_PAGE_STALLED")
        assertEquals(R.string.account_sync_stalled, stalled.syncMessage(connected))
        assertTrue(stalled.canStartSync(connected))
        val mismatch = stalled.copy(lastErrorCode = "DEVICE_RESET_REQUIRED")
        assertEquals(R.string.account_sync_journal_mismatch, mismatch.syncMessage(AccountConnection.ATTENTION))
        assertTrue(mismatch.canStartSync(AccountConnection.ATTENTION))
        for (error in listOf("NETWORK_TIMEOUT", "NETWORK_INTERRUPTED")) {
            val retry = running.copy(work = SyncWorkState.RETRY, lastErrorCode = error)
            assertEquals(R.string.account_sync_retry, retry.syncMessage(connected))
            assertTrue(retry.canStartSync(connected))
            val offline = retry.copy(networkAvailable = false)
            assertEquals(R.string.account_sync_waiting_network, offline.syncMessage(AccountConnection.OFFLINE))
            assertFalse(offline.canStartSync(AccountConnection.OFFLINE))
            assertEquals(R.string.account_sync_delay, retry.copy(work = SyncWorkState.IDLE).syncMessage(connected))
        }
        assertEquals(R.string.account_sync_enqueue_failed, empty.copy(enqueueFailed = true).syncMessage(connected))
        assertFalse(empty.canStartSync(AccountConnection.TRUST_ERROR))
        assertFalse(empty.canStartSync(AccountConnection.SIGN_IN))
        assertFalse(empty.canStartSync(AccountConnection.ACCESS_DENIED))
    }

    @Test fun onlyACompleteExchangeWithNoPendingAccountWorkOrConflictIsUpToDate() {
        val completed = SyncStatus(0, 0, 0, 123L, "READY")
        val connected = AccountConnection.CONNECTED
        assertEquals(R.string.account_sync_current, completed.syncMessage(connected))
        for (work in SyncWorkState.entries.filterNot { it == SyncWorkState.IDLE }) {
            assertNull(completed.copy(accountWork = work).syncMessage(connected))
        }
        assertNull(completed.copy(pending = 1).syncMessage(connected))
        assertNull(completed.copy(conflicts = 1).syncMessage(connected))
        assertNull(completed.copy(bootstrapState = "BOOTSTRAPPING").syncMessage(connected))
        assertNull(completed.copy(lastAttemptAtMs = 124L).syncMessage(connected))
        assertNull(completed.syncMessage(AccountConnection.UNVERIFIED))
    }
}
