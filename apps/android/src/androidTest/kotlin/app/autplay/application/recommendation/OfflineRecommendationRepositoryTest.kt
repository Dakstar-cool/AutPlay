package app.autplay.application.recommendation

import androidx.room3.withWriteTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.playback.NewPlaybackQueueEntry
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.application.playback.QueueEditorRepository
import app.autplay.application.server.ServerFeatureRepository
import app.autplay.voice.excludeGuest
import app.autplay.data.local.entity.ArtistCreditNameProjectionEntity
import app.autplay.data.local.entity.ArtistCreditProjectionEntity
import app.autplay.data.local.entity.ArtistProjectionEntity
import app.autplay.data.local.entity.CatalogArtistCreditLinkEntity
import app.autplay.data.local.entity.CatalogArtistCreditLinkOwnerEntity
import app.autplay.playback.PlaybackCommand
import app.autplay.playback.PlaybackSessionOwner
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.library.LibraryVerticalSliceRepository
import app.autplay.application.library.PlaylistImportFile
import app.autplay.application.library.SharedPlaylistTrack
import app.autplay.application.library.projectMetadata
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.CollectionPreferenceEvent
import app.autplay.data.local.entity.CatalogPage
import app.autplay.data.local.observeCollectionFavorites
import app.autplay.application.portableaccount.PortableAccountDataRepository
import app.autplay.LikedReleaseWindow
import app.autplay.likedReleaseArtists
import app.autplay.loadLikedArtistReleases
import app.autplay.data.local.entity.LibraryEntryEntity
import app.autplay.data.local.entity.LocalAudioStateEntity
import app.autplay.data.local.entity.AggregateRedirectEntity
import app.autplay.data.local.entity.TombstoneEntity
import app.autplay.data.local.entity.RecordingProjectionEntity
import app.autplay.data.local.entity.RecommendationPackEntity
import app.autplay.data.local.entity.ReleaseProjectionEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.data.local.entity.UserTrackPreferenceEntity
import app.autplay.data.local.entity.TrackMetadataEntity
import app.autplay.data.local.entity.WaveSuitabilityEntity
import app.autplay.data.local.entity.WaveFit
import app.autplay.data.security.CredentialStore
import app.autplay.domain.DeviceId
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.erdtman.jcs.JsonCanonicalizer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OfflineRecommendationRepositoryTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "autplay-p11-recommendation.db"
    private lateinit var database: AutPlayDatabase

    @Before
    fun setUp() = runBlocking {
        context.deleteDatabase(name)
        database = AutPlayDatabase.open(context, name)
        seedLocalTrack(database, PROFILE, TRACK, LOCAL_RECORDING, RECORDING)
    }

    @After
    fun clean() {
        database.close()
        context.deleteDatabase(name)
    }

    @Test
    fun ownerIsolationAndLocallyAvailablePackMappingFailClosed() = runBlocking {
        val repository = OfflineRecommendationRepository(database)
        repository.storeVerifiedPack(pack(), BINDING, NOW)

        val feed = repository.loadHomeFeed(BINDING, NOW)
        assertEquals("FRESH_OFFLINE_PACK", feed.statusCode)
        assertEquals(PACK, feed.packId)
        assertEquals(listOf(RECORDING), feed.recommendationSections.values.flatten().map { it.recordingId })

        val other = ClientEventBinding(UserId(OTHER_USER), DeviceId(OTHER_DEVICE), ServerProfileId(OTHER_PROFILE))
        val isolated = repository.loadHomeFeed(other, NOW)
        assertEquals("NO_USABLE_OFFLINE_PACK", isolated.statusCode)
        assertTrue(isolated.recommendationSections.isEmpty())
        assertTrue(database.recommendationPackDao().latest(OTHER_PROFILE, OTHER_USER, 5).isEmpty())

        val sameProfileOtherOwner = ClientEventBinding(UserId(OTHER_USER), DeviceId(OTHER_DEVICE), ServerProfileId(PROFILE))
        val crossOwnerAttempt = runCatching {
            repository.storeVerifiedPack(
                pack(OTHER_USER, OTHER_DEVICE, OTHER_PACK, OTHER_REQUEST),
                sameProfileOtherOwner,
                NOW,
            )
        }
        assertTrue(crossOwnerAttempt.isFailure)
        assertTrue(database.recommendationPackDao().latest(PROFILE, OTHER_USER, 5).isEmpty())
    }

    @Test
    fun offlineCleanupKeepsTheLastFallbackMillisecondAndPreservesImpressions() = runBlocking {
        val repo = OfflineRecommendationRepository(database)
        val dao = database.recommendationPackDao()
        repo.storeVerifiedPack(pack(), BINDING, NOW)
        LibraryVerticalSliceRepository(database).setPreference(
            BINDING, LocalId(TRACK), LocalId(PREFERENCE_EVENT), "LIKED", false, null, NOW + 1,
        )
        val item = repo.loadHomeFeed(BINDING, NOW + 2).recommendationSections.values.flatten().single()
        val impression = repo.recordPresentation(BINDING, LocalId(PACK), item, NOW + 3)
        val eventId = impression.impressionEventId.value
        val journal = requireNotNull(database.journalDao().event(eventId))
        val lastFallback = EXPIRES + 86_400_000L
        val stale = repo.loadHomeFeed(BINDING, lastFallback)
        assertTrue(stale.isStaleFallback)
        assertEquals(PACK, stale.packId)
        assertEquals(1, dao.deltaCount(PROFILE, USER))

        repeat(2) {
            assertEquals(null, repo.loadHomeFeed(BINDING, lastFallback + 1).packId)
            assertEquals(null, dao.pack(PACK, PROFILE, USER))
            assertEquals(0, dao.deltaCount(PROFILE, USER))
            assertEquals(PACK, dao.presentationByEventId(eventId)?.offlinePackId)
            assertEquals(journal.payloadJson, database.journalDao().event(eventId)?.payloadJson)
            assertEquals(2, database.journalDao().eventCount())
        }
    }

    @Test
    fun onlyVerifiedRefreshPrunesTheBoundOwnersExpiredPacks() = runBlocking {
        val repo = OfflineRecommendationRepository(database)
        val dao = database.recommendationPackDao()
        repo.storeVerifiedPack(pack(), BINDING, NOW)
        dao.upsert(pack(OTHER_USER, OTHER_DEVICE, EVENT_ONE, OTHER_REQUEST))
        dao.upsert(pack(packId = EVENT_TWO).copy(serverProfileId = OTHER_PROFILE))
        val later = EXPIRES + 86_400_001L
        repo.loadHomeFeed(BINDING.copy(deviceId = DeviceId(OTHER_DEVICE)), later)
        repo.loadHomeFeed(BINDING.copy(journalEpoch = LocalId(OTHER_REQUEST)), later)
        val next = pack(packId = OTHER_PACK, requestId = OTHER_REQUEST, expiresAtMs = later + 60_000)
        assertTrue(runCatching {
            repo.storeVerifiedPack(next.copy(payloadSha256 = ByteArray(32)), BINDING, later)
        }.isFailure)
        assertEquals(PACK, dao.pack(PACK, PROFILE, USER)?.offlinePackId)

        repo.storeVerifiedPack(next, BINDING, later)
        assertEquals(listOf(OTHER_PACK), dao.latest(PROFILE, USER, 10).map { it.offlinePackId })
        assertEquals(EVENT_ONE, dao.pack(EVENT_ONE, PROFILE, OTHER_USER)?.offlinePackId)
        assertEquals(EVENT_TWO, dao.pack(EVENT_TWO, OTHER_PROFILE, USER)?.offlinePackId)
        assertEquals(OTHER_PACK, repo.loadHomeFeed(BINDING, later).packId)
    }

    @Test
    fun oldInstallationDrainsInBatchesWithoutEvictingFreshWaveCandidates() = runBlocking {
        val repo = OfflineRecommendationRepository(database)
        val dao = database.recommendationPackDao()
        repo.storeVerifiedPack(pack(), BINDING, NOW)
        repeat(16) { dao.upsert(pack(packId = LocalId.random().value)) }
        val later = EXPIRES + 86_400_001L
        val fresh = List(8) { LocalId.random().value }
        for (id in fresh) dao.upsert(pack(packId = id, expiresAtMs = later + 60_000))

        repo.loadHomeFeed(BINDING, later)
        assertEquals(9, dao.latest(PROFILE, USER, 30).size)
        repo.loadHomeFeed(BINDING, later)
        assertEquals(fresh.toSet(), dao.latest(PROFILE, USER, 30).map { it.offlinePackId }.toSet())
    }

    @Test
    fun downloadedServerTrackWithoutLocalRecordingProjectionRemainsEligible() = runBlocking {
        val original = checkNotNull(database.libraryDao().trackRef(TRACK))
        database.libraryDao().upsertTrackRef(original.copy(localRecordingId = null))
        val repository = OfflineRecommendationRepository(database)
        repository.storeVerifiedPack(pack(), BINDING, NOW)
        val feed = repository.loadHomeFeed(BINDING, NOW)
        assertEquals(listOf(RECORDING), feed.recommendationSections.values.flatten().map { it.recordingId })

        database.libraryDao().upsertTrackRef(original.copy(localRecordingId = null, resolutionStatus = "UNRESOLVED"))
        assertTrue(repository.loadHomeFeed(BINDING, NOW + 1).recommendationSections.isEmpty())
        database.libraryDao().upsertTrackRef(original.copy(localRecordingId = null, deletedAtMs = NOW))
        assertTrue(repository.loadHomeFeed(BINDING, NOW + 2).recommendationSections.isEmpty())
    }

    @Test
    fun serverOnlyRecommendationStillRejectsRedirectedRecordings() = runBlocking {
        val original = checkNotNull(database.libraryDao().trackRef(TRACK))
        database.libraryDao().upsertTrackRef(original.copy(localRecordingId = null))
        val repository = OfflineRecommendationRepository(database)
        repository.storeVerifiedPack(pack(), BINDING, NOW)
        assertFalse(repository.loadHomeFeed(BINDING, NOW).recommendationSections.isEmpty())
        database.syncDao().upsertRedirect(AggregateRedirectEntity(
            serverProfileId = PROFILE, aggregateType = "RECORDING", aliasLocalId = LOCAL_RECORDING,
            aliasServerId = RECORDING, canonicalLocalId = "00000000-0000-0000-0000-000000000901",
            canonicalServerId = "00000000-0000-0000-0000-000000000902", createdByServerSequence = 1, createdAtMs = NOW,
        ))
        assertTrue(repository.loadHomeFeed(BINDING, NOW + 1).recommendationSections.isEmpty())
    }

    @Test
    fun serverOnlyRecommendationStillRejectsRecordingTombstones() = runBlocking {
        val original = checkNotNull(database.libraryDao().trackRef(TRACK))
        database.libraryDao().upsertTrackRef(original.copy(localRecordingId = null))
        val repository = OfflineRecommendationRepository(database)
        repository.storeVerifiedPack(pack(), BINDING, NOW)
        assertFalse(repository.loadHomeFeed(BINDING, NOW).recommendationSections.isEmpty())
        database.syncDao().upsertTombstone(TombstoneEntity(
            tombstoneId = "00000000-0000-0000-0000-000000000903", serverProfileId = PROFILE,
            aggregateType = "RECORDING", aggregateLocalId = LOCAL_RECORDING,
            aggregateServerId = RECORDING, deletedByEventId = EVENT_ONE,
            deletedAtMs = NOW, retainUntilMs = NOW + 1000, serverAcked = true,
        ))
        assertTrue(repository.loadHomeFeed(BINDING, NOW + 1).recommendationSections.isEmpty())
    }

    @Test
    fun mockedProductionTransportRefreshesAndStoresVerifiedPack() = runBlocking {
        val source = pack()
        val repository = OfflineRecommendationRepository(database)
        val decoded = repository.refreshPack(
            BINDING,
            RecommendationPackTransport { binding, request ->
                assertEquals(BINDING, binding)
                assertEquals("cpu-baseline", request.pipelineKey)
                DownloadedRecommendationPack(
                    offlinePackId = source.offlinePackId,
                    recommendationRequestId = REQUEST,
                    payloadVersion = 1,
                    payloadEncoding = "RAW_JSON",
                    payloadBase64 = Base64.getEncoder().encodeToString(source.payload),
                    payloadSha256 = source.payloadSha256.joinToString("") { "%02x".format(it.toInt() and 0xff) },
                    createdAtMs = source.createdAtMs,
                    expiresAtMs = source.expiresAtMs,
                )
            },
            NOW,
        )
        assertEquals(PACK, decoded.offlinePackId)
        assertEquals(PACK, database.recommendationPackDao().latest(PROFILE, USER, 5).single().offlinePackId)
    }

    @Test
    fun samePresentationRecompositionAndRestartReuseFirstStableEventId() = runBlocking {
        val firstRepository = OfflineRecommendationRepository(database, eventIdFactory = { LocalId(EVENT_ONE) })
        firstRepository.storeVerifiedPack(pack(), BINDING, NOW)
        val item = firstRepository.loadHomeFeed(BINDING, NOW).recommendationSections.values.flatten().single()
        val first = firstRepository.recordPresentation(BINDING, LocalId(PACK), item, NOW)
        val recomposed = firstRepository.recordPresentation(BINDING, LocalId(PACK), item, NOW + 1)
        assertFalse(first.duplicate)
        assertTrue(recomposed.duplicate)
        assertEquals(EVENT_ONE, recomposed.impressionEventId.value)

        database.close()
        database = AutPlayDatabase.open(context, name)
        val restartedRepository = OfflineRecommendationRepository(database, eventIdFactory = { LocalId(EVENT_TWO) })
        val restartedItem = restartedRepository.loadHomeFeed(BINDING, NOW + 2).recommendationSections.values.flatten().single()
        val restarted = restartedRepository.recordPresentation(BINDING, LocalId(PACK), restartedItem, NOW + 2)

        assertTrue(restarted.duplicate)
        assertEquals(EVENT_ONE, restarted.impressionEventId.value)
        assertNotEquals(EVENT_TWO, restarted.impressionEventId.value)
        assertEquals(1, database.recommendationPackDao().presentationCount(PROFILE, USER))
        assertEquals(1, database.journalDao().eventCount())
        val journal = database.journalDao().event(EVENT_ONE)!!
        assertEquals("RECOMMENDATION_IMPRESSION_RECORDED", journal.eventType)
        assertEquals("USER_INTERACTION_EVENT", journal.aggregateType)
        assertTrue(journal.payloadJson.contains("\"source_rank\":1"))
        assertTrue(journal.payloadJson.contains("\"offline_pack_id\":\"$PACK\""))
    }

    @Test
    fun temporalDeltaSurvivesRestartCreatesImpressionOnlyOnVisibilityAndPurgesOnUnbind() = runBlocking {
        val repository = OfflineRecommendationRepository(database, eventIdFactory = { LocalId(EVENT_ONE) })
        repository.storeVerifiedPack(pack(), BINDING, NOW)
        LibraryVerticalSliceRepository(database).setPreference(
            BINDING,
            LocalId(TRACK),
            LocalId(PREFERENCE_EVENT),
            "LIKED",
            false,
            null,
            NOW + 1,
        )

        val firstItem = repository.loadHomeFeed(BINDING, NOW + 2).recommendationSections.values.flatten().single()
        val deltaId = requireNotNull(firstItem.deltaId)
        val deltaEventId = requireNotNull(firstItem.impressionEventId)
        assertEquals("local_temporal_delta", firstItem.source)
        assertEquals(1, database.recommendationPackDao().deltaCount(PROFILE, USER))
        assertEquals(1, database.journalDao().eventCount())

        database.close()
        database = AutPlayDatabase.open(context, name)
        val restarted = OfflineRecommendationRepository(database, eventIdFactory = { LocalId(EVENT_TWO) })
        val restartedItem = restarted.loadHomeFeed(BINDING, NOW + 3).recommendationSections.values.flatten().single()
        assertEquals(deltaId, restartedItem.deltaId)
        assertEquals(deltaEventId, restartedItem.impressionEventId)
        assertEquals(1, database.journalDao().eventCount())

        val presented = restarted.recordPresentation(BINDING, LocalId(PACK), restartedItem, NOW + 3)
        val repeated = restarted.recordPresentation(BINDING, LocalId(PACK), restartedItem, NOW + 4)
        assertEquals(deltaEventId, presented.impressionEventId.value)
        assertTrue(repeated.duplicate)
        assertEquals(2, database.journalDao().eventCount())

        restarted.purgeLocalRecommendationContext(PROFILE)
        assertTrue(database.recommendationPackDao().latest(PROFILE, USER, 5).isEmpty())
        assertEquals(0, database.recommendationPackDao().deltaCount(PROFILE, USER))
        assertEquals(0, database.recommendationPackDao().presentationCount(PROFILE, USER))
        assertEquals(2, database.journalDao().eventCount())
        assertEquals(TRACK, requireNotNull(database.libraryDao().trackRef(TRACK)).localUserTrackRefId)
    }

    @Test
    fun expiredDeltaFallsBackWithoutChangingExistingPresentationAttribution() = runBlocking {
        val repository = OfflineRecommendationRepository(database, eventIdFactory = { LocalId(EVENT_ONE) })
        val parentExpiry = NOW + OfflineTemporalDeltaCodec.MAX_DELTA_LIFETIME_MS + 10_000
        repository.storeVerifiedPack(pack(expiresAtMs = parentExpiry), BINDING, NOW)
        LibraryVerticalSliceRepository(database).setPreference(
            BINDING,
            LocalId(TRACK),
            LocalId(PREFERENCE_EVENT),
            "LIKED",
            false,
            null,
            NOW + 1,
        )
        val deltaItem = repository.loadHomeFeed(BINDING, NOW + 2).recommendationSections.values.flatten().single()
        val first = repository.recordPresentation(BINDING, LocalId(PACK), deltaItem, NOW + 3)

        val afterExpiry = NOW + 2 + OfflineTemporalDeltaCodec.MAX_DELTA_LIFETIME_MS
        val baseItem = repository.loadHomeFeed(BINDING, afterExpiry).recommendationSections.values.flatten().single()
        assertEquals("offline_pack", baseItem.source)
        assertEquals(null, baseItem.deltaId)

        val repeated = repository.recordPresentation(BINDING, LocalId(PACK), baseItem, afterExpiry)
        assertTrue(repeated.duplicate)
        assertEquals(first.impressionEventId, repeated.impressionEventId)
        assertEquals(1, database.recommendationPackDao().presentationCount(PROFILE, USER))
        assertEquals(2, database.journalDao().eventCount())
        repository.activatePresentedPlayback(BINDING, LocalId(PACK), baseItem, first.impressionEventId, afterExpiry, { true })
        val queue = requireNotNull(app.autplay.application.playback.PlaybackPersistenceRepository(database).restoreActive(afterExpiry))
        assertEquals(
            repository.attributionJson(LocalId(PACK), first.impressionEventId, deltaItem),
            queue.entries.single().recommendationAttributionJson,
        )
        assertEquals(2, database.journalDao().eventCount())
    }

    @Test
    fun refreshRevalidatesBindingBeforeCommittingDownloadedPack() = runBlocking {
        val source = pack()
        val repository = OfflineRecommendationRepository(database)
        val failure = runCatching {
            repository.refreshPack(
                BINDING,
                RecommendationPackTransport { _, _ ->
                    DownloadedRecommendationPack(
                        offlinePackId = source.offlinePackId,
                        recommendationRequestId = REQUEST,
                        payloadVersion = 1,
                        payloadEncoding = "RAW_JSON",
                        payloadBase64 = Base64.getEncoder().encodeToString(source.payload),
                        payloadSha256 = source.payloadSha256.joinToString("") { "%02x".format(it.toInt() and 0xff) },
                        createdAtMs = source.createdAtMs,
                        expiresAtMs = source.expiresAtMs,
                    )
                },
                NOW,
                isBindingActive = { false },
            )
        }
        assertTrue(failure.isFailure)
        assertTrue(database.recommendationPackDao().latest(PROFILE, USER, 5).isEmpty())
    }

    @Test
    fun mappingAndJournalRollBackTogetherWhenJournalStepFails() = runBlocking {
        val base = OfflineRecommendationRepository(database)
        base.storeVerifiedPack(pack(), BINDING, NOW)
        val item = base.loadHomeFeed(BINDING, NOW).recommendationSections.values.flatten().single()
        val failing = OfflineRecommendationRepository(
            database,
            eventIdFactory = { LocalId(EVENT_ONE) },
            failureInjector = PresentationFailureInjector { error("injected") },
        )

        val failure = runCatching {
            failing.recordPresentation(BINDING, LocalId(PRESENTATION_TWO), item, NOW)
        }
        assertTrue(failure.isFailure)
        assertEquals(0, database.recommendationPackDao().presentationCount(PROFILE, USER))
        assertEquals(0, database.journalDao().eventCount())
    }

    @Test
    fun artistHeartUsesCachedServerOverviewUntilDayFourteenWithoutHistory(): Unit = runBlocking {
        val artist = "aaaa0000-0000-4000-8000-000000000001"
        val event = CollectionPreferenceEvent(owner = USER, kind = "artist", target = "mb:$artist", liked = true, label = "QA Duo")
        val portable = PortableAccountDataRepository(database)
        val dao = database.catalogProjectionDao()
        val overview = InstrumentationRegistry.getInstrumentation().context.assets
            .open("liked-artist-overview.json").bufferedReader().use { it.readText() }
        dao.putCatalogPage(CatalogPage(PROFILE, app.autplay.artistOverviewCacheKey(USER, artist), overview, NOW))
        suspend fun releases(day: String, owner: String = USER, profile: String = PROFILE): List<String> {
            val saved = database.observeCollectionFavorites(owner, profile).first()
            var ids = emptyList<String>()
            loadLikedArtistReleases(likedReleaseArtists(owner, saved), owner, profile,
                read = { dao.catalogPage(profile, it) }, save = { error("Offline") }, server = { null },
                discard = { error("An offline read cannot invalidate an artist page") },
                window = LikedReleaseWindow({ java.time.Instant.parse("${day}T00:00:00Z") }) { rows ->
                    assertTrue(rows.all { it.catalogueOnly && !it.fromSubscription })
                    ids = rows.map { it.stableId }
                })
            return ids
        }
        assertTrue(releases("2026-12-24").isEmpty())
        portable.setArtistPreference(USER, event, NOW)
        assertEquals(listOf(RELEASE), releases("2026-12-24"))
        assertTrue(releases("2026-12-24", owner = OTHER_USER).isEmpty())
        assertTrue(releases("2026-12-24", profile = OTHER_PROFILE).isEmpty())
        assertTrue(releases("2026-12-25").isEmpty())
        portable.setArtistPreference(USER, event.copy(liked = false), NOW + 1)
        assertTrue(releases("2026-12-24").isEmpty())
    }

    @Test
    fun artistNameRefreshDiscardsOnlyTheObservedPageInItsProfile(): Unit = runBlocking {
        val dao = database.catalogProjectionDao()
        val old = CatalogPage(PROFILE, "artist-alias", "first", NOW)
        val other = old.copy(profile = OTHER_PROFILE)
        val exact = old.copy(pageKey = "artist-exact")
        for (page in listOf(old, other, exact)) dao.putCatalogPage(page)
        suspend fun discard() = dao.discardUnchangedCatalogPage(PROFILE, old.pageKey, NOW, old.document)
        for (newer in listOf(old.copy(document = "replacement"), old.copy(observedAtMs = NOW + 1))) {
            dao.putCatalogPage(newer)
            discard()
            assertEquals(newer, dao.catalogPage(PROFILE, old.pageKey))
        }
        dao.putCatalogPage(old)
        discard()
        assertTrue(dao.catalogPage(PROFILE, old.pageKey) == null)
        assertEquals(other, dao.catalogPage(OTHER_PROFILE, old.pageKey))
        assertEquals(exact, dao.catalogPage(PROFILE, exact.pageKey))
    }

    @Test
    fun releaseLikesCountRecordingsAcrossAliasesAndIgnoreExcludedRefs() = runBlocking {
        val library = database.libraryDao()
        val track = requireNotNull(library.trackRef(TRACK))
        val like = UserTrackPreferenceEntity(TRACK, "LIKED", null, false, "SYNCED", 0, NOW, PROFILE)
        suspend fun likedIds() = database.recommendationPackDao().releaseArtistActivity(PROFILE, 0, NOW)
            .mapNotNull { it.likedTrack }
        library.upsertPreference(like)
        for (alias in listOf(track, track.copy(serverRecordingId = null))) {
            val id = LocalId.random().value
            library.upsertTrackRef(alias.copy(localUserTrackRefId = id))
            library.upsertPreference(like.copy(localUserTrackRefId = id))
        }
        assertEquals(listOf(RECORDING), likedIds())

        val local = LocalId.random().value
        val catalog = database.catalogProjectionDao()
        val projection = requireNotNull(catalog.recording(LOCAL_RECORDING))
        catalog.upsertRecordings(listOf(projection.copy(localRecordingId = local, serverRecordingId = null)))
        repeat(2) {
            val id = LocalId.random().value
            library.upsertTrackRef(track.copy(localUserTrackRefId = id, localRecordingId = local, serverRecordingId = null))
            library.upsertPreference(like.copy(localUserTrackRefId = id))
        }
        val third = track.copy(localUserTrackRefId = LocalId.random().value, localRecordingId = null,
            serverRecordingId = LocalId.random().value)
        val thirdLike = like.copy(localUserTrackRefId = third.localUserTrackRefId)
        library.upsertTrackRef(third)
        library.upsertPreference(thirdLike.copy(excludedFromTaste = true))
        assertEquals(setOf(RECORDING, local), likedIds().toSet())
        library.upsertPreference(thirdLike)
        assertEquals(3, likedIds().size)
        library.upsertTrackRef(third.copy(deletedAtMs = NOW))
        assertEquals(setOf(RECORDING, local), likedIds().toSet())
    }

    @Test
    fun releasesUseLifetimeListeningWithoutAnyLikesAndKeepCompactedPlays() = runBlocking {
        val repo = OfflineRecommendationRepository(database)
        repo.storeVerifiedPack(pack(), BINDING, NOW)
        val now = java.time.Instant.parse("2026-08-17T23:59:59.999Z").toEpochMilli()
        val old = now - 60L * 86_400_000
        suspend fun listen(at: Long, played: Long) {
            database.historyDao().insert(app.autplay.data.local.entity.ListeningEventEntity(
                LocalId.random().value, TRACK, RECORDING, at, played, 180_000L, played / 180_000.0,
                "ORGANIC", "GENERAL", null, "NONE", false, "SYNCED", now, serverProfileId = PROFILE,
            ))
        }
        suspend fun selected() = repo.loadHomeFeed(BINDING, now).releaseArtists
        repeat(19) { listen(old + it * 180_000L, 180_000L) }
        listen(old + 19 * 180_000L, 179_999L)
        listen(now + 1, 180_000L)
        assertTrue(selected().isEmpty())
        listen(now - 1, 1)
        assertEquals(setOf("autplay artist"), selected())
        repeat(100) { listen(now - 200 + it, 0) }
        assertEquals(setOf("autplay artist"), selected())
    }

    @Test
    fun portableListeningReplacesProfileTotalsAndNeverCountsTheSameListenTwice() = runBlocking {
        val repo = OfflineRecommendationRepository(database)
        repo.storeVerifiedPack(pack(), BINDING, NOW)
        val account = database.portableAccountDao()
        suspend fun record(owner: String, name: String, played: Long) {
            val doc = """{"artist":"$name","played_ms":$played,"started_at_ms":${NOW - 1}}"""
            account.putRecord(app.autplay.data.local.PortableAccountRecordEntity(
                owner, LocalId.random().value, "LISTENING", doc, "fixture", account.latestRevision(owner) + 1))
        }
        repeat(10) { i ->
            database.historyDao().insert(app.autplay.data.local.entity.ListeningEventEntity(
                LocalId.random().value, TRACK, RECORDING, NOW - (i+1) * 180_000L, 180_000L, 180_000L, 1.0,
                "ORGANIC", "GENERAL", null, "NONE", false, "SYNCED", NOW, serverProfileId = PROFILE,
            ))
        }
        record(OTHER_USER, "Other artist", 3_600_000L)
        record(USER, "AutPlay Artist", 1_800_000L)
        assertTrue(repo.loadHomeFeed(BINDING, NOW).releaseArtists.isEmpty())
        for (i in 1..13) record(USER, "Portable $i", 3_600_000L)
        assertEquals((1..13).map { "portable $it" }.toSet(), repo.loadHomeFeed(BINDING, NOW).releaseArtists)
    }

    @Test
    fun currentMonthReleasePreservesItsPrecisionAndOwner() = runBlocking {
        OfflineRecommendationRepository(database).storeVerifiedPack(pack(), BINDING, NOW)
        val dates = listOf("2026-07", "2026-08", "2026", "2026-09", "2026-08-03", "2026-08-18", "2026-08-16")
        database.catalogProjectionDao().upsertReleases(dates.map { date ->
            ReleaseProjectionEntity(
                localReleaseId = LocalId.random().value, serverReleaseId = null, serverReleaseGroupId = null,
                title = "Release $date", displayArtist = "AutPlay Artist", releaseDateText = date,
                releaseType = "ALBUM", artworkRef = null, catalogVersion = 8, projectionUpdatedAtMs = NOW, isDeleted = false,
            )
        })
        suspend fun recent(owner: String) = database.recommendationPackDao()
            .recentRelevantReleases(PROFILE, owner, "2026-08-11", "2026-08-17").map { it.releaseDateText }
        assertEquals(listOf("2026-08-16", "2026-08"), recent(USER))
        assertTrue(recent(OTHER_USER).isEmpty())
    }

    @Test
    fun relevantArtistReleaseDoesNotRequireOwningItsTracksAndRemainsProfileScoped() = runBlocking {
        OfflineRecommendationRepository(database).storeVerifiedPack(pack(), BINDING, NOW)
        database.catalogProjectionDao().upsertReleases(
            listOf(
                ReleaseProjectionEntity(
                    localReleaseId = RELEASE,
                    serverReleaseId = null,
                    serverReleaseGroupId = null,
                    title = "New release without owned tracks",
                    displayArtist = "AutPlay Artist",
                    releaseDateText = "2026-08-17",
                    releaseType = "ALBUM",
                    artworkRef = null,
                    catalogVersion = 8,
                    projectionUpdatedAtMs = NOW,
                    isDeleted = false,
                ),
            ),
        )

        val ownedArtistReleases = database.recommendationPackDao().recentRelevantReleases(PROFILE, USER, "2026-08-11", "2026-08-17")
        val otherProfileReleases = database.recommendationPackDao().recentRelevantReleases(OTHER_PROFILE, OTHER_USER, "2026-08-11", "2026-08-17")
        assertEquals(listOf(RELEASE), ownedArtistReleases.map { it.localReleaseId })
        assertTrue(otherProfileReleases.isEmpty())

        val today = java.time.Instant.parse("2026-08-17T12:00:00Z").toEpochMilli()
        val repo = OfflineRecommendationRepository(database)
        val like = UserTrackPreferenceEntity(TRACK, "LIKED", null, false, "SYNCED", 0, today, PROFILE)
        database.libraryDao().upsertPreference(like)
        repeat(2) {
            assertTrue(repo.loadHomeFeed(BINDING, today).recentRelevantReleases.isEmpty())
            val ref = LocalId.random().value
            seedLocalTrack(database, PROFILE, ref, LocalId.random().value, LocalId.random().value, entryId = LocalId.random().value)
            database.libraryDao().upsertPreference(like.copy(localUserTrackRefId = ref))
        }
        assertTrue(repo.loadHomeFeed(BINDING, today).releaseArtists.isEmpty())
        repeat(20) { i ->
            database.historyDao().insert(app.autplay.data.local.entity.ListeningEventEntity(
                LocalId.random().value, TRACK, RECORDING, today - (i + 1) * 180_000L, 180_000L, 180_000L, 1.0,
                "ORGANIC", "GENERAL", null, "NONE", false, "SYNCED", today, serverProfileId = PROFILE,
            ))
        }
        val withoutPack = repo.loadHomeFeed(BINDING, today)
        assertEquals("NO_USABLE_OFFLINE_PACK", withoutPack.statusCode)
        assertEquals(listOf(RELEASE), withoutPack.recentRelevantReleases.map { it.localReleaseId })
        val albums = app.autplay.application.library.CoreProductRepository(database)
        assertEquals("New release without owned tracks",
            albums.releaseDetail(RELEASE, PROFILE, withoutPack.recentRelevantReleases.single())?.title)
        val otherOwner = ClientEventBinding(UserId(OTHER_USER), BINDING.deviceId, BINDING.serverProfileId)
        val otherFeed = repo.loadHomeFeed(otherOwner, today)
        assertTrue(otherFeed.releaseArtists.isEmpty())
        org.junit.Assert.assertNull(albums.releaseDetail(RELEASE, OTHER_PROFILE, withoutPack.recentRelevantReleases.single()))
    }

    @Test
    fun standaloneWaveStartsWithoutAProfileOrRecommendationAttribution() = runBlocking {
        val trackId = LocalId.random().value
        seedLocalTrack(database, "legacy-unscoped", trackId, LocalId.random().value, LocalId.random().value)
        val download = app.autplay.data.local.entity.DownloadIntentEntity(
            downloadIntentId = LocalId.random().value, localUserTrackRefId = trackId,
            serverAudioVariantId = LocalId.random().value, state = "COMPLETED",
            media3DownloadId = null, desiredStorageClass = "USER_DOWNLOAD", qualityPolicy = "ORIGINAL",
            sourcePolicy = "VAULT", failureCode = null, createdAtMs = NOW, updatedAtMs = NOW, completedAtMs = NOW,
        )
        database.localAudioDao().upsertDownloadIntent(download)
        val newer = LocalId.random().value
        val library = database.libraryDao()
        library.upsertTrackRef(requireNotNull(library.trackRef(trackId)).copy(
            localUserTrackRefId = newer, localRecordingId = null, serverRecordingId = LocalId.random().value, rawTitle = "Newer song",
        ))
        library.upsertEntry(requireNotNull(library.entry(LIBRARY_ENTRY)).copy(
            localLibraryEntryId = LocalId.random().value, localUserTrackRefId = newer, addedAtMs = NOW + 1,
        ))
        database.localAudioDao().upsertDownloadIntent(download.copy(
            downloadIntentId = LocalId.random().value, localUserTrackRefId = newer, serverAudioVariantId = LocalId.random().value,
        ))
        val guard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(null, null, null)
        val snapshot = requireNotNull(PersonalWaveQueue(database).start(null, guard, false, { true }) { _, _ ->
            error("standalone start attempted HTTP")
        })
        val entries = database.queueDao().entries(snapshot.value, 10)
        assertEquals(listOf(newer, trackId), entries.map { it.localUserTrackRefId })
        assertTrue(entries.all { it.recommendationAttributionJson == null })
        assertEquals(0, database.journalDao().eventCount())
    }

    @Test
    fun wavePackUnlocksRemixOnlyWhileItsOriginalHasAnOwnerLike() = runBlocking {
        val dao = database.libraryDao()
        database.trackMetadataDao().upsert(TrackMetadataEntity(
            PROFILE, TRACK, 1,
            """{"revision":1,"state":"READY","fields":{"title":"Local recommendation (Club Remix)"}}""",
            null, NOW,
        ))
        val ref = requireNotNull(dao.trackRef(TRACK))
        val original = LocalId.random().value
        val other = LocalId.random().value
        dao.upsertTrackRef(ref.copy(localUserTrackRefId = original, localRecordingId = null, serverRecordingId = null))
        dao.upsertTrackRef(ref.copy(localUserTrackRefId = other, localRecordingId = null,
            serverRecordingId = null, serverProfileId = OTHER_PROFILE))
        val like = UserTrackPreferenceEntity(original, "LIKED", null, false, "SYNCED", 0, NOW, PROFILE)
        dao.upsertPreference(like.copy(localUserTrackRefId = other, serverProfileId = OTHER_PROFILE))
        dao.upsertPreference(like.copy(localUserTrackRefId = TRACK))
        val now = System.currentTimeMillis()
        OfflineRecommendationRepository(database).storeVerifiedPack(pack(expiresAtMs = now + 60_000), BINDING, now)
        val guard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(null, null, PROFILE)
        val queue = PersonalWaveQueue(database)
        val home = OfflineRecommendationRepository(database)
        assertTrue(home.loadHomeFeed(BINDING, now).recommendationSections.isEmpty())
        assertEquals(null, queue.start(BINDING, guard, false, { true }) { _, _ -> error("offline") })
        dao.upsertPreference(like)
        assertEquals(TRACK, home.loadHomeFeed(BINDING, now).recommendationSections.values.flatten().single().localUserTrackRefId)
        // The one-item pack has no room for the nineteen ordinary wave tracks.
        assertEquals(null, queue.start(BINDING, guard, false, { true }) { _, _ -> error("offline") })
        dao.upsertPreference(like.copy(preference = "NEUTRAL"))
        assertTrue(home.loadHomeFeed(BINDING, now).recommendationSections.isEmpty())
    }

    @Test
    fun retitledCoverInOfflineFeedRequiresTheLikedMusicBrainzRecordingOfThatWork() = runBlocking {
        val dao = database.libraryDao()
        val ref = requireNotNull(dao.trackRef(TRACK))
        val original = LocalId.random().value
        val originalMbid = LocalId.random().value
        val coverMbid = LocalId.random().value
        val work = LocalId.random().value
        val foreign = LocalId.random().value
        dao.upsertTrackRef(ref.copy(localUserTrackRefId = original, localRecordingId = null, serverRecordingId = null))
        dao.upsertTrackRef(ref.copy(localUserTrackRefId = foreign, localRecordingId = null, serverRecordingId = null,
            serverProfileId = OTHER_PROFILE))
        suspend fun project(profile: String, id: String, recording: String, workId: String, cover: Boolean, revision: Int) {
            val title = if (cover) "Другие слова" else "First song"
            val artist = if (cover) "Группа" else "Original singer"
            val role = if (cover) "COVER" else "PERFORMANCE"
            val parent = if (cover) "\"$originalMbid\"" else "null"
            val json = """{"revision":$revision,"state":"READY","fields":{"title":"$title","artist":"$artist",
                "mb_recording_id":"$recording"},"musicbrainz_performance_v1":{"role":"$role","work_id":"$workId",
                "recording_id":"$recording","original_recording_id":$parent}}"""
            assertTrue(database.projectMetadata(profile, id, kotlinx.serialization.json.Json.parseToJsonElement(json).jsonObject))
        }
        project(PROFILE, TRACK, coverMbid, work, true, 1)
        project(OTHER_PROFILE, foreign, originalMbid, work, false, 1)
        val like = UserTrackPreferenceEntity(original, "LIKED", null, false, "SYNCED", 0, NOW, PROFILE)
        dao.upsertPreference(like.copy(localUserTrackRefId = foreign, serverProfileId = OTHER_PROFILE))
        dao.upsertPreference(like.copy(localUserTrackRefId = TRACK))
        dao.upsertPreference(like)
        val home = OfflineRecommendationRepository(database)
        val now = System.currentTimeMillis()
        home.storeVerifiedPack(pack(expiresAtMs = now + 60_000), BINDING, now)
        suspend fun visible() = home.loadHomeFeed(BINDING, now).recommendationSections.values.flatten()
            .map { it.localUserTrackRefId }
        project(PROFILE, original, LocalId.random().value, work, false, 1)
        assertTrue(visible().isEmpty())
        project(PROFILE, original, originalMbid, LocalId.random().value, false, 2)
        assertTrue(visible().isEmpty())
        project(PROFILE, original, originalMbid, work, false, 3)
        assertEquals(listOf(TRACK), visible())
        dao.upsertPreference(like.copy(excludedFromTaste = true))
        assertTrue(visible().isEmpty())
        dao.upsertPreference(like.copy(preference = "NEUTRAL"))
        assertTrue(visible().isEmpty())
        dao.upsertPreference(like)
        val week = 7L * 24 * 60 * 60 * 1000
        val played = app.autplay.data.local.entity.ListeningEventEntity(LocalId.random().value, original,
            null, now - week, 12_000, null, null, "ORGANIC", "GENERAL", null, "NONE", false, "CLEAN", now,
            serverProfileId = PROFILE)
        database.historyDao().insert(played)
        assertEquals(listOf(TRACK), visible())
        database.historyDao().insert(played.copy(listeningEventId = LocalId.random().value, startedAtMs = now + 1))
        database.historyDao().insert(played.copy(listeningEventId = LocalId.random().value, startedAtMs = now - 1,
            excludedFromTaste = true))
        assertEquals(listOf(TRACK), visible())
        database.historyDao().insert(played.copy(listeningEventId = LocalId.random().value, startedAtMs = now - week + 1))
        assertTrue(visible().isEmpty())
        assertTrue(home.loadHomeFeed(BINDING, now + 1).recommendationSections.isEmpty())
    }

    @Test
    fun frequentSkipsThinOnlyTheAffectedVersionTypeAndSurface() = runBlocking {
        val dao = database.libraryDao()
        val template = requireNotNull(dao.trackRef(TRACK))
        val parent = LocalId.random().value
        dao.upsertTrackRef(template.copy(localUserTrackRefId = parent, localRecordingId = null, serverRecordingId = null))
        dao.upsertPreference(UserTrackPreferenceEntity(parent, "LIKED", null, false, "SYNCED", 0, NOW, PROFILE))
        database.trackMetadataDao().upsert(TrackMetadataEntity(PROFILE, TRACK, 1,
            """{"revision":1,"state":"READY","fields":{"title":"Local recommendation (Club Remix)"}}""", null, NOW))
        val day = 86_400_000L
        val start = System.currentTimeMillis()
        val now = (0..2).map { start + it * day }.first { !retainedVariation(RECORDING, it) }
        val repo = OfflineRecommendationRepository(database)
        repo.storeVerifiedPack(pack(expiresAtMs = now + 4 * day), BINDING, now)
        suspend fun visible(at: Long) = repo.loadHomeFeed(BINDING, at).recommendationSections.values.flatten().map { it.localUserTrackRefId }
        suspend fun play(ms: Long, ratio: Double, surface: String, kind: String? = null, age: Long = 8L, excluded: Boolean = false) {
            val event = app.autplay.data.local.entity.ListeningEventEntity(LocalId.random().value, TRACK, RECORDING,
                now - age * day, ms, null, ratio, "RECOMMENDED", "GENERAL", REQUEST, "NONE", excluded, "CLEAN", now,
                recommendationAttributionJson = """{"surface":"$surface"}""", serverProfileId = PROFILE, variationKind = kind)
            database.historyDao().insert(event)
        }
        play(29_999, .9, "offline_pack")
        play(30_000, .2, "home")
        play(30_000, .1, "home")
        play(30_000, .21, "home")
        assertEquals(listOf(TRACK), visible(now))
        play(90_000, 1.0, "home")
        play(1000, .1, "personal_wave", "LIVE")
        play(1000, .1, "home", age = 30)
        play(1000, .1, "home", age = -1, excluded = true)
        play(1000, .1, "home", excluded = true)
        assertEquals(setOf(VariationSkips("home","REMIX",5,3), VariationSkips("personal_wave","LIVE",1,1)), dao.variationSkips(PROFILE, now).toSet())
        assertTrue(dao.variationSkips(OTHER_PROFILE, now).isEmpty())
        assertTrue(visible(now).isEmpty())
        val retained = (1..2).map { now + it * day }.first { retainedVariation(RECORDING, it) }
        assertEquals(listOf(TRACK), visible(retained))
        play(90_000, 1.0, "home")
        assertEquals(listOf(TRACK), visible(now))
        // Other devices can still put this category over the account-wide threshold.
        assertTrue(dao.selectSongRefs(PROFILE, listOf(TRACK), now, wave = false, lessFrequentRecordings = setOf(RECORDING)).isEmpty())
    }

    @Test fun likedOriginalOnlyUnlocksTheMatchingNamesakesLiveVersion(): Unit = runBlocking {
        val dao = database.libraryDao()
        val like = UserTrackPreferenceEntity(TRACK, "LIKED", null, false, "SYNCED", 0, NOW, PROFILE)
        dao.upsertPreference(like)
        val original = requireNotNull(dao.waveRecordings(PROFILE, listOf(TRACK)).single())
        val live = original.copy(refId = "live", recordingKind = "LIVE", recordingMbid = null,
            catalogRecordingId = "live-recording", primaryArtistId = "two")
        // Two known owners make the liked text alone ambiguous.
        val other = live.copy(refId = "other", title = "Other title", primaryArtistId = "one")
        suspend fun pick(rows: List<app.autplay.data.local.dao.WaveRecordingRow>) =
            dao.selectSongRefs(PROFILE, listOf("live"), NOW, wave = false, preloaded = rows)
        assertEquals(listOf("live"), pick(listOf(live)))
        assertTrue(pick(listOf(live, other)).isEmpty())
        dao.upsertPreference(like.copy(preference = "DISLIKED"))
        assertTrue(pick(listOf(live)).isEmpty())
    }

    @Test fun firstWaveAndRefillSpaceOneCatalogArtistAcrossAliasesAndIgnoreRecentTracks() = runBlocking {
        val library = database.libraryDao()
        val template = requireNotNull(library.trackRef(TRACK))
        val entry = requireNotNull(library.entry(LIBRARY_ENTRY))
        val catalog = database.catalogProjectionDao()
        fun id() = LocalId.random().value
        val artist = id()
        val credit = id()
        catalog.upsertArtists(listOf(app.autplay.data.local.entity.ArtistProjectionEntity(
            id(), PROFILE, artist, "Joji", null, null, null, null, null, 1, 1)))
        catalog.upsertArtistCredits(listOf(app.autplay.data.local.entity.ArtistCreditProjectionEntity(
            id(), PROFILE, credit, "Joji", 1, 1)))
        catalog.upsertArtistCreditNames(listOf(app.autplay.data.local.entity.ArtistCreditNameProjectionEntity(
            id(), PROFILE, credit, artist, 1, "Joji", "", "PRIMARY")))
        val tracks = List(33) { id() }
        val recordings = List(33) { id() }
        val joji = tracks.filterIndexed { i, _ -> i % 16 < 8 && i < 32 }.toSet()
        for ((i, ref) in tracks.withIndex()) {
            val name = if (ref in joji) "Credit $i" else "Other $i"
            library.upsertTrackRef(template.copy(localUserTrackRefId = ref, localRecordingId = null,
                serverRecordingId = recordings[i], rawTitle = "Song $i", rawArtist = name))
            library.upsertEntry(entry.copy(localLibraryEntryId = id(), localUserTrackRefId = ref))
            seedWaveAudio(ref)
            if (ref in joji) {
                val scope = id()
                catalog.upsertArtistCreditLinks(listOf(app.autplay.data.local.entity.CatalogArtistCreditLinkEntity(
                    id(), PROFILE, "RECORDING", recordings[i], credit, scope, 1, 0, true, 1, 0, 1)))
                catalog.upsertArtistCreditLinkOwners(listOf(app.autplay.data.local.entity.CatalogArtistCreditLinkOwnerEntity(
                    id(), PROFILE, "RECORDING", recordings[i], scope, recordings[i])))
            }
        }
        assertEquals(joji, library.waveRecordings(PROFILE, tracks).filter { it.primaryArtistId == artist }.map { it.refId }.toSet())
        val now = System.currentTimeMillis()
        database.historyDao().insert(app.autplay.data.local.entity.ListeningEventEntity(
            id(), tracks.last(), recordings.last(), now - 60_000, 30_000, 180_000, null,
            "ORGANIC", "GENERAL", null, "NONE", false, "CLEAN", now, serverProfileId = PROFILE))
        fun response(batch: List<String>) = app.autplay.application.server.ServerRecommendationResult(
            id(), "served", batch.mapIndexed { i, recording ->
                app.autplay.application.server.ServerRecommendationItem(recording, i + 1, 1.0, "BASELINE", "recommendations")
            })
        val first = recordings.take(16) + recordings.last()
        val repo = app.autplay.application.playback.PlaybackPersistenceRepository(database)
        fun checkOrder(ids: List<String>, expected: Int) {
            assertEquals(expected, ids.size)
            assertEquals(expected, ids.distinct().size)
            assertFalse(tracks.last() in ids)
            assertTrue(ids.zipWithNext().none { (a, b) -> a in joji && b in joji })
        }
        for (mode in listOf("online", "prepared", "local", "pack")) {
            val queue = PersonalWaveQueue(database)
            val active = database.queueDao().activeSnapshotOnce()
            val guard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(
                active?.queueSnapshotId, active?.queueType, PROFILE)
            if (mode == "pack") {
                val home = OfflineRecommendationRepository(database)
                home.storeVerifiedPack(pack(expiresAtMs = now + 60_000, recordings = first), BINDING, now)
                val cards = home.loadHomeFeed(BINDING, now).recommendationSections.values.flatten()
                assertEquals(2, cards.count { it.localUserTrackRefId in joji })
            }
            val prepared = CompletableDeferred<List<LocalId>>()
            val job = if (mode == "prepared") launch {
                queue.prepare(BINDING, { _, _ -> response(first) }) { prepared.complete(it) }
            } else null
            val snapshot = try {
                if (job != null) withTimeout(5_000) { prepared.await() }
                requireNotNull(queue.start(BINDING, guard, mode == "online" || job != null, { true }) { _, _ ->
                    check(mode == "online")
                    response(first)
                })
            } finally { job?.cancelAndJoin() }
            val initial = database.queueDao().entries(snapshot.value, 100)
            val ids = initial.map { it.localUserTrackRefId }
            checkOrder(ids, if (mode == "local") 32 else 16)
            if (mode == "local") {
                assertTrue(initial.all { it.sourceOrigin == "WAVE" })
                continue
            }
            assertTrue(initial.all { it.sourceOrigin == "RECOMMENDED" })
            if (mode == "pack") assertTrue(initial.all { it.recommendationRequestId == REQUEST })
            if (mode == "prepared") assertEquals(prepared.await().map { it.value }, ids.take(3))
            if (mode == "prepared" || mode == "online") assertEquals(ids, queue.artwork.value?.tracks)
            val more = repo.extendWave(snapshot.value, initial.last().queueEntryId, initial.size, BINDING, true,
                response(recordings.drop(16) + recordings.first()))
            checkOrder(ids + more.map { it.localUserTrackRefId }, 32)
        }
    }

    @Test fun homePreparationServesOnePlayAndLeavesHistoryUntouched() = runBlocking {
        seedWaveAudio(TRACK)
        val queue = PersonalWaveQueue(database)
        val guard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(null, null, PROFILE)
        val ready = CompletableDeferred<List<LocalId>>()
        val served = CompletableDeferred<Unit>()
        var requests = 0
        var preparedId: LocalId? = null
        suspend fun fetch(owner: ClientEventBinding, wave: PersonalWaveSession): app.autplay.application.server.ServerRecommendationResult {
            assertEquals(BINDING, owner)
            requests++
            preparedId = wave.id
            delay(750)
            served.complete(Unit)
            return servedTrack()
        }
        val preparation = launch { queue.prepare(BINDING, ::fetch) { ready.complete(it) } }
        try {
            withTimeout(10_000) { served.await() }
            app.autplay.application.sync.SyncBindingInitializer(database).ensure(BINDING)
            assertEquals(listOf(LocalId(TRACK)), withTimeout(10_000) { ready.await() })
            assertEquals(null, database.queueDao().activeSnapshotOnce())
            assertEquals(0, database.journalDao().eventCount())
            val start = android.os.SystemClock.elapsedRealtime()
            val first = requireNotNull(queue.start(BINDING, guard, true, { true }, fetch = ::fetch))
            val warmMs = android.os.SystemClock.elapsedRealtime() - start
            assertEquals(1, requests)
            assertEquals(preparedId, first)
            val secondStart = android.os.SystemClock.elapsedRealtime()
            val second = queue.start(BINDING, guard.copy(snapshotId = first.value, queueType = "USER"), true, { true }, fetch = ::fetch)
            val coldMs = android.os.SystemClock.elapsedRealtime() - secondStart
            android.util.Log.i("AutPlayWaveTiming", "queueReady warmMs=$warmMs coldMs=$coldMs simulatedServerMs=750")
            assertNotEquals(first, second)
            assertEquals(2, requests)
        } finally { preparation.cancelAndJoin() }
    }

    @Test fun playDuringHomeFetchSharesTheRequestWithoutWaitingForAudio() = runBlocking {
        seedWaveAudio(TRACK)
        val queue = PersonalWaveQueue(database)
        val requested = CompletableDeferred<LocalId>()
        val release = CompletableDeferred<Unit>()
        val preparation = launch {
            queue.prepare(BINDING, { _, wave ->
                requested.complete(wave.id)
                release.await()
                servedTrack()
            }) { kotlinx.coroutines.awaitCancellation() }
        }
        try {
            val id = withTimeout(10_000) { requested.await() }
            val guard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(null, null, PROFILE)
            val tapped = async { queue.start(BINDING, guard, true, { true }) { _, _ -> error("duplicate fetch") } }
            delay(50)
            assertFalse(tapped.isCompleted)
            release.complete(Unit)
            assertEquals(id, withTimeout(10_000) { tapped.await() })
        } finally { preparation.cancelAndJoin() }
    }

    @Test fun recordingVetoAppliesToBothRefsAcrossLocalTaggedFreshAndStaleSelections() = runBlocking {
        val dao = database.libraryDao()
        val template = requireNotNull(dao.trackRef(TRACK))
        val entry = requireNotNull(dao.entry(LIBRARY_ENTRY))
        val sibling = LocalId.random().value
        val namesake = LocalId.random().value
        val foreign = LocalId.random().value
        for (ref in listOf(sibling, namesake, foreign)) {
            val profile = if (ref == foreign) OTHER_PROFILE else PROFILE
            dao.upsertTrackRef(template.copy(localUserTrackRefId = ref, localRecordingId = null,
                serverRecordingId = if (ref == namesake) LocalId.random().value else RECORDING, serverProfileId = profile))
            dao.upsertEntry(entry.copy(localLibraryEntryId = LocalId.random().value,
                localUserTrackRefId = ref, serverProfileId = profile))
        }
        listOf(TRACK, sibling, namesake, foreign).forEach { seedWaveAudio(it) }
        val home = OfflineRecommendationRepository(database)
        home.storeVerifiedPack(pack(), BINDING, NOW)
        val both = listOf(TRACK, sibling)
        for (veto in both) {
            for (excluded in listOf(false, true)) {
                val pref = UserTrackPreferenceEntity(veto, if (excluded) "NEUTRAL" else "DISLIKED",
                    null, excluded, "CLEAN", 0, NOW, PROFILE)
                dao.upsertPreference(pref)
                for (synced in listOf(false, true)) {
                    assertEquals(listOf(namesake), dao.playbackCandidates(PROFILE, synced, 10,
                        includeSyncedCatalog = synced, requireWaveAudio = true))
                    assertTrue(dao.playbackCandidates(PROFILE, synced, 10, requireWaveAudio = true,
                        onlyTrackIds = both).isEmpty())
                }
                assertTrue(both.none { dao.wavePlaybackAllowed(PROFILE, it) })
                assertTrue(dao.wavePlaybackAllowed(OTHER_PROFILE, foreign))
                assertFalse(dao.wavePlaybackAllowed(OTHER_PROFILE, veto))
                assertTrue(home.loadHomeFeed(BINDING, NOW).recommendationSections.isEmpty())
                val stale = home.loadHomeFeed(BINDING, EXPIRES + 1)
                assertTrue(stale.isStaleFallback)
                assertTrue(stale.recommendationSections.isEmpty())
                dao.upsertPreference(pref.copy(preference = "NEUTRAL", excludedFromTaste = false))
                assertTrue(both.all { dao.wavePlaybackAllowed(PROFILE, it) })
                assertEquals(RECORDING, home.loadHomeFeed(BINDING, NOW).recommendationSections.values.flatten().single().recordingId)
            }
        }
    }

    @Test fun dislikeAfterPreparationStillExcludesTheTrackAtPlayTime() = runBlocking {
        seedWaveAudio(TRACK)
        app.autplay.application.sync.SyncBindingInitializer(database).ensure(BINDING)
        val queue = PersonalWaveQueue(database)
        val ready = CompletableDeferred<Unit>()
        val preparation = launch { queue.prepare(BINDING, { _, _ -> servedTrack() }) { ready.complete(Unit) } }
        try {
            withTimeout(10_000) { ready.await() }
            database.libraryDao().upsertPreference(UserTrackPreferenceEntity(
                TRACK, "DISLIKED", null, false, "SYNCED", 0, System.currentTimeMillis(), PROFILE,
            ))
            val guard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(null, null, PROFILE)
            assertEquals(null, queue.start(BINDING, guard, true, { true }) { _, _ -> error("duplicate fetch") })
            assertEquals(null, database.queueDao().activeSnapshotOnce())
            assertEquals(0, database.journalDao().eventCount())
        } finally { preparation.cancelAndJoin() }
    }

    @Test fun skippedSleepTrackStillStartsInCalmAfterHistoryCompaction() = runBlocking {
        val now = System.currentTimeMillis()
        val others = List(2) { LocalId.random().value }
        val candidates = listOf(TRACK) + others
        val recordings = listOf(RECORDING, LocalId.random().value, LocalId.random().value)
        for ((index, id) in candidates.withIndex()) {
            if (index > 0) seedLocalTrack(database, PROFILE, id, LocalId.random().value, recordings[index],
                "Song $index", LocalId.random().value)
            seedWheelAudio(id)
            val json = """{"revision":1,"state":"READY","fields":{"moods":["sleep","calm"]}}"""
            database.trackMetadataDao().upsert(TrackMetadataEntity(PROFILE, id, 1, json, null, now))
        }
        val history = database.historyDao()
        val library = database.libraryDao()
        val first = app.autplay.data.local.entity.ListeningEventEntity(
            LocalId.random().value, TRACK, RECORDING, now - 120_000, 0, 180_000, 0.0, "WAVE",
            "GENERAL", null, "NONE", false, "SYNCED", now, serverProfileId = PROFILE,
            waveActivityId = "sleep", waveSessionId = LocalId.random().value, waveEndReason = "MANUAL_NEXT",
        )
        suspend fun checkSelection() {
            assertEquals(emptyList<String>(), library.recentlyPlayedWaveRecordings(PROFILE, 0, now, "", 200)
                .map { it.recording.refId })
            assertTrue(library.recentWaveListens(PROFILE, 0, now).isEmpty())
            assertEquals(null, library.preference(TRACK))
            assertTrue(database.rankActivityTracks(PROFILE, "sleep", candidates, now).indexOf(TRACK) > 0)
            val calm = database.rankActivityTracks(PROFILE, "calm", candidates, now)
            assertEquals(candidates, calm)
            assertEquals(candidates.toSet(), library.selectSongRefs(PROFILE, calm, now, wave = true).toSet())
        }
        history.insert(first)
        checkSelection()
        history.insert(first.copy(listeningEventId = LocalId.random().value, waveSessionId = LocalId.random().value,
            playedMs = 4_000, startedAtMs = now - 60_000, completionRatio = 4.0 / 180))
        checkSelection()
        repeat(100) {
            history.insert(first.copy(listeningEventId = LocalId.random().value, startedAtMs = now - it,
                excludedFromTaste = true, waveActivityId = null, waveSessionId = null, waveEndReason = null))
        }
        assertEquals(null, history.event(first.listeningEventId))
        assertEquals(2, history.activityListens(PROFILE, 0, now, "sleep").size)
        checkSelection()
        val queue = PersonalWaveQueue(database)
        val guard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(null, null, PROFILE)
        val mix = HomeWheelRanking.suggestions(database, PROFILE, null).mixes.getValue("calm")
        val started = queue.start(BINDING, guard, false, { true }, mix) { _, _ -> error("unexpected fetch") }
        val actual = database.queueDao().entries(requireNotNull(started).value, 10)
        assertEquals(candidates.toSet(), actual.map { it.localUserTrackRefId }.toSet())
    }

    @Test fun onlyEarlyActivitySkipsStayOutOfGlobalRepeatHistory() = runBlocking {
        val now = System.currentTimeMillis()
        val history = database.historyDao()
        val library = database.libraryDao()
        val reasons = listOf("MANUAL_NEXT", "AUTO", "SLEEP_TIMER")
        val samples = listOf(0L to 180_000L, 4_000L to 180_000L, 4_000L to 5_000L,
            125_999L to 180_000L, 126_000L to 180_000L, 180_000L to 180_000L, 9_999L to null, 10_000L to null)
        var at = now - 100
        for (reason in reasons) for ((played, duration) in samples) {
            val id = LocalId.random().value
            history.insert(app.autplay.data.local.entity.ListeningEventEntity(id, TRACK, RECORDING, ++at,
                played, duration, duration?.let { played.toDouble() / it }, "WAVE", "GENERAL", null, "NONE",
                false, "SYNCED", now, serverProfileId = PROFILE, variationSurface = "personal_wave",
                variationKind = "REMIX", waveActivityId = "sleep", waveSessionId = LocalId.random().value,
                waveEndReason = reason))
            val outcome = history.activityListens(PROFILE, at, at, "sleep").single()
            val penalized = ActivityListening.penalty(outcome) > 0
            val recent = library.recentlyPlayedWaveRecordings(PROFILE, at - 1, at, "", 10)
            assertEquals("$reason $played/$duration", played > 0 && !penalized, recent.isNotEmpty())
            if (reason != "MANUAL_NEXT") assertFalse(penalized)
            assertTrue(library.variationOutcomes(PROFILE, at - 1, at, listOf(TRACK)).isEmpty())
        }
        assertEquals(null, library.preference(TRACK))
    }

    @Test fun ninetyMinutesInOneThemeDoNotBecomeGlobalFavoritesEvenAfterCompaction() = runBlocking {
        val now = System.currentTimeMillis()
        val history = database.historyDao()
        val library = database.libraryDao()
        val start = now - 90 * 60_000L
        val sample = app.autplay.data.local.entity.ListeningEventEntity(
            LocalId.random().value, TRACK, RECORDING, start, 180_000L, 180_000L, 1.0,
            "WAVE", "GENERAL", null, "NONE", false, "SYNCED", now, serverProfileId = PROFILE,
            variationSurface = "personal_wave", waveActivityId = "energy",
            waveSessionId = LocalId.random().value, waveEndReason = "AUTO",
        )
        repeat(30) {
            history.insert(sample.copy(listeningEventId = LocalId.random().value, startedAtMs = start + it * 180_000L))
        }
        suspend fun checkSession() {
            assertEquals(30, history.activityListens(PROFILE, start - 1, now, "energy").size)
            assertEquals(30, library.recentWaveListens(PROFILE, start - 1, now).size)
            assertTrue(library.variationOutcomes(PROFILE, start - 1, now, listOf(TRACK)).isEmpty())
            assertTrue(library.favoriteWaveRefs(PROFILE, start - 1, now, listOf(TRACK), true).isEmpty())
            assertTrue(database.recommendationPackDao().releaseArtistActivity(PROFILE, start - 1, now).isEmpty())
        }
        checkSession()
        repeat(100) {
            history.insert(sample.copy(listeningEventId = LocalId.random().value, startedAtMs = now - it,
                excludedFromTaste = true, waveActivityId = null, waveSessionId = null, waveEndReason = null))
        }
        checkSession()
        LibraryVerticalSliceRepository(database).setPreference(
            BINDING, LocalId(TRACK), LocalId(PREFERENCE_EVENT), "LIKED", false, null, now + 1,
        )
        assertEquals(RECORDING, database.recommendationPackDao().releaseArtistActivity(PROFILE, start - 1, now)
            .single().likedTrack)
    }

    @Test fun namedMixRechecksExplicitEvidenceInPackLibraryAndRefill() = runBlocking {
        assertEquals(NamedWaveMix.entries.toSet(), NamedWaveMix.available.values.toSet())
        val now = System.currentTimeMillis()
        val recordings = listOf(RECORDING) + List(6) { LocalId.random().value }
        val refs = listOf(TRACK) + List(6) { LocalId.random().value }
        suspend fun tag(i: Int, fields: String, extra: String = "") {
            val payload = """{"revision":1,"state":"READY","fields":{"artist":"Performer $i",$fields}$extra}"""
            database.trackMetadataDao().upsert(TrackMetadataEntity(PROFILE, refs[i], 1, payload, null, now))
        }
        for (i in refs.indices) {
            if (i > 0) seedLocalTrack(database, PROFILE, refs[i], LocalId.random().value, recordings[i],
                "Sample $i", LocalId.random().value)
            seedWheelAudio(refs[i])
        }
        tag(0, """"genres":["Pop"]""")
        tag(1, """"moods":["Energy"]""")
        tag(2, """"genres":["Dance"]""")
        tag(3, """"moods":["Calm"]""")
        tag(4, """"moods":["Focus"],"genres":["Instrumental"]""")
        tag(5, """"moods":["energy","calm"]""", ""","audio_moods_v1":["energy","calm"]""")
        tag(6, """"genres":["Dance Pop"],"moods":["energy"]""")
        val packs = OfflineRecommendationRepository(database)
        packs.storeVerifiedPack(pack(expiresAtMs = now + 120_000, recordings = recordings), BINDING, now)
        val feed = packs.loadHomeFeed(BINDING, now)
        assertEquals(refs.toSet(), feed.recommendationSections.values.flatten().map { it.localUserTrackRefId }.toSet())
        val choices = HomeWheelRanking.suggestions(database, PROFILE, feed)
        val groove = choices.mixes.getValue("mix_groove_one")
        val reading = HomeWheelRanking.suggestions(database, PROFILE, null).mixes.getValue("mix_reading_one")
        assertEquals(feed.packId, groove.packId)
        assertEquals(setOf(refs[0], refs[1], refs[2], refs[6]), groove.trackIds)
        assertEquals(setOf(refs[3], refs[4]), reading.trackIds)
        assertTrue(HomeWheelRanking.ring(11, choices.weights, choices.mixes.keys, choices.taste)
            .containsAll(listOf(groove.genre, reading.genre)))
        val queue = PersonalWaveQueue(database)
        val playback = app.autplay.application.playback.PlaybackPersistenceRepository(database)
        val guard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(null, null, PROFILE)
        val first = requireNotNull(queue.start(BINDING, guard, false, { true }, groove) { _, _ -> error("network") })
        val entries = database.queueDao().entries(first.value, 10)
        assertEquals(listOf(2, 0, 1, 6), entries.map { refs.indexOf(it.localUserTrackRefId) })
        assertTrue(entries.all { it.sourceOrigin == "RECOMMENDED" })
        val next = guard.copy(snapshotId = first.value, queueType = "USER")
        val second = requireNotNull(queue.start(BINDING, next, false, { true }, reading) { _, _ -> error("network") })
        val restored = requireNotNull(playback.restoreActive())
        assertEquals(reading.genre, PersonalWaveSession.genreOf(restored.snapshot.sourceContextId))
        assertEquals(NamedWaveMix.Reading.key, WaveActivities.categoryOf(restored.snapshot.sourceContextId))
        assertEquals(listOf(refs[4], refs[3]), restored.entries.map { it.localUserTrackRefId })
        tag(4, """"genres":["Instrumental"]""")
        assertEquals(null, queue.start(BINDING, next.copy(snapshotId = second.value), false, { true }, reading) {
            _, _ -> error("network")
        })
        assertEquals(second.value, database.queueDao().activeSnapshotOnce()?.queueSnapshotId)
        tag(0, """"moods":["focus"]""")
        val more = playback.extendWave(second.value, restored.entries.last().queueEntryId, 2, BINDING, false)
        assertEquals(listOf(refs[0]), more.map { it.localUserTrackRefId })
    }

    // U05 experiment. Only a single, resolved primary artist can seed an album continuation.
    private suspend fun nextAlbumTrack(snapshot: String): Pair<String, String>? {
        val library = database.libraryDao()
        val entries = database.queueDao().entries(snapshot, 100)
        val queued = library.queuedWaveRecordings(PROFILE, snapshot).associateBy { it.refId }
        val album = entries.filter { it.sourceOrigin == "LIBRARY" }.map { it.localUserTrackRefId }
        val artist = album.map { queued[it]?.primaryArtistId }.distinct().singleOrNull() ?: return null
        val candidates = library.playbackCandidates(PROFILE, false, 200, randomOrder = false,
            excludeSnapshot = snapshot, requireWaveAudio = true)
        val byRef = library.waveRecordings(PROFILE, candidates).associateBy { it.refId }
        val eligible = library.selectSongRefs(PROFILE, candidates, System.currentTimeMillis(), wave = true,
            queued = entries.mapNotNull { queued[it.localUserTrackRefId] }, queueSize = entries.size)
        eligible.firstOrNull { byRef[it]?.primaryArtistId == artist }?.let { return it to "PRIMARY_ARTIST_ID" }
        val genres = database.trackMetadataDao().forTracks(PROFILE, album + eligible)
            .associate { it.localUserTrackRefId to HomeWheelRanking.cardGenres(it.payloadJson) }
        val seed = album.flatMap { genres[it].orEmpty() }.toSet()
        for (ref in eligible) {
            if (byRef[ref]?.primaryArtistId == null) continue
            val shared = seed.intersect(genres[ref].orEmpty()).sorted().firstOrNull() ?: continue
            return ref to "ALBUM_GENRE:$shared"
        }
        return null
    }

    @Test fun albumFollowsPrimaryIdentityThenSharedGenreOnTheActiveQueue() = runBlocking {
        val catalog = database.catalogProjectionDao()
        val now = System.currentTimeMillis()
        val refs = listOf(TRACK) + List(6) { LocalId.random().value }
        val artists = List(4) { LocalId.random().value }
        val credits = List(4) { LocalId.random().value }
        val names = listOf("Echo", "Echo", "Nova", "Dusk")
        for (i in artists.indices) {
            catalog.upsertArtists(listOf(ArtistProjectionEntity("a$i", PROFILE, artists[i], names[i],
                null, null, null, null, "ACTIVE", 1, now)))
            catalog.upsertArtistCredits(listOf(ArtistCreditProjectionEntity("c$i", PROFILE, credits[i], names[i], 1, now)))
            catalog.upsertArtistCreditNames(listOf(ArtistCreditNameProjectionEntity("n$i", PROFILE,
                credits[i], artists[i], 1, names[i], "", "PRIMARY")))
        }
        val performer = listOf(0, 0, 1, 2, 0, 3, 0)
        val genres = listOf("Jazz", "Jazz", "Metal", "Jazz", "Rock", "Rock", "Jazz")
        for (i in refs.indices) {
            val recording = if (i == 0) RECORDING else LocalId.random().value
            if (i > 0) seedLocalTrack(database, PROFILE, refs[i], LocalId.random().value, recording,
                "Track $i", LocalId.random().value)
            seedWaveAudio(refs[i])
            val scope = i.toString().repeat(64)
            catalog.upsertArtistCreditLinks(listOf(CatalogArtistCreditLinkEntity("l$i", PROFILE, "RECORDING",
                recording, credits[performer[i]], scope, 1, 0, true, 1, 0, now)))
            catalog.upsertArtistCreditLinkOwners(listOf(CatalogArtistCreditLinkOwnerEntity("o$i", PROFILE,
                "RECORDING", recording, scope, recording)))
            val artist = if (i == 4) "Echo Alias" else names[performer[i]]
            val json = """{"revision":1,"state":"READY","fields":{"artist":"$artist","genres":["${genres[i]}"]}}"""
            database.trackMetadataDao().upsert(TrackMetadataEntity(PROFILE, refs[i], 1, json, null, now))
        }
        database.libraryDao().upsertPreference(UserTrackPreferenceEntity(refs.last(), "DISLIKED", null,
            false, "SYNCED", 0, now, PROFILE))
        val session = PersonalWaveSession.start("GENERAL", album = AlbumWave("Fixture", "Echo"))
        val playback = PlaybackPersistenceRepository(database)
        fun entry(ref: String, origin: String) = NewPlaybackQueueEntry(LocalId.random(), LocalId(ref), origin, "LOCAL_THEN_VAULT")
        playback.activateQueue(session.id, refs.take(2).map { entry(it, "LIBRARY") }, "USER",
            session.queueContext(BINDING), PROFILE, "GENERAL", now)
        val editor = QueueEditorRepository(database, object : PlaybackSessionOwner {
            override suspend fun dispatch(command: PlaybackCommand) { assertTrue(command is PlaybackCommand.RefreshQueue) }
        })
        for ((i, reason) in listOf(4 to "PRIMARY_ARTIST_ID", 3 to "ALBUM_GENRE:jazz")) {
            val selection = requireNotNull(nextAlbumTrack(session.id.value))
            assertEquals(refs[i] to reason, selection)
            editor.addToEnd(entry(selection.first, "WAVE"), PROFILE, session.id)
        }
        assertEquals(null, nextAlbumTrack(session.id.value))
        val restored = requireNotNull(playback.restoreActive())
        assertEquals(listOf(0, 1, 4, 3), restored.entries.map { refs.indexOf(it.localUserTrackRefId) })
        assertEquals(session.album, PersonalWaveSession.albumOf(restored.snapshot.sourceContextId))
    }

    /** Opt in with an adb reverse port to a disposable M04 fixture. No device credentials. */
    @Test fun nightlyGenreVotesFromLoopbackApi(): Unit = runBlocking {
        val port = InstrumentationRegistry.getArguments().getString("playlistThemesQaPort")?.toIntOrNull()
        assumeTrue(context.packageName == "app.autplay.qa.musicshare" && port != null && port in 1024..65535)
        val origin = "http://127.0.0.1:$port"
        val credentials = object : CredentialStore {
            override suspend fun read(profileId: ServerProfileId) =
                if (profileId == BINDING.serverProfileId) "qa-playlist-themes".toByteArray() else null
            override suspend fun write(profileId: ServerProfileId, material: ByteArray) = error("Unexpected rotation")
            override suspend fun clear(profileId: ServerProfileId) = error("Unexpected clear")
        }
        val api = ServerFeatureRepository(origin, origin, BINDING.serverProfileId, credentials)
        val library = LibraryVerticalSliceRepository(database)
        val second = "77777777-7777-4777-8777-777777777777"
        val serverId = "44444444-4444-4444-8444-444444444444"
        val list = LocalId.random()
        val dao = database.playlistDao()
        val tracks = database.libraryDao()
        seedLocalTrack(database, PROFILE, second, LocalId.random().value, LocalId.random().value,
            "Second song", LocalId.random().value)
        library.createPlaylist(BINDING, list, LocalId.random(), "Синты 🎛️", null, NOW)
        dao.upsertPlaylist(dao.playlist(list.value)!!.copy(serverPlaylistId = serverId))
        val refs = listOf(TRACK, second)
        for (ref in refs) {
            tracks.upsertTrackRef(tracks.trackRef(ref)!!.copy(serverUserTrackRefId = ref))
            library.addPlaylistEntry(BINDING, list, LocalId.random(), LocalId(ref), LocalId.random(), null, null, NOW)
        }
        val titles = PlaylistAnalysis.titles(database, PROFILE).first()
        assertEquals(mapOf(serverId to "Синты 🎛️"), titles.associate { it.serverId to it.title })
        val scope = requireNotNull(PlaylistAnalysis.scope(database, PROFILE, BINDING))
        suspend fun refresh(): Map<String, Double> {
            PlaylistAnalysis.refresh(database, BINDING, titles, api::playlistThemes)
            return PlaylistAnalysis.topics(dao.playlist(list.value)!!, refs, System.currentTimeMillis(), scope)
        }
        assertTrue(refresh().isEmpty()) // Registration
        assertTrue(refresh().isEmpty()) // Electronic sound alone
        assertEquals(mapOf("electronic" to .8), refresh()) // Two distinct genre votes
        assertTrue(PlaylistAnalysis.topics(dao.playlist(list.value)!!, listOf(TRACK), System.currentTimeMillis(), scope).isEmpty())
        assertTrue(refresh().isEmpty()) // Genre removed on the following night
        assertTrue(dao.playlist(list.value)!!.waveAnalysisJson == null)
    }

    @Test fun ordinaryBuildIgnoresNightlyResultsEvenIfACacheSurvived(): Unit = runBlocking {
        assumeTrue(!PlaylistAnalysis.enabled)
        val library = LibraryVerticalSliceRepository(database)
        val dao = database.playlistDao()
        val list = LocalId.random()
        library.createPlaylist(BINDING, list, LocalId.random(), "Рок", null, NOW)
        val tracks = database.libraryDao()
        tracks.upsertTrackRef(tracks.trackRef(TRACK)!!.copy(serverUserTrackRefId = TRACK))
        dao.upsertPlaylist(dao.playlist(list.value)!!.copy(serverPlaylistId = PACK))
        library.addPlaylistEntry(BINDING, list, LocalId.random(), LocalId(TRACK), LocalId.random(), null, null, NOW)
        val cursor = requireNotNull(database.syncDao().cursor(PROFILE))
        val key = PlaylistAnalysis.digest("$PROFILE|$USER|$DEVICE|${cursor.journalEpoch}")
        val signature = PlaylistAnalysis.digest("Рок\n$TRACK")
        val saved = """{"owner_user_id":"$USER","playlist_id":"$PACK","local_scope":"$key",
            "signature":"$signature","topics":{"workout":0.74},"expires_ms":${System.currentTimeMillis() + 120000}}"""
        dao.saveAnalysis(PROFILE, PACK, "Рок", saved)
        assertEquals(null, PlaylistAnalysis.scope(database, PROFILE, BINDING))
        val titles = PlaylistAnalysis.titles(database, PROFILE).first()
        PlaylistAnalysis.refresh(database, BINDING, titles) { _, _ -> error("E5 disabled") }
        val weights = PlaylistWaveWeights.load(database, PROFILE, binding = BINDING)
        assertEquals(1.0, weights.forTheme("rock").getValue(TRACK), .0001)
        assertTrue(weights.forTheme("workout").isEmpty())
    }

    @Test fun nightlyThemesSurviveOfflineButNeverApplyToAnotherRoster(): Unit = runBlocking {
        assumeTrue(PlaylistAnalysis.enabled)
        val library = LibraryVerticalSliceRepository(database)
        val list = LocalId.random()
        val second = "77777777-7777-4777-8777-777777777777"
        val title = "Качалочка 💪"
        val now = System.currentTimeMillis()
        seedLocalTrack(database, PROFILE, second, LocalId.random().value, LocalId.random().value,
            "Second song", LocalId.random().value)
        library.createPlaylist(BINDING, list, LocalId.random(), title, null, NOW)
        val dao = database.playlistDao()
        assertTrue(PlaylistAnalysis.titles(database, PROFILE).first().isEmpty())
        dao.upsertPlaylist(dao.playlist(list.value)!!.copy(serverPlaylistId = list.value))
        val last = LocalId.random()
        val tracks = database.libraryDao()
        for (ref in listOf(TRACK, second)) {
            tracks.upsertTrackRef(tracks.trackRef(ref)!!.copy(serverUserTrackRefId = ref))
            seedWheelAudio(ref)
            library.addPlaylistEntry(BINDING, list, if (ref == second) last else LocalId.random(),
                LocalId(ref), LocalId.random(), null, null, NOW)
        }
        val titles = PlaylistAnalysis.titles(database, PROFILE).first()
        assertEquals(mapOf(list.value to title), titles.associate { it.serverId to it.title })
        assertTrue(PlaylistAnalysis.titles(database, OTHER_PROFILE).first().isEmpty())
        val signature = "3033ebb1f38bab51d7a1f84aa0804a6db6c82995f997106401d149e0b478f716"
        val scope = requireNotNull(PlaylistAnalysis.scope(database, PROFILE, BINDING))
        val reply = Json.parseToJsonElement("""{"${list.value}":{"signature":"$signature",
            "owner_user_id":"$USER","playlist_id":"${list.value}",
            "topics":{"workout":0.74},"expires_ms":${now + 120000}}}""").jsonObject
        val other = BINDING.copy(userId = UserId(OTHER_USER))
        PlaylistAnalysis.refresh(database, other, titles) { _, _ -> error("wrong owner") }
        PlaylistAnalysis.refresh(database, BINDING, titles.map { it.copy(profile = OTHER_PROFILE) }) { _, _ ->
            error("wrong profile")
        }
        PlaylistAnalysis.refresh(database, BINDING, titles) { proof, readOnly ->
            assertFalse(readOnly)
            assertEquals(PlaylistAnalysis.digest(title), proof.getValue(list.value).jsonPrimitive.content)
            reply
        }
        val saved = dao.playlist(list.value)!!
        assertTrue(PlaylistAnalysis.topics(saved, listOf(TRACK, second), now + 120000, scope).isEmpty())
        assertTrue(PlaylistAnalysis.topics(saved, listOf(TRACK, second, null), now, scope).isEmpty())
        assertTrue(PlaylistAnalysis.topics(saved.copy(name = "123"), listOf(TRACK, second), now, scope).isEmpty())
        assertTrue(PlaylistWaveWeights.load(database, PROFILE, binding = other).forTheme("workout").isEmpty())
        database.close()
        database = AutPlayDatabase.open(context, name)
        val weights = PlaylistWaveWeights.load(database, PROFILE, binding = BINDING)
        assertEquals(.74, weights.forTheme("workout").getValue(TRACK), 0.0001)
        assertTrue(weights.forTheme("running").getValue(second) in .01..0.73)
        val mixes = HomeWheelRanking.suggestions(database, PROFILE, null, binding = BINDING).mixes
        assertFalse("running" in mixes)
        val mix = mixes.getValue("workout")
        val guard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(null, null, PROFILE)
        val started = requireNotNull(PersonalWaveQueue(database).start(BINDING, guard, false,
            { true }, mix) { _, _ -> error("network") })
        assertEquals(2, database.queueDao().entries(started.value, 10).size)
        PlaylistAnalysis.refresh(database, BINDING, titles) { _, _ ->
            LibraryVerticalSliceRepository(database).removePlaylistEntry(BINDING, last, LocalId.random(), NOW)
            reply
        }
        assertEquals(null, database.playlistDao().playlist(list.value)!!.waveAnalysisJson)
        assertTrue(PlaylistWaveWeights.load(database, PROFILE, binding = BINDING).forTheme("workout").isEmpty())
    }

    @Test fun secondDeviceNeedsAFreshConfirmationToPlayDownloadsSavedOnlyInThePlaylist(): Unit = runBlocking {
        assumeTrue(PlaylistAnalysis.enabled)
        val library = LibraryVerticalSliceRepository(database)
        val tracks = database.libraryDao()
        val dao = database.playlistDao()
        val list = LocalId.random()
        val title = "Рок"
        library.createPlaylist(BINDING, list, LocalId.random(), title, null, NOW)
        dao.upsertPlaylist(dao.playlist(list.value)!!.copy(serverPlaylistId = PACK, ownerNamed = false))
        val refs = List(3) { LocalId.random().value }
        val pair = refs.take(2)
        suspend fun append(ref: String) {
            seedLocalTrack(database, PROFILE, ref, LocalId.random().value, LocalId.random().value,
                "Download ${refs.indexOf(ref)}", entryId = null)
            setWheelDuration(ref)
            tracks.upsertTrackRef(tracks.trackRef(ref)!!.copy(serverUserTrackRefId = ref, syncState = "CLEAN"))
            library.addPlaylistEntry(BINDING, list, LocalId.random(), LocalId(ref), LocalId.random(), null, null, NOW)
            assertEquals(null, tracks.entryForTrack(ref))
        }
        suspend fun download(ref: String) {
            database.localAudioDao().upsertDownloadIntent(app.autplay.data.local.entity.DownloadIntentEntity(
                downloadIntentId = LocalId.random().value, localUserTrackRefId = ref, serverProfileId = PROFILE,
                serverAudioVariantId = LocalId.random().value, state = "COMPLETED", media3DownloadId = null,
                desiredStorageClass = "USER_DOWNLOAD", qualityPolicy = "ORIGINAL", sourcePolicy = "VAULT",
                failureCode = null, createdAtMs = NOW, updatedAtMs = NOW, completedAtMs = NOW,
            ))
        }
        suspend fun confirm(members: List<String>) {
            val signature = PlaylistAnalysis.digest(title + "\n" + members.sorted().joinToString("\n"))
            PlaylistAnalysis.refresh(database, BINDING, PlaylistAnalysis.titles(database, PROFILE).first()) { _, readOnly ->
                assertTrue(readOnly)
                Json.parseToJsonElement("""{"$PACK":{"signature":"$signature","owner_user_id":"$USER",
                    "playlist_id":"$PACK","topics":{"workout":0.74},
                    "expires_ms":${System.currentTimeMillis() + 120000}}}""").jsonObject
            }
        }
        suspend fun mixes(binding: ClientEventBinding? = BINDING) =
            HomeWheelRanking.suggestions(database, PROFILE, null, binding = binding).mixes
        pair.forEach { append(it) }
        download(pair.first())
        confirm(pair)
        assertTrue(mixes().isEmpty()) // One download is below the minimum.
        download(pair.last())
        val mix = mixes().getValue("workout")
        assertEquals(pair.toSet(), mix.trackIds)
        assertFalse("rock" in mixes())
        assertFalse(dao.playlist(list.value)!!.ownerNamed)
        assertTrue(mixes(null).isEmpty())
        assertTrue(mixes(BINDING.copy(userId = UserId(OTHER_USER))).isEmpty())
        assertTrue(tracks.playbackCandidates(PROFILE, false, 10, requireWaveAudio = true,
            onlyTrackIds = pair, includePlaylist = true).isEmpty())
        val guard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(null, null, PROFILE)
        suspend fun start() = PersonalWaveQueue(database).start(BINDING, guard, false, { true }, mix) { _, _ ->
            error("network")
        }
        val veto = UserTrackPreferenceEntity(pair.first(), "DISLIKED", null, false, "SYNCED", 0, NOW, PROFILE)
        tracks.upsertPreference(veto)
        assertEquals(null, start())
        tracks.upsertPreference(veto.copy(preference = "NEUTRAL", excludedFromTaste = true))
        assertTrue(mixes().isEmpty())
        tracks.upsertPreference(veto.copy(preference = "NEUTRAL"))
        tracks.setWaveSuitability(WaveSuitabilityEntity(PROFILE, pair.first(), "workout", WaveFit.NO))
        assertEquals(null, start())
        tracks.clearWaveSuitability(PROFILE, pair.first(), "workout")
        val valid = Json.parseToJsonElement(requireNotNull(dao.playlist(list.value)!!.waveAnalysisJson)).jsonObject
        dao.saveAnalysis(PROFILE, PACK, title, JsonObject(valid + ("expires_ms" to JsonPrimitive(1))).toString())
        pair.forEach { tracks.setWaveSuitability(WaveSuitabilityEntity(PROFILE, it, "workout", WaveFit.STRONG)) }
        assertTrue(mixes().isEmpty()) // Explicit answers cannot authorize a stale or unconfirmed import.
        assertEquals(null, start())
        pair.forEach { tracks.clearWaveSuitability(PROFILE, it, "workout") }
        confirm(pair)
        val started = requireNotNull(start())
        val first = database.queueDao().entries(started.value, 10)
        assertEquals(pair.toSet(), first.map { it.localUserTrackRefId }.toSet())
        append(refs.last())
        download(refs.last())
        suspend fun refill() = PlaybackPersistenceRepository(database).extendWave(started.value,
            first.last().queueEntryId, first.size, BINDING, false, allowRecycling = false)
        assertTrue(refill().isEmpty())
        confirm(refs)
        assertEquals(listOf(refs.last()), refill().map { it.localUserTrackRefId })
    }

    @Test fun nightlyLookupOnAnotherInstallationNeverEnrollsImportsOrResurrectsRenamedLists(): Unit = runBlocking {
        assumeTrue(PlaylistAnalysis.enabled)
        val list = LocalId.random()
        val library = LibraryVerticalSliceRepository(database)
        val dao = database.playlistDao()
        val title = "Рок"
        library.createPlaylist(BINDING, list, LocalId.random(), title, null, NOW)
        dao.upsertPlaylist(dao.playlist(list.value)!!.copy(serverPlaylistId = PACK, ownerNamed = false))
        val tracks = database.libraryDao()
        tracks.upsertTrackRef(tracks.trackRef(TRACK)!!.copy(serverUserTrackRefId = TRACK))
        library.addPlaylistEntry(BINDING, list, LocalId.random(), LocalId(TRACK), LocalId.random(), null, null, NOW)
        val titles = PlaylistAnalysis.titles(database, PROFILE).first()
        val signature = PlaylistAnalysis.digest("$title\n$TRACK")
        val reply = Json.parseToJsonElement("""{"$PACK":{"signature":"$signature",
            "owner_user_id":"$USER","playlist_id":"$PACK","topics":{"workout":0.74},
            "expires_ms":${System.currentTimeMillis() + 120000}}}""").jsonObject
        suspend fun weights() = PlaylistWaveWeights.load(database, PROFILE, binding = BINDING).byTrack[TRACK].orEmpty()
        assertTrue(weights().isEmpty())
        PlaylistAnalysis.refresh(database, BINDING, titles) { _, readOnly ->
            assertTrue(readOnly)
            reply
        }
        assertFalse(dao.playlist(list.value)!!.ownerNamed)
        assertEquals(.74, weights().getValue("workout"), .0001)
        assertFalse("rock" in weights())
        val duplicate = LocalId.random()
        library.addPlaylistEntry(BINDING, list, duplicate, LocalId(TRACK), LocalId.random(), null, null, NOW)
        library.removePlaylistEntry(BINDING, duplicate, LocalId.random(), NOW)
        assertEquals(.74, weights().getValue("workout"), .0001)
        val valid = requireNotNull(dao.playlist(list.value)!!.waveAnalysisJson)
        val expired = JsonObject(Json.parseToJsonElement(valid).jsonObject +
            ("expires_ms" to JsonPrimitive(1))).toString()
        dao.saveAnalysis(PROFILE, PACK, title, expired)
        val expiry = launch { PlaylistAnalysis.expire(database, PROFILE) }
        try {
            withTimeout(5_000) { dao.observeAnalysisCache(PROFILE).first { it.isEmpty() } }
        } finally {
            expiry.cancelAndJoin()
        }
        assertTrue(weights().isEmpty())
        PlaylistAnalysis.refresh(database, BINDING, titles) { _, _ -> reply }
        PlaylistAnalysis.refresh(database, BINDING, titles) { _, _ ->
            library.updatePlaylistMetadata(BINDING, list, LocalId.random(), "Джаз", null, NOW)
            reply
        }
        assertEquals(null, dao.playlist(list.value)!!.waveAnalysisJson)
        val renamed = PlaylistAnalysis.titles(database, PROFILE).first()
        val failure = runCatching {
            PlaylistAnalysis.refresh(database, BINDING, renamed) { _, readOnly ->
                assertFalse(readOnly)
                throw java.io.IOException()
            }
        }
        assertTrue(failure.exceptionOrNull() is java.io.IOException)
        assertEquals(1.0, weights().getValue("jazz"), .0001)
        PlaylistAnalysis.refresh(database, BINDING, renamed) { _, _ ->
            library.deletePlaylist(BINDING, list, LocalId.random(), NOW)
            reply
        }
        assertEquals(null, dao.playlist(list.value)!!.waveAnalysisJson)
        assertTrue(weights().isEmpty())
    }

    @Test fun playlistDictionaryFeedsTheActualWheelAndSearchWithoutCreatingFalsePairs(): Unit = runBlocking {
        val library = LibraryVerticalSliceRepository(database)
        val list = LocalId.random()
        val second = LocalId.random().value
        seedLocalTrack(database, PROFILE, second, LocalId.random().value, LocalId.random().value,
            "Second song", LocalId.random().value)
        val ids = setOf(TRACK, second)
        library.createPlaylist(BINDING, list, LocalId.random(), "Мой список", null, NOW)
        for (ref in ids) {
            seedWheelAudio(ref)
            library.addPlaylistEntry(BINDING, list, LocalId.random(), LocalId(ref), LocalId.random(), null, null, NOW)
        }
        val index = PlaylistThemes.Index(emptyMap())
        val themes = PlaylistThemes.neighbors.keys + MueWheel.axes
        val titles = themes.map { id ->
            val title = when (id) {
                "evening" -> "Вечер"
                else -> requireNotNull(PlaylistThemes.label(id, true) ?: HomeWheelTags.customLabel(id)) { id }
            }
            assertEquals(title, setOf(id), index.direct(title))
            title
        } + listOf("Панк-рок", "Пост-рок", "Рок для бега", "Не для бега")
        for (title in titles) {
            library.updatePlaylistMetadata(BINDING, list, LocalId.random(), title, null, NOW)
            val choices = HomeWheelRanking.suggestions(database, PROFILE, null)
            val direct = index.direct(title)
            val visible = direct + direct.mapNotNull(HomeWheelTags::family)
            if (title == "Пост-рок") assertEquals(setOf("tag:post rock", "rock"), visible)
            assertEquals(title, visible, choices.mixes.keys)
            assertEquals(title, visible.intersect(MueWheel.axes), MueWheel.roots(18, choices).toSet())
            val names = PlaylistThemes.searchNames(choices.mixes.keys)
            for ((theme, weight) in index.weights(title)) {
                // Neighbors still supply queue candidates, but only direct evidence opens a chip.
                val selection = database.wheelSelection(PROFILE, theme, ids.toList())
                assertEquals(theme, ids, ids.filter(selection::contains).toSet())
                if (theme !in visible) continue
                assertEquals(title, ids, choices.mixes.getValue(theme).trackIds)
                assertEquals(title, weight * 2, choices.weights.getValue(theme), .0001)
                assertTrue(theme, theme in WaveActivities.search(names.getValue(theme).first(), names))
            }
        }
        assertTrue(database.historyDao().recentForProfile(PROFILE, 1).first().isEmpty())
    }

    @Test fun playlistWavesRecheckOfflineMembershipOnStartRefillAndReopen(): Unit = runBlocking {
        val library = LibraryVerticalSliceRepository(database)
        val list = LocalId.random()
        val second = LocalId.random().value
        val third = LocalId.random().value
        val recording = LocalId.random().value
        val localSecond = LocalId.random().value
        seedLocalTrack(database, PROFILE, second, localSecond, recording, "Second song", LocalId.random().value)
        seedLocalTrack(database, PROFILE, third, LocalId.random().value, LocalId.random().value, "C", LocalId.random().value)
        for ((local, server) in listOf(LOCAL_RECORDING to RECORDING, localSecond to recording)) {
            val foreign = LocalId.random().value
            val title = if (server == RECORDING) "Local recommendation" else "Second song"
            seedLocalTrack(database, OTHER_PROFILE, foreign, local, server, title, LocalId.random().value)
            seedWaveAudio(foreign)
        }
        listOf(TRACK, second, third).forEach { seedWheelAudio(it) }
        library.createPlaylist(BINDING, list, LocalId.random(), "Тренировка", null, NOW)
        suspend fun append(id: String) = library.addPlaylistEntry(BINDING, list, LocalId.random(),
            LocalId(id), LocalId.random(), null, null, NOW)
        append(TRACK)
        assertTrue(HomeWheelRanking.suggestions(database, PROFILE, null).mixes.isEmpty())
        val answer = WaveSuitabilityEntity(PROFILE, second, "running", WaveFit.NO)
        database.libraryDao().setWaveSuitability(answer)
        append(second)
        val veto = HomeWheelRanking.suggestions(database, PROFILE, null)
        assertFalse("running" in veto.mixes)
        assertEquals(setOf("workout"), veto.mixes.keys)
        assertFalse(database.wheelSelection(PROFILE, "running", listOf(second)).contains(second))
        database.libraryDao().setWaveSuitability(answer.copy(choice = WaveFit.STRONG))
        assertTrue(PlaylistWaveWeights.load(database, PROFILE).forTheme("running").getValue(second) > 1.0)
        assertFalse("running" in HomeWheelRanking.suggestions(database, PROFILE, null).mixes)
        database.libraryDao().setWaveSuitability(WaveSuitabilityEntity(PROFILE, TRACK, "running", WaveFit.STRONG))
        val confirmed = HomeWheelRanking.suggestions(database, PROFILE, null).mixes.getValue("running")
        assertEquals(1_800_000L, confirmed.durationMs)
        database.libraryDao().clearWaveSuitability(PROFILE, TRACK, "running")
        database.libraryDao().clearWaveSuitability(PROFILE, second, "running")
        val offline = HomeWheelRanking.suggestions(database, PROFILE, null)
        assertEquals("workout", MueWheel.roots(18, offline).first())
        assertTrue(HomeWheelRanking.suggestions(database, OTHER_PROFILE, null).mixes.isEmpty())
        assertEquals(setOf("workout"), offline.mixes.keys)
        val weights = PlaylistWaveWeights.load(database, PROFILE)
        for (theme in listOf("running", "sport", "energy", "motivation")) {
            val neighbors = weights.forTheme(theme)
            assertEquals(setOf(TRACK, second), neighbors.keys)
            assertTrue(neighbors.values.sum() < offline.weights.getValue("workout"))
        }
        val guard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(null, null, PROFILE)
        val queue = PersonalWaveQueue(database)
        val mix = offline.mixes.getValue("workout")
        val started = requireNotNull(queue.start(BINDING, guard, false, { true }, mix) { _, _ -> error("network") })
        val first = database.queueDao().entries(started.value, 10)
        assertEquals(setOf(TRACK, second), first.map { it.localUserTrackRefId }.toSet())
        append(third)
        assertEquals(first, database.queueDao().entries(started.value, 10))
        val more = PlaybackPersistenceRepository(database).extendWave(started.value,
            first.last().queueEntryId, first.size, BINDING, false, allowRecycling = false)
        assertEquals(listOf(third), more.map { it.localUserTrackRefId })
        library.updatePlaylistMetadata(BINDING, list, LocalId.random(), "Перед сном", null, NOW)
        database.close()
        database = AutPlayDatabase.open(context, name)
        val fresh = HomeWheelRanking.suggestions(database, PROFILE, null)
        assertEquals("sleep", MueWheel.roots(23, fresh).first())
        assertTrue(offline.mixes.keys.intersect(fresh.mixes.keys).isEmpty())
        assertEquals(setOf("sleep"), fresh.mixes.keys)
        assertEquals(setOf(TRACK, second, third), fresh.mixes.getValue("sleep").trackIds)
        val next = guard.copy(snapshotId = started.value, queueType = "USER")
        assertEquals(null, PersonalWaveQueue(database).start(BINDING, next, false, { true }, mix) { _, _ -> error("network") })
        assertEquals(started.value, database.queueDao().activeSnapshotOnce()?.queueSnapshotId)
        assertEquals(first + more, database.queueDao().entries(started.value, 10))
        assertTrue(HomeWheelRanking.suggestions(database, OTHER_PROFILE, null).mixes.isEmpty())
    }

    @Test fun playlistWavesRespectImportsRepeatedEntriesPackAndVetoes(): Unit = runBlocking {
        val now = System.currentTimeMillis()
        val second = LocalId.random().value
        val recording = LocalId.random().value
        seedLocalTrack(database, PROFILE, second, LocalId.random().value, recording, "Second", LocalId.random().value)
        listOf(TRACK, second).forEach { seedWheelAudio(it) }
        val library = LibraryVerticalSliceRepository(database)
        val list = LocalId.random()
        val snapshot = PlaylistImportFile("Тренировка", null, listOf(RECORDING, recording).map {
            SharedPlaylistTrack(null, null, null, it)
        }, listOf(0, 1, 0), null)
        val liked = UserTrackPreferenceEntity(TRACK, "LIKED", null, false, "SYNCED", 0, now, PROFILE)
        database.libraryDao().upsertPreference(liked)
        val before = database.historyDao().recentForProfile(PROFILE, 10).first()
        val metadata = database.trackMetadataDao().forTracks(PROFILE, listOf(TRACK, second))
        library.saveImportedPlaylist(BINDING, list, snapshot, NOW)
        library.updatePlaylistMetadata(BINDING, list, LocalId.random(), "Тренировка", "Описание", NOW)
        assertTrue(PlaylistWaveWeights.load(database, PROFILE).byTrack.isEmpty())
        library.updatePlaylistMetadata(BINDING, list, LocalId.random(), "Перед сном", null, NOW)
        val repo = OfflineRecommendationRepository(database)
        repo.storeVerifiedPack(pack(expiresAtMs = now + 120_000, recordings = listOf(RECORDING, recording)), BINDING, now)
        val feed = repo.loadHomeFeed(BINDING, now)
        val choices = HomeWheelRanking.suggestions(database, PROFILE, feed)
        assertEquals(2.0, choices.weights.getValue("sleep"), 0.0)
        assertEquals(liked, database.libraryDao().preference(TRACK))
        assertEquals(before, database.historyDao().recentForProfile(PROFILE, 10).first())
        assertEquals(metadata, database.trackMetadataDao().forTracks(PROFILE, listOf(TRACK, second)))
        assertEquals(listOf("sleep"), MueWheel.roots(23, choices))
        val mix = choices.mixes.getValue("sleep")
        assertEquals(1_800_000L, mix.durationMs)
        assertEquals(feed.packId, mix.packId)
        val guard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(null, null, PROFILE)
        val started = requireNotNull(PersonalWaveQueue(database).start(BINDING, guard, false, { true }, mix) { _, _ -> error("network") })
        val entries = database.queueDao().entries(started.value, 10)
        assertEquals(setOf(TRACK, second), entries.map { it.localUserTrackRefId }.toSet())
        assertTrue(entries.all { it.recommendationAttributionJson != null })
        val other = LocalId.random()
        library.createPlaylist(BINDING, other, LocalId.random(), "Медитация", null, NOW)
        val entry = LocalId.random()
        library.addPlaylistEntry(BINDING, other, entry, LocalId(TRACK), LocalId.random(), null, null, NOW)
        suspend fun weight() = PlaylistWaveWeights.load(database, PROFILE).forTheme("meditation")[TRACK]
        assertEquals(1.0, weight())
        assertFalse("meditation" in HomeWheelRanking.suggestions(database, PROFILE, feed).mixes)
        library.removePlaylistEntry(BINDING, entry, LocalId.random(), NOW)
        assertTrue(requireNotNull(weight()) < 1.0)
        val preference = UserTrackPreferenceEntity(TRACK, "LIKED", null, true, "SYNCED", 0, now, PROFILE)
        database.libraryDao().upsertPreference(preference)
        assertEquals(null, weight())
        database.libraryDao().upsertPreference(preference.copy(preference = "DISLIKED", excludedFromTaste = false))
        assertEquals(null, weight())
        assertFalse("sleep" in HomeWheelRanking.suggestions(database, PROFILE, feed).mixes)
        database.libraryDao().upsertPreference(preference.copy(excludedFromTaste = false))
        assertTrue(requireNotNull(weight()) < 1.0)
        val json = """{"revision":1,"state":"READY","fields":{"moods":["sleep"]}}"""
        for (ref in listOf(TRACK, second)) {
            database.trackMetadataDao().upsert(TrackMetadataEntity(PROFILE, ref, 1, json, null, now))
        }
        val manual = WaveSuitabilityEntity(PROFILE, TRACK, "sleep", WaveFit.NO)
        database.libraryDao().setWaveSuitability(manual)
        assertFalse("sleep" in HomeWheelRanking.suggestions(database, PROFILE, feed).mixes)
        assertFalse(database.wheelSelection(PROFILE, "sleep", listOf(TRACK)).contains(TRACK))
        database.libraryDao().clearWaveSuitability(PROFILE, TRACK, "sleep")
        library.deletePlaylist(BINDING, list, LocalId.random(), NOW)
        assertEquals(null, weight())
        val tagged = HomeWheelRanking.suggestions(database, PROFILE, null)
        assertEquals(setOf(TRACK, second), tagged.mixes.getValue("sleep").trackIds)
        assertFalse("meditation" in tagged.mixes)
    }

    @Test fun wheelAndReadingMixRecheckArtistExclusionsInThePackAndFallback(): Unit = runBlocking {
        val now = System.currentTimeMillis()
        val second = LocalId.random().value
        val recording = LocalId.random().value
        seedLocalTrack(database, PROFILE, second, LocalId.random().value, recording, "Reading two", LocalId.random().value)
        val tags = """{"revision":1,"state":"READY","fields":{"moods":["calm"]}}"""
        for (ref in listOf(TRACK, second)) {
            seedWheelAudio(ref)
            database.trackMetadataDao().upsert(TrackMetadataEntity(PROFILE, ref, 1, tags, null, now))
        }
        val repository = OfflineRecommendationRepository(database)
        val expires = now + 600_000
        repository.storeVerifiedPack(pack(expiresAtMs = expires, recordings = listOf(RECORDING, recording)), BINDING, now)
        val feed = repository.loadHomeFeed(BINDING, now)
        val key = NamedWaveMix.Reading.key
        suspend fun suggestions() = HomeWheelRanking.suggestions(database, PROFILE, feed)
        val before = suggestions()
        val mix = before.mixes.getValue(key)
        assertEquals(PACK, mix.packId)
        assertEquals(expires, before.packExpiresAtMs)
        assertEquals(setOf(TRACK, second), mix.libraryFallbackIds)
        assertTrue(MueWheel.roots(12, before).containsAll(setOf(key, "calm")))
        val expired = HomeWheelRanking.suggestions(database, PROFILE, feed, now = expires)
        assertEquals(null, expired.mixes.getValue(key).packId)
        assertEquals(null, expired.packExpiresAtMs)

        val denied = database.excludeGuest(PROFILE, TRACK)
        val blocked = suggestions()
        assertTrue(blocked.mixes.isEmpty())
        assertTrue(MueWheel.roots(12, blocked).isEmpty())
        val guard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(null, null, PROFILE)
        val queue = PersonalWaveQueue(database)
        assertEquals(null, queue.start(BINDING, guard, false, { true }, mix) { _, _ -> error("network") })
        assertEquals(null, database.queueDao().activeSnapshotOnce())

        app.autplay.application.artist.ArtistExclusions(database).setExcluded(PROFILE, denied, false)
        val restored = suggestions()
        assertTrue(key in MueWheel.roots(12, restored))
        val selected = restored.mixes.getValue(key)
        assertEquals(2, selected.recordingCount)
        val id = requireNotNull(queue.start(BINDING, guard, false, { true }, selected) { _, _ -> error("network") })
        assertEquals(setOf(TRACK, second), database.queueDao().entries(id.value, 3).map { it.localUserTrackRefId }.toSet())
    }

    @Test fun wheelCountsDistinctPlayableTimeForEachTagCombination(): Unit = runBlocking {
        val library = database.libraryDao()
        val alias = LocalId.random().value
        val second = LocalId.random().value
        val third = LocalId.random().value
        seedWheelAudio(TRACK)
        library.upsertTrackRef(requireNotNull(library.trackRef(TRACK)).copy(
            localUserTrackRefId = alias, localRecordingId = null))
        library.upsertEntry(requireNotNull(library.entry(LIBRARY_ENTRY)).copy(
            localLibraryEntryId = LocalId.random().value, localUserTrackRefId = alias))
        seedWaveAudio(alias, 900_000L)
        seedLocalTrack(database, PROFILE, second, LocalId.random().value, LocalId.random().value,
            "Second song", LocalId.random().value)
        seedLocalTrack(database, PROFILE, third, LocalId.random().value, LocalId.random().value,
            "Third song", LocalId.random().value)
        // Until the catalogue fills the duration, only the local file supplies it.
        setWheelDuration(second, null)
        seedWaveAudio(second, 899_999L)
        seedWheelAudio(third)
        for (ref in listOf(TRACK, alias, second, third)) {
            val moods = if (ref == third) """["aggressive"]""" else """["aggressive","running"]"""
            val tags = """{"revision":1,"state":"READY","fields":{"moods":$moods,"genres":["Rock"]}}"""
            database.trackMetadataDao().upsert(TrackMetadataEntity(PROFILE, ref, 1, tags, null, NOW))
        }
        val pair = "mue:aggressive+genre:rock"
        val triple = "mue:aggressive+running+genre:rock"
        suspend fun mixes() = HomeWheelRanking.suggestions(database, PROFILE, null).mixes
        val short = mixes()
        assertTrue(short.keys.containsAll(setOf("aggressive", "rock", pair)))
        assertFalse("running" in short)
        assertFalse(triple in short)
        assertEquals(3, short.getValue(pair).recordingCount)
        assertEquals(2_699_999L, short.getValue(pair).durationMs)

        setWheelDuration(second)
        val ready = mixes()
        assertEquals(1_800_000L, ready.getValue("running").durationMs)
        assertEquals(1_800_000L, ready.getValue(triple).durationMs)
        assertTrue(triple in MueWheel.children(pair, ready))
        library.setWaveSuitability(WaveSuitabilityEntity(PROFILE, second, triple, WaveFit.NO))
        val blocked = mixes()
        assertFalse(triple in blocked)
        assertTrue("running" in blocked && pair in blocked)
    }

    @Test fun qa167SurvivesLocalReadsAndControlsWheelStartAndRefill(): Unit = runBlocking {
        suspend fun project(ref: String, doc: String) {
            database.withWriteTransaction {
                assertTrue(database.projectMetadata(PROFILE, ref, Json.parseToJsonElement(doc).jsonObject))
            }
        }
        suspend fun label(ref: String) {
            val recording = requireNotNull(database.libraryDao().trackRef(ref)?.serverRecordingId)
            seedWheelAudio(ref)
            project(ref, """{"revision":1,"state":"READY","fields":{},"qa167_v1":{
                "recording_id":"$recording","audio_variant_id":"${LocalId.random().value}",
                "tags":["running","rock","calm","electronic"],"waves":["running+genre:rock","g.rock","calm"]}}""")
        }
        suspend fun song(title: String): String {
            val ref = LocalId.random().value
            seedLocalTrack(database, PROFILE, ref, LocalId.random().value, LocalId.random().value,
                title, LocalId.random().value)
            label(ref)
            return ref
        }
        label(TRACK)
        val local = """{"revision":0,"state":"LOCAL","fields":{"genres":["Jazz"]},
            "provenance":{"genres":{"source":"EMBEDDED","source_id":"local-file"}}}"""
        project(TRACK, local)
        val second = song("Second")
        val pair = "mue:running+genre:rock"
        suspend fun mixes() = HomeWheelRanking.suggestions(database, PROFILE, null).mixes
        val available = mixes()
        val mix = available.getValue(pair)
        assertEquals(1_800_000L, mix.durationMs)
        assertTrue(pair in MueWheel.children("rock", available))
        assertTrue(NamedWaveMix.Reading.key in available)
        assertFalse("mue:calm+genre:electronic" in available)
        val queue = PersonalWaveQueue(database)
        val guard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(null, null, PROFILE)
        suspend fun start() = queue.start(BINDING, guard, false, { true }, mix) { _, _ -> error("network") }
        val library = database.libraryDao()
        val veto = WaveSuitabilityEntity(PROFILE, second, pair, WaveFit.NO)
        library.setWaveSuitability(veto)
        val blocked = mixes()
        assertTrue("rock" in blocked && pair !in blocked)
        assertEquals(null, start())
        library.setWaveSuitability(veto.copy(choice = WaveFit.STRONG))
        val id = requireNotNull(start())
        val initial = database.queueDao().entries(id.value, 3)
        assertEquals(setOf(TRACK, second), initial.map { it.localUserTrackRefId }.toSet())
        val third = song("Third")
        val added = PlaybackPersistenceRepository(database).extendWave(id.value,
            initial.last().queueEntryId, initial.size, BINDING, false)
        assertEquals(third, added.single().localUserTrackRefId)
        assertEquals(pair, added.single().wavePath)
        project(TRACK, """{"revision":2,"state":"READY","fields":{},"provenance":{"genres":{"source":"USER"}}}""")
        project(TRACK, local)
        val refreshed = requireNotNull(database.trackMetadataDao().get(PROFILE, TRACK))
        val metadata = requireNotNull(HomeWheelRanking.metadata(refreshed.payloadJson))
        assertTrue(metadata.genres().isEmpty())
        assertFalse("qa167_v1" in metadata.payload)
    }

    @Test fun searchedTripleStartsWithoutAnyOfItsParentsOnTheWheel(): Unit = runBlocking {
        val now = System.currentTimeMillis()
        val second = LocalId.random().value
        seedLocalTrack(database, PROFILE, second, LocalId.random().value, LocalId.random().value, "Another song", LocalId.random().value)
        val tags = """{"revision":1,"state":"READY","fields":{"moods":["aggressive","running"],"genres":["Rock"]}}"""
        for (ref in listOf(TRACK, second)) {
            seedWheelAudio(ref)
            database.trackMetadataDao().upsert(TrackMetadataEntity(PROFILE, ref, 1, tags, null, now))
        }
        val triple = "mue:aggressive+running+genre:rock"
        val parents = MueWheel.branches.getValue(triple)
        for (parent in parents) {
            database.libraryDao().setWaveSuitability(WaveSuitabilityEntity(PROFILE, TRACK, parent, WaveFit.NO))
        }
        val choices = HomeWheelRanking.suggestions(database, PROFILE, null)
        assertTrue(MueWheel.roots(12, choices).none { it in parents })
        val names = PlaylistThemes.searchNames(choices.mixes.keys)
        for (russian in listOf(true, false)) {
            val label = requireNotNull(PlaylistThemes.label(triple, russian))
            assertTrue(triple in WaveActivities.search(label, names))
        }
        val guard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(null, null, PROFILE)
        val mix = choices.mixes.getValue(triple)
        val queue = PersonalWaveQueue(database)
        // The card is still on screen when the catalogue corrects one duration.
        setWheelDuration(second, 899_999L)
        assertEquals(null, queue.start(BINDING, guard, false, { true }, mix) { _, _ -> error("network") })
        setWheelDuration(second)
        val id = requireNotNull(queue.start(BINDING, guard, false, { true }, mix) { _, _ -> error("network") })
        assertEquals(triple, PersonalWaveSession.genreOf(database.queueDao().activeSnapshotOnce()?.sourceContextId))
        assertEquals(setOf(TRACK, second), database.queueDao().entries(id.value, 3).map { it.localUserTrackRefId }.toSet())
    }

    @Test fun exhaustedPairReturnsToTheChosenRockParentOfflineThenMyWave(): Unit = runBlocking {
        checkWheelAscent("rock", fromTriple = false, online = false)
    }

    @Test fun exhaustedTripleReturnsViaTheSamePairToRunningWithoutRemoteResults(): Unit = runBlocking {
        checkWheelAscent("running", fromTriple = true, online = true)
    }

    private suspend fun checkWheelAscent(root: String, fromTriple: Boolean, online: Boolean) {
        val pair = "mue:running+genre:rock"
        val triple = "mue:aggressive+running+genre:rock"
        val route = if (fromTriple) listOf(root, pair, triple) else listOf(root, pair)
        val rock = """"genres":["Rock"]"""
        val running = """"moods":["running"]"""
        val both = "$rock,$running"
        val leaf = if (fromTriple) """$rock,"moods":["aggressive","running"]""" else both
        suspend fun song(title: String, fields: String, ref: String = LocalId.random().value): String {
            if (ref != TRACK) seedLocalTrack(database, PROFILE, ref, LocalId.random().value,
                LocalId.random().value, title, LocalId.random().value)
            seedWheelAudio(ref)
            val payload = """{"revision":1,"state":"READY","fields":{$fields}}"""
            database.trackMetadataDao().upsert(TrackMetadataEntity(PROFILE, ref, 1, payload, null, NOW))
            return ref
        }
        val child = setOf(song("First", leaf, TRACK), song("Second", leaf))
        val pairOnly = if (fromTriple) song("Pair only", both) else null
        val rockOnly = song("Rock only", rock)
        val runningOnly = song("Running only", running)
        val untagged = song("Other", "")
        val blocked = song("Late veto", if (root == "rock") rock else running)
        val library = database.libraryDao()
        // Another playable reference for a queued recording must not return in My Wave.
        val alias = LocalId.random().value
        library.upsertTrackRef(requireNotNull(library.trackRef(TRACK)).copy(
            localUserTrackRefId = alias, localRecordingId = null))
        library.upsertEntry(requireNotNull(library.entry(LIBRARY_ENTRY)).copy(
            localLibraryEntryId = LocalId.random().value, localUserTrackRefId = alias))
        seedWaveAudio(alias)

        val choices = HomeWheelRanking.suggestions(database, PROFILE, null)
        val mix = choices.mixes.getValue(route.last()).copy(ancestors = route.dropLast(1))
        val guard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(null, null, PROFILE)
        val id = requireNotNull(PersonalWaveQueue(database).start(BINDING, guard, online, { true }, mix) { _, _ ->
            error("A wheel selection must not fetch a remote ranking")
        })
        var entries = database.queueDao().entries(id.value, 20)
        assertEquals(2, entries.size)
        assertEquals(child, entries.map { it.localUserTrackRefId }.toSet())
        assertTrue(entries.all { it.wavePath == route.joinToString("|") })
        library.upsertPreference(UserTrackPreferenceEntity(blocked, "DISLIKED", null, false, "SYNCED", 0, NOW, PROFILE))

        suspend fun append(path: String, expected: Set<String>) {
            database.close()
            database = AutPlayDatabase.open(context, name)
            val player = PlaybackPersistenceRepository(database)
            val restored = requireNotNull(player.restoreActive())
            assertEquals(id.value, restored.snapshot.queueSnapshotId)
            assertEquals(entries, restored.entries)
            val added = player.extendWave(id.value, entries.last().queueEntryId, entries.size, BINDING, online)
            assertEquals(expected.size, added.size)
            assertEquals(expected, added.map { it.localUserTrackRefId }.toSet())
            assertTrue(added.all { it.wavePath == path })
            entries = entries + added
            val after = requireNotNull(player.restoreActive())
            assertEquals(entries, after.entries)
            val next = requireNotNull(player.prepareWaveContinuation(after, BINDING))
            assertEquals(id, next.session.id)
            assertEquals(path.substringAfterLast('|').ifEmpty { null }, next.session.genre)
        }
        if (pairOnly != null) append("$root|$pair", setOf(pairOnly))
        append(root, setOf(if (root == "rock") rockOnly else runningOnly))
        append("", setOf(untagged, if (root == "rock") runningOnly else rockOnly))
    }

    @Test fun wheelRequiresDeviceAudioForThePackAndChecksVaultOnlyInTheLibrary(): Unit = runBlocking {
        val now = System.currentTimeMillis()
        val second = LocalId.random().value
        val recording = LocalId.random().value
        seedLocalTrack(database, PROFILE, second, LocalId.random().value, recording, "Second", LocalId.random().value)
        seedWheelAudio(TRACK)
        setWheelDuration(second)
        val tags = """{"revision":1,"state":"READY","fields":{"moods":["focus"]}}"""
        for (ref in listOf(TRACK, second)) {
            database.trackMetadataDao().upsert(TrackMetadataEntity(PROFILE, ref, 1, tags, null, now))
        }
        val repository = OfflineRecommendationRepository(database)
        repository.storeVerifiedPack(pack(expiresAtMs = now + 600_000, recordings = listOf(RECORDING, recording)), BINDING, now)
        val feed = repository.loadHomeFeed(BINDING, now)
        // Home accepts the cached LOCAL label. Playback needs a usable URI or completed download.
        assertEquals(2, feed.recommendationSections.values.flatten().size)
        suspend fun mixes(online: Boolean) = HomeWheelRanking.suggestions(database, PROFILE, feed, vaultAvailable = online).mixes
        assertTrue(mixes(false).isEmpty())
        assertTrue(mixes(true).isEmpty())
        val library = database.libraryDao()
        library.upsertTrackRef(requireNotNull(library.trackRef(second)).copy(serverUserTrackRefId = LocalId.random().value))
        library.upsertEntry(requireNotNull(library.entryForTrack(second)).copy(availabilityStatus = "VAULT"))
        assertTrue(mixes(false).isEmpty())
        val key = NamedWaveMix.Reading.key
        val local = mixes(true).getValue(key)
        assertEquals(null, local.packId)
        assertEquals(setOf(TRACK, second), local.trackIds)
        val queue = PersonalWaveQueue(database)
        val guard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(null, null, PROFILE)
        assertEquals(null, queue.start(BINDING, guard, false, { true }, local) { _, _ -> error("network") })
        val id = requireNotNull(queue.start(BINDING, guard, true, { true }, local) { _, _ -> error("network") })
        assertTrue(database.queueDao().entries(id.value, 3).all { it.sourceOrigin == "WAVE" })
        seedWaveAudio(second, 900_000L)
        val downloaded = mixes(false).getValue(key)
        assertEquals(PACK, downloaded.packId)
        assertEquals(setOf(TRACK, second), downloaded.libraryFallbackIds)
    }

    @Test fun wheelPrefersTaggedRecommendationsAndRechecksBeforeReplacingQueue() = runBlocking {
        val now = System.currentTimeMillis()
        val second = LocalId.random().value
        val third = LocalId.random().value
        val secondRecording = LocalId.random().value
        val thirdRecording = LocalId.random().value
        seedLocalTrack(database, PROFILE, second, LocalId.random().value, secondRecording, "Northern Lights", LocalId.random().value)
        seedLocalTrack(database, PROFILE, third, LocalId.random().value, thirdRecording, "Falling Leaves", LocalId.random().value)
        listOf(TRACK, second, third).forEach { seedWheelAudio(it) }
        suspend fun tag(id: String, genre: String) {
            val json = """{"revision":1,"state":"READY","fields":{"genres":["$genre"]}}"""
            database.trackMetadataDao().upsert(app.autplay.data.local.entity.TrackMetadataEntity(PROFILE, id, 1, json, null, now))
        }
        tag(TRACK, "Rock")
        tag(second, "Рок")
        tag(third, "Jazz")
        val repository = OfflineRecommendationRepository(database)
        repository.storeVerifiedPack(pack(expiresAtMs = now + 120_000,
            recordings = listOf(RECORDING, secondRecording, thirdRecording)), BINDING, now)
        val feed = repository.loadHomeFeed(BINDING, now)
        val baseline = HomeWheelRanking.suggestions(database, PROFILE, feed)
        assertEquals(setOf("rock"), baseline.mixes.keys)
        val mix = baseline.mixes.getValue("rock")
        assertEquals(feed.packId, mix.packId)
        assertEquals(setOf(TRACK, second), mix.trackIds)
        val libraryMix = HomeWheelRanking.suggestions(database, PROFILE, null).mixes.getValue("rock")
        assertEquals(null, libraryMix.packId)
        assertEquals(mix.trackIds, libraryMix.trackIds)
        val pref = UserTrackPreferenceEntity(TRACK, "LIKED", null, false, "SYNCED", 0, now, PROFILE)
        database.libraryDao().upsertPreference(pref)
        assertTrue(HomeWheelRanking.suggestions(database, PROFILE, feed).weights.getValue("rock") > baseline.weights.getValue("rock"))
        assertTrue(HomeWheelRanking.suggestions(database, OTHER_PROFILE, feed).mixes.isEmpty())
        val guard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(null, null, PROFILE)
        val queue = PersonalWaveQueue(database)
        val started = requireNotNull(queue.start(BINDING, guard, false, { true }, mix) { _, _ -> error("unexpected fetch") })
        val playback = app.autplay.application.playback.PlaybackPersistenceRepository(database)
        assertEquals(listOf(TRACK, second), requireNotNull(playback.restoreActive()).entries.map { it.localUserTrackRefId })
        val next = guard.copy(snapshotId = started.value, queueType = "USER")
        tag(second, "Jazz")
        assertEquals(null, queue.start(BINDING, next, true, { true }, mix) { _, _ -> error("unexpected fetch") })
        assertEquals(null, queue.start(BINDING, next, false, { true }, libraryMix) { _, _ -> error("unexpected fetch") })
        assertEquals(started.value, database.queueDao().activeSnapshotOnce()?.queueSnapshotId)
        tag(second, "Rock")
        val stale = mix.copy(packId = LocalId.random().value)
        val fallback = requireNotNull(queue.start(BINDING, next, false, { true }, stale) { _, _ -> error("unexpected fetch") })
        val entries = database.queueDao().entries(fallback.value, 10)
        assertEquals(mix.libraryFallbackIds, entries.map { it.localUserTrackRefId }.toSet())
        assertTrue(entries.all { it.recommendationAttributionJson == null })
    }

    @Test fun startingWaveReplacesFiveFavoritesWithTheRankedCatalogQueue() = runBlocking {
        val library = database.libraryDao()
        val template = requireNotNull(library.trackRef(TRACK))
        val favorites = List(5) { i ->
            val id = LocalId.random()
            library.upsertTrackRef(template.copy(localUserTrackRefId = id.value, localRecordingId = null,
                serverRecordingId = LocalId.random().value, rawTitle = "Favorite $i"))
            library.upsertPreference(UserTrackPreferenceEntity(id.value, "LIKED", null, false, "SYNCED", 0, NOW, PROFILE))
            app.autplay.application.playback.NewPlaybackQueueEntry(LocalId.random(), id, "LIBRARY", "LOCAL_THEN_VAULT")
        }
        val previous = LocalId.random()
        val player = app.autplay.application.playback.PlaybackPersistenceRepository(database)
        player.activateQueue(previous, favorites, "LIBRARY", "favorites", PROFILE, "GENERAL", NOW)
        // Synced catalog handles are playable online without an entry in the owner's library.
        val catalog = List(25) { i ->
            val track = LocalId.random().value
            val recording = LocalId.random().value
            library.upsertTrackRef(template.copy(localUserTrackRefId = track, localRecordingId = null,
                serverRecordingId = recording, serverUserTrackRefId = LocalId.random().value, rawTitle = "Catalog song $i", syncState = "CLEAN"))
            track to app.autplay.application.server.ServerRecommendationItem(recording, i + 1, 1.0, "BASELINE", "recommendations")
        }
        val replacement = app.autplay.application.playback.OrdinaryQueueReplacementGuard(previous.value, "LIBRARY", PROFILE)
        val wave = PersonalWaveQueue(database).start(BINDING, replacement, true, { true }) { _, _ ->
            app.autplay.application.server.ServerRecommendationResult(REQUEST, "served", catalog.map { it.second })
        }
        val restored = requireNotNull(player.restoreActive())
        assertEquals(requireNotNull(wave).value, restored.snapshot.queueSnapshotId)
        assertEquals(catalog.map { it.first }, restored.entries.map { it.localUserTrackRefId })
        assertEquals("OFF", restored.snapshot.repeatMode)
    }

    @Test fun delayedServerWaveFiltersGuestOnStartAndRefillAndKeepsSourceRanks() = runBlocking {
        seedWaveAudio(TRACK)
        val more = List(3) { index ->
            val ref = LocalId.random().value
            val recording = LocalId.random().value
            seedLocalTrack(database, PROFILE, ref, LocalId.random().value, recording,
                "Distinct song $index", LocalId.random().value)
            seedWaveAudio(ref)
            ref to recording
        }
        val server = okhttp3.mockwebserver.MockWebServer()
        fun reply(request: String, songs: List<String>) {
            val rows = songs.mapIndexed { i, recording ->
                """{"recommendation_request_id":"$request","recording_id":"$recording","source_rank":${i + 1},"score":0.8,"reason_code":"BASELINE","section":"for_you"}"""
            }.joinToString(",")
            server.enqueue(okhttp3.mockwebserver.MockResponse().setBody(
                """{"recommendation_request_id":"$request","replay":"served","items":[$rows]}"""))
        }
        server.start()
        try {
            val url = server.url("/").toString()
            val http = ServerFeatureRepository(url, url, BINDING.serverProfileId, object : CredentialStore {
                override suspend fun read(profileId: ServerProfileId) =
                    if (profileId == BINDING.serverProfileId) "synthetic-session".toByteArray() else null
                override suspend fun clear(profileId: ServerProfileId) = error("Unexpected clear")
                override suspend fun write(profileId: ServerProfileId, material: ByteArray) = error("Unexpected rotation")
            })
            val player = PlaybackPersistenceRepository(database)
            val guard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(null, null, PROFILE)
            reply(REQUEST, listOf(RECORDING, more[0].second))
            val snapshot = requireNotNull(PersonalWaveQueue(database).start(BINDING, guard, true, { true }) { _, wave ->
                val response = http.startWave(wave)
                database.excludeGuest(PROFILE, TRACK)
                response
            })
            assertEquals("/api/v1/recommendations", server.takeRequest().path)
            val queue = requireNotNull(player.restoreActive())
            val first = queue.entries.single()
            assertEquals(more[0].first, first.localUserTrackRefId)
            val next = requireNotNull(player.prepareWaveContinuation(queue, BINDING))
            val request = LocalId.random().value
            reply(request, listOf(more[1].second, more[2].second))
            val late = http.continueWave(next.session, next.excludedRecordingIds)
            val sent = server.takeRequest()
            assertEquals("/api/v1/recommendations", sent.path)
            assertTrue(sent.body.readUtf8().contains(more[0].second))
            database.excludeGuest(PROFILE, more[1].first)
            val added = player.extendWave(snapshot.value, first.queueEntryId, 1, BINDING, true, late).single()
            assertEquals(more[2].first, added.localUserTrackRefId)
            assertTrue(player.extendWave(snapshot.value, first.queueEntryId, 1, BINDING, true, late).isEmpty())
            for ((entry, expected) in listOf(first to REQUEST, added to request)) {
                assertTrue(entry.automatic)
                assertEquals("RECOMMENDED", entry.sourceOrigin)
                val attribution = Json.parseToJsonElement(requireNotNull(entry.recommendationAttributionJson)).jsonObject
                assertEquals(expected, attribution.getValue("recommendation_request_id").jsonPrimitive.content)
                assertEquals("2", attribution.getValue("source_rank").jsonPrimitive.content)
            }
            assertEquals(listOf(first, added), database.queueDao().entries(snapshot.value, 10))
            assertEquals(0, database.journalDao().eventCount())
        } finally { server.shutdown() }
    }

    @Test fun banSurvivesPackAndLibraryFallbackAndEmptyWavePreservesQueue() = runBlocking {
        seedWaveAudio(TRACK)
        val second = LocalId.random().value
        val recording = LocalId.random().value
        seedLocalTrack(database, PROFILE, second, LocalId.random().value, recording, "Fallback", LocalId.random().value)
        seedWaveAudio(second)
        val now = System.currentTimeMillis()
        val feed = OfflineRecommendationRepository(database)
        feed.storeVerifiedPack(pack(expiresAtMs = now + 600_000, recordings = listOf(RECORDING, recording)), BINDING, now)
        val denied = database.excludeGuest(PROFILE, TRACK)
        assertEquals(listOf(second), feed.loadHomeFeed(BINDING, now).recommendationSections.values.flatten().map { it.localUserTrackRefId })
        val player = PlaybackPersistenceRepository(database)
        val wave = PersonalWaveQueue(database)
        val guard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(null, null, PROFILE)
        val id = requireNotNull(wave.start(BINDING, guard, false, { true }) { _, _ -> error("Offline HTTP") })
        val entry = database.queueDao().entries(id.value, 10).single()
        assertTrue(entry.automatic)
        assertEquals(second, entry.localUserTrackRefId)
        val attr = Json.parseToJsonElement(requireNotNull(entry.recommendationAttributionJson)).jsonObject
        assertEquals(PACK, attr.getValue("offline_pack_id").jsonPrimitive.content)
        assertEquals("2", attr.getValue("source_rank").jsonPrimitive.content)
        database.excludeGuest(PROFILE, second)
        val previous = requireNotNull(player.restoreActive())
        val replace = guard.copy(snapshotId = id.value, queueType = "USER")
        val empty = servedTrack().copy(items = emptyList())
        assertEquals(null, wave.start(BINDING, replace, true, { true }) { _, _ -> empty })
        assertTrue(player.extendWave(id.value, entry.queueEntryId, 1, BINDING, false).isEmpty())
        assertEquals(previous.snapshot, player.restoreActive()?.snapshot)
        assertEquals(previous.entries, player.restoreActive()?.entries)
        app.autplay.application.artist.ArtistExclusions(database).setExcluded(PROFILE, denied, false)
        val newRef = LocalId.random().value
        seedLocalTrack(database, PROFILE, newRef, LocalId.random().value, LocalId.random().value, "Library only", LocalId.random().value)
        seedWaveAudio(newRef)
        val library = player.extendWave(id.value, entry.queueEntryId, 1, BINDING, false)
        assertEquals(setOf(TRACK, newRef), library.map { it.localUserTrackRefId }.toSet())
        assertTrue(library.all { it.automatic && it.sourceOrigin == "WAVE" && it.recommendationAttributionJson == null })
    }

    @Test fun similarKeepsTheOriginalPresentationWithoutCreatingAnImpression(): Unit = runBlocking {
        seedWaveAudio(TRACK)
        val now = System.currentTimeMillis()
        val home = OfflineRecommendationRepository(database)
        home.storeVerifiedPack(pack(expiresAtMs = now + 600_000), BINDING, now)
        val feed = home.loadHomeFeed(BINDING, now)
        val item = feed.recommendationSections.values.flatten().single()
        val source = LocalId.random()
        seedLocalTrack(database, PROFILE, source.value, LocalId.random().value, LocalId.random().value,
            "Source", LocalId.random().value)
        val doc = """{"revision":1,"state":"READY","fields":{"genres":["punk rock"],"moods":["energy"]}}"""
        database.withWriteTransaction {
            for (ref in listOf(TRACK, source.value)) {
                assertTrue(database.projectMetadata(PROFILE, ref, Json.parseToJsonElement(doc).jsonObject))
            }
        }
        val snapshot = LocalId.random()
        val origin = NewPlaybackQueueEntry(LocalId.random(), source, "LIBRARY", "LOCAL_THEN_VAULT")
        val context = PersonalWaveSession.start("GENERAL").queueContext(BINDING)
        PlaybackPersistenceRepository(database).activateQueue(snapshot, listOf(origin), "USER", context, PROFILE, "GENERAL", now)
        val search = app.autplay.voice.SimilarTrackSearch(database, BINDING, feed, false)
        val local = requireNotNull(search.choose(snapshot.value, source.value) { true })
        assertEquals("WAVE", local.entry.sourceOrigin)
        assertEquals(null, local.entry.recommendationAttributionJson)
        assertEquals(0, database.journalDao().eventCount())
        val impression = home.recordPresentation(BINDING, LocalId(PACK), item, now)
        val selected = requireNotNull(search.choose(snapshot.value, source.value) { true })
        val guard = app.autplay.application.playback.QueueEditGuard(origin.queueEntryId.value,
            listOf(origin.queueEntryId.value)) { true }
        val editor = QueueEditorRepository(database, object : PlaybackSessionOwner {
            override suspend fun dispatch(command: PlaybackCommand) { assertTrue(command is PlaybackCommand.RefreshQueue) }
        })
        editor.addNext(selected.entry, PROFILE, snapshot, guard, selected.stillEligible)
        val rows = database.queueDao().entries(snapshot.value, 10)
        assertEquals(listOf(origin.queueEntryId.value, selected.entry.queueEntryId.value), rows.map { it.queueEntryId })
        assertTrue(rows.last().automatic)
        assertEquals("RECOMMENDED", rows.last().sourceOrigin)
        assertEquals(context, database.queueDao().activeSnapshotOnce()?.sourceContextId)
        val json = Json.parseToJsonElement(requireNotNull(rows.last().recommendationAttributionJson)).jsonObject
        assertEquals(RECORDING, json.getValue("recording_id").jsonPrimitive.content)
        assertEquals(REQUEST, json.getValue("recommendation_request_id").jsonPrimitive.content)
        assertEquals(PACK, json.getValue("presentation_id").jsonPrimitive.content)
        assertEquals(impression.impressionEventId.value, json.getValue("impression_event_local_id").jsonPrimitive.content)
        assertEquals(1, database.journalDao().eventCount())
    }

    @Test fun voiceWaveFromIsolatedSona(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("i17Loopback") == "1")
        check(android.os.Build.HARDWARE in setOf("ranchu", "goldfish", "ranchu64"))
        val url = "http://127.0.0.1:49187"
        val http = ServerFeatureRepository(url, url, BINDING.serverProfileId, object : CredentialStore {
            override suspend fun read(profileId: ServerProfileId) =
                if (profileId == BINDING.serverProfileId) "synthetic-wave".toByteArray() else null
            override suspend fun clear(profileId: ServerProfileId) = error("Unexpected clear")
            override suspend fun write(profileId: ServerProfileId, material: ByteArray) = error("Unexpected rotation")
        })
        val player = PlaybackPersistenceRepository(database)
        val guard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(null, null, PROFILE)
        val known = mutableMapOf<String, String>()
        suspend fun project(recording: String): String {
            known[recording]?.let { return it }
            val ref = LocalId.random().value
            seedLocalTrack(database, PROFILE, ref, LocalId.random().value, recording,
                "Sona song ${known.size}", LocalId.random().value)
            seedWaveAudio(ref)
            known[recording] = ref
            return ref
        }
        var firstRequest = ""
        val id = requireNotNull(PersonalWaveQueue(database).start(BINDING, guard, true, { true }) { _, session ->
            val response = http.startWave(session)
            firstRequest = response.requestId
            assertTrue(response.items.size >= 4)
            val forbidden = project(response.items[0].recordingId)
            project(response.items[1].recordingId)
            database.excludeGuest(PROFILE, forbidden)
            response
        })
        val active = requireNotNull(player.restoreActive())
        val first = active.entries.single()
        assertTrue(first.automatic)
        val doc = Json.parseToJsonElement(requireNotNull(first.recommendationAttributionJson)).jsonObject
        assertEquals(firstRequest, doc.getValue("recommendation_request_id").jsonPrimitive.content)
        assertEquals("2", doc.getValue("source_rank").jsonPrimitive.content)
        val request = requireNotNull(player.prepareWaveContinuation(active, BINDING))
        assertEquals(listOf(doc.getValue("recording_id").jsonPrimitive.content), request.excludedRecordingIds)
        val response = http.continueWave(request.session, request.excludedRecordingIds)
        assertTrue(response.items.none { it.recordingId in request.excludedRecordingIds })
        val newSongs = response.items.filterNot { it.recordingId in known }
        assertTrue(newSongs.size >= 2)
        for (song in newSongs) project(song.recordingId)
        database.excludeGuest(PROFILE, known.getValue(newSongs.first().recordingId))
        val added = player.extendWave(id.value, first.queueEntryId, 1, BINDING, true, response)
        assertEquals(newSongs.drop(1).map { known.getValue(it.recordingId) }.toSet(),
            added.map { it.localUserTrackRefId }.toSet())
        for (entry in added) {
            assertTrue(entry.automatic)
            val attr = Json.parseToJsonElement(requireNotNull(entry.recommendationAttributionJson)).jsonObject
            assertEquals(response.requestId, attr.getValue("recommendation_request_id").jsonPrimitive.content)
            val song = newSongs.single { known[it.recordingId] == entry.localUserTrackRefId }
            assertEquals(song.sourceRank.toString(), attr.getValue("source_rank").jsonPrimitive.content)
        }
        assertEquals(0, database.journalDao().eventCount())
    }

    private fun servedTrack() = app.autplay.application.server.ServerRecommendationResult(REQUEST, "served", listOf(
        app.autplay.application.server.ServerRecommendationItem(RECORDING, 1, 0.5, "BASELINE", "recommendations"),
    ))

    @Test
    fun onlineWaveDefersRetitledRemixToTwentiethPositionAndPreservesItsSourceRank() = runBlocking {
        val dao = database.libraryDao()
        val template = requireNotNull(dao.trackRef(TRACK))
        val entry = requireNotNull(dao.entry(LIBRARY_ENTRY))
        val parent = LocalId.random().value
        val mix = LocalId.random().value
        val source = LocalId.random().value
        dao.upsertTrackRef(template.copy(localUserTrackRefId = source, localRecordingId = null,
            serverRecordingId = null, rawTitle = "Earlier song", rawArtist = "Original artist"))
        suspend fun metadata(id: String, json: String) = database.projectMetadata(
            PROFILE, id, kotlinx.serialization.json.Json.parseToJsonElement(json).jsonObject)
        assertTrue(metadata(source, """{"revision":1,"state":"READY","fields":{"mb_recording_id":"$parent"}}"""))
        assertTrue(metadata(TRACK, """{"revision":1,"state":"READY","fields":{"title":"New title","artist":"New DJ",
            "mb_recording_id":"$mix"},"musicbrainz_performance_v1":{"role":"REMIX","work_id":null,
            "recording_id":"$mix","original_recording_id":"$parent"}}"""))
        dao.upsertPreference(UserTrackPreferenceEntity(source, "LIKED", null, false, "SYNCED", 0, NOW, PROFILE))
        val recordings = mutableListOf(RECORDING)
        seedWaveAudio(TRACK)
        // The last recording is another retitled remix whose metadata hasn't synced yet.
        repeat(20) { n ->
            val ref = LocalId.random().value
            val recording = LocalId.random().value
            dao.upsertTrackRef(template.copy(localUserTrackRefId = ref, localRecordingId = null,
                serverRecordingId = recording, rawTitle = "Song $n"))
            dao.upsertEntry(entry.copy(localLibraryEntryId = LocalId.random().value, localUserTrackRefId = ref))
            seedWaveAudio(ref)
            recordings.add(recording)
        }
        val guard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(null, null, PROFILE)
        val id = requireNotNull(PersonalWaveQueue(database).start(BINDING, guard, true, { true }) { _, _ ->
            app.autplay.application.server.ServerRecommendationResult(REQUEST, "served", recordings.mapIndexed { i, r ->
                app.autplay.application.server.ServerRecommendationItem(r, i + 1, 1.0, "BASELINE", "recommendations",
                    confirmedVariation = i == 0 || i == recordings.lastIndex)
            })
        })
        val entries = database.queueDao().entries(id.value, 100)
        assertEquals(20, entries.size)
        assertEquals(TRACK, entries.last().localUserTrackRefId)
        val attribution = kotlinx.serialization.json.Json.parseToJsonElement(requireNotNull(entries.last().recommendationAttributionJson)).jsonObject
        assertEquals("1", attribution.getValue("source_rank").jsonPrimitive.content)
        assertEquals("20", attribution.getValue("display_position").jsonPrimitive.content)

        val day = 86_400_000L
        val today = System.currentTimeMillis()
        val limited = (0..2).map { today + it * day }.first { !retainedVariation(RECORDING, it) }
        val history = app.autplay.application.library.LibraryVerticalSliceRepository(database)
        repeat(5) { index ->
            val event = LocalId.random()
            val at = limited - 9 * day + index
            repeat(2) {
                history.recordListening(BINDING, event, LocalId(TRACK), 1000, null, false, "WAVE",
                    now = at, personalWaveFallback = true)
            }
            val saved = requireNotNull(database.historyDao().event(PROFILE, event.value))
            assertEquals("REMIX", saved.variationKind)
            assertEquals("personal_wave", saved.variationSurface)
        }
        val refs = entries.map { it.localUserTrackRefId }
        assertEquals(19, dao.selectSongRefs(PROFILE, refs, limited, wave = true).size)
        assertTrue(TRACK in dao.selectSongRefs(PROFILE, refs, limited, wave = false))
        val next = (1..2).map { limited + it * day }.first { retainedVariation(RECORDING, it) }
        assertEquals(TRACK, dao.selectSongRefs(PROFILE, refs, next, wave = true).last())
    }

    @Test
    fun emptyServerWavePlaysSyncedUnlikedTracksAndHonorsAccountExclusions() = runBlocking {
        val dao = database.libraryDao()
        val template = requireNotNull(dao.trackRef(TRACK))
        suspend fun addRef(recording: String = LocalId.random().value, profile: String = PROFILE): String {
            val id = LocalId.random().value
            dao.upsertTrackRef(template.copy(
                localUserTrackRefId = id, localRecordingId = null, serverRecordingId = recording,
                serverUserTrackRefId = LocalId.random().value, serverProfileId = profile,
                rawTitle = "Song $id", syncState = "CLEAN",
            ))
            return id
        }
        val first = addRef()
        val second = addRef()
        val blockedRecording = LocalId.random().value
        val blocked = addRef(blockedRecording)
        addRef(blockedRecording)
        dao.upsertPreference(UserTrackPreferenceEntity(blocked, "DISLIKED", null, false, "CLEAN", 0, NOW, PROFILE))
        addRef(profile = OTHER_PROFILE)
        val removed = addRef()
        val entry = requireNotNull(dao.entry(LIBRARY_ENTRY))
        dao.upsertEntry(entry.copy(localLibraryEntryId = LocalId.random().value, localUserTrackRefId = removed, removedAtMs = NOW))
        val guard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(null, null, PROFILE)
        val queue = PersonalWaveQueue(database)
        assertEquals(null, queue.start(BINDING, guard, false, { true }) { _, _ -> error("Unexpected offline fetch") })
        val id = requireNotNull(queue.start(BINDING, guard, true, { true }) { _, _ ->
            app.autplay.application.server.ServerRecommendationResult(REQUEST, "served", emptyList())
        })
        val entries = database.queueDao().entries(id.value, 10)
        assertEquals(setOf(first, second), entries.map { it.localUserTrackRefId }.toSet())
        assertTrue(entries.all { it.sourceOrigin == "WAVE" && it.recommendationAttributionJson == null })
    }

    @Test
    fun waveUsesAnOwnedFreshPackWhenDisconnected() = runBlocking {
        seedWaveAudio(TRACK)
        val now = System.currentTimeMillis()
        OfflineRecommendationRepository(database).storeVerifiedPack(pack(expiresAtMs = now + 60_000), BINDING, now)
        val guard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(null, null, PROFILE)
        val id = requireNotNull(PersonalWaveQueue(database).start(BINDING, guard, false, { true }) { _, _ ->
            error("offline start attempted HTTP")
        })
        val entry = database.queueDao().entries(id.value, 1).single()
        val attr = kotlinx.serialization.json.Json.parseToJsonElement(requireNotNull(entry.recommendationAttributionJson)).jsonObject
        assertEquals(PACK, attr.getValue("offline_pack_id").jsonPrimitive.content)
        assertEquals(REQUEST, attr.getValue("recommendation_request_id").jsonPrimitive.content)
        assertEquals(0, database.journalDao().eventCount())
    }

    @Test
    fun waveStartsFromTheLocalLibraryWhenTheOnlineRankingHasNoLocalMatches() = runBlocking {
        seedWaveAudio(TRACK)
        val guard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(null, null, PROFILE)
        suspend fun start(usePack: Boolean): app.autplay.data.local.entity.QueueEntryEntity {
            if (usePack) {
                val now = System.currentTimeMillis()
                OfflineRecommendationRepository(database).storeVerifiedPack(pack(expiresAtMs = now + 60_000), BINDING, now)
            }
            val previous = database.queueDao().activeSnapshotOnce()
            val replacement = previous?.let { guard.copy(snapshotId = it.queueSnapshotId, queueType = it.queueType) } ?: guard
            val id = requireNotNull(PersonalWaveQueue(database).start(BINDING, replacement, true, { true }) { _, _ ->
                app.autplay.application.server.ServerRecommendationResult(REQUEST, "served", listOf(
                    app.autplay.application.server.ServerRecommendationItem(LocalId.random().value, 1, 0.5, "BASELINE", "recommendations"),
                ))
            })
            return database.queueDao().entries(id.value, 2).single()
        }
        val local = start(usePack = false)
        assertEquals(TRACK, local.localUserTrackRefId)
        assertEquals("WAVE", local.sourceOrigin)
        val cached = start(usePack = true)
        assertEquals(TRACK, cached.localUserTrackRefId)
        assertEquals("RECOMMENDED", cached.sourceOrigin)
        assertTrue(requireNotNull(cached.recommendationAttributionJson).contains(PACK))
    }

    @Test
    fun waveQueueRecordsOnlyPlayedItemsAndKeepsOwnerAfterRestart() = runBlocking {
        seedWaveAudio(TRACK)
        val cursor = app.autplay.application.sync.SyncBindingInitializer(database).ensure(BINDING)
        val guard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(null, null, PROFILE)
        val queue = PersonalWaveQueue(database)
        val id = requireNotNull(queue.start(BINDING, guard, online = true, stillActive = { true }) { _, wave ->
            assertEquals("GENERAL", wave.mode)
            app.autplay.application.server.ServerRecommendationResult(REQUEST, "served", listOf(
                app.autplay.application.server.ServerRecommendationItem(RECORDING, 1, 0.5, "BASELINE", "recommendations"),
            ))
        })
        assertEquals(0, database.journalDao().eventCount())
        database.close()
        database = AutPlayDatabase.open(context, name)
        val playback = app.autplay.application.playback.PlaybackPersistenceRepository(database)
        val restored = requireNotNull(playback.restoreActive())
        val bound = BINDING.copy(journalEpoch = LocalId(cursor.journalEpoch))
        assertEquals(id, PersonalWaveSession.restore(restored.snapshot.sourceContextId, bound)?.id)
        val entry = LocalId(restored.entries.single().queueEntryId)
        val wrong = app.autplay.playback.PlaybackSessionOwnerBinding(OTHER_USER, DEVICE, PROFILE)
        val now = System.currentTimeMillis()
        assertEquals(null, playback.startSessionIfActive(id, entry, 0, now, wrong))
        val owner = app.autplay.playback.PlaybackSessionOwnerBinding(USER, DEVICE, PROFILE)
        val started = requireNotNull(playback.startSessionIfActive(id, entry, 0, now, owner))
        val impression = requireNotNull(database.journalDao().event(requireNotNull(started.attribution).localImpressionId.value))
        assertEquals("RECOMMENDATION_IMPRESSION_RECORDED", impression.eventType)
        playback.finalizeSession(started, 12_000, 180_000, 12_000, now + 12_000)
        val listen = requireNotNull(database.journalDao().event(started.listeningEventId.value))
        assertTrue(listen.deviceSequence > impression.deviceSequence)
        assertEquals(REQUEST, kotlinx.serialization.json.Json.parseToJsonElement(listen.payloadJson)
            .jsonObject.getValue("recommendation").jsonObject.getValue("recommendation_request_id").jsonPrimitive.content)
        assertEquals(2, database.journalDao().eventCount())
    }

    @Test
    fun presentedPlaybackSurvivesRestartAndFinalizesOneCausalJournalFact() = runBlocking {
        val repository = OfflineRecommendationRepository(database)
        repository.storeVerifiedPack(pack(), BINDING, NOW)
        val item = repository.loadHomeFeed(BINDING, NOW).recommendationSections.values.flatten().single()
        val impression = repository.recordPresentation(BINDING, LocalId(PACK), item, NOW)
        val snapshotId = repository.activatePresentedPlayback(
            BINDING, LocalId(PACK), item, impression.impressionEventId, NOW + 1, { true },
        )
        val playback = app.autplay.application.playback.PlaybackPersistenceRepository(database)
        val queue = requireNotNull(playback.restoreActive(NOW + 2))
        assertEquals(snapshotId.value, queue.snapshot.queueSnapshotId)
        assertEquals(1, queue.entries.size)
        assertEquals(TRACK, queue.entries.single().localUserTrackRefId)
        assertEquals("RECOMMENDED", queue.entries.single().sourceOrigin)
        assertEquals(1, database.journalDao().eventCount())
        val owner = app.autplay.playback.PlaybackSessionOwnerBinding(USER, DEVICE, PROFILE)
        val session = playback.startSession(LocalId(queue.entries.single().queueEntryId), 0, NOW + 3, owner)
        playback.checkpoint(session, 90_000, 90_000, "OFF", "OFF", null, NOW + 90_003)
        database.close()
        database = AutPlayDatabase.open(context, name)
        val restarted = app.autplay.application.playback.PlaybackPersistenceRepository(database)
        val recovered = requireNotNull(restarted.recoverSession())
        assertEquals(impression.impressionEventId, recovered.attribution?.localImpressionId)
        assertEquals(owner, recovered.ownerBinding)
        restarted.finalizeSession(recovered, 100_000, 180_000, 10_000, NOW + 100_003)
        restarted.finalizeSession(recovered, 100_000, 180_000, 10_000, NOW + 100_004)
        val fact = requireNotNull(database.journalDao().event(session.listeningEventId.value))
        val payload = kotlinx.serialization.json.Json.parseToJsonElement(fact.payloadJson).jsonObject
        assertEquals("RECOMMENDED", payload["event_origin"]?.jsonPrimitive?.content)
        val attribution = requireNotNull(payload["recommendation"]).jsonObject
        assertEquals(impression.impressionEventId.value, attribution["impression_event_local_id"]?.jsonPrimitive?.content)
        assertEquals(REQUEST, attribution["recommendation_request_id"]?.jsonPrimitive?.content)
        assertEquals(RECORDING, attribution["recording_id"]?.jsonPrimitive?.content)
        assertEquals("1", attribution["source_rank"]?.jsonPrimitive?.content)
        assertEquals(100_000L, database.historyDao().event(session.listeningEventId.value)?.playedMs)
        assertTrue(fact.deviceSequence > impression.deviceSequence)
        assertEquals(2, database.journalDao().eventCount())
    }

    @Test
    fun playbackRequiresExactPersistedImpressionAndOwnerWithoutCreatingFacts() = runBlocking {
        val repository = OfflineRecommendationRepository(database)
        repository.storeVerifiedPack(pack(), BINDING, NOW)
        val item = repository.loadHomeFeed(BINDING, NOW).recommendationSections.values.flatten().single()
        val missing = runCatching {
            repository.activatePresentedPlayback(BINDING, LocalId(PACK), item, LocalId(EVENT_ONE), NOW, { true })
        }
        assertEquals("RECOMMENDATION_IMPRESSION_REQUIRED", missing.exceptionOrNull()?.message)
        assertEquals(0, database.journalDao().eventCount())
        val impression = repository.recordPresentation(BINDING, LocalId(PACK), item, NOW)
        val cases = listOf(
            Triple(BINDING, item, LocalId(EVENT_TWO)),
            Triple(BINDING.copy(deviceId = DeviceId(OTHER_DEVICE)), item, impression.impressionEventId),
            Triple(BINDING.copy(userId = UserId(OTHER_USER)), item, impression.impressionEventId),
            Triple(BINDING.copy(serverProfileId = ServerProfileId(OTHER_PROFILE)), item, impression.impressionEventId),
            Triple(BINDING.copy(journalEpoch = LocalId(OTHER_REQUEST)), item, impression.impressionEventId),
            Triple(BINDING, item.copy(localUserTrackRefId = OTHER_REQUEST), impression.impressionEventId),
            Triple(BINDING, item.copy(recordingId = OTHER_REQUEST), impression.impressionEventId),
            Triple(BINDING, item.copy(sourceRank = 2), impression.impressionEventId),
        )
        for ((owner, candidate, event) in cases) {
            assertTrue(runCatching {
                repository.activatePresentedPlayback(owner, LocalId(PACK), candidate, event, NOW + 1, { true })
            }.isFailure)
            assertEquals(null, database.queueDao().activeSnapshotOnce())
            assertEquals(1, database.journalDao().eventCount())
        }
    }

    @Test
    fun playbackRejectsInactiveBindingRemovedTrackAndWaveWithoutReplacingQueue() = runBlocking {
        val repository = OfflineRecommendationRepository(database)
        repository.storeVerifiedPack(pack(), BINDING, NOW)
        val item = repository.loadHomeFeed(BINDING, NOW).recommendationSections.values.flatten().single()
        val impression = repository.recordPresentation(BINDING, LocalId(PACK), item, NOW)
        val inactive = runCatching {
            repository.activatePresentedPlayback(BINDING, LocalId(PACK), item, impression.impressionEventId, NOW + 1, { false })
        }
        assertEquals("RECOMMENDATION_PROFILE_NOT_ACTIVE", inactive.exceptionOrNull()?.message)
        var checks = 0
        val changed = runCatching {
            repository.activatePresentedPlayback(BINDING, LocalId(PACK), item, impression.impressionEventId, NOW + 1, { ++checks == 1 })
        }
        assertEquals("RECOMMENDATION_PROFILE_NOT_ACTIVE", changed.exceptionOrNull()?.message)
        val track = requireNotNull(database.libraryDao().trackRef(TRACK))
        database.libraryDao().upsertTrackRef(track.copy(deletedAtMs = NOW))
        val removed = runCatching {
            repository.activatePresentedPlayback(BINDING, LocalId(PACK), item, impression.impressionEventId, NOW + 1, { true })
        }
        assertEquals("RECOMMENDATION_ITEM_NO_LONGER_ELIGIBLE", removed.exceptionOrNull()?.message)
        database.libraryDao().upsertTrackRef(track)
        assertEquals(null, database.queueDao().activeSnapshotOnce())
        val playback = app.autplay.application.playback.PlaybackPersistenceRepository(database)
        playback.activateQueue(LocalId(EVENT_TWO), listOf(app.autplay.application.playback.NewPlaybackQueueEntry(
            LocalId(EVENT_ONE), LocalId(TRACK), "ORGANIC", "LOCAL_THEN_VAULT",
        )), "WAVE", null, PROFILE, "GENERAL", NOW)
        val previous = database.queueDao().activeSnapshotOnce()
        val wave = runCatching {
            repository.activatePresentedPlayback(BINDING, LocalId(PACK), item, impression.impressionEventId, NOW + 1, { true })
        }
        assertEquals("ORDINARY_QUEUE_AUTHORITY_CHANGED", wave.exceptionOrNull()?.message)
        assertEquals(previous, database.queueDao().activeSnapshotOnce())
        assertEquals(1, database.journalDao().eventCount())
    }

    @Test fun metadataOnlyLibraryEntryIsExcludedFromRankingAndFallback() = runBlocking {
        val library = database.libraryDao()
        val track = requireNotNull(library.trackRef(TRACK))
        library.upsertTrackRef(track.copy(serverUserTrackRefId = LocalId.random().value))
        val entry = requireNotNull(library.entry(LIBRARY_ENTRY))
        val guard = app.autplay.application.playback.OrdinaryQueueReplacementGuard(null, null, PROFILE)
        val queue = PersonalWaveQueue(database)
        for (status in listOf("PENDING", "LOCAL")) {
            library.upsertEntry(entry.copy(availabilityStatus = status))
            assertEquals(null, queue.start(BINDING, guard, true, { true }) { _, _ -> servedTrack() })
        }
        library.upsertEntry(entry.copy(availabilityStatus = "VAULT"))
        val snapshot = requireNotNull(queue.start(BINDING, guard, true, { true }) { _, _ -> servedTrack() })
        assertEquals(TRACK, database.queueDao().entries(snapshot.value, 1).single().localUserTrackRefId)
    }

    // Two tracks reach the 30-minute threshold, including downloads without local audio rows.
    private suspend fun setWheelDuration(track: String, durationMs: Long? = 900_000L) {
        val library = database.libraryDao()
        val ref = requireNotNull(library.trackRef(track))
        library.upsertTrackRef(ref.copy(rawDurationMs = durationMs))
        val catalog = database.catalogProjectionDao()
        val recording = requireNotNull(catalog.recording(requireNotNull(ref.localRecordingId)))
        catalog.upsertRecordings(listOf(recording.copy(durationMs = durationMs)))
    }

    private suspend fun seedWheelAudio(track: String) {
        setWheelDuration(track)
        seedWaveAudio(track, 900_000L)
    }

    private suspend fun seedWaveAudio(track: String, durationMs: Long = 180_000L) {
        database.localAudioDao().upsertState(LocalAudioStateEntity(
            LocalId.random().value, track, null, null, "content://media/audio/$track", true, null,
            null, null, null, null, null, null, null, null, durationMs, "AVAILABLE", "USER_IMPORT",
            null, null, null, NOW, NOW,
        ))
    }

    private suspend fun seedLocalTrack(
        db: AutPlayDatabase,
        profile: String,
        track: String,
        localRecording: String,
        serverRecording: String,
        title: String = "Local recommendation",
        entryId: String? = LIBRARY_ENTRY,
    ) {
        db.catalogProjectionDao().upsertRecordings(
            listOf(
                RecordingProjectionEntity(
                    localRecordingId = localRecording,
                    serverRecordingId = serverRecording,
                    redirectServerRecordingId = null,
                    title = title,
                    normalizedTitle = title.lowercase(),
                    displayArtist = "AutPlay Artist",
                    normalizedArtist = "autplay artist",
                    artistCreditJson = "{}",
                    durationMs = 180_000,
                    recordingKind = "SONG",
                    versionText = null,
                    explicitState = 0,
                    artworkRef = null,
                    catalogVersion = 7,
                    projectionUpdatedAtMs = NOW,
                ),
            ),
        )
        db.libraryDao().upsertTrackRef(
            UserTrackRefEntity(
                localUserTrackRefId = track,
                serverUserTrackRefId = null,
                localRecordingId = localRecording,
                serverRecordingId = serverRecording,
                resolutionStatus = "RESOLVED",
                rawTitle = title,
                rawArtist = "AutPlay Artist",
                rawAlbum = null,
                rawDurationMs = 180_000,
                resolutionConfidence = 1.0,
                syncState = "SYNCED",
                serverRowVersion = 1,
                lastLocalSequence = 0,
                createdAtMs = NOW,
                updatedAtMs = NOW,
                deletedAtMs = null,
                serverProfileId = profile,
            ),
        )
        if (entryId == null) return
        db.libraryDao().upsertEntry(
            LibraryEntryEntity(
                localLibraryEntryId = entryId,
                serverLibraryEntryId = null,
                localUserTrackRefId = track,
                addedAtMs = NOW,
                source = "IMPORT",
                availabilityStatus = "LOCAL",
                syncState = "SYNCED",
                serverRowVersion = 1,
                lastLocalSequence = 0,
                removedAtMs = null,
                updatedAtMs = NOW,
                serverProfileId = profile,
            ),
        )
    }

    private fun pack(
        user: String = USER,
        device: String = DEVICE,
        packId: String = PACK,
        requestId: String = REQUEST,
        expiresAtMs: Long = EXPIRES,
        recordings: List<String> = listOf(RECORDING),
    ): RecommendationPackEntity {
        val items = recordings.mapIndexed { index, recording ->
            """{"offline_pack_id":"$packId","recording_id":"$recording","source_rank":${index + 1},"pack_position":${index + 1},"section":"for_you","score":1.0,"reason_code":"AFFINITY","reason_codes":["AFFINITY"],"contributions":[{"source_key":"library_affinity","source_version":"1","source_rank":1,"raw_score":1.0,"provenance":{"kind":"explicit"}}]}"""
        }.joinToString(",")
        val raw = """{"payload_version":1,"offline_pack_id":"$packId","recommendation_request_id":"$requestId","user_id":"$user","device_id":"$device","pipeline":{"key":"cpu_baseline","version":"cpu-v1","manifest_sha256":"${"a".repeat(64)}"},"input_snapshot_sha256":"${"b".repeat(64)}","catalog_snapshot":7,"availability_snapshot":"availability-7","created_at_ms":$CREATED,"expires_at_ms":$expiresAtMs,"request":{"schema_version":1,"canonicalization_version":1,"surface":"home","context":"GENERAL","limit":${recordings.size},"exploration":0.1,"seed":42,"shadow":false},"items":[$items]}"""
        val bytes = JsonCanonicalizer(raw).encodedString.toByteArray(StandardCharsets.UTF_8)
        return RecommendationPackEntity(
            offlinePackId = packId,
            serverProfileId = PROFILE,
            ownerUserId = user,
            catalogSnapshot = 7,
            modelBundleVersion = "cpu-v1",
            payloadVersion = 1,
            payloadEncoding = "RAW_JSON",
            payload = bytes,
            payloadSha256 = MessageDigest.getInstance("SHA-256").digest(bytes),
            createdAtMs = CREATED,
            expiresAtMs = expiresAtMs,
        )
    }

    private companion object {
        const val PROFILE = "11111111-1111-4111-8111-111111111111"
        const val USER = "22222222-2222-4222-8222-222222222222"
        const val DEVICE = "33333333-3333-4333-8333-333333333333"
        const val PACK = "44444444-4444-4444-8444-444444444444"
        const val REQUEST = "55555555-5555-4555-8555-555555555555"
        const val RECORDING = "66666666-6666-4666-8666-666666666666"
        const val LOCAL_RECORDING = "77777777-7777-4777-8777-777777777777"
        const val TRACK = "88888888-8888-4888-8888-888888888888"
        const val LIBRARY_ENTRY = "99999999-9999-4999-8999-999999999999"
        const val EVENT_ONE = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        const val EVENT_TWO = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
        const val PREFERENCE_EVENT = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
        const val PRESENTATION_TWO = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
        const val RELEASE = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"
        const val OTHER_PROFILE = "d1111111-1111-4111-8111-111111111111"
        const val OTHER_USER = "d2222222-2222-4222-8222-222222222222"
        const val OTHER_DEVICE = "d3333333-3333-4333-8333-333333333333"
        const val OTHER_PACK = "d4444444-4444-4444-8444-444444444444"
        const val OTHER_REQUEST = "d5555555-5555-4555-8555-555555555555"
        const val CREATED = 1_000L
        const val NOW = 2_000L
        const val EXPIRES = 100_000L
        val BINDING = ClientEventBinding(UserId(USER), DeviceId(DEVICE), ServerProfileId(PROFILE))
    }
}
