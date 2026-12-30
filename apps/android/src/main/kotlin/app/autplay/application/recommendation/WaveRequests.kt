package app.autplay.application.recommendation

import app.autplay.domain.ServerProfileId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/** Only background pack work waits. A play or refill never queues behind a download. */
internal object WaveRequests {
    private val active = MutableStateFlow<Map<ServerProfileId, Int>>(emptyMap())

    suspend fun <T> run(profile: ServerProfileId, request: suspend () -> T): T {
        active.update { it + (profile to (it.getOrDefault(profile, 0) + 1)) }
        try {
            return request()
        } finally {
            active.update {
                val remaining = it.getValue(profile) - 1
                if (remaining == 0) it - profile else it + (profile to remaining)
            }
        }
    }

    suspend fun awaitIdle(profile: ServerProfileId) {
        active.first { profile !in it }
    }
}
