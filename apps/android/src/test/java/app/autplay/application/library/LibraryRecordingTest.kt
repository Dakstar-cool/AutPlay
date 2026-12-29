package app.autplay.application.library

import app.autplay.application.search.VaultSearchResult
import app.autplay.application.search.vaultQueue
import app.autplay.continuationTrackIds
import app.autplay.ui.core.LibraryFilter
import app.autplay.ui.core.LibrarySort
import app.autplay.ui.core.buildHomeScreenUiState
import app.autplay.ui.core.buildLibraryTrackSummaries
import app.autplay.ui.core.filterAndSortTracks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryRecordingTest {
    private val saved = CoreLibraryEntrySummary(
        "entry", "save", "Title", "Artist", 12L, "VAULT", false, true,
        serverProfileId = "profile", serverRecordingId = "recording",
    )
    private val liked = saved.copy(
        localLibraryEntryId = null, localUserTrackRefId = "favorite", title = "Alias",
        availabilityStatus = "PENDING", addedAtMs = 11L, loved = true, likedAtMs = 40L, genre = "Jazz",
    )

    @Test fun bestSourceKeepsAllOriginalActionsAndNewestLike() {
        val local = liked.copy(localUserTrackRefId = "local", addedAtMs = 9L, onDevice = true, likedAtMs = 10L, genre = null)
        val sources = listOf(saved, liked, local)
        val displayed = libraryRecordings(sources).single()
        assertEquals("local", displayed.localUserTrackRefId)
        assertEquals(12L, displayed.addedAtMs)
        assertEquals(40L, displayed.likedAtMs)
        assertEquals("Jazz", displayed.genre)
        assertTrue(displayed.loved)
        assertEquals(sources, displayed.sources)
        assertEquals("save", libraryRecordings(listOf(liked, saved)).single().localUserTrackRefId)
    }

    @Test fun titleCannotMergeUnknownDifferentRemovedOrForeignRecordings() {
        val rows = listOf(
            saved, saved.copy(localUserTrackRefId = "foreign", serverProfileId = "other"),
            saved.copy(localUserTrackRefId = "remix", serverRecordingId = "other"),
            saved.copy(localUserTrackRefId = "unknown", serverRecordingId = null),
            saved.copy(localUserTrackRefId = "unknown2", serverRecordingId = null),
            saved.copy(localUserTrackRefId = "removed", removed = true),
        )
        assertEquals(rows, libraryRecordings(rows))
    }

    @Test fun countersAndRecentCardsUseOneRecordingIncludingItsAliasActions() {
        val entries = libraryRecordings(listOf(saved, liked.copy(onDevice = true)))
        val tracks = buildLibraryTrackSummaries(entries, emptyList(), setOf("favorite"), true, "Untitled")
        val only = tracks.single()
        assertTrue(only.canRemove && only.loved && only.onDevice && only.downloaded)
        assertEquals("favorite", only.stableId)
        assertEquals(listOf("save"), only.aliasIds)
        for (filter in listOf(LibraryFilter.All, LibraryFilter.Loved, LibraryFilter.OnDevice, LibraryFilter.Downloaded)) {
            assertEquals(1, filterAndSortTracks(tracks, filter, LibrarySort.RecentlyAdded).size)
        }
        val recent = listOf(CoreHomeTrackSummary("save", "Title", "Artist", 12),
            CoreHomeTrackSummary("favorite", "Alias", "Artist", 11))
        val home = buildHomeScreenUiState(false, false, false, emptyList(), emptyList(), null,
            recent, recent, tracks, emptyList(), false, "Untitled")
        assertEquals("favorite", home.recentlyPlayed.single().id)
        assertEquals("favorite", home.recentlyAdded.single().id)
        assertTrue(home.likedTrackIds.containsAll(listOf("save", "favorite")))
    }

    @Test fun aliasSelectedFromHistoryReplacesTheSameRecordingInLibraryContinuation() {
        val next = saved.copy(localUserTrackRefId = "next", serverRecordingId = "next")
        val rows = libraryRecordings(listOf(saved, liked, next))
        assertEquals(listOf("favorite", "next"), continuationTrackIds("favorite", "USER", rows))
        assertEquals(listOf("save", "next"), continuationTrackIds("next", "LIBRARY", rows))
        assertEquals(listOf("favorite"), continuationTrackIds("favorite", "PLAYLIST", rows))
    }

    @Test fun vaultQueuePreservesSelectionOrPrefersOfflineAndKeepsUnknownRefs() {
        fun hit(id: String, recording: String?) =
            VaultSearchResult(id, id, "Title", "Artist", "LIBRARY", "VAULT", id, recordingId = recording)
        val vault = hit("vault", "a")
        val offline = hit("offline", "a")
        val first = hit("a", null)
        val second = hit("b", null)
        val hits = listOf(vault, first, offline, second, first)
        assertEquals(listOf(vault, first, second), hits.vaultQueue("vault", setOf("offline")))
        assertEquals(listOf(offline, first, second), hits.vaultQueue("a", setOf("offline")))
    }
}
