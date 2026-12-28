package app.autplay.application.portableaccount

import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.MainCollectionPreferences
import app.autplay.application.artist.ArtistId
import app.autplay.application.artist.ArtistKey
import app.autplay.application.artist.ArtistSummary
import app.autplay.data.local.entity.CatalogPage
import app.autplay.data.local.entity.ListeningEventEntity
import app.autplay.data.local.observeCollectionFavoriteState
import app.autplay.domain.ServerProfileId
import app.autplay.ui.core.DetailKind
import app.autplay.ui.core.DetailTarget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.PortableLocalListeningRow
import app.autplay.data.local.entity.RecommendationInteractionFactEntity
import app.autplay.data.local.entity.UserTrackPreferenceEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.application.library.AddLocalTrackCommand
import app.autplay.application.library.LocalLibraryCommandRepository
import app.autplay.application.library.LibraryVerticalSliceRepository
import app.autplay.application.library.CoreProductRepository
import app.autplay.application.sync.ClientEventBinding
import app.autplay.domain.DeviceId
import app.autplay.domain.UserId
import app.autplay.data.local.CollectionPreferenceEvent
import app.autplay.data.local.observeCollectionFavorites
import app.autplay.domain.LocalId
import kotlinx.serialization.json.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Real Room transactions with a scripted wire boundary, including process-style coordinator restart. */
class PortableAccountDataSyncTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "portable-data-sync-test.db"
    private lateinit var db: AutPlayDatabase
    @Before fun setup() {
        context.deleteDatabase(name)
        context.deleteDatabase("${name}.second")
        db = AutPlayDatabase.open(context, name)
    }
    @After fun cleanup() {
        db.close()
        context.deleteDatabase(name)
        context.deleteDatabase("${name}.second")
    }

    @Test fun recommendationActionsDoNotCreateOrOverwriteAccountRatings(): Unit = runBlocking {
        val repository = PortableAccountDataRepository(db)
        val account = id(1); val profile = id(2); val track = id(3); val recording = id(4)
        repository.persistOwnership(account, profile)
        db.libraryDao().upsertTrackRef(UserTrackRefEntity(track, null, null, recording, "UNRESOLVED",
            "Song", null, null, null, null, "CLEAN", 1, 0, 1, 1, null, profile))
        for ((index, type) in listOf("SELECTED", "DISMISSED").withIndex()) {
            val payload = buildJsonObject {
                put("feedback_type", type)
                put("recommendation", buildJsonObject { put("recording_id", recording) })
            }
            db.syncDao().insertInteractionFact(RecommendationInteractionFactEntity(
                profile, id(10 + index), "RECOMMENDATION_FEEDBACK_RECORDED", payload.toString(), 10,
            ))
        }
        suspend fun capture() {
            assertEquals(PortableAccountDataSyncOutcome.COMPLETE, repository.captureLocal(account, deadlineMs = 60_000))
        }
        capture()
        assertNull(repository.uploadPage(account, profile))

        // An older version completed its local TASTE stage before the upgrade.
        val destination = PortableAccountDataRepository.stableId(account, "local-cache:v1")
        val oldCursor = repository.cursor(account, destination, "local:$profile:TASTE")
            .copy(cursorId = id(11), complete = true)
        db.portableAccountDao().putCursor(oldCursor)

        // Even a matching event ID cannot establish the provenance of a stored rating.
        val historical = PortableAccountDataCodec.checked(id(10), "TASTE", buildJsonObject {
            put("version", 1); put("updated_at_ms", 2); put("track_key", recording)
            put("interaction", "DISLIKE"); put("weight", -1000)
        })
        repeat(2) { repository.mergeRecords(account, listOf(historical)) }
        for ((index, state) in listOf("LIKED", "DISLIKED", "NEUTRAL").withIndex()) {
            db.libraryDao().upsertPreference(UserTrackPreferenceEntity(
                track, state, null, false, "CLEAN", 0, 20L + index, profile,
            ))
            capture()
            assertEquals(oldCursor, db.portableAccountDao().cursor(account, destination, oldCursor.source))
            val records = checkNotNull(repository.uploadPage(account, profile)).records
            assertEquals(2, records.size)
            assertEquals(historical, records.single { it.kind == "TASTE" })
            val preference = records.single { it.kind == "PREFERENCE" }.document
            assertEquals(recording, preference.getValue("track_key").jsonPrimitive.content)
            assertEquals(state, preference.getValue("preference").jsonPrimitive.content)
        }
    }

    // One artist download, one page per local kind and one per remote source on a repeat pass.
    private val pagesThroughLastGet = 1 + PortableAccountDataRepository.localKinds.size + PortableAccountDataCodec.sources.size

    @Test fun upgradeResendsOnlyMissingWaveActivityEvenIfLastGetExhaustsWorkerBudget(): Unit = runBlocking {
        val account = id(1)
        val profile = id(2)
        val repository = PortableAccountDataRepository(db)
        repository.persistOwnership(account, profile)
        val wave = PortableAccountDataCodec.listening(PortableLocalListeningRow(id(9), null, id(3), null,
            null, null, 1, 0, null, false, "WAVE", "GENERAL", 2, "sleep", id(5), null, "MANUAL_NEXT"))
        repository.mergeRecords(account, listOf(wave, listening(id(8), null)))
        val received = mutableListOf<PortableDataRecord>()
        suspend fun runPass(upgraded: Boolean, pages: Int): PortableAccountDataSyncOutcome {
            val server = object : PortableAccountDataTransport {
                override var waveActivitySupported: Boolean? = null
                override suspend fun upload(accountId: String, records: List<PortableDataRecord>) {
                    if (upgraded) received.addAll(records)
                    waveActivitySupported = upgraded
                }
                override suspend fun download(accountId: String, source: String, after: PortableDataCursor): PortableDataPage {
                    waveActivitySupported = upgraded
                    return PortableDataPage(account, emptyList(), null, null)
                }
            }
            return PortableAccountDataSync(repository, server, maxPages = pages).run(account, profile)
        }
        assertEquals(PortableAccountDataSyncOutcome.COMPLETE, runPass(false, 32))
        assertTrue(received.isEmpty())
        assertEquals(PortableAccountDataSyncOutcome.CONTINUE, runPass(true, pagesThroughLastGet))
        assertEquals(PortableAccountDataSyncOutcome.COMPLETE, runPass(true, 1))
        assertEquals(listOf(wave), received)
        assertEquals(PortableAccountDataSyncOutcome.COMPLETE, runPass(true, 12))
        assertEquals(listOf(wave), received)
    }

    private fun preferenceForRetry(track: String, date: Long?, updated: Long = 900, state: String = "LIKED") =
        PortableAccountDataCodec.checked(PortableAccountDataRepository.stableId(id(1), "preference:v1:$track"),
            "PREFERENCE", buildJsonObject {
                put("version", 1); put("updated_at_ms", updated); put("track_key", track)
                put("title", "Song"); put("artist", JsonNull); put("rating", JsonNull)
                put("preference", state); put("excluded_from_taste", false)
                date?.let { put("liked_at_ms", it) }
            })

    @Test fun upgradeResendsMissingLikeDatesAcrossRestartAndFailedReplayOnlyOnce(): Unit = runBlocking {
        val account = id(1); val profile = id(2)
        val repository = PortableAccountDataRepository(db)
        repository.persistOwnership(account, profile)
        val dated = (0..32).map { preferenceForRetry(id(100 + it), it.toLong()) }
        (dated + preferenceForRetry(id(200), null) + listening(id(8), null)).chunked(32).forEach {
            repository.mergeRecords(account, it)
        }
        val received = mutableListOf<PortableDataRecord>()
        suspend fun runPass(upgraded: Boolean, pages: Int): PortableAccountDataSyncOutcome {
            val server = object : PortableAccountDataTransport {
                override var likeDatesOmitted = false
                override suspend fun upload(accountId: String, records: List<PortableDataRecord>) {
                    assertTrue(records.size in 1..32)
                    likeDatesOmitted = !upgraded
                    if (upgraded) received.addAll(records)
                }
                override suspend fun download(accountId: String, source: String, after: PortableDataCursor) =
                    PortableDataPage(account, emptyList(), null, null)
            }
            return PortableAccountDataSync(PortableAccountDataRepository(db), server, maxPages = pages).run(account, profile)
        }
        assertEquals(PortableAccountDataSyncOutcome.COMPLETE, runPass(false, 32))
        assertNull(repository.uploadPage(account, profile))
        assertNull(repository.pendingLikeDatePage(account, id(3)))
        assertNull(repository.pendingLikeDatePage(id(3), profile))
        db.close()
        db = AutPlayDatabase.open(context, name)
        // The last GET ends this worker's budget. A fresh worker still encounters the
        // old server, so its successful fallback must not advance the replay cursor.
        assertEquals(PortableAccountDataSyncOutcome.CONTINUE, runPass(false, pagesThroughLastGet))
        assertEquals(PortableAccountDataSyncOutcome.COMPLETE, runPass(false, 1))
        assertEquals(PortableAccountDataSyncOutcome.CONTINUE, runPass(true, pagesThroughLastGet + 1))
        assertEquals(dated.take(32), received)
        assertEquals(PortableAccountDataSyncOutcome.COMPLETE, runPass(true, 1))
        assertEquals(dated, received)
        assertEquals(PortableAccountDataSyncOutcome.COMPLETE, runPass(true, 12))
        assertEquals(dated, received)
    }

    @Test fun likeDateReplayUsesServerIdentityAndNeverReplaysAnUnlikeOrANewerUpload(): Unit = runBlocking {
        val repository = PortableAccountDataRepository(db)
        val account = id(1); val profile = id(2)
        repository.persistOwnership(account, profile)
        val local = id(50); val server = id(51)
        val removedLocal = id(52); val removedServer = id(53)
        listOf(local to server, removedLocal to removedServer).forEach { (key, canonical) ->
            db.libraryDao().upsertTrackRef(UserTrackRefEntity(key, canonical, null, null, "UNRESOLVED", "Song",
                null, null, null, null, "CLEAN", 1, 0, 1, 1, null, profile))
        }
        repository.mergeRecords(account, listOf(preferenceForRetry(local, 10), preferenceForRetry(removedLocal, 20),
            preferenceForRetry(id(54), 30)))
        val first = checkNotNull(repository.uploadPage(account, profile))
        repository.acknowledgeUpload(account, profile, first.throughRevision, omittedLikeDates = true)
        repository.mergeRecords(account, listOf(
            preferenceForRetry(removedServer, null, 901, "NEUTRAL"),
            preferenceForRetry(id(54), null, 901, "DISLIKED"),
            preferenceForRetry(id(55), 901, 901),
        ))
        val current = checkNotNull(repository.uploadPage(account, profile))
        repository.acknowledgeUpload(account, profile, current.throughRevision)
        val replay = checkNotNull(repository.pendingLikeDatePage(account, profile))
        assertEquals(listOf(preferenceForRetry(server, 10)), replay.records)
        repository.acknowledgeLikeDatePage(account, profile, replay.throughRevision)
        assertNull(repository.pendingLikeDatePage(account, profile))
        assertNull(repository.uploadPage(account, profile))
    }

    @Test fun anEvictedOfflineSkipGainsItsJournalAliasOnFirstBind(): Unit = runBlocking {
        val account = id(1)
        val profile = id(2)
        val owner = ClientEventBinding(UserId(account), DeviceId(id(3)), ServerProfileId(profile))
        val track = LocalId(id(10))
        val repository = PortableAccountDataRepository(db)
        repository.persistOwnership(account, null)
        LocalLibraryCommandRepository(db).add(AddLocalTrackCommand(null, track, LocalId(id(11)), LocalId(id(12)), "Track", "Artist", 1))
        val library = LibraryVerticalSliceRepository(db)
        library.recordListening(null, LocalId(id(13)), track, 0, 60_000, false, "WAVE", now = 2,
            waveActivityId = "sleep", waveSessionId = id(15), waveEndReason = "MANUAL_NEXT")
        assertTrue(repository.capturePage(account, profile, repository.scopes(account).single(), "LISTENING"))
        repeat(100) { index ->
            library.recordListening(null, LocalId.random(), track, 1_000, 10_000, false, "ORGANIC", now = 3L + index)
        }
        assertNull(db.historyDao().event(id(13)))
        repository.persistOwnership(account, profile)
        library.materializeStandalone(owner, LocalId(id(12)), LocalId(id(16)), 105)
        library.materializeStandalone(owner, LocalId(id(13)), LocalId(id(14)), 106)
        val scope = requireNotNull(db.portableAccountDao().scope(profile))
        assertTrue(repository.capturePage(account, profile, scope, "LISTENING"))
        val record = repository.listeningPage(account).single()
        assertEquals(listOf(id(13), id(14)), record.document.getValue("event_ids").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(1, db.historyDao().activityListens(profile, 0, 106, null).size)
    }

    @Test fun portableExclusionAppliesBeforeTheTrackArrivesAndIsIsolatedByAccount(): Unit = runBlocking {
        val repository = PortableAccountDataRepository(db)
        repository.persistOwnership(id(1), id(2))
        repository.persistOwnership(id(3), id(4))
        val wave = PortableAccountDataCodec.listening(PortableLocalListeningRow(id(6), null, id(8), null, null,
            null, 1, 120_000, 130_000, false, "WAVE", "GENERAL", 120_001, "sad", id(9), null, "AUTO"))
        val preference = PortableAccountDataCodec.checked(id(7), "PREFERENCE", buildJsonObject {
            put("version", 1); put("updated_at_ms", 120_002); put("track_key", id(8))
            put("title", JsonNull); put("artist", JsonNull); put("rating", JsonNull)
            put("preference", "NEUTRAL"); put("excluded_from_taste", true)
        })
        repository.mergeRecords(id(1), listOf(wave))
        repository.mergeRecords(id(3), listOf(wave, preference))
        assertEquals(1, db.historyDao().activityListens(id(2), 0, 130_000, null).size)
        assertTrue(db.historyDao().activityListens(id(4), 0, 130_000, null).isEmpty())
    }

    @Test fun portablePreferenceKeepsServerIdentityWhenItIsCapturedAgain() = runBlocking {
        val repository = PortableAccountDataRepository(db)
        val account = id(1); val profile = id(2)
        val local = id(50); val server = id(51)
        repository.persistOwnership(account, profile)
        db.libraryDao().upsertTrackRef(UserTrackRefEntity(local, server, null, null, "UNRESOLVED", "Adieu",
            "Rammstein", null, null, null, "CLEAN", 1, 0, 1, 1, null, profile))
        db.libraryDao().upsertPreference(UserTrackPreferenceEntity(local, "LIKED", null, false, "CLEAN", 0, 2, profile, likedAtMs = 1))
        val scope = checkNotNull(db.portableAccountDao().scope(profile))

        assertTrue(repository.capturePage(account, profile, scope, "PREFERENCE"))

        val preference = checkNotNull(repository.uploadPage(account, profile)).records.single()
        assertEquals(PortableAccountDataRepository.stableId(account, "preference:v1:$server"), preference.recordId)
        assertEquals(server, preference.document.getValue("track_key").jsonPrimitive.content)
        assertEquals(1L, preference.document.getValue("liked_at_ms").jsonPrimitive.long)
        assertEquals(2L, preference.document.getValue("updated_at_ms").jsonPrimitive.long)
    }

    @Test fun uploadRewritesStagedPreferenceAliasOnlyForItsOwnProfile() = runBlocking {
        val repository = PortableAccountDataRepository(db)
        val account = id(1); val profile = id(2); val otherProfile = id(3)
        val local = id(50); val server = id(51); val otherLocal = id(52)
        repository.persistOwnership(account, profile)
        repository.persistOwnership(account, otherProfile)
        listOf(local to profile, otherLocal to otherProfile).forEach { (ref, scope) ->
            db.libraryDao().upsertTrackRef(UserTrackRefEntity(ref, server, null, null, "UNRESOLVED", "Adieu",
                "Rammstein", null, null, null, "CLEAN", 1, 0, 1, 1, null, scope))
        }
        fun preference(key: String, updatedAt: Int, value: String) = PortableAccountDataCodec.checked(
            PortableAccountDataRepository.stableId(account, "preference:v1:$key"), "PREFERENCE", buildJsonObject {
                put("version", 1); put("updated_at_ms", updatedAt); put("track_key", key)
                put("title", "Adieu"); put("artist", "Rammstein"); put("preference", value)
                put("rating", JsonNull); put("excluded_from_taste", false)
            },
        )
        repository.mergeRecords(account, listOf(preference(server, 1, "NEUTRAL"),
            preference(otherLocal, 2, "LIKED"), preference(local, 3, "LIKED")))

        val page = checkNotNull(repository.uploadPage(account, profile))
        assertEquals(listOf(preference(server, 3, "LIKED"), preference(otherLocal, 2, "LIKED")), page.records)
        assertEquals(db.portableAccountDao().latestRevision(account), page.throughRevision)
        repository.acknowledgeUpload(account, profile, page.throughRevision)
        assertNull(repository.uploadPage(account, profile))
    }

    @Test fun removalOnlyCleansEmptyLocalMetadataAndKeepsMusic() = runBlocking {
        val repository = PortableAccountDataRepository(db)
        val account = id(1)
        repository.persistOwnership(account, null)
        repository.removeEmptyLocalAccount(account)
        assertNull(db.portableAccountDao().scope(PortableAccountDataRepository.STANDALONE_PROFILE))
        repository.persistOwnership(account, null)
        LocalLibraryCommandRepository(db).add(AddLocalTrackCommand(null, LocalId(id(50)), LocalId(id(51)), LocalId(id(52)), "Track", "Artist", 1))
        assertTrue(runCatching { repository.removeEmptyLocalAccount(account) }.isFailure)
        assertNotNull(db.libraryDao().trackRef(id(50)))
        assertEquals(account, db.portableAccountDao().scope(PortableAccountDataRepository.STANDALONE_PROFILE)?.accountId)
    }

    @Test fun legacyArtistHeartAndOfflineUnlikeConvergeAcrossTwoDatabases(): Unit = runBlocking {
        val account = id(1)
        val profile = id(2)
        val first = PortableAccountDataRepository(db)
        val original = CollectionPreferenceEvent(owner = account, kind = "artist", target = "mb:${id(51)}",
            liked = true, label = "Band", route = id(50))
        db.collectionPreferences().record(original)
        db.collectionPreferences().record(original.copy(owner = id(3), target = "mb:${id(52)}"))
        assertTrue(first.captureLegacyArtistPreferences(account))
        val migrated = checkNotNull(first.uploadPage(account, profile, artistPreferences = true)).records.single()
        assertNull(first.uploadPage(account, profile))
        val other = AutPlayDatabase.open(context, "${name}.second")
        try {
            val second = PortableAccountDataRepository(other)
            second.mergeRecords(account, listOf(migrated))
            val visible = other.observeCollectionFavorites(account, profile).first().single()
            assertEquals(original.target, visible.route)
            second.setArtistPreference(account, original.copy(liked = false), 2)
            val removed = checkNotNull(second.uploadPage(account, profile, artistPreferences = true)).records.single()
            first.mergeRecords(account, listOf(removed, migrated))
            assertTrue(db.observeCollectionFavorites(account, profile).first().isEmpty())
            assertTrue(other.observeCollectionFavorites(account, profile).first().isEmpty())
            assertEquals(1, db.observeCollectionFavorites(id(3), profile).first().size)
        } finally {
            other.close()
        }
    }

    @Test fun cachedProfileAliasMakesAnExistingMusicBrainzHeartWorkOfflineOnAnotherPhone(): Unit = runBlocking {
        val account = id(1)
        val profile = id(2)
        val route = id(50)
        val mbid = id(51)
        val key = "mb:$mbid"
        val first = PortableAccountDataRepository(db)
        val original = CollectionPreferenceEvent(owner = account, kind = "artist", target = key,
            liked = true, label = "Band", route = route)
        first.setArtistPreference(account, original, 5)
        db.catalogProjectionDao().putCatalogPage(CatalogPage(profile, "ranking-v2:$account:$route",
            """{"artist_mbid":"$mbid"}""", 6))
        assertTrue(first.captureArtistAliases(account, profile))
        val liked = checkNotNull(first.uploadPage(account, profile, artistPreferences = true)).records.single()
        assertEquals(listOf("$profile/$route"), PortableAccountDataCodec.artistAliases(liked.document))

        val other = AutPlayDatabase.open(context, "${name}.second")
        try {
            val second = PortableAccountDataRepository(other)
            second.mergeRecords(account, listOf(liked))
            val detail = DetailTarget(DetailKind.Artist, route)
            val band = ArtistSummary(ArtistKey(ServerProfileId(profile), ArtistId(route)), "Band",
                null, null, null, null, null)
            suspend fun checkHeart(expected: Boolean) {
                val state = other.observeCollectionFavoriteState(account, profile).first()
                val controls = MainCollectionPreferences(context, other, second, account, profile, state)
                val target = controls.target(detail, band, null, null, null, null)
                assertEquals("artist" to key, target)
                assertEquals(expected, controls.liked(target))
            }
            assertTrue(other.observeCollectionFavoriteState(account, id(3)).first().artistKeysByRoute.isEmpty())
            checkHeart(true)
            second.setArtistPreference(account, original.copy(liked = false), 7)
            checkHeart(false)
            val removed = checkNotNull(second.uploadPage(account, profile, artistPreferences = true)).records.single()
            assertEquals(liked.recordId, removed.recordId)
            assertEquals(listOf("$profile/$route"), PortableAccountDataCodec.artistAliases(removed.document))
            first.mergeRecords(account, listOf(removed, liked))
            assertTrue(db.observeCollectionFavorites(account, profile).first().isEmpty())
        } finally {
            other.close()
        }
    }

    @Test fun linkedProfileUsesLocalRankingUntilAnAccountHistorySnapshotArrives() = runBlocking {
        val account = id(1)
        val profile = id(2)
        val track = id(51)
        val now = 90 * 86_400_000L
        db.libraryDao().upsertTrackRef(UserTrackRefEntity(track, null, null, null, "UNRESOLVED", "Song",
            "Local band", null, 60_000, null, "CLEAN", 1, 0, 1, 1, null, profile))
        db.historyDao().insert(ListeningEventEntity(id(10), track, null, now, 45_000, 60_000,
            null, "ORGANIC", "GENERAL", null, "NONE", false, "CLEAN", now, serverProfileId = profile))

        val repository = PortableAccountDataRepository(db)
        val ranking = CoreProductRepository(db).mostListenedArtists(profile, account, now)
        assertEquals("Local band", ranking.first().single().artistName)
        repository.applyPage(id(3), profile, "history", PortableDataPage(id(3), emptyList(), null, null))
        assertEquals("Local band", ranking.first().single().artistName)
        repository.applyPage(account, profile, "history", PortableDataPage(account, emptyList(), null, null))
        assertTrue(ranking.first().isEmpty())
        repository.beginPass(account, profile)
        assertTrue(ranking.first().isEmpty())
    }

    @Test fun weeklyAndMonthlyLeadersMatchAfterHistoryTransfer() = runBlocking {
        val account = id(1)
        val profile = id(2)
        val destination = id(3)
        val now = java.time.Instant.parse("2026-03-20T12:00:00Z").toEpochMilli()
        val week = 7 * 86_400_000L
        val history = mutableListOf<PortableDataRecord>()
        suspend fun play(artist: String, ageMs: Long, ms: Long) {
            val event = id(10 + history.size)
            val track = id(50 + history.size)
            val started = now - ageMs
            db.libraryDao().upsertTrackRef(UserTrackRefEntity(track, null, null, null, "UNRESOLVED",
                "Track", artist, null, 60_000, null, "CLEAN", 1, 0, 1, 1, null, profile))
            db.historyDao().insert(ListeningEventEntity(event, track, null, started, ms, 60_000,
                null, "ORGANIC", "GENERAL", null, "NONE", false, "CLEAN", now, serverProfileId = profile))
            history += PortableAccountDataCodec.listening(PortableLocalListeningRow(event, null, track,
                "Track", artist, null, started, ms, 60_000, false, "ORGANIC", "GENERAL", now))
        }
        play("Lewis Del Mar", week, 55_000)
        play("Two", 1, 22_000)
        play("Two", 2, 23_000)
        play("Three", 3, 35_000)
        play("Four", 4, 25_000)
        play("Five", 5, 15_000)
        play("Six", 6, 5_000)
        play("Six", week + 1, 58_000)
        play("Previous month", 30 * 86_400_000L, 60_000)
        PortableAccountDataRepository(db).mergeRecords(account, history)
        val library = CoreProductRepository(db)
        val weekly = listOf("Lewis Del Mar" to 55_000L, "Two" to 45_000L, "Three" to 35_000L,
            "Four" to 25_000L, "Five" to 15_000L)
        val monthly = listOf("Six" to 63_000L) + weekly.take(4)
        for ((source, owner) in listOf(profile to null, destination to account)) {
            suspend fun ranking(month: Boolean) = library.mostListenedArtists(source, owner, now, monthly = month)
                .first().map { it.artistName to it.listenedMs }
            assertEquals(weekly, ranking(false))
            assertEquals(monthly, ranking(true))
        }
    }

    @Test fun libraryRankingUsesOnlyAccountHistoryAndComparesTwoWeeks() = runBlocking {
        val account = id(1)
        val day = 86_400_000L
        val now = 90 * day
        val first = PortableAccountDataRepository(db)
        fun play(event: Int, age: Int, ms: Int, artist: String = "Band", alias: Int? = null) =
            PortableAccountDataCodec.listening(PortableLocalListeningRow(id(event), alias?.let(::id), id(50),
                "Track", artist, null, now - age * day, ms.toLong(), 60000, false, "ORGANIC", "GENERAL", now))
        first.mergeRecords(account, listOf(play(10, 14, 10000), play(11, 7, 20000, alias = 12),
            play(12, 7, 20000), play(13, 1, 20000), play(14, 3, 10000, "New band"), play(16, 15, 40000)))
        first.mergeRecords(id(3), listOf(play(15, 2, 60000, "Another account")))
        val ranking = CoreProductRepository(db).mostListenedArtists(id(2), account, now).first()
        assertEquals(listOf("Band", "New band"), ranking.map { it.artistName })
        assertEquals(40000L, ranking.first().listenedMs)
        assertEquals(30000L, ranking.first().changeMs)
        assertNull(ranking.last().changeMs)

        val clock = MutableStateFlow(now)
        val displayed = CompletableDeferred<Unit>()
        val updates = async {
            CoreProductRepository(db).mostListenedArtists(id(2), account, clock)
                .onEach { displayed.complete(Unit) }.take(2).toList()
        }
        withTimeout(5_000) {
            displayed.await()
            clock.value += day
            assertEquals(listOf(30000L, null), updates.await().map { it.first().changeMs })
        }
    }

    @Test fun aliasesCutoffsCrashRetryAndLastPageContinuationPreserveOneLogicalEvent() = runBlocking {
        val account = id(1); val profile = id(2)
        val repository = PortableAccountDataRepository(db)
        repository.persistOwnership(account, profile)
        repository.persistOwnership(account, null, 100)
        assertTrue(runCatching { repository.persistOwnership(id(3), profile) }.isFailure)
        val first = listening(id(10), id(20))
        val originalBase = listening(id(20), null)
        val original = PortableAccountDataCodec.checked(originalBase.recordId, "LISTENING", JsonObject(originalBase.document + mapOf(
            "title" to JsonPrimitive("Zulu"), "artist" to JsonPrimitive("Other artist"),
            "event_origin" to JsonPrimitive("SEARCH"), "context" to JsonPrimitive("SLEEP"),
        )))
        repository.mergeRecords(account, listOf(original, first))
        assertEquals(1, repository.listeningPage(account).size)
        val revision = db.portableAccountDao().latestRevision(account)
        repository.mergeRecords(account, listOf(first, original))
        assertEquals(revision, db.portableAccountDao().latestRevision(account))
        assertEquals(100L, db.portableAccountDao().scope(PortableAccountDataRepository.STANDALONE_PROFILE)!!.ownerSinceMs)

        LocalLibraryCommandRepository(db).add(AddLocalTrackCommand(null, LocalId(id(50)), LocalId(id(51)), LocalId(id(52)), "Track", "Artist", 1))
        val library = LibraryVerticalSliceRepository(db)
        library.recordListening(null, LocalId(id(53)), LocalId(id(50)), 30000, 60000, false, "ORGANIC", now = 50)
        library.recordListening(null, LocalId(id(54)), LocalId(id(50)), 30000, 60000, false, "ORGANIC", now = 200)

        val downloaded = PortableAccountDataCodec.checked(id(30), "TASTE", buildJsonObject {
            put("version", 1); put("updated_at_ms", 2); put("track_key", id(50)); put("interaction", "LIKE"); put("weight", 1000)
        })
        var uploads = 0
        var failFirstUpload = true
        val transport = object : PortableAccountDataTransport {
            override suspend fun upload(accountId: String, records: List<PortableDataRecord>) {
                assertEquals(account, accountId); assertTrue(records.size <= 32)
                uploads++
                if (failFirstUpload) { failFirstUpload = false; throw java.io.IOException("injected") }
            }
            override suspend fun download(accountId: String, source: String, after: PortableDataCursor): PortableDataPage {
                return if (source == "tastes") PortableDataPage(account, listOf(downloaded), PortableDataCursor("2026-10-08T00:00:00Z", id(99)), null)
                else PortableDataPage(account, emptyList(), null, null)
            }
        }
        // Artist download/backfill, eight local stages, one upload, and six sources: the last remote page exactly
        // consumes the budget. Its newly imported row still needs a final upload continuation.
        assertTrue(runCatching { PortableAccountDataSync(repository, transport, maxPages = 17).run(account, profile) }.isFailure)
        assertEquals(0L, repository.cursor(account, profile, "upload").uploadedRevision)
        assertEquals(PortableAccountDataSyncOutcome.CONTINUE, PortableAccountDataSync(repository, transport, maxPages = 7).run(account, profile))
        assertFalse(repository.cursor(account, profile, "pass").complete)
        assertEquals(PortableAccountDataSyncOutcome.COMPLETE, PortableAccountDataSync(repository, transport, maxPages = 1).run(account, profile))
        assertTrue(repository.cursor(account, profile, "pass").complete)
        assertEquals(2, repository.listeningPage(account).size)
        val aliases = repository.listeningPage(account).flatMap { it.document["event_ids"]!!.jsonArray.map { value -> value.jsonPrimitive.content } }
        assertFalse(id(53) in aliases); assertTrue(id(54) in aliases)
        assertEquals(3, uploads)
        val foreignPage = PortableDataPage(id(3), listOf(listening(id(40), null)), PortableDataCursor("2026-10-09T00:00:00Z", id(40)), null)
        assertTrue(runCatching { repository.applyPage(account, profile, "records", foreignPage) }.isFailure)
        assertEquals(2, repository.listeningPage(account).size)
    }

    private fun listening(event: String, materialized: String?): PortableDataRecord = PortableAccountDataCodec.listening(
        PortableLocalListeningRow(event, materialized, id(50), "Track", "Artist", null, 1, 30000, 60000, false, "ORGANIC", "GENERAL", 2))
    private fun id(number: Int): String = "00000000-0000-0000-0000-%012d".format(number)
}
