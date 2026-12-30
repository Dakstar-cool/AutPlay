package app.autplay

import app.autplay.application.portableaccount.PortableRecoveryFile
import java.io.ByteArrayInputStream
import org.junit.Assert.*
import org.junit.Test

class AccountRestoreStateTest {
    @Test fun signInAndProfileShareOneEntryAndAResultReturnsTheVerifiedDestination() {
        val restore = AccountRestoreState()
        val open: (String?, String?) -> Unit = restore.open
        open("https://one.example", "suggestion")
        assertEquals(RestorePage.Entry("https://one.example", "suggestion"), restore.page)
        restore.offerFileAfterCreation("previous")
        assertTrue(restore.page is RestorePage.Entry)
        restore.close(null)
        restore.openProfile(null, "owner")
        assertEquals(RestorePage.Entry(null, "owner", fromProfile = true), restore.page)
        val result = AccountRestoreResult("https://two.example", "owner")
        restore.restored(result)
        assertEquals(result, (restore.page as RestorePage.Copy).result)
        restore.close("new")
        restore.offerFileAfterCreation("new")
        assertNull(restore.page)
        restore.offerFileAfterCreation("later-key")
        assertEquals(RestorePage.Copy(false), restore.page)
    }

    @Test fun pickerSelectionIsIsolatedConsumedOnceAndForgottenOnCancellation() {
        val file = RestoreFileSelection()
        val data = byteArrayOf(1, 2, 3)
        file.replace("owner", data)
        data.fill(0)
        assertEquals("owner", file.publicId)
        val consumed = requireNotNull(file.take())
        try { assertArrayEquals(byteArrayOf(1, 2, 3), consumed) } finally { consumed.fill(0) }
        assertNull(file.publicId)
        assertNull(file.take())
        file.replace("next", byteArrayOf(4, 5))
        file.clear()
        assertNull(file.publicId)
        assertNull(file.take())
    }

    @Test fun pickerRejectsTruncationAndNeverReadsBeyondOneExtraByte() {
        assertTrue(runCatching { readBoundedPortableRecoveryBytes(ByteArrayInputStream(byteArrayOf(1))) }.isFailure)
        val oversized = ByteArrayInputStream(ByteArray(PortableRecoveryFile.MAX_BYTES + 2))
        assertTrue(runCatching { readBoundedPortableRecoveryBytes(oversized) }.isFailure)
        assertEquals(1, oversized.available())
    }

    @Test fun recoveryErrorsProvideDifferentNextActions() {
        assertEquals(R.string.account_restore_bad_code, restoreError("ACCOUNT_RECOVERY_CODE_INVALID"))
        assertEquals(R.string.account_restore_bad_file, restoreError("ACCOUNT_RECOVERY_FILE_INVALID"))
        assertEquals(R.string.account_restore_no_document, restoreError("ACCOUNT_RECOVERY_DOCUMENT_REQUIRED"))
        assertEquals(R.string.account_restore_unavailable, restoreError("ACCOUNT_SERVER_UNAVAILABLE"))
        assertEquals(R.string.account_restore_wrong_owner, restoreError("ACCOUNT_IDENTITY_CONFLICT"))
    }
}
