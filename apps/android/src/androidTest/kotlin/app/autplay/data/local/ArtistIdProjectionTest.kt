package app.autplay.data.local

import androidx.room3.withWriteTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.autplay.ArtistPageCache
import app.autplay.application.artist.ArtistId
import app.autplay.application.artist.ArtistKey
import app.autplay.application.artist.ArtistLocalTarget
import app.autplay.application.artist.RoomArtistCatalogPort
import app.autplay.application.library.CoreProductRepository
import app.autplay.data.local.entity.ArtistCreditNameProjectionEntity
import app.autplay.data.local.entity.ArtistCreditProjectionEntity
import app.autplay.data.local.entity.ArtistProjectionEntity
import app.autplay.data.local.entity.CatalogArtistCreditLinkEntity
import app.autplay.data.local.entity.CatalogArtistCreditLinkOwnerEntity
import app.autplay.data.local.entity.RecordingProjectionEntity
import app.autplay.data.local.entity.ReleaseProjectionEntity
import app.autplay.data.local.entity.ReleaseTrackProjectionEntity
import app.autplay.data.local.entity.TrackMetadataEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.domain.ServerId
import app.autplay.domain.ServerProfileId
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ArtistIdProjectionTest {
    @Test fun distinctNamesOrderedUnknownMembersEmptyAndLinksRemainProfileScoped() = runBlocking {
        val db = AutPlayDatabase.open(ApplicationProvider.getApplicationContext(), "artist-projection-${System.nanoTime()}.db")
        try {
            val dao = db.catalogProjectionDao()
            dao.upsertArtists(listOf(
                ArtistProjectionEntity("a1", "p1", "artist-1", "Same", null, "UNKNOWN_TYPE", null, null, "UNKNOWN_STATUS", 2, 2),
                ArtistProjectionEntity("a2", "p1", "artist-2", "Same", null, null, null, null, null, 1, 1),
            ))
            dao.upsertArtistCredits(listOf(ArtistCreditProjectionEntity("c1", "p1", "credit-1", "Same feat. Guest", 2, 2)))
            dao.upsertArtistCreditNames(listOf(
                ArtistCreditNameProjectionEntity("n2", "p1", "credit-1", "artist-2", 2, "Guest", "", "FUTURE_ROLE"),
                ArtistCreditNameProjectionEntity("n1", "p1", "credit-1", "artist-1", 1, "Same", " feat. ", "PRIMARY"),
            ))
            dao.upsertArtistCredits(listOf(ArtistCreditProjectionEntity("empty", "p1", "credit-empty", "Legacy", 1, 1)))
            val scope = "a".repeat(64)
            dao.upsertArtistCreditLinks(listOf(
                CatalogArtistCreditLinkEntity("l1", "p1", "RECORDING", "recording-1", "credit-1", scope, 1, 0, true, 2, 0, 2),
                CatalogArtistCreditLinkEntity("l2", "p1", "RELEASE", "release-1", "credit-1", scope, 1, 0, true, 2, 0, 2),
                CatalogArtistCreditLinkEntity("l3", "p2", "RECORDING", "recording-1", "credit-other", scope, 1, 0, true, 1, 0, 1),
            ))
            assertEquals(listOf(1, 2), dao.namesForCredit("p1", "credit-1", 10).map { it.position })
            assertEquals("FUTURE_ROLE", dao.namesForCredit("p1", "credit-1", 10)[1].role)
            assertEquals(0, dao.namesForCredit("p1", "credit-empty", 10).size)
            assertEquals("credit-1", dao.artistCreditLink("p1", "RECORDING", "recording-1")?.serverArtistCreditId)
            assertEquals("credit-1", dao.artistCreditLink("p1", "RELEASE", "release-1")?.serverArtistCreditId)
            assertNull(dao.artistCredit("p2", "credit-1"))
        } finally { db.close() }
    }

    @Test fun legacyTsoiAndKinoCreditLinksToBothExistingSoloPages(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val databaseName = "legacy-credit-${System.nanoTime()}.db"
        val db = AutPlayDatabase.open(context, databaseName)
        try {
            val catalog = db.catalogProjectionDao()
            val profile = ServerProfileId(PROFILE_ONE)
            val port = RoomArtistCatalogPort(db)
            val names = listOf("Виктор Цой", "Кино", "Виктор Цой/группа Кино")
            // Sona's fresh-catalog UUIDv5 values for the two different MusicBrainz artists.
            // Existing catalogs can map these MBIDs to different server IDs.
            val ids = listOf("b60d0f5c-50ea-5fb9-a10b-779507ef61f0", "ad477f01-74b1-5a0b-a609-60eead48be98")
            val recordings = listOf(RECORDING_ONE, RECORDING_TWO, RECORDING_PRIVATE)
            for ((i, performer) in names.withIndex()) {
                catalog.upsertRecordings(listOf(recording("r$i", recordings[i], "Song $i")
                    .copy(displayArtist = performer, normalizedArtist = performer.lowercase())))
                db.libraryDao().upsertTrackRef(track("t$i", "r$i", recordings[i], PROFILE_ONE)
                    .copy(rawArtist = performer, rawTitle = "Song $i"))
                if (i == 2) continue // Old recording with only its original tag.
                val id = ids[i]
                val creditId = listOf(CREDIT_ONE, CREDIT_TWO)[i]
                val scope = listOf(SCOPE_ONE, SCOPE_TWO)[i]
                catalog.upsertArtists(listOf(artist("a$i", PROFILE_ONE, id, performer, null).copy(identityStatus = "ACTIVE")))
                catalog.upsertArtistCredits(listOf(credit("c$i", PROFILE_ONE, creditId, performer)))
                catalog.upsertArtistCreditNames(listOf(name("n$i", PROFILE_ONE, creditId, id, performer)))
                catalog.upsertArtistCreditLinks(listOf(link("l$i", PROFILE_ONE, "RECORDING", recordings[i], creditId, scope)))
                catalog.upsertArtistCreditLinkOwners(listOf(owner("o$i", PROFILE_ONE, "RECORDING", recordings[i], scope, recordings[i])))
            }
            suspend fun verifySharedRecording() {
                val links = port.observeTrackArtists(profile, "t2").first()
                assertEquals(ids, links.map { it.key.artistId.value })
                assertEquals(names.take(2), links.map { it.name })
                for ((i, link) in links.withIndex()) {
                    assertEquals(link.key, port.search(profile, names[i]).first().single().key)
                    assertEquals(listOf(link.key), port.observeTrackArtists(profile, "t$i").first().map { it.key })
                    val rows = port.allAppearances(link.key)
                    val appearances = rows.mapNotNull { it.localTarget as? ArtistLocalTarget.Track }
                    assertEquals(2, appearances.size)
                    assertEquals(setOf("t$i", "t2"), appearances.map { it.localUserTrackRefId }.toSet())
                    val joint = rows.single { it.localTarget == ArtistLocalTarget.Track("t2") }
                    assertEquals(links.map { it.key }, joint.performers.map { it.key })
                }
            }
            verifySharedRecording()

            val provisional = artist("a2", PROFILE_ONE, ARTIST_PRIVATE, names[2], null).copy(identityStatus = "PROVISIONAL")
            val member = name("n2", PROFILE_ONE, CREDIT_PRIVATE, ARTIST_PRIVATE, names[2])
            catalog.upsertArtists(listOf(provisional))
            catalog.upsertArtistCredits(listOf(credit("c2", PROFILE_ONE, CREDIT_PRIVATE, names[2])))
            catalog.upsertArtistCreditNames(listOf(member))
            catalog.upsertArtistCreditLinks(listOf(link("l2", PROFILE_ONE, "RECORDING", RECORDING_PRIVATE, CREDIT_PRIVATE, SCOPE_PRIVATE)))
            catalog.upsertArtistCreditLinkOwners(listOf(owner("o2", PROFILE_ONE, "RECORDING", RECORDING_PRIVATE, SCOPE_PRIVATE, RECORDING_PRIVATE)))
            verifySharedRecording()
            assertEquals(listOf(member), catalog.namesForCredit(PROFILE_ONE, CREDIT_PRIVATE, 10))

            // A confirmed single identity takes precedence over a display-credit exception.
            catalog.upsertArtists(listOf(provisional.copy(identityStatus = "ACTIVE", serverRowVersion = 2, projectionUpdatedAtMs = 2)))
            val confirmed = port.observeTrackArtists(profile, "t2").first().single()
            assertEquals(ARTIST_PRIVATE, confirmed.key.artistId.value)
            assertEquals(names[2], confirmed.name)
            assertEquals(listOf(RECORDING_PRIVATE), port.allAppearances(confirmed.key).map { it.subjectId?.value })
            for ((i, id) in ids.withIndex()) {
                val solo = ArtistKey(profile, ArtistId(id))
                assertEquals(listOf(recordings[i]), port.allAppearances(solo).map { it.subjectId?.value })
            }

            // A later catalog revision supplies both IDs. A second local ref must not
            // duplicate the recording, regardless of which link opens the artist page.
            catalog.deleteArtistCreditNames(PROFILE_ONE, CREDIT_PRIVATE)
            catalog.upsertArtistCreditNames(ids.mapIndexed { i, id ->
                name("joint-$i", PROFILE_ONE, CREDIT_PRIVATE, id, names[i], i)
            })
            db.libraryDao().upsertTrackRef(requireNotNull(db.libraryDao().trackRef("t2")).copy(localUserTrackRefId = "t2-copy"))
            verifySharedRecording()
            assertEquals(ids, port.observeTrackArtists(profile, "t2-copy").first().map { it.key.artistId.value })
        } finally {
            db.close()
            context.deleteDatabase(databaseName)
            assertFalse(context.getDatabasePath(databaseName).exists())
        }
    }

    @Test fun uncreditedManualAdditionJoinsTheExistingArtistPage() = runBlocking {
        val db = AutPlayDatabase.open(ApplicationProvider.getApplicationContext(), "manual-artist-${System.nanoTime()}.db")
        try {
            val catalog = db.catalogProjectionDao()
            val port = RoomArtistCatalogPort(db)
            val profile = ServerProfileId(PROFILE_ONE)
            val band = "Ice Nine Kills"
            catalog.upsertRecordings(listOf(recording("r1", RECORDING_ONE, "Play Dead"),
                recording("r2", RECORDING_TWO, "Manual addition")))
            db.libraryDao().upsertTrackRefs(listOf(track("t1", "r1", RECORDING_ONE, PROFILE_ONE).copy(rawArtist = band)))
            catalog.upsertArtists(listOf(artist("a", PROFILE_ONE, ARTIST_ONE, band, null)
                .copy(identityStatus = "ACTIVE", artistType = "UNKNOWN")))
            catalog.upsertArtistCredits(listOf(credit("c", PROFILE_ONE, CREDIT_ONE, band)))
            catalog.upsertArtistCreditNames(listOf(name("n", PROFILE_ONE, CREDIT_ONE, ARTIST_ONE, band)))
            catalog.upsertArtistCreditLinks(listOf(link("l", PROFILE_ONE, "RELEASE", RELEASE_ONE, CREDIT_ONE, SCOPE_ONE)))
            catalog.upsertArtistCreditLinkOwners(listOf(owner("o", PROFILE_ONE, "RELEASE", RELEASE_ONE, SCOPE_ONE, RECORDING_ONE)))
            val before = port.search(profile, band).first().single()
            assertEquals(ARTIST_ONE, before.key.artistId.value)
            db.libraryDao().upsertTrackRefs(listOf(track("t2", "r2", RECORDING_TWO, PROFILE_ONE)
                .copy(rawArtist = "ICE NINE KILLS", rawTitle = "Manual addition")))
            assertEquals(before.key, port.search(profile, band).first().single().key)
            assertTrue(port.allAppearances(before.key).any { it.localTarget == ArtistLocalTarget.Track("t2") })
        } finally { db.close() }
    }

    @Test
    fun typedPortKeepsSameNamesDistinctAndBuildsOnlyOwnerVisibleLocalTargets() = runBlocking {
        val db = AutPlayDatabase.open(ApplicationProvider.getApplicationContext(), "artist-port-${System.nanoTime()}.db")
        try {
            val catalog = db.catalogProjectionDao()
            catalog.upsertRecordings(
                listOf(
                    recording("local-recording-1", RECORDING_ONE, "Owned recording"),
                    recording("local-recording-2", RECORDING_TWO, "Second recording"),
                    recording("local-recording-private", RECORDING_PRIVATE, "Private recording"),
                ),
            )
            catalog.upsertReleases(
                listOf(
                    ReleaseProjectionEntity(
                        "local-release-1",
                        RELEASE_ONE,
                        null,
                        "Owned release",
                        "Same",
                        "2026",
                        "ALBUM",
                        null,
                        1,
                        1,
                        false,
                    ),
                    ReleaseProjectionEntity(
                        "local-release-hidden",
                        RELEASE_HIDDEN,
                        null,
                        "Not owned release",
                        "Same",
                        "2026",
                        "ALBUM",
                        null,
                        1,
                        1,
                        false,
                    ),
                ),
            )
            catalog.upsertReleaseTracks(
                listOf(
                    ReleaseTrackProjectionEntity(
                        "local-release-track-1",
                        null,
                        "local-release-1",
                        "local-recording-1",
                        1,
                        1,
                        "1",
                        "Owned recording",
                        "Same",
                        180_000,
                    ),
                ),
            )
            db.libraryDao().upsertTrackRefs(
                listOf(
                    track("local-track-1", "local-recording-1", RECORDING_ONE, PROFILE_ONE),
                    track("local-track-1-new", "local-recording-1", RECORDING_ONE, PROFILE_ONE, updatedAt = 2),
                    track("local-track-2", "local-recording-2", RECORDING_TWO, PROFILE_ONE),
                    track("local-track-private", "local-recording-private", RECORDING_PRIVATE, PROFILE_TWO),
                ),
            )
            catalog.upsertArtists(
                listOf(
                    artist("local-artist-1", PROFILE_ONE, ARTIST_ONE, "Same", "First"),
                    artist("local-artist-2", PROFILE_ONE, ARTIST_TWO, "Same", "Second"),
                    artist("local-artist-private", PROFILE_TWO, ARTIST_PRIVATE, "Private", null),
                ),
            )
            catalog.upsertArtistCredits(
                listOf(
                    credit("local-credit-1", PROFILE_ONE, CREDIT_ONE, "Same"),
                    credit("local-credit-2", PROFILE_ONE, CREDIT_TWO, "Same"),
                    credit("local-credit-private", PROFILE_TWO, CREDIT_PRIVATE, "Private"),
                ),
            )
            catalog.upsertArtistCreditNames(
                listOf(
                    name("local-name-1", PROFILE_ONE, CREDIT_ONE, ARTIST_ONE, "Same"),
                    name("local-name-2", PROFILE_ONE, CREDIT_TWO, ARTIST_TWO, "Same"),
                    name("local-name-2-member", PROFILE_ONE, CREDIT_TWO, ARTIST_ONE, "Same", position = 2),
                    name("local-name-private", PROFILE_TWO, CREDIT_PRIVATE, ARTIST_PRIVATE, "Private"),
                ),
            )
            catalog.upsertArtistCreditLinks(
                listOf(
                    link("link-recording-1", PROFILE_ONE, "RECORDING", RECORDING_ONE, CREDIT_ONE, SCOPE_ONE),
                    link("link-release-1", PROFILE_ONE, "RELEASE", RELEASE_ONE, CREDIT_ONE, SCOPE_TWO),
                    link("link-release-hidden", PROFILE_ONE, "RELEASE", RELEASE_HIDDEN, CREDIT_ONE, SCOPE_HIDDEN),
                    link("link-recording-2", PROFILE_ONE, "RECORDING", RECORDING_TWO, CREDIT_TWO, SCOPE_THREE),
                    link("link-private", PROFILE_TWO, "RECORDING", RECORDING_PRIVATE, CREDIT_PRIVATE, SCOPE_PRIVATE),
                ),
            )
            catalog.upsertArtistCreditLinkOwners(
                listOf(
                    owner("owner-recording-1", PROFILE_ONE, "RECORDING", RECORDING_ONE, SCOPE_ONE, RECORDING_ONE),
                    owner("owner-release-1", PROFILE_ONE, "RELEASE", RELEASE_ONE, SCOPE_TWO, RECORDING_ONE),
                    owner("owner-release-hidden", PROFILE_ONE, "RELEASE", RELEASE_HIDDEN, SCOPE_HIDDEN, RECORDING_ONE),
                    owner("owner-recording-2", PROFILE_ONE, "RECORDING", RECORDING_TWO, SCOPE_THREE, RECORDING_TWO),
                    owner("owner-private", PROFILE_TWO, "RECORDING", RECORDING_PRIVATE, SCOPE_PRIVATE, RECORDING_PRIVATE),
                ),
            )

            val port = RoomArtistCatalogPort(db)
            val profileOne = ServerProfileId(PROFILE_ONE)
            // Catalog handles acquired for playback alone do not populate My Music.
            assertTrue(port.browse(profileOne, 10).isEmpty())
            for (trackId in listOf("local-track-1-new", "local-track-2")) {
                db.libraryDao().upsertPreference(app.autplay.data.local.entity.UserTrackPreferenceEntity(
                    trackId, "LIKED", null, false, "CLEAN", 0, 1, PROFILE_ONE,
                ))
            }
            val browse = port.observeBrowse(profileOne, 10).first()
            assertEquals(listOf(ARTIST_ONE, ARTIST_TWO), browse.map { it.key.artistId.value })
            assertEquals(listOf("Same", "Same"), browse.map { it.name })
            assertNull(port.detail(ArtistKey(ServerProfileId(PROFILE_TWO), ArtistId(ARTIST_ONE)), 10, 10))

            val appearances = port.appearances(ArtistKey(profileOne, ArtistId(ARTIST_ONE)), 10)
            assertEquals(
                setOf(
                    ArtistLocalTarget.Track("local-track-1"),
                    ArtistLocalTarget.Track("local-track-2"),
                    ArtistLocalTarget.Release("local-release-1"),
                ),
                appearances.mapNotNull { it.localTarget }.toSet(),
            )
            assertNull(appearances.single { it.subjectId?.value == RELEASE_HIDDEN }.localTarget)
            assertEquals(
                CREDIT_ONE,
                port.subjectCredits(profileOne, "RECORDING", ServerId(RECORDING_ONE), 10).single().creditId.value,
            )
            assertTrue(
                port.subjectCredits(profileOne, "RECORDING", ServerId(RECORDING_PRIVATE), 10).isEmpty(),
            )
            // Removing disambiguation must preserve both independently addressable artists.
            catalog.upsertArtists(listOf(
                artist("local-artist-1", PROFILE_ONE, ARTIST_ONE, "Same", null),
                artist("local-artist-2", PROFILE_ONE, ARTIST_TWO, " SAME ", null),
            ))
            assertEquals(listOf(ARTIST_ONE, ARTIST_TWO), port.browse(profileOne, 10).map { it.key.artistId.value })
            assertEquals(listOf(RECORDING_TWO), port.appearances(ArtistKey(profileOne, ArtistId(ARTIST_TWO)), 10).map { it.subjectId?.value })
        } finally {
            db.close()
        }
    }

    @Test fun aliasesHaveOnePageAndSharedTracksLinkOnlyTheirActualPartners() = runBlocking {
        val db = AutPlayDatabase.open(ApplicationProvider.getApplicationContext(), "artist-aliases-" + System.nanoTime() + ".db")
        try {
            val library = db.libraryDao()
            val profile = ServerProfileId(PROFILE_ONE)
            val raw = listOf("25 17", "25-17", "25/17/Грязь", "25/17, Хаски, HASH TAG", "Другой")
            raw.forEachIndexed { index, credit ->
                val id = "song-" + index
                library.upsertTrackRef(track(id, "local-" + index, RECORDING_ONE, PROFILE_ONE)
                    .copy(localRecordingId = null, serverRecordingId = null, rawArtist = credit, rawTitle = id))
                library.upsertPreference(app.autplay.data.local.entity.UserTrackPreferenceEntity(
                    id, "LIKED", null, false, "SYNCED", 0, 10, PROFILE_ONE))
            }
            val fromServer = track("server-only", "local-server-only", RECORDING_TWO, PROFILE_ONE)
                .copy(localRecordingId = null, rawArtist = "Другой", rawTitle = "Склад")
            library.upsertTrackRef(fromServer)
            val entry = app.autplay.data.local.entity.LibraryEntryEntity("server-entry", null, "server-only", 1,
                "IMPORT", "VAULT", "CLEAN", 1, 0, null, 1, PROFILE_ONE, personalSave = false)
            library.upsertEntry(entry)
            assertTrue(library.browseLibrary(PROFILE_ONE, 50).first().none { it.localUserTrackRefId == "server-only" })
            library.upsertEntry(entry.copy(personalSave = true))
            assertTrue(library.browseLibrary(PROFILE_ONE, 50).first().any { it.localUserTrackRefId == "server-only" })
            val port = RoomArtistCatalogPort(db)
            val artist = port.search(profile, "25-17", personal = true).first().single()
            assertEquals("25/17", artist.name)
            val songs = port.allAppearances(artist.key)
            assertEquals(setOf("song-0", "song-1", "song-2", "song-3"), songs.map { it.title }.toSet())
            val duet = songs.single { it.title == "song-2" }
            assertFalse(duet.guest)
            val partner = duet.performers.single { it.name == "Грязь" }
            assertEquals(listOf("song-2"), port.allAppearances(partner.key).map { it.title })
            assertEquals(duet.performers.map { it.key }.toSet(), port.observeTrackArtists(profile, "song-2").first().map { it.key }.toSet())
            assertTrue(port.search(profile, "Хакси").first().any { it.name == "Хаски" })
            val query = app.autplay.PersonalLibrarySearch(db, app.autplay.application.library.CoreProductRepository(db), port, PROFILE_ONE)
            assertEquals(listOf("25/17"), query.find(app.autplay.ui.core.LibrarySection.Artists,
                app.autplay.ui.core.LibraryFilter.All, "25 17").first().artists.map { it.name })
            assertEquals(listOf("25/17", "Хаски", "HASH TAG"), songs.single { it.title == "song-3" }.performers.map { it.name })
            assertEquals(4, query.find(app.autplay.ui.core.LibrarySection.Tracks,
                app.autplay.ui.core.LibraryFilter.All, "25 17").first().tracks.size)
            db.collectionPreferences().record(CollectionPreferenceEvent(owner = "my-account", kind = "artist", target = artistPreferenceTarget(partner), liked = true))
            val queue = listOf("song-4", "song-1", "song-2")
            assertEquals("song-2", db.preferCollections("my-account", PROFILE_ONE, queue)[1])
            assertEquals(queue, db.preferCollections("other-account", PROFILE_ONE, queue))
        } finally {
            db.close()
        }
    }

    @Test fun iceNineKillsAliasesHaveOnePageWithoutUnknownArtistPlaceholders() = runBlocking {
        val db = AutPlayDatabase.open(ApplicationProvider.getApplicationContext(), "artist-ink-${System.nanoTime()}.db")
        try {
            val library = db.libraryDao()
            val profile = ServerProfileId(PROFILE_ONE)
            val tags = listOf("Ice Nine Kills", "  ICE NINE KILLS ", "Unknown", "Unknown artist")
            for ((index, artist) in tags.withIndex()) {
                val ref = "ink-$index"
                library.upsertTrackRef(track(ref, "recording-$index", RECORDING_ONE, PROFILE_ONE)
                    .copy(localRecordingId = null, serverRecordingId = null, rawArtist = artist, rawTitle = ref))
                library.upsertPreference(app.autplay.data.local.entity.UserTrackPreferenceEntity(
                    ref, "LIKED", null, false, "SYNCED", 0, 10, PROFILE_ONE))
            }
            val port = RoomArtistCatalogPort(db)
            val band = port.browse(profile, 10).single()
            assertTrue(band.name.equals("Ice Nine Kills", ignoreCase = true))
            val cache = app.autplay.ArtistPageCache()
            val repository = app.autplay.application.library.CoreProductRepository(db)
            val first = requireNotNull(cache.load(repository, port, null, band.key, PROFILE_ONE))
            val repeat = requireNotNull(cache.load(repository, port, null, band.key, PROFILE_ONE))
            assertEquals(setOf("ink-0", "ink-1"), first.appearances.map { it.title }.toSet())
            org.junit.Assert.assertSame(first, repeat)
            assertEquals("Unknown", library.trackRef("ink-2")?.rawArtist)
            assertEquals("Unknown artist", library.trackRef("ink-3")?.rawArtist)
        } finally { db.close() }
    }

    @Test
    fun artistPageCompletesInLargeLibrary() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dbName = "large-artist-${System.nanoTime()}.db"
        val db = AutPlayDatabase.open(context, dbName)
        try {
            val catalog = db.catalogProjectionDao()
            val library = db.libraryDao()
            val recordingIds = List(6_000) { UUID(2, it.toLong()).toString() }
            val creditIds = List(recordingIds.size) { UUID(3, it.toLong()).toString() }
            db.withWriteTransaction {
                library.upsertTrackRefs(List(25_522) { index ->
                    track("unresolved-$index", "", "", PROFILE_ONE).copy(
                        localRecordingId = null, serverRecordingId = null, resolutionStatus = "UNRESOLVED",
                        rawTitle = "Other track", rawArtist = "Other artist",
                    )
                })
                library.upsertTrackRefs(recordingIds.mapIndexed { index, recordingId ->
                    track("ref-$index", "", recordingId, PROFILE_ONE).copy(localRecordingId = null)
                })
                catalog.upsertArtists(listOf(
                    artist("target", PROFILE_ONE, ARTIST_ONE, "Target", null),
                    artist("other", PROFILE_ONE, ARTIST_TWO, "Other", null),
                ))
                catalog.upsertArtistCredits(creditIds.mapIndexed { index, id ->
                    credit("credit-$index", PROFILE_ONE, id, if (index == 0) "Target" else "Other")
                })
                catalog.upsertArtistCreditNames(creditIds.mapIndexed { index, id ->
                    if (index == 0) name("name-$index", PROFILE_ONE, id, ARTIST_ONE, "Target")
                    else name("name-$index", PROFILE_ONE, id, ARTIST_TWO, "Other")
                })
                catalog.upsertArtistCreditLinks(recordingIds.mapIndexed { index, id ->
                    link("link-$index", PROFILE_ONE, "RECORDING", id, creditIds[index], SCOPE_ONE)
                })
                catalog.upsertArtistCreditLinkOwners(recordingIds.mapIndexed { index, id ->
                    owner("owner-$index", PROFILE_ONE, "RECORDING", id, SCOPE_ONE, id)
                })
            }
            val key = ArtistKey(ServerProfileId(PROFILE_ONE), ArtistId(ARTIST_ONE))
            val page = requireNotNull(ArtistPageCache().load(
                CoreProductRepository(db), RoomArtistCatalogPort(db), null, key, PROFILE_ONE,
            ))
            assertFalse(page.loading)
            assertEquals(0L, requireNotNull(page.completedRevision))
            assertEquals(ArtistLocalTarget.Track("ref-0"), page.appearances.single().localTarget)
        } finally {
            db.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test fun likedTrackWithoutCatalogCreditCreatesAnArtistAndPlayableTrack() = runBlocking {
        val db = AutPlayDatabase.open(ApplicationProvider.getApplicationContext(), "liked-artist-${System.nanoTime()}.db")
        try {
            val library = db.libraryDao()
            val profile = ServerProfileId(PROFILE_ONE)
            val row = track("liked-local", "local-recording", RECORDING_ONE, PROFILE_ONE)
                .copy(localRecordingId = null, serverRecordingId = null, rawArtist = "ГРОТ", rawTitle = "Магия возраста")
            val liked = app.autplay.data.local.entity.UserTrackPreferenceEntity(
                row.localUserTrackRefId, "LIKED", null, false, "SYNCED", 0, 10, PROFILE_ONE)
            library.upsertTrackRef(row)
            library.upsertPreference(liked)
            val port = RoomArtistCatalogPort(db)
            val artist = port.observeBrowse(profile, 10).first().single()
            assertEquals("ГРОТ", artist.name)
            assertEquals(artist, port.detail(artist.key, 10, 10)?.summary)
            val song = port.appearances(artist.key, 10).single()
            assertEquals("Магия возраста", song.title)
            assertEquals(ArtistLocalTarget.Track("liked-local"), song.localTarget)
            assertTrue(port.browse(ServerProfileId(PROFILE_TWO), 10).isEmpty())
            library.upsertPreference(liked.copy(preference = "NEUTRAL", updatedAtMs = 11))
            assertTrue(port.observeBrowse(profile, 10).first().isEmpty())
        } finally { db.close() }
    }

    @Test fun oldCreditsUseEvidenceAcrossPagesWithoutRewritingMetadata(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "paged-artists-${System.nanoTime()}.db"
        var db = AutPlayDatabase.open(context, name)
        try {
            val names = listOf("North", "East", "South")
            val text = names.joinToString(", ")
            val profile = ServerProfileId(PROFILE_ONE)
            val original = track("a", "", "", PROFILE_ONE).copy(localRecordingId = null, serverRecordingId = null,
                serverUserTrackRefId = "original", rawTitle = "Old name", rawArtist = text, rawAlbum = "Old album")
            val document = """{"revision":7,"state":"READY","fields":{"title":"Edited","artist":"$text",
                "release_date":"1999","album":"Edited album"},"provenance":{"title":{"source":"MANUAL","locked":true}},
                "catalog_artist_image_v1":{"pinned":true,"id":"portrait"}}"""
            val metadata = TrackMetadataEntity(PROFILE_ONE, "a", 7, document, null, 1234)
            db.libraryDao().upsertTrackRef(original)
            db.trackMetadataDao().upsert(metadata)
            assertEquals(text, RoomArtistCatalogPort(db).observeTrackArtists(profile, "a").first().single().name)
            db.libraryDao().upsertTrackRefs(List(500) { i ->
                original.copy(localUserTrackRefId = "filler-$i", serverUserTrackRefId = null, rawArtist = "Solo")
            } + names.map { artist ->
                original.copy(localUserTrackRefId = "z-$artist", serverUserTrackRefId = null, rawArtist = artist)
            })
            db.close()
            db = AutPlayDatabase.open(context, name)
            val port = RoomArtistCatalogPort(db)
            val links = port.observeTrackArtists(profile, "a").first()
            assertEquals(names, links.map { it.name })
            for (artist in links) {
                val joint = port.allAppearances(artist.key).single { it.localTarget == ArtistLocalTarget.Track("a") }
                assertEquals("Edited", joint.title)
                assertEquals(links.map { it.key }, joint.performers.map { it.key })
                assertEquals("original", db.trackMetadataDao().portraitSources(PROFILE_ONE,
                    artist.portraitTrackIds, artist.portraitArtistIds).first().single().ref)
            }
            assertEquals(original, db.libraryDao().trackRef("a"))
            assertEquals(metadata, db.trackMetadataDao().get(PROFILE_ONE, "a"))
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun legacyCommaCollaborationsAppearOnceForEachPerformer(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "collaboration-artists-${System.nanoTime()}.db"
        val db = AutPlayDatabase.open(context, name)
        try {
            val lead = "100 Атмосфер"
            val first = "enemyofthedream"
            val second = "Катя Смолина"
            db.catalogProjectionDao().upsertRecordings(listOf(
                recording("r1", RECORDING_ONE, "Solo"),
                recording("r2", RECORDING_TWO, "First duet"),
                recording("r3", RECORDING_PRIVATE, "Second duet"),
            ))
            db.libraryDao().upsertTrackRefs(listOf(
                track("solo", "r1", RECORDING_ONE, PROFILE_ONE).copy(rawArtist = lead, rawTitle = "Solo"),
                track("duet1", "r2", RECORDING_TWO, PROFILE_ONE).copy(rawArtist = "$lead, $first", rawTitle = "First duet"),
                track("duet2", "r3", RECORDING_PRIVATE, PROFILE_ONE).copy(rawArtist = "$lead, $second", rawTitle = "Second duet"),
            ))
            val port = RoomArtistCatalogPort(db)
            val profile = ServerProfileId(PROFILE_ONE)
            val performers = port.observeTrackArtists(profile, "duet1").first()
            assertEquals(listOf(lead, first), performers.map { it.name })
            assertEquals(listOf("First duet", "Second duet", "Solo"), port.allAppearances(performers[0].key).mapNotNull { it.title }.sorted())
            assertEquals(listOf("First duet"), port.allAppearances(performers[1].key).map { it.title })
            val artists = port.search(profile, lead).first()
            assertEquals(listOf(lead), artists.map { it.name })
            val secondPage = port.search(profile, second).first().single()
            assertEquals(listOf("Second duet"), port.allAppearances(secondPage.key).map { it.title })
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun trackWithCommaInArtistCreditOpensOneArtistWithTheRecording(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "comma-artist-${System.nanoTime()}.db"
        val db = AutPlayDatabase.open(context, name)
        try {
            val band = "Chunk! No, Captain Chunk!"
            db.catalogProjectionDao().upsertRecordings(listOf(recording("r1", RECORDING_ONE, "Come On (Demo 2007)")))
            db.libraryDao().upsertTrackRefs(listOf(track("comma-track", "r1", RECORDING_ONE, PROFILE_ONE)
                .copy(rawArtist = band, rawTitle = "Come On (Demo 2007)")))
            val port = RoomArtistCatalogPort(db)
            val profile = ServerProfileId(PROFILE_ONE)
            val artist = port.observeTrackArtists(profile, "comma-track").first().single()
            assertEquals(band, artist.name)
            assertEquals(artist.key, port.search(profile, band).first().single().key)
            assertEquals("Come On (Demo 2007)", port.allAppearances(artist.key).single().title)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun portraitsKeepDirectTracksAndOnlyCompleteRecordingOwners() = runBlocking {
        val db = AutPlayDatabase.open(ApplicationProvider.getApplicationContext(), "artist-portraits-${System.nanoTime()}.db")
        try {
            val catalog = db.catalogProjectionDao()
            catalog.upsertArtistCreditNames(listOf(name("portrait-name", PROFILE_ONE, CREDIT_ONE, ARTIST_ONE, "Artist")))
            catalog.upsertArtistCreditLinks(listOf(
                link("portrait-owned", PROFILE_ONE, "RECORDING", RECORDING_ONE, CREDIT_ONE, SCOPE_ONE),
                link("portrait-wrong-owner", PROFILE_ONE, "RECORDING", RECORDING_TWO, CREDIT_ONE, SCOPE_TWO),
                link("portrait-incomplete", PROFILE_ONE, "RECORDING", RECORDING_PRIVATE, CREDIT_ONE, SCOPE_THREE)
                    .copy(ownerScopeComplete = false),
            ))
            catalog.upsertArtistCreditLinkOwners(listOf(
                owner("portrait-owner", PROFILE_ONE, "RECORDING", RECORDING_ONE, SCOPE_ONE, RECORDING_ONE),
                owner("wrong-portrait-owner", PROFILE_ONE, "RECORDING", RECORDING_TWO, SCOPE_TWO, RECORDING_ONE),
                owner("incomplete-portrait-owner", PROFILE_ONE, "RECORDING", RECORDING_PRIVATE, SCOPE_THREE, RECORDING_PRIVATE),
            ))
            val tracks = listOf(
                track("owned", "unused", RECORDING_ONE, PROFILE_ONE),
                track("owned-second", "unused", RECORDING_ONE, PROFILE_ONE),
                track("direct", "unused", RECORDING_TWO, PROFILE_ONE),
                track("wrong-owner", "unused", RECORDING_TWO, PROFILE_ONE),
                track("incomplete", "unused", RECORDING_PRIVATE, PROFILE_ONE),
                track("other-profile", "unused", RECORDING_ONE, PROFILE_TWO),
                track("deleted", "unused", RECORDING_ONE, PROFILE_ONE).copy(deletedAtMs = 1),
                track("missing-image", "unused", RECORDING_ONE, PROFILE_ONE),
            ).map { it.copy(localRecordingId = null, serverUserTrackRefId = "ref-${it.localUserTrackRefId}") }
            db.libraryDao().upsertTrackRefs(tracks)
            val metadata = db.trackMetadataDao()
            for (track in tracks) {
                val image = if (track.localUserTrackRefId == "missing-image") "{}" else """{"catalog_artist_image_v1":{"artist_id":1}}"""
                metadata.upsert(TrackMetadataEntity(track.serverProfileId, track.localUserTrackRefId, 1, image, null, 1))
            }

            val refs = metadata.portraitSources(PROFILE_ONE, listOf("direct", "owned"), listOf(ARTIST_ONE)).first()
                .map { it.ref }
            assertEquals(listOf("ref-direct", "ref-owned", "ref-owned-second"), refs)
            assertTrue(metadata.portraitSources(PROFILE_ONE, emptyList(), emptyList()).first().isEmpty())
        } finally { db.close() }
    }

    private fun recording(localId: String, serverId: String, title: String) = RecordingProjectionEntity(
        localId, serverId, null, title, title.lowercase(), "Same", "same", "{}", 180_000,
        "SONG", null, 0, null, 1, 1,
    )

    private fun track(
        localId: String,
        localRecordingId: String,
        serverRecordingId: String,
        profileId: String,
        updatedAt: Long = 1,
    ) =
        UserTrackRefEntity(
            localId, null, localRecordingId, serverRecordingId, "RESOLVED", "Owned recording", "Same",
            null, 180_000, 1.0, "SYNCED", 1, 0, 1, updatedAt, null, profileId,
        )

    private fun artist(localId: String, profileId: String, serverId: String, name: String, disambiguation: String?) =
        ArtistProjectionEntity(localId, profileId, serverId, name, null, null, disambiguation, null, null, 1, 1)

    private fun credit(localId: String, profileId: String, serverId: String, displayName: String) =
        ArtistCreditProjectionEntity(localId, profileId, serverId, displayName, 1, 1)

    private fun name(
        localId: String,
        profileId: String,
        creditId: String,
        artistId: String,
        creditedName: String,
        position: Int = 1,
    ) = ArtistCreditNameProjectionEntity(
        localId, profileId, creditId, artistId, position, creditedName, "", "PRIMARY",
    )

    private fun link(
        localId: String,
        profileId: String,
        subjectType: String,
        subjectId: String,
        creditId: String,
        scopeId: String,
    ) = CatalogArtistCreditLinkEntity(
        localId, profileId, subjectType, subjectId, creditId, scopeId, 1, 0, true, 1, 0, 1,
    )

    private fun owner(
        localId: String,
        profileId: String,
        subjectType: String,
        subjectId: String,
        scopeId: String,
        ownerRecordingId: String,
    ) = CatalogArtistCreditLinkOwnerEntity(
        localId, profileId, subjectType, subjectId, scopeId, ownerRecordingId,
    )

    private companion object {
        const val PROFILE_ONE = "10000000-0000-4000-8000-000000000001"
        const val PROFILE_TWO = "10000000-0000-4000-8000-000000000002"
        const val ARTIST_ONE = "20000000-0000-4000-8000-000000000001"
        const val ARTIST_TWO = "20000000-0000-4000-8000-000000000002"
        const val ARTIST_PRIVATE = "20000000-0000-4000-8000-000000000003"
        const val CREDIT_ONE = "30000000-0000-4000-8000-000000000001"
        const val CREDIT_TWO = "30000000-0000-4000-8000-000000000002"
        const val CREDIT_PRIVATE = "30000000-0000-4000-8000-000000000003"
        const val RECORDING_ONE = "40000000-0000-4000-8000-000000000001"
        const val RECORDING_TWO = "40000000-0000-4000-8000-000000000002"
        const val RECORDING_PRIVATE = "40000000-0000-4000-8000-000000000003"
        const val RELEASE_ONE = "50000000-0000-4000-8000-000000000001"
        const val RELEASE_HIDDEN = "50000000-0000-4000-8000-000000000002"
        const val SCOPE_ONE = "1111111111111111111111111111111111111111111111111111111111111111"
        const val SCOPE_TWO = "2222222222222222222222222222222222222222222222222222222222222222"
        const val SCOPE_THREE = "3333333333333333333333333333333333333333333333333333333333333333"
        const val SCOPE_PRIVATE = "4444444444444444444444444444444444444444444444444444444444444444"
        const val SCOPE_HIDDEN = "5555555555555555555555555555555555555555555555555555555555555555"
    }
}
