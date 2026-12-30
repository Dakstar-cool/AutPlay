package app.autplay.ui

import app.autplay.application.playback.ActiveQueueContext
import app.autplay.application.playback.ArtistPlayback
import app.autplay.application.recommendation.AlbumWave
import app.autplay.application.recommendation.PersonalWaveSession
import app.autplay.playback.presentation.PlaybackPresentationState
import app.autplay.playback.presentation.PlaybackControlGate
import app.autplay.playback.presentation.PlaybackControlLockReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomePlaybackHeroStateTest {
    @Test fun unfamiliarFilterFollowsThePlayingEntryAndSurvivesPause() {
        val session = PersonalWaveSession.start("GENERAL").copy(unfamiliarOnly = true)
        val queue = ActiveQueueContext.Loaded(session.id.value, "entry", "USER", session.queueContext(null))
        fun active(context: ActiveQueueContext, playing: Boolean = false) = buildHomePlaybackHeroUiState(
            homeState(null), PlaybackPresentationState(mediaId = "entry", context = context, isPlaying = playing),
            null, false,
        ).unfamiliarOnly
        assertTrue(active(queue, playing = true))
        assertTrue(active(queue))
        assertFalse(active(queue.copy(queueType = "LIBRARY")))
        assertFalse(active(queue.copy(currentEntryId = "other")))
        assertFalse(active(queue.copy(sourceContextId = session.copy(unfamiliarOnly = false).queueContext(null))))
        assertFalse(active(ActiveQueueContext.Loading))
    }

    @Test fun onlyMatchingNamedSourcesOfferReturnEvenWhenPausedOrControlsAreLocked() {
        val album = AlbumWave("Record", "Performer")
        val contexts = listOf(
            "USER" to PersonalWaveSession.start("GENERAL", unfamiliarOnly = true).queueContext(null),
            "USER" to PersonalWaveSession.start("GENERAL", genre = "sleep").queueContext(null),
            "USER" to PersonalWaveSession.start("GENERAL", album = album).queueContext(null),
            "USER" to PersonalWaveSession.start("GENERAL", genre = "mue:aggressive+genre:rock").queueContext(null),
            "LIBRARY" to ArtistPlayback("id", "Artist", true).source(),
            "LIBRARY" to ArtistPlayback("id", "Artist", false).source(),
        )
        for ((type, source) in contexts) for (playing in listOf(true, false)) {
            val queue = ActiveQueueContext.Loaded("queue", "entry", type, source)
            fun hero(context: ActiveQueueContext) = buildHomePlaybackHeroUiState(homeState(null),
                PlaybackPresentationState(mediaId = "entry", context = context, isPlaying = playing), null, false)
            assertTrue(hero(queue).offersWaveReturn)
            assertFalse(hero(queue.copy(currentEntryId = "new")).offersWaveReturn)
            assertFalse(hero(queue.copy(queueType = "WAVE")).offersWaveReturn)
            assertFalse(hero(queue.copy(sourceContextId = null)).offersWaveReturn)
            val personal = PersonalWaveSession.start("GENERAL").queueContext(null)
            assertFalse(hero(queue.copy(queueType = "USER", sourceContextId = personal)).offersWaveReturn)
        }
    }

    @Test
    fun fallbackLikeReflectsStoredPreferenceBeforePlaybackStarts() {
        val home = homeState(HomeContinueUiItem("fallback", "Title", "Artist", "0:00"))
        val liked = buildHomePlaybackHeroUiState(home.copy(likedTrackIds = setOf("fallback")), PlaybackPresentationState(), null, false)
        val neutral = buildHomePlaybackHeroUiState(home, PlaybackPresentationState(), null, false)
        assertTrue(liked.liked)
        assertFalse(neutral.liked)
    }

    @Test
    fun unplayedLibraryAdditionIsNotShownAsTheLastTrack() {
        val home = homeState(null).copy(recentlyAdded = listOf(HomeTrackUiItem("new", "New", null)))
        val result = buildHomePlaybackHeroUiState(home, PlaybackPresentationState(), null, false)
        assertNull(result.trackId)
        assertNull(result.title)
    }

    @Test
    fun activePlaybackWinsOverHomeFallback() {
        val result = buildHomePlaybackHeroUiState(
            homeState = homeState(
                continueListening = HomeContinueUiItem("fallback", "Fallback", "Artist", "0:12"),
            ),
            playerState = PlaybackPresentationState(
                mediaId = "queue-entry",
                title = "Active",
                artist = "Current artist",
                isPlaying = true,
                controls = PlaybackControlGate.Allowed,
            ),
            currentTrackRefId = "active-track",
            currentTrackLiked = true,
        )

        assertEquals("active-track", result.trackId)
        assertEquals("Active", result.title)
        assertTrue(result.isPlaying)
        assertTrue(result.hasActivePlayback)
        assertTrue(result.liked)
        assertTrue(result.playPauseEnabled)
    }

    @Test
    fun restoredPlaybackRemainsControllableBeforeLocalTrackMappingArrives() {
        val result = buildHomePlaybackHeroUiState(
            homeState = homeState(
                continueListening = HomeContinueUiItem("fallback", "Fallback", "Artist", "0:12"),
            ),
            playerState = PlaybackPresentationState(
                mediaId = "restored-queue-entry",
                title = "Restored playback",
                artist = "Current artist",
                isPlaying = true,
                controls = PlaybackControlGate.Allowed,
            ),
            currentTrackRefId = null,
            currentTrackLiked = false,
        )

        assertNull(result.trackId)
        assertEquals("Restored playback", result.title)
        assertTrue(result.hasActivePlayback)
        assertTrue(result.isPlaying)
        assertTrue(result.playPauseEnabled)
    }

    @Test
    fun localContinueItemProvidesAnHonestPausedFallback() {
        val result = buildHomePlaybackHeroUiState(
            homeState = homeState(
                continueListening = HomeContinueUiItem("fallback", "Fallback", "Artist", "0:12"),
            ),
            playerState = PlaybackPresentationState(),
            currentTrackRefId = null,
            currentTrackLiked = true,
        )

        assertEquals("fallback", result.trackId)
        assertEquals("Fallback", result.title)
        assertFalse(result.isPlaying)
        assertFalse(result.hasActivePlayback)
        assertFalse(result.liked)
        assertTrue(result.playPauseEnabled)
    }

    @Test
    fun lockedActivePlaybackDisablesOnlyDirectTransportControl() {
        val result = buildHomePlaybackHeroUiState(
            homeState = homeState(null),
            playerState = PlaybackPresentationState(
                mediaId = "wave-entry",
                title = "Wave track",
                isPlaying = true,
                controls = PlaybackControlGate.Locked(
                    PlaybackControlLockReason.WAVE_QUEUE,
                ),
            ),
            currentTrackRefId = "wave-track",
            currentTrackLiked = false,
        )

        assertTrue(result.hasActivePlayback)
        assertFalse(result.playPauseEnabled)
    }

    @Test
    fun temporarilyUnavailableOrdinaryPlaybackAlsoDisablesDirectTransportControl() {
        val result = buildHomePlaybackHeroUiState(
            homeState = homeState(null),
            playerState = PlaybackPresentationState(
                mediaId = "ordinary-entry",
                title = "Local track",
                isPlaying = false,
                controls = PlaybackControlGate.Locked(
                    PlaybackControlLockReason.CONTEXT_LOADING,
                ),
            ),
            currentTrackRefId = "local-track",
            currentTrackLiked = true,
        )

        assertTrue(result.hasActivePlayback)
        assertFalse(result.playPauseEnabled)
        assertTrue(result.liked)
    }

    private fun homeState(continueListening: HomeContinueUiItem?) = HomeScreenUiState(
        localMode = true,
        recommendationLoading = false,
        offlineFallback = false,
        releases = emptyList(),
        recommendations = emptyList(),
        continueListening = continueListening,
    )
}
