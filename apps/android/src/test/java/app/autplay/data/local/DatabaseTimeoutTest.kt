package app.autplay.data.local

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class DatabaseTimeoutTest {
    @Test
    fun timeoutCancelsDatabaseJobWithoutPassingATimeoutException() = runBlocking {
        var cancellation: CancellationException? = null
        val result: String? = withDatabaseTimeoutOrNull(100) {
            try {
                awaitCancellation()
            } catch (error: CancellationException) {
                cancellation = error
                throw error
            }
        }

        assertNull(result)
        assertNotNull(cancellation)
        assertFalse(cancellation is TimeoutCancellationException)
        assertEquals("done", withDatabaseTimeoutOrNull(100) { "done" })
    }
}
