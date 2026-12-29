package app.autplay.ui.downloads

import androidx.work.WorkInfo
import app.autplay.application.download.DownloadIntentPresentation
import app.autplay.download.ArtistDownloadTarget
import app.autplay.download.PendingBatch
import app.autplay.download.pendingBatchTargets
import app.autplay.ui.AutPlayNavigationState
import app.autplay.ui.UiDestination
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LibraryDownloadsTest {
    private val artist = ActiveArtistDownload(
        ArtistDownloadTarget("op", "artist", "Artist", true, paused = false), running = true, progress = null)
    private val album = PendingBatch("album", "release", "Album", phone = false)

    @Test fun rapidRepeatPreservesThePlaylistOriginAndSettingsBackStack() {
        val nav = AutPlayNavigationState(UiDestination.NowPlaying, emptyList())
        nav.openLibraryDetail()
        repeat(2) { nav.navigate(UiDestination.Downloads) }
        assertEquals(listOf("now-playing", "library", "downloads"), nav.savedRoutes())
        nav.navigateBack()
        assertEquals(UiDestination.Library, nav.current)
        nav.navigate(UiDestination.Settings)
        nav.navigate(UiDestination.Downloads)
        nav.navigateBack()
        assertEquals(UiDestination.Settings, nav.current)
        nav.navigateBack()
        nav.navigateBack()
        assertEquals(UiDestination.NowPlaying, nav.current)
    }

    private fun status(vararg states: String, preparing: Set<String> = emptySet(),
        batches: List<BatchDownload> = emptyList(), artists: List<ActiveArtistDownload> = emptyList()) =
        libraryDownloadStatus(states.mapIndexed { i, state -> DownloadIntentPresentation("job-$i", "ref-$i", state) },
            preparing, batches, artists)

    @Test fun audioRecoveryAppearsBeforeAnyTransferIsCreatedAndDisappearsWhenFinished() {
        fun recovery(vararg states: WorkInfo.State) =
            libraryDownloadStatus(emptyList(), emptySet(), emptyList(), emptyList(), states.toList())
        assertEquals(DownloadStatus.Queued, recovery(WorkInfo.State.ENQUEUED))
        assertEquals(DownloadStatus.Finding, recovery(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING))
        assertNull(recovery(WorkInfo.State.SUCCEEDED, WorkInfo.State.CANCELLED, WorkInfo.State.FAILED))
    }

    @Test fun noDiscographyIsRequiredForTrackStatus() {
        assertNull(status())
        assertEquals(DownloadStatus.Requested, status(preparing = setOf("track")))
        for ((wire, label) in mapOf("REQUESTED" to DownloadStatus.Requested, "QUEUED" to DownloadStatus.Queued,
            "DOWNLOADING" to DownloadStatus.Running, "PAUSED" to DownloadStatus.Paused, "FAILED" to DownloadStatus.Failed)) {
            assertEquals(label, status(wire))
        }
        assertNull(status("COMPLETED", "CANCELLED"))
    }

    @Test fun olderRetryBeatsTheLaterCreatedFailureForTheSameTrack() {
        val newer = DownloadIntentPresentation("newer", "ref", "FAILED", updatedAtMs = 20)
        val older = DownloadIntentPresentation("older", "ref", "FAILED", updatedAtMs = 10)
        fun current(retry: DownloadIntentPresentation) = listOf(newer, retry).currentDownloadsByTrack().getValue("ref")
        assertEquals(newer, current(older))
        assertEquals(newer, current(older.copy(updatedAtMs = 20)))
        for ((wire, label) in mapOf("REQUESTED" to DownloadStatus.Requested, "QUEUED" to DownloadStatus.Queued,
            "DOWNLOADING" to DownloadStatus.Running, "PAUSED" to DownloadStatus.Paused, "COMPLETED" to null)) {
            val retry = older.copy(state = wire, updatedAtMs = 30)
            assertEquals("older", current(retry).transferId)
            assertEquals(label, libraryDownloadStatus(listOf(current(retry)), emptySet(), emptyList(), emptyList()))
        }
        val running = older.copy(state = "DOWNLOADING")
        assertEquals(running, current(running))
        val other = newer.copy(localUserTrackRefId = "other")
        assertEquals(mapOf("ref" to running, "other" to other),
            listOf(newer.copy(state = "PAUSED"), other, running).currentDownloadsByTrack())
    }

    @Test fun currentWorkTakesPrecedenceOverHistoryAndPreparation() {
        assertEquals(DownloadStatus.Running, status("FAILED", "PAUSED", "DOWNLOADING"))
        assertEquals(DownloadStatus.Running, status("FAILED", batches = listOf(BatchDownload(album, DownloadStatus.Running))))
        val track = PendingBatch("save", "library_track", null, phone = false, trackRef = "track")
        assertEquals(DownloadStatus.Queued, status(preparing = setOf("track"),
            batches = listOf(BatchDownload(track, DownloadStatus.Queued))))
        assertEquals(DownloadStatus.Failed, status(batches = listOf(BatchDownload(album, DownloadStatus.Failed))))
    }

    @Test fun discographyPauseWaitFailureAndCancellationAreNotActiveTransfers() {
        fun summary(item: ActiveArtistDownload) = status(artists = listOf(item))
        assertEquals(DownloadStatus.Running, summary(artist))
        assertEquals(DownloadStatus.Queued, summary(artist.copy(waitReason = "music_search_rate_limit")))
        assertEquals(DownloadStatus.Paused, summary(artist.copy(target = artist.target.copy(paused = true))))
        assertEquals(DownloadStatus.Cancelling, summary(artist.copy(target = artist.target.copy(cancelling = true))))
        assertEquals(DownloadStatus.Failed, summary(artist.copy(running = false, failed = true)))
    }

    @Test fun vaultAndPhoneStagesAreScopedToOneAccountAndNeverDuplicateArtistCards() {
        val values = mutableMapOf<String, Any>(
            "p:u:release:r:false" to "album", "album:collectionTitle" to "Album",
            "p:u:library_release:r2:false" to "other-album", "other-album:saved" to 0,
            "p:u:library_track:t:false" to "track", "p:u:full-discography:id:false" to "artist",
            "q:u:release:r:false" to "wrong-profile", "p:v:library_track:t:false" to "wrong-user",
        )
        fun pending() = pendingBatchTargets(values, "p", "u") { "phone-$it" }
        assertEquals(listOf(album, PendingBatch("track", "library_track", null, false, "t")), pending())
        values["album:saved"] = 3
        values["album:phone_requested"] = true
        values["track:saved"] = 1
        assertEquals(listOf(album.copy(operationId = "phone-album", phone = true)), pending())
        values["phone-album:saved"] = 0
        assertEquals(emptyList<PendingBatch>(), pending())
        values["phone-album:preparing"] = true
        assertEquals(listOf(album.copy(operationId = "phone-album", phone = true)), pending())
        values["album:phone_requested"] = false
        assertEquals(emptyList<PendingBatch>(), pending())
        values["album:phone_requested"] = true
        values.remove("phone-album:preparing")
        assertEquals(emptyList<PendingBatch>(), pending())
    }
}
