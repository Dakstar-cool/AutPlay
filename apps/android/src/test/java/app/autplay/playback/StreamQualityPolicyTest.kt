package app.autplay.playback

import app.autplay.data.settings.StreamQuality
import org.junit.Assert.*
import org.junit.Test

class StreamQualityPolicyTest {
    private val policy = StreamQualityPolicy()
    private val owner = PlaybackRecoveryOwner(3, "one", "profile")

    @Test fun onlyContinuousNetworkBufferingDowngradesAndOnlyOncePerOccurrence() {
        assertFalse(policy.delayed(null, 0, 0, true))
        assertFalse(policy.delayed(null, 4_000, 0, true))
        assertFalse(policy.delayed(owner, 5_000, 21, true))
        assertFalse(policy.delayed(owner, 7_000, 21, false))
        assertFalse(policy.delayed(owner, 9_000, 21, true))
        assertFalse(policy.delayed(owner, 12_000, 22, true))
        assertFalse(policy.delayed(owner, 14_999, 22, true))
        assertTrue(policy.delayed(owner, 15_000, 22, true))
        assertTrue(policy.economy(owner))
        assertFalse(policy.delayed(owner, 30_000, 22, true))
        assertFalse(policy.failure(owner, transient = true, unsupported = false))
        assertEquals(StreamQuality.ORIGINAL, policy.preferred)
        assertFalse(policy.economy(owner.copy(generation = 4)))
        assertFalse(policy.economy(owner.copy(profileId = "other")))
        policy.select(owner.copy(entryId = "two"))
        assertFalse(policy.economy(owner))
    }

    @Test fun errorsRespectAuthorizationAndUnsupportedServersCannotLoop() {
        assertFalse(policy.failure(null, true, false))
        assertFalse(policy.failure(owner, false, false))
        assertTrue(policy.failure(owner, true, false))
        assertTrue(policy.economy(owner))
        assertTrue(policy.failure(owner, false, true))
        assertFalse(policy.economy(owner))
        assertFalse(policy.failure(owner, true, false))
        assertFalse(policy.delayed(owner, 0, 0, true))
        assertFalse(policy.delayed(owner, 4_000, 0, true))
    }

    @Test fun manualEconomySurvivesLegacyServerAndManualResetClearsTemporaryState() {
        policy.reset(StreamQuality.ECONOMY)
        assertTrue(policy.economy(owner))
        assertFalse(policy.failure(owner, true, false))
        assertTrue(policy.failure(owner, false, true))
        assertFalse(policy.economy(owner))
        assertTrue(policy.economy(owner.copy(entryId = "next")))
        assertEquals(StreamQuality.ECONOMY, policy.preferred)
        policy.reset(StreamQuality.ORIGINAL)
        assertFalse(policy.economy(owner))
        assertTrue(policy.failure(owner, true, false))
        policy.reset()
        assertFalse(policy.economy(owner))
    }
}
