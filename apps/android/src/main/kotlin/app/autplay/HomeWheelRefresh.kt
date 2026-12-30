package app.autplay

import app.autplay.application.recommendation.HomeWheelSuggestions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select

/** Each artist page cached by Home can invalidate the wheel while a large library is still
 * being ranked. Finish that pass and keep only the newest pending input. A change of Vault
 * access cancels the entire pass, as does leaving the owner's LaunchedEffect. */
@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun <T> collectHomeWheelSuggestions(
    connection: Flow<Boolean>, updates: Flow<T>,
    load: suspend (online: Boolean, input: T) -> HomeWheelSuggestions,
    publish: (HomeWheelSuggestions) -> Unit,
) {
    connection.distinctUntilChanged().collectLatest { online ->
        coroutineScope {
            val pending = updates.conflate().produceIn(this)
            var input = pending.receiveCatching()
            while (input.isSuccess) {
                val result = try {
                    load(online, input.getOrThrow())
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // A previously visible mix may now contain a blocked artist or have lost its audio.
                    HomeWheelSuggestions()
                }
                ensureActive()
                publish(result)
                // A fresh input supersedes the deadline. On expiry, recheck the same library.
                input = select {
                    pending.onReceiveCatching { it }
                    result.nextRefreshAtMs?.let { expires ->
                        onTimeout((expires - System.currentTimeMillis() + 1L).coerceAtLeast(1L)) { input }
                    }
                }
            }
            input.exceptionOrNull()?.let { throw it }
        }
    }
}
