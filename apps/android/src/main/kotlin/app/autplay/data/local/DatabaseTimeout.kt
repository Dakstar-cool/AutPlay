package app.autplay.data.local

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

// Room's pool handles its own TimeoutCancellationException while acquiring a connection.
// Expire the wait separately so the database job receives an ordinary cancellation.
internal suspend fun <T> withDatabaseTimeoutOrNull(timeoutMs: Long, operation: suspend () -> T): T? =
    coroutineScope {
        val result = async { operation() }
        try {
            withTimeoutOrNull(timeoutMs) { result.await() }
        } finally {
            result.cancel()
        }
    }
