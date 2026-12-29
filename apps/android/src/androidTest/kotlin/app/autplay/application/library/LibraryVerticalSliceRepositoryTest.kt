package app.autplay.application.library

import android.os.SystemClock
import androidx.room3.withWriteTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.importing.ContentUriInspection
import app.autplay.application.importing.ContentUriInspector
import app.autplay.application.importing.ContentUriStatus
import app.autplay.application.search.LocalTrackSearchRepository
import app.autplay.application.download.DownloadIntentRepository
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.DownloadIntentEntity
import app.autplay.data.local.entity.PlaylistEntryEntity
import app.autplay.data.local.entity.RecordingProjectionEntity
import app.autplay.data.local.entity.ReleaseProjectionEntity
import app.autplay.data.local.entity.ReleaseTrackProjectionEntity
import app.autplay.data.local.entity.TrackSearchContentEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.domain.DeviceId
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import app.autplay.domain.library.PlaylistPositionKeys
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LibraryVerticalSliceRepositoryTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "p07-vertical-slice-test.db"
    private lateinit var database: AutPlayDatabase

    @Before fun setUp() { context.deleteDatabase(name); database = AutPlayDatabase.open(context, name) }
    @After fun tearDown() { database.close(); context.deleteDatabase(name) }

    @Test fun playbackFeedbackPreservesExclusionInBothRowAndImmutableIntent() = runBlocking {
        val ids = ids(810)
        LocalLibraryCommandRepository(database).add(AddLocalTrackCommand(null, ids.track, ids.entry, ids.change, "Taste", "Artist", 1))
        val repository = LibraryVerticalSliceRepository(database)
        repository.setPreference(null, ids.track, id(814), "NEUTRAL", true, null, 2)
        val original = checkNotNull(database.libraryDao().preference(ids.track.value))
        database.libraryDao().upsertPreference(original.copy(rating = 4))
        listOf("LIKED", "DISLIKED", "NEUTRAL").forEachIndexed { index, preference ->
            val change = id(815 + index)
            repository.setPlaybackPreference(null, ids.track, change, preference, null, 3L + index)
            assertEquals(preference, database.libraryDao().preference(ids.track.value)?.preference)
            assertEquals(true, database.libraryDao().preference(ids.track.value)?.excludedFromTaste)
            assertEquals(4, database.libraryDao().preference(ids.track.value)?.rating)
            val saved = database.libraryDao().preference(ids.track.value)
            val pending = database.journalDao().outboxCount()
            repository.setPlaybackPreference(null, ids.track, LocalId.random(), preference, null, 50)
            if (preference == "DISLIKED") {
                repository.setPlaybackPreference(null, ids.track, LocalId.random(), "NEUTRAL", null, 51, onlyIfLiked = true)
            }
            assertEquals(saved, database.libraryDao().preference(ids.track.value))
            assertEquals(pending, database.journalDao().outboxCount())
            assertTrue(database.journalDao().outbox(change.value)!!.payloadJson.contains("\"excluded_from_taste\":true"))
        }
        val before = database.libraryDao().preference(ids.track.value)
        val count = database.journalDao().outboxCount()
        val failing = LibraryVerticalSliceRepository(database, SliceFailureInjector { error("injected") })
        assertTrue(runCatching { failing.setPlaybackPreference(null, ids.track, id(818), "LIKED", null, 9) }.isFailure)
        assertEquals(before, database.libraryDao().preference(ids.track.value))
        assertEquals(count, database.journalDao().outboxCount())
    }

    @Test fun standaloneMutationRollsBackAggregateAndOutboxOnInjectedFailure() = runBlocking {
        val ids = ids(1)
        LocalLibraryCommandRepository(database).add(AddLocalTrackCommand(null, ids.track, ids.entry, ids.change, "Title", "Artist", 1))
        val failing = LibraryVerticalSliceRepository(database, SliceFailureInjector { throw IllegalStateException("injected") })
        runCatching { failing.removeLibrary(null, ids.entry, id(10), 2) }
        assertNull(database.libraryDao().entry(ids.entry.value)?.removedAtMs)
        assertEquals(1, database.journalDao().outboxCount()) // only the initial add
    }

    @Test fun offlineRemoveAndRestoreCommitAsDistinctAtomicIntents() = runBlocking {
        val ids = ids(10)
        LocalLibraryCommandRepository(database).add(
            AddLocalTrackCommand(null, ids.track, ids.entry, ids.change, "Title", "Artist", 1),
        )
        val repository = LibraryVerticalSliceRepository(database)
        val browse = CoreProductRepository(database)
        repository.removeLibrary(null, ids.entry, id(14), 2)
        assertEquals(2L, database.libraryDao().entry(ids.entry.value)?.removedAtMs)
        assertTrue(browse.libraryEntries(null).first().isEmpty())
        val removed = browse.removedLibraryEntries(null).first().single()
        assertEquals(ids.track.value, removed.localUserTrackRefId)
        assertEquals("Title", removed.title)
        assertTrue(removed.removed)
        assertTrue(browse.removedLibraryEntries("foreign-profile").first().isEmpty())
        repository.restoreLibrary(null, ids.entry, id(15), 3)
        assertNull(database.libraryDao().entry(ids.entry.value)?.removedAtMs)
        assertEquals(ids.track.value, browse.libraryEntries(null).first().single().localUserTrackRefId)
        assertTrue(browse.removedLibraryEntries(null).first().isEmpty())
        assertEquals(3, database.journalDao().outboxCount())
    }

    @Test fun everyP07AggregateUsesTheSharedRollbackBoundary() = runBlocking {
        val ids = ids(90)
        val regular = LibraryVerticalSliceRepository(database)
        LocalLibraryCommandRepository(database).add(
            AddLocalTrackCommand(null, ids.track, ids.entry, ids.change, "Title", "Artist", 1),
        )
        val failing = LibraryVerticalSliceRepository(
            database,
            SliceFailureInjector { throw IllegalStateException("injected") },
        )
        runCatching { failing.setPreference(null, ids.track, id(94), "LIKED", false, null, 2) }
        assertNull(database.libraryDao().preference(ids.track.value))
        val playlist = id(95)
        runCatching { failing.createPlaylist(null, playlist, id(96), "P", null, 3) }
        assertNull(database.playlistDao().playlist(playlist.value))
        regular.createPlaylist(null, playlist, id(97), "P", null, 4)
        val playlistEntry = id(98)
        runCatching {
            failing.addPlaylistEntry(null, playlist, playlistEntry, ids.track, id(99), null, null, 5)
        }
        assertNull(database.playlistDao().entry(playlistEntry.value))
        val listening = id(100)
        runCatching {
            failing.recordListening(null, listening, ids.track, 1, null, false, "ORGANIC", now = 6)
        }
        assertNull(database.historyDao().event(listening.value))
        val imported = id(101)
        runCatching {
            failing.importUri(
                null,
                imported,
                id(102),
                id(103),
                id(104),
                "Import",
                "Artist",
                ContentUriInspection(
                    "content://missing.autplay.test/audio/101",
                    ContentUriStatus.MISSING,
                    null,
                    null,
                ),
                false,
                7,
            )
        }
        assertNull(database.libraryDao().trackRef(imported.value))
        assertEquals(2, database.journalDao().outboxCount())
    }

    @Test fun boundPreferenceProducesOneJournalEventAndNoDuplicateInteractionFact() = runBlocking {
        val ids = ids(20)
        val binding = binding()
        LocalLibraryCommandRepository(database).add(AddLocalTrackCommand(binding, ids.track, ids.entry, ids.change, "Title", "Artist", 1))
        val attribution = "{\"recommendation_request_id\":\"00000000-0000-0000-0000-000000000201\",\"recording_id\":\"00000000-0000-0000-0000-000000000202\",\"source_rank\":1,\"source\":\"p07\",\"surface\":\"library\",\"future\":\"x\"}"
        val result = LibraryVerticalSliceRepository(database).setPreference(binding, ids.track, id(21), "LIKED", false, attribution, 2)
        assertTrue(result.journaled)
        assertEquals(2, database.journalDao().eventCount())
        assertEquals(0, database.journalDao().outboxCount())
        assertEquals("LIKED", database.libraryDao().preference(ids.track.value)?.preference)
        assertEquals(binding.serverProfileId.value, database.libraryDao().preference(ids.track.value)?.serverProfileId)
        assertEquals(
            listOf(ids.track.value),
            database.libraryDao().preferencesForProfile(binding.serverProfileId.value, 10).first()
                .filter { it.preference == "LIKED" }
                .map { it.localUserTrackRefId },
        )
    }

    @Test fun listeningUsesTheSameSpecializedAggregateAndEventId() = runBlocking {
        val ids = ids(30)
        LocalLibraryCommandRepository(database).add(AddLocalTrackCommand(null, ids.track, ids.entry, ids.change, "Title", "Artist", 1))
        val listeningId = id(31)
        val result = LibraryVerticalSliceRepository(database).recordListening(null, listeningId, ids.track, 100, 200, true, "ORGANIC", now = 2)
        assertEquals(listeningId, result.changeId)
        assertEquals(listeningId.value, database.historyDao().recent(1).first().first().listeningEventId)
        assertEquals(listeningId.value, database.journalDao().outbox(listeningId.value)?.aggregateLocalId)
    }

    @Test fun boundMutationsRejectForeignProfileAggregatesWithoutJournalWrites() = runBlocking {
        val ownerA = binding(200)
        val callerB = binding(210)
        val ids = ids(220)
        val repository = LibraryVerticalSliceRepository(database)
        LocalLibraryCommandRepository(database).add(
            AddLocalTrackCommand(ownerA, ids.track, ids.entry, ids.change, "Owner A", "Artist", 1),
        )
        val playlist = id(224)
        repository.createPlaylist(ownerA, playlist, id(225), "Owner A playlist", null, 2)
        val baselineEvents = database.journalDao().eventCount()

        val failures = listOf(
            runCatching { repository.setPreference(callerB, ids.track, id(226), "LIKED", false, null, 3) },
            runCatching { repository.removeLibrary(callerB, ids.entry, id(227), 4) },
            runCatching {
                repository.addPlaylistEntry(callerB, playlist, id(228), ids.track, id(229), null, null, 5)
            },
            runCatching {
                repository.recordListening(callerB, id(230), ids.track, 10, 100, false, "ORGANIC", now = 6)
            },
        )

        failures.forEach { result ->
            assertEquals(LocalSliceErrorCode.NOT_FOUND, (result.exceptionOrNull() as LocalSliceException).code)
        }
        assertNull(database.libraryDao().preference(ids.track.value))
        assertNull(database.libraryDao().entry(ids.entry.value)?.removedAtMs)
        assertEquals(0, database.playlistDao().activeEntryList(playlist.value, 10).size)
        assertEquals(baselineEvents, database.journalDao().eventCount())
    }

    @Test fun downloadPresentationAndOfflineIdsAreProfileScoped() = runBlocking {
        val ownerA = binding(240)
        val ownerB = binding(250)
        val a = ids(260)
        val b = ids(270)
        LocalLibraryCommandRepository(database).add(
            AddLocalTrackCommand(ownerA, a.track, a.entry, a.change, "A", "Artist", 1),
        )
        LocalLibraryCommandRepository(database).add(
            AddLocalTrackCommand(ownerB, b.track, b.entry, b.change, "B", "Artist", 2),
        )
        database.localAudioDao().upsertDownloadIntent(
            downloadIntent(id(280).value, a.track.value, ownerA.serverProfileId.value),
        )
        database.localAudioDao().upsertDownloadIntent(
            downloadIntent(id(281).value, b.track.value, ownerB.serverProfileId.value),
        )

        val presentation = DownloadIntentRepository(context, database)
            .observePresentation(ownerB.serverProfileId.value)
            .first()
        val downloaded = CoreProductRepository(database)
            .downloadedTrackIds(ownerB.serverProfileId.value)
            .first()

        assertEquals(listOf(b.track.value), presentation.map { it.localUserTrackRefId })
        assertEquals(setOf(b.track.value), downloaded)
    }

    @Test fun coreProductListProjectionsAreOwnerScopedAndPresentationSafe() = runBlocking {
        val ownerA = binding(290)
        val ownerB = binding(300)
        val a = ids(310)
        val b = ids(320)
        LocalLibraryCommandRepository(database).add(
            AddLocalTrackCommand(ownerA, a.track, a.entry, a.change, "Owner A", "Artist A", 1),
        )
        LocalLibraryCommandRepository(database).add(
            AddLocalTrackCommand(ownerB, b.track, b.entry, b.change, "Owner B", "Artist B", 2),
        )
        val slice = LibraryVerticalSliceRepository(database)
        slice.createPlaylist(ownerA, id(330), id(331), "Playlist A", null, 3)
        slice.createPlaylist(ownerB, id(332), id(333), "Playlist B", null, 4)
        slice.recordListening(ownerB, id(334), b.track, 0, 100, true, "ORGANIC", now = 5)

        val product = CoreProductRepository(database)
        val entries = product.libraryEntries(ownerB.serverProfileId.value).first()
        val playlists = product.playlists(ownerB.serverProfileId.value).first()
        val historyCount = product.historyCount(ownerB.serverProfileId.value).first()

        assertEquals(listOf(b.track.value), entries.map { it.localUserTrackRefId })
        assertEquals(listOf("Owner B"), entries.map { it.title })
        assertEquals(listOf(id(332).value), playlists.map { it.stableId })
        assertEquals(1, historyCount)
    }

    @Test fun libraryIncludesPersistedLikesBeyondRecentEntriesAndWithoutMembership() = runBlocking {
        val owner = binding(900)
        val profile = owner.serverProfileId.value
        val old = ids(910)
        val recent = ids(920)
        val withoutEntry = id(930)
        val other = binding(940)
        val foreignTrack = id(950)
        val commands = LocalLibraryCommandRepository(database)
        commands.add(AddLocalTrackCommand(owner, old.track, old.entry, old.change, "Old", "Artist", 1))
        commands.add(AddLocalTrackCommand(owner, recent.track, recent.entry, recent.change, "Recent", "Artist", 2))
        val ref = requireNotNull(database.libraryDao().trackRef(old.track.value))
        database.libraryDao().upsertTrackRef(ref.copy(localUserTrackRefId = withoutEntry.value, rawTitle = "From player"))
        database.libraryDao().upsertTrackRef(ref.copy(localUserTrackRefId = foreignTrack.value, serverProfileId = other.serverProfileId.value))
        val slice = LibraryVerticalSliceRepository(database)
        slice.setPlaybackPreference(owner, old.track, id(961), "LIKED", null, 3)
        slice.setPlaybackPreference(owner, withoutEntry, id(962), "LIKED", null, 4)
        slice.setPlaybackPreference(other, foreignTrack, id(963), "LIKED", null, 5)
        slice.setPlaybackPreference(owner, recent.track, id(964), "DISLIKED", null, 6)

        database.close()
        database = AutPlayDatabase.open(context, name)
        val product = CoreProductRepository(database)
        val library = product.libraryEntries(profile, limit = 1).first()
        assertEquals(listOf(withoutEntry.value, recent.track.value, old.track.value), library.map { it.localUserTrackRefId })
        assertEquals(listOf("From player", "Old"), library.filter { it.loved }.map { it.title })
        assertNull(library.first().localLibraryEntryId)
        assertEquals("LIKED", product.trackPreference(profile, old.track.value).first())
        assertNull(product.trackPreference(other.serverProfileId.value, old.track.value).first())

        val reopened = LibraryVerticalSliceRepository(database)
        reopened.setPlaybackPreference(owner, withoutEntry, id(965), "NEUTRAL", null, 7)
        reopened.setPlaybackPreference(owner, recent.track, id(966), "LIKED", null, 8)
        assertEquals(listOf(recent.track.value, old.track.value),
            product.libraryEntries(profile, limit = 1).first().filter { it.loved }.map { it.localUserTrackRefId })
        reopened.setPlaybackPreference(owner, recent.track, id(967), "NEUTRAL", null, 9)
        val remaining = product.libraryEntries(profile, limit = 1).first()
        assertEquals(2, remaining.size)
        assertEquals(listOf(old.track.value), remaining.filter { it.loved }.map { it.localUserTrackRefId })
    }

    @Test fun confirmedRecordingGroupsPersonalSourcesWithoutChangingThePlaylistOrLosingLikes() = runBlocking {
        val owner = binding(970)
        val profile = owner.serverProfileId.value
        val saved = ids(980)
        val alias = id(990)
        val dao = database.libraryDao()
        LocalLibraryCommandRepository(database).add(
            AddLocalTrackCommand(owner, saved.track, saved.entry, saved.change, "Saved", "Artist", 1))
        val entry = checkNotNull(dao.entry(saved.entry.value))
        dao.upsertEntry(entry.copy(source = "SEARCH", availabilityStatus = "VAULT"))
        val ref = checkNotNull(dao.trackRef(saved.track.value)).copy(
            serverUserTrackRefId = id(991).value, serverRecordingId = id(992).value, resolutionStatus = "RESOLVED")
        val other = ref.copy(localUserTrackRefId = alias.value, serverUserTrackRefId = id(993).value)
        dao.upsertTrackRef(ref)
        dao.upsertTrackRef(other)
        val slice = LibraryVerticalSliceRepository(database)
        slice.setPlaybackPreference(owner, alias, LocalId.random(), "LIKED", null, 2)
        val playlist = id(994)
        slice.createPlaylist(owner, playlist, LocalId.random(), "Manual", null, 3)
        repeat(2) { slice.addPlaylistEntry(owner, playlist, LocalId.random(), alias, LocalId.random(), null, null, 4) }
        val library = CoreProductRepository(database)
        suspend fun row() = library.libraryEntries(profile).first().single()
        val displayed = row()
        assertTrue(displayed.loved && displayed.includes(alias.value))
        assertEquals(saved.track.value, displayed.localUserTrackRefId)
        assertEquals(1, dao.collectionWaveCandidates(profile, true, 10).size)
        assertTrue(dao.nextPlayableLibraryTracks(profile, saved.track.value, true).isEmpty())

        dao.upsertTrackRef(other.copy(resolutionStatus = "UNRESOLVED"))
        assertEquals(2, library.libraryEntries(profile).first().size)
        assertTrue(runCatching { slice.removeRecordingSelection(owner, displayed, true, 5) }.isFailure)
        assertEquals("LIKED", dao.preference(alias.value)?.preference)
        dao.upsertTrackRef(other)
        slice.setPreference(owner, saved.track, LocalId.random(), "LIKED", true, null, 6)
        slice.removeRecordingSelection(owner, row(), true, 6)
        assertEquals("NEUTRAL", dao.preference(alias.value)?.preference)
        assertEquals("NEUTRAL", dao.preference(saved.track.value)?.preference)
        assertTrue(checkNotNull(dao.preference(saved.track.value)).excludedFromTaste)
        assertNull(dao.entry(saved.entry.value)?.removedAtMs)
        slice.setPlaybackPreference(owner, alias, LocalId.random(), "LIKED", null, 7)
        slice.removeRecordingSelection(owner, row(), false, 8)
        assertEquals(8L, dao.entry(saved.entry.value)?.removedAtMs)
        assertTrue(row().loved)
        assertEquals(alias.value, row().localUserTrackRefId)
        assertEquals(2, library.playlistOrder(playlist.value, profile).size)
        assertEquals(saved.track.value, library.removedLibraryEntries(profile).first().single().localUserTrackRefId)
    }

    @Test fun myMusicKeepsEachIndependentSaveUntilItsLastReasonIsRemoved() = runBlocking {
        val owner = binding(970)
        val profile = owner.serverProfileId.value
        val saved = ids(980)
        val other = id(990)
        val commands = LocalLibraryCommandRepository(database)
        commands.add(AddLocalTrackCommand(owner, saved.track, saved.entry, saved.change, "Saved", "Vault artist", 1))
        val dao = database.libraryDao()
        val libraryEntry = requireNotNull(dao.entry(saved.entry.value))
        dao.upsertEntry(libraryEntry.copy(source = "SEARCH", availabilityStatus = "VAULT"))
        val ref = requireNotNull(dao.trackRef(saved.track.value))
        dao.upsertTrackRef(ref.copy(localUserTrackRefId = other.value, rawTitle = "Wave", rawArtist = "Playlist artist"))

        val library = CoreProductRepository(database)
        val slice = LibraryVerticalSliceRepository(database)
        val artists = app.autplay.application.artist.RoomArtistCatalogPort(database)
        suspend fun tracks() = library.libraryEntries(profile).first().map { it.localUserTrackRefId }.toSet()
        suspend fun names() = artists.browse(owner.serverProfileId, 20).map { it.name }.toSet()
        assertEquals(setOf(saved.track.value), tracks())
        slice.setPlaybackPreference(owner, other, id(991), "LIKED", null, 2)
        assertEquals(setOf(saved.track.value, other.value), tracks())
        slice.setPlaybackPreference(owner, other, id(992), "NEUTRAL", null, 3)
        assertEquals(setOf(saved.track.value), tracks())
        assertEquals(setOf("Vault artist"), names())

        val lists = listOf(id(993), id(994))
        val entries = listOf(id(995), id(996))
        lists.forEachIndexed { index, playlist ->
            slice.createPlaylist(owner, playlist, LocalId.random(), "Manual $index", null, 4)
            slice.addPlaylistEntry(owner, playlist, entries[index], other, LocalId.random(), null, null, 5)
        }
        slice.setPlaybackPreference(owner, other, LocalId.random(), "LIKED", null, 6)
        slice.setPlaybackPreference(owner, other, LocalId.random(), "NEUTRAL", null, 7)
        slice.setPlaybackPreference(owner, saved.track, LocalId.random(), "LIKED", null, 8)
        slice.setPlaybackPreference(owner, saved.track, LocalId.random(), "NEUTRAL", null, 9)
        assertEquals(setOf(saved.track.value, other.value), tracks())
        assertEquals(2, library.libraryEntries(profile).first().size)
        assertEquals(setOf("Vault artist", "Playlist artist"), names())
        slice.removePlaylistEntry(owner, entries.first(), LocalId.random(), 10)
        assertTrue(other.value in tracks())
        slice.deletePlaylist(owner, lists.last(), LocalId.random(), 11)
        assertEquals(setOf(saved.track.value), tracks())
        assertEquals(setOf("Vault artist"), names())

        slice.setPlaybackPreference(owner, saved.track, LocalId.random(), "LIKED", null, 12)
        slice.removeLibrary(owner, saved.entry, LocalId.random(), 13)
        assertEquals(setOf(saved.track.value), tracks())
        slice.setPlaybackPreference(owner, saved.track, LocalId.random(), "NEUTRAL", null, 14)
        assertTrue(tracks().isEmpty())
    }

    @Test fun coreProductDetailsRejectForeignProfileTargets() = runBlocking {
        val ownerA = binding(340)
        val ownerB = binding(350)
        val owned = ids(360)
        LocalLibraryCommandRepository(database).add(
            AddLocalTrackCommand(ownerA, owned.track, owned.entry, owned.change, "Owned title", "Owned artist", 1),
        )
        val playlist = id(370)
        val slice = LibraryVerticalSliceRepository(database)
        slice.createPlaylist(ownerA, playlist, id(371), "Owned playlist", null, 2)
        slice.addPlaylistEntry(ownerA, playlist, id(372), owned.track, id(373), null, null, 3)

        val recordingId = id(374).value
        val releaseId = id(375).value
        database.catalogProjectionDao().upsertRecordings(
            listOf(
                RecordingProjectionEntity(
                    localRecordingId = recordingId,
                    serverRecordingId = null,
                    redirectServerRecordingId = null,
                    title = "Owned title",
                    normalizedTitle = "owned title",
                    displayArtist = "Owned artist",
                    normalizedArtist = "owned artist",
                    artistCreditJson = "[]",
                    durationMs = 180_000,
                    recordingKind = "TRACK",
                    versionText = null,
                    explicitState = 0,
                    artworkRef = null,
                    catalogVersion = 1,
                    projectionUpdatedAtMs = 4,
                ),
            ),
        )
        database.catalogProjectionDao().upsertReleases(
            listOf(
                ReleaseProjectionEntity(
                    localReleaseId = releaseId,
                    serverReleaseId = null,
                    serverReleaseGroupId = null,
                    title = "Owned release",
                    displayArtist = "Owned artist",
                    releaseDateText = "2026",
                    releaseType = "ALBUM",
                    artworkRef = null,
                    catalogVersion = 1,
                    projectionUpdatedAtMs = 4,
                    isDeleted = false,
                ),
            ),
        )
        database.catalogProjectionDao().upsertReleaseTracks(
            listOf(
                ReleaseTrackProjectionEntity(
                    localReleaseTrackId = id(376).value,
                    serverReleaseTrackId = null,
                    localReleaseId = releaseId,
                    localRecordingId = recordingId,
                    mediumPosition = 1,
                    sequenceNo = 1,
                    numberText = "1",
                    creditedTitle = "Owned title",
                    creditedArtist = "Owned artist",
                    durationMs = 180_000,
                ),
            ),
        )
        val track = requireNotNull(database.libraryDao().trackRef(owned.track.value))
        database.libraryDao().upsertTrackRef(track.copy(localRecordingId = recordingId))

        val product = CoreProductRepository(database)
        assertNull(product.trackDetail(owned.track.value, ownerB.serverProfileId.value))
        assertNull(product.playlistDetail(playlist.value, ownerB.serverProfileId.value))
        assertNull(product.releaseDetail(releaseId, ownerB.serverProfileId.value))
        assertEquals(owned.track.value, product.trackDetail(owned.track.value, ownerA.serverProfileId.value)?.localUserTrackRefId)
        assertEquals(playlist.value, product.playlistDetail(playlist.value, ownerA.serverProfileId.value)?.localPlaylistId)
        assertEquals(releaseId, product.releaseDetail(releaseId, ownerA.serverProfileId.value)?.localReleaseId)
    }

    @Test fun importedUriCreatesUnresolvedIntentAndIsSearchable() = runBlocking {
        val repository = LibraryVerticalSliceRepository(database)
        val track = id(40)
        repository.importUri(null, track, id(41), id(42), id(43), "Cyrillic Импорт", "Artist", ContentUriInspection("content://test.provider/audio/40", ContentUriStatus.MISSING, "track.mp3", 1), false, 1)
        assertEquals("UNRESOLVED", database.libraryDao().trackRef(track.value)?.resolutionStatus)
        assertEquals("NOT_FOUND", database.libraryDao().entry(id(41).value)?.availabilityStatus)
        assertEquals(listOf(track.value), LocalTrackSearchRepository(database).search("Импорт").map { it.localUserTrackRefId })
    }

    @Test fun revokedContentPermissionIsARepairableState() {
        val testPackageName = InstrumentationRegistry.getInstrumentation().context.packageName
        val inspection = ContentUriInspector(context.contentResolver).inspect(
            "content://$testPackageName.revoked/audio/1",
        )
        assertEquals(ContentUriStatus.PERMISSION_REVOKED, inspection.status)
    }

    @Test fun firstPlaylistAndTrackCommitTogetherAndReplayAfterReopen() = runBlocking {
        val ids = ids(50)
        val playlist = id(54)
        val owner = binding()
        LocalLibraryCommandRepository(database).add(AddLocalTrackCommand(owner, ids.track, ids.entry, ids.change, "BASS PESADÃO", "SVRGN & RAGETRAIN", 1))
        var writes = 0
        val failing = LibraryVerticalSliceRepository(database, SliceFailureInjector {
            if (++writes == 2) error("interrupted")
        })
        assertTrue(runCatching { failing.createPlaylistWithTrack(owner, playlist, "First", null, ids.track, 2) }.isFailure)
        assertNull(database.playlistDao().playlist(playlist.value))
        LibraryVerticalSliceRepository(database).createPlaylistWithTrack(owner, playlist, "First", null, ids.track, 3)
        database.close()
        database = AutPlayDatabase.open(context, name)
        val repository = LibraryVerticalSliceRepository(database)
        repository.createPlaylistWithTrack(owner, playlist, "First", null, ids.track, 4)
        val first = database.playlistDao().activeEntryList(playlist.value, 10).single()
        repository.addPlaylistEntry(owner, playlist, id(58), ids.track, id(59), null, null, 5)
        val rows = database.playlistDao().activeEntryList(playlist.value, 10)
        assertEquals(listOf(first.localPlaylistEntryId, id(58).value), rows.map { it.localPlaylistEntryId })
        assertEquals("PRIVATE", database.playlistDao().playlist(playlist.value)?.visibility)
    }

    @Test fun duplicatePlaylistEntriesRemainDistinctAcrossReorder() = runBlocking {
        val ids = ids(50)
        LocalLibraryCommandRepository(database).add(AddLocalTrackCommand(null, ids.track, ids.entry, ids.change, "Title", "Artist", 1))
        val repository = LibraryVerticalSliceRepository(database)
        val playlist = id(54)
        repository.createPlaylist(null, playlist, id(55), "P", null, 2)
        repository.addPlaylistEntry(null, playlist, id(56), ids.track, id(57), null, null, 3)
        repository.addPlaylistEntry(null, playlist, id(58), ids.track, id(59), null, null, 4)
        repository.reorderPlaylistEntry(null, id(58), id(56), id(60), 5)
        val entries = database.playlistDao().activeEntryList(playlist.value, 10)
        assertEquals(2, entries.size)
        assertEquals(ids.track.value, entries[0].localUserTrackRefId)
        assertEquals(ids.track.value, entries[1].localUserTrackRefId)
        assertTrue(entries[0].activePositionKey!! < entries[1].activePositionKey!!)
        val detail = requireNotNull(CoreProductRepository(database).playlistDetail(playlist.value, null))
        assertEquals(entries.map { it.localPlaylistEntryId }, detail.entries.map { it.localPlaylistEntryId })
        assertEquals(2, detail.entries.map { it.localPlaylistEntryId }.distinct().size)
        assertEquals(listOf(ids.track.value, ids.track.value), detail.entries.map { it.localUserTrackRefId })
        val addPayload = requireNotNull(database.journalDao().outbox(id(59).value)).payloadJson
        assertTrue(addPayload.contains("\"local_playlist_id\":\"${playlist.value}\""))
        assertTrue(addPayload.contains("\"before_local_playlist_entry_id\":null"))
        assertEquals(listOf(id(58).value, id(56).value), detail.entries.map { it.localPlaylistEntryId })
        repository.removePlaylistEntry(null, id(58), id(61), 6)
        database.close()
        database = AutPlayDatabase.open(context, name)
        val reopened = requireNotNull(CoreProductRepository(database).playlistDetail(playlist.value, null))
        assertEquals(id(56).value, reopened.entries.single().localPlaylistEntryId)
        assertEquals(ids.track.value, reopened.entries.single().localUserTrackRefId)
    }

    @Test fun organicAndAttributedOwningEventsRemainDistinctAfterRestart() = runBlocking {
        val ids = ids(110)
        val repository = LibraryVerticalSliceRepository(database)
        LocalLibraryCommandRepository(database).add(
            AddLocalTrackCommand(null, ids.track, ids.entry, ids.change, "Title", "Artist", 1),
        )
        repository.setPreference(null, ids.track, id(114), "LIKED", false, null, 2)
        repository.setPreference(null, ids.track, id(115), "LIKED", false, attribution(115), 3)
        val playlist = id(116)
        repository.createPlaylist(null, playlist, id(117), "P", null, 4)
        repository.addPlaylistEntry(null, playlist, id(118), ids.track, id(119), null, null, 5)
        repository.addPlaylistEntry(
            null,
            playlist,
            id(120),
            ids.track,
            id(121),
            null,
            attribution(121),
            6,
        )

        database.close()
        database = AutPlayDatabase.open(context, name)
        val organicPreference = requireNotNull(database.journalDao().outbox(id(114).value))
        val attributedPreference = requireNotNull(database.journalDao().outbox(id(115).value))
        val organicPlaylist = requireNotNull(database.journalDao().outbox(id(119).value))
        val attributedPlaylist = requireNotNull(database.journalDao().outbox(id(121).value))
        assertTrue(!organicPreference.payloadJson.contains("recommendation_request_id"))
        assertTrue(attributedPreference.payloadJson.contains("recommendation_request_id"))
        assertTrue(!organicPlaylist.payloadJson.contains("recommendation_request_id"))
        assertTrue(attributedPlaylist.payloadJson.contains("recommendation_request_id"))
        assertEquals(6, database.journalDao().outboxCount())
    }

    @Test fun largeSearchAndPlaylistQueriesMeetApi26Baseline() = runBlocking {
        val ids = ids(70)
        LocalLibraryCommandRepository(database).add(
            AddLocalTrackCommand(null, ids.track, ids.entry, ids.change, "Benchmark anchor", "Artist", 1),
        )
        val repository = LibraryVerticalSliceRepository(database)
        val playlist = id(74)
        repository.createPlaylist(null, playlist, id(75), "Benchmark", null, 2)
        database.withWriteTransaction {
            database.libraryDao().upsertTrackRefs(
                (0 until 1_000).map { index ->
                    UserTrackRefEntity(
                        localUserTrackRefId = id(40_000 + index).value,
                        serverUserTrackRefId = null,
                        localRecordingId = null,
                        serverRecordingId = null,
                        resolutionStatus = "UNRESOLVED",
                        rawTitle = "Playlist track $index",
                        rawArtist = "Artist",
                        rawAlbum = null,
                        rawDurationMs = null,
                        resolutionConfidence = null,
                        syncState = "LOCAL_ONLY",
                        serverRowVersion = null,
                        lastLocalSequence = 0,
                        createdAtMs = 3,
                        updatedAtMs = 3,
                        deletedAtMs = null,
                    )
                },
            )
            database.searchDao().insertContents(
                (0 until 10_000).map { index ->
                    TrackSearchContentEntity(
                        localUserTrackRefId = id(10_000 + index).value,
                        title = "Benchmark track $index",
                        artist = "Artist",
                        album = null,
                        aliases = null,
                        transliterations = null,
                    )
                },
            )
            database.playlistDao().upsertEntries(
                (0 until 1_000).map { index ->
                    val key = PlaylistPositionKeys.initial(index)
                    PlaylistEntryEntity(
                        localPlaylistEntryId = id(30_000 + index).value,
                        serverPlaylistEntryId = null,
                        localPlaylistId = playlist.value,
                        localUserTrackRefId = id(40_000 + index).value,
                        positionKey = key,
                        activePositionKey = key,
                        sourcePosition = index.toLong(),
                        addedAtMs = 3,
                        syncState = "LOCAL_ONLY",
                        serverRowVersion = null,
                        lastLocalSequence = 0,
                        removedAtMs = null,
                    )
                },
            )
        }

        database.searchDao().search("\"benchmark\"*", 50)
        database.playlistDao().activeEntryList(playlist.value, 1_000)
        val detail = requireNotNull(CoreProductRepository(database).playlistDetail(playlist.value, null))
        assertEquals(1_000, detail.entries.size)
        assertEquals(1_000, detail.entries.map { it.localUserTrackRefId }.distinct().size)
        val searchSamples = DoubleArray(30)
        val playlistSamples = DoubleArray(30)
        repeat(30) { sample ->
            val searchStart = SystemClock.elapsedRealtimeNanos()
            val search = database.searchDao().search("\"benchmark\"*", 50)
            searchSamples[sample] = (SystemClock.elapsedRealtimeNanos() - searchStart) / 1_000_000.0
            val playlistStart = SystemClock.elapsedRealtimeNanos()
            val entries = database.playlistDao().activeEntryList(playlist.value, 1_000)
            playlistSamples[sample] = (SystemClock.elapsedRealtimeNanos() - playlistStart) / 1_000_000.0
            assertEquals(50, search.size)
            assertEquals(1_000, entries.size)
        }
        val searchP50 = percentile(searchSamples, 0.50)
        val searchP95 = percentile(searchSamples, 0.95)
        val searchP99 = percentile(searchSamples, 0.99)
        val playlistP50 = percentile(playlistSamples, 0.50)
        val playlistP95 = percentile(playlistSamples, 0.95)
        val playlistP99 = percentile(playlistSamples, 0.99)
        println(
            "P14_ANDROID_PERFORMANCE search_p50_ms=$searchP50 search_p95_ms=$searchP95 " +
                "search_p99_ms=$searchP99 playlist_p50_ms=$playlistP50 " +
                "playlist_p95_ms=$playlistP95 playlist_p99_ms=$playlistP99",
        )
        assertTrue("FTS top-50 p95 took ${searchP95}ms", searchP95 <= 150.0)
        assertTrue("Playlist 1,000 p95 took ${playlistP95}ms", playlistP95 <= 150.0)
    }

    private data class Ids(val track: LocalId, val entry: LocalId, val change: LocalId)
    private fun ids(seed: Int) = Ids(id(seed), id(seed + 1), id(seed + 2))
    private fun id(seed: Int) = LocalId(UUID(0, seed.toLong()).toString())
    private fun downloadIntent(intentId: String, trackId: String, profileId: String) = DownloadIntentEntity(
        downloadIntentId = intentId,
        localUserTrackRefId = trackId,
        serverAudioVariantId = id(290).value,
        media3DownloadId = "download-$intentId",
        desiredStorageClass = "USER_DOWNLOAD",
        qualityPolicy = "BEST_AVAILABLE",
        sourcePolicy = "VAULT_ONLY",
        state = "COMPLETED",
        failureCode = null,
        createdAtMs = 1,
        updatedAtMs = 1,
        completedAtMs = 1,
        serverProfileId = profileId,
    )
    private fun binding(seed: Int = 100) = ClientEventBinding(
        UserId(UUID(0, seed.toLong()).toString()),
        DeviceId(UUID(0, (seed + 1).toLong()).toString()),
        ServerProfileId(UUID(0, (seed + 2).toLong()).toString()),
    )
    private fun attribution(seed: Int): String =
        "{\"recommendation_request_id\":\"${UUID(0, seed.toLong())}\",\"recording_id\":\"${UUID(1, seed.toLong())}\",\"source_rank\":1,\"source\":\"p07\",\"surface\":\"library\"}"
    private fun percentile(samples: DoubleArray, fraction: Double): Double {
        val sorted = samples.sorted()
        val index = kotlin.math.ceil(sorted.size * fraction).toInt().coerceIn(1, sorted.size) - 1
        return sorted[index]
    }
}
