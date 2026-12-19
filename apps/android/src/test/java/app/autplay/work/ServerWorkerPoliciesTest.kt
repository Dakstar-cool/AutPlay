package app.autplay.work

import app.autplay.application.server.mergeUploadProgress
import app.autplay.application.server.vaultUploadIntentId
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.data.local.entity.VaultUploadIntentEntity
import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerWorkerPoliciesTest {
    private val cancelling = VaultUploadIntentEntity(
        "intent", "profile", "audio", "recording", "a".repeat(64), 100, null, 0,
        "CANCEL_REQUESTED", 1, null, 1, 10,
    )

    @Test
    fun onlyAnActiveManualUploadMayPublishItsOwnMatchingLibraryTrack() {
        val track = UserTrackRefEntity(
            "local", "remote", null, "recording", "RESOLVED", "Song", null, null, null, null,
            "SYNCED", 1, 0, 1, 1, null, "profile",
        )
        val intent = cancelling.copy(
            state = "SEALED",
            uploadIntentId = vaultUploadIntentId("profile", "audio", "recording"),
        )
        assertEquals("remote", intent.manualPublicationRef(track))
        assertEquals(null, intent.manualPublicationRef(null))
        assertEquals(null, intent.manualPublicationRef(track.copy(serverProfileId = "other")))
        assertEquals(null, intent.manualPublicationRef(track.copy(serverRecordingId = "other")))
        assertEquals(null, intent.manualPublicationRef(track.copy(deletedAtMs = 2)))
        assertEquals(null, intent.manualPublicationRef(track.copy(serverUserTrackRefId = null)))
        assertEquals(null, intent.copy(state = "CANCEL_REQUESTED").manualPublicationRef(track))
        assertEquals(null, intent.copy(state = "COMMITTED").manualPublicationRef(track))
        val automatic = intent.copy(uploadIntentId = vaultUploadIntentId("profile", "audio", "recording", "job"))
        assertEquals(null, automatic.manualPublicationRef(track))
    }

    @Test
    fun lateUploadReceiptSavesIdentityAndOffsetWithoutLosingCancellation() {
        val late = cancelling.copy(serverUploadId = "remote", remoteOffset = 100, state = "UPLOADING")
        val saved = cancelling.mergeUploadProgress(late)
        assertEquals("CANCEL_REQUESTED", saved.state)
        assertEquals("remote", saved.serverUploadId)
        assertEquals(100L, saved.remoteOffset)
        for (state in listOf("RETRY", "BLOCKED_PROFILE", "SEALED", "PROCESSING")) {
            assertEquals(saved, saved.mergeUploadProgress(cancelling.copy(state = state)))
        }
    }

    @Test
    fun confirmedUploadOutcomesCannotBeReopenedByLateProgress() {
        for (state in listOf("CANCELLED", "COMMITTED", "REUSED", "EXPIRED")) {
            val settled = cancelling.copy(state = state)
            assertEquals(settled, cancelling.mergeUploadProgress(settled))
            assertEquals(settled, settled.mergeUploadProgress(cancelling.copy(state = "UPLOADING")))
        }
    }

    @Test
    fun syncWorkerSeparatesNetworkRetryTerminalAuthAndCancellation() {
        assertEquals(
            SyncWorkerErrorDisposition.RETRY,
            syncWorkerErrorDisposition(IOException("offline")),
        )
        assertEquals(
            SyncWorkerErrorDisposition.FAILURE,
            syncWorkerErrorDisposition(IllegalStateException("SESSION_REQUIRED")),
        )
        assertEquals(
            SyncWorkerErrorDisposition.CANCEL,
            syncWorkerErrorDisposition(CancellationException("cancelled")),
        )
    }

    @Test
    fun vaultIngestStatesPollUntilRealServerTerminalState() {
        assertEquals(VaultUploadOutcome.POLL, vaultUploadOutcome("SEALED"))
        assertEquals(VaultUploadOutcome.POLL, vaultUploadOutcome("PROCESSING"))
        assertEquals(VaultUploadOutcome.POLL, vaultUploadOutcome("COMMIT_PREPARED"))
        assertEquals(VaultUploadOutcome.SUCCESS, vaultUploadOutcome("COMMITTED"))
        assertEquals(VaultUploadOutcome.SUCCESS, vaultUploadOutcome("REUSED"))
        assertEquals(VaultUploadOutcome.FAILURE, vaultUploadOutcome("FAILED"))
        assertEquals(VaultUploadOutcome.FAILURE, vaultUploadOutcome("QUARANTINED"))
    }

    @Test
    fun pausedImportPollingRequiresAnExplicitForegroundRefresh() {
        assertTrue(shouldScheduleRemoteImport("RUNNING", null))
        assertFalse(shouldScheduleRemoteImport("RUNNING", "IMPORT_POLLING_PAUSED"))
        assertFalse(shouldScheduleRemoteImport("RUNNING", "IMPORT_STATUS_UNAVAILABLE"))
        assertFalse(shouldScheduleRemoteImport("COMPLETED", null))
        assertFalse(shouldScheduleRemoteImport("RUNNING", "SESSION_REQUIRED"))
        assertFalse(shouldScheduleRemoteImport("RUNNING", "SERVER_PROFILE_NOT_ACTIVE"))
    }
}
