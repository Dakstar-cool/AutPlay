package app.autplay.application.recommendation

import app.autplay.application.server.ServerFeatureHttpException
import app.autplay.application.server.ServerRecommendationResult
import app.autplay.data.security.SessionRequiredException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** Failure of the ranking service alone does not revoke access to the owner's Vault. */
internal class PersonalWaveFetch private constructor(
    val response: ServerRecommendationResult?,
    private val allowVault: Boolean,
) {
    fun useVault(connected: Boolean): Boolean = connected && allowVault

    companion object {
        const val UNFAMILIAR_TIMEOUT_MS = 15_000L
        private const val DEFAULT_TIMEOUT_MS = 4_000L
        val local = PersonalWaveFetch(null, false)
        private val unavailable = PersonalWaveFetch(null, true)

        suspend fun load(
            continuation: Boolean = false,
            unfamiliarOnly: Boolean = false,
            fetch: suspend () -> ServerRecommendationResult,
        ): PersonalWaveFetch = try {
            val timeout = if (unfamiliarOnly) UNFAMILIAR_TIMEOUT_MS else DEFAULT_TIMEOUT_MS
            PersonalWaveFetch(withTimeoutOrNull(timeout) { fetch() }, true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            unavailable
        } catch (_: SessionRequiredException) {
            local
        } catch (error: ServerFeatureHttpException) {
            when {
                error.status == 429 || error.status in 500..599 -> unavailable
                continuation -> local
                else -> throw error
            }
        } catch (error: IllegalArgumentException) {
            if (continuation) local else throw error
        } catch (error: IllegalStateException) {
            if (continuation && error.message == "SERVER_PROFILE_NOT_ACTIVE") local else throw error
        }
    }
}
