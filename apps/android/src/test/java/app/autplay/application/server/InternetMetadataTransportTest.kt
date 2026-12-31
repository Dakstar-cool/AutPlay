package app.autplay.application.server

import app.autplay.decodeArtistOverview
import app.autplay.application.recommendation.recommendedReleaseArtists
import app.autplay.data.local.dao.ArtistListeningTotal
import app.autplay.data.local.dao.RecentRelevantReleaseRow
import app.autplay.data.local.CollectionPreferenceEvent
import app.autplay.data.local.entity.CatalogPage
import app.autplay.LikedReleaseWindow
import app.autplay.likedReleaseArtists
import app.autplay.loadHomeCatalogueReleases
import app.autplay.loadLikedArtistReleases
import app.autplay.application.library.CoreReleaseSummary
import app.autplay.application.library.editionTargetId
import app.autplay.application.library.homeReleaseWindowOf
import app.autplay.homeCatalogueReleaseCards
import app.autplay.mergeHomeWeeklyReleases
import app.autplay.artistOverviewCacheKey
import app.autplay.ui.HomeReleaseStatus
import app.autplay.ui.core.DetailKind
import app.autplay.ui.core.buildHomeScreenUiState
import app.autplay.ui.detailTarget
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import app.autplay.application.search.LibrarySearchKind
import app.autplay.data.security.CredentialStore
import app.autplay.data.security.SessionCredentialEnvelope
import app.autplay.data.security.SessionCredentialEnvelopeCodec
import app.autplay.data.security.SessionRequiredException
import app.autplay.domain.ServerProfileId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Loopback-only HTTP proofs. No provider, production server, Room or Android UI is used. */
class InternetMetadataTransportTest {
    @Test
    fun searchPreparationIsAnonymousBoundedAndConfinedToTheActiveHttpsOrigin() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(302).message("Found").header("Location", "https://other.invalid/")
                .body(Buffer().asResponseBody()).build()
        }.build()
        var active = true
        var checked = 0
        fun repository(url: String) = ServerFeatureRepository(url, "https://streams.invalid", PROFILE,
            Store(ACCESS.toByteArray()), client, beforeRequest = { checked++; check(active) })
        val repo = repository("https://server.invalid:9443")
        repo.prepareSearchConnection()
        val probe = requests.single()
        assertEquals("HEAD", probe.method)
        assertEquals("https://server.invalid:9443/.well-known/assetlinks.json", probe.url.toString())
        assertEquals(0, probe.headers.size)
        assertNull(probe.body)
        active = false
        assertTrue(runCatching { repo.prepareSearchConnection() }.exceptionOrNull() is IllegalStateException)
        for (url in listOf("http://server.invalid", "https://server.invalid/other",
            "https://user@server.invalid", "https://server.invalid/?q=private")) {
            repository(url).prepareSearchConnection()
        }
        assertEquals(2, checked)
        assertEquals(1, requests.size)
    }

    @Test
    fun discoverySearchUsesExplicitKindsPagingAndPrivateHeaders() = runBlocking {
        withRepository { server, repository ->
            server.enqueue(success(page(ARTIST_PAGE, limit = 10, offset = 7)))
            server.enqueue(success(page(ALBUM_PAGE, limit = 15, offset = 12)))
            val query = "Massive Attack / Live (2024)"
            val artists = repository.discoverMusic("  $query  ", InternetMetadataDiscoveryKind.ARTIST, 10, 7)
            val artistRequest = take(server)
            assertGet(artistRequest, "/api/v1/music/discovery/search")
            assertQuery(artistRequest, mapOf("q" to query, "kind" to "artist", "limit" to "10", "offset" to "7"))
            assertEquals(7, artists.offset)
            assertEquals(10, artists.limit)
            assertEquals(ARTIST, artists.items.single().browseTarget?.entityId)

            val albums = repository.discoverMusic(query, InternetMetadataDiscoveryKind.ALBUM, 15, 12)
            val albumRequest = take(server)
            assertGet(albumRequest, "/api/v1/music/discovery/search")
            assertQuery(albumRequest, mapOf("q" to query, "kind" to "album", "limit" to "15", "offset" to "12"))
            assertEquals(RELEASE, albums.items.single().browseTarget?.entityId)
            assertFalse(albums.directAcquisitionAllowed)
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun busyArtistSearchRetriesTheSameReadAndReturnsItsResult() = runBlocking {
        withRepository { server, repository ->
            server.enqueue(errorResponse(503, "music_discovery_busy", true))
            server.enqueue(success(page(ARTIST_PAGE, limit = 25, offset = 0)))
            val result = repository.discoverMusic("Apashe", InternetMetadataDiscoveryKind.ARTIST)
            assertEquals(ARTIST, result.items.single().browseTarget?.entityId)
            assertEquals(take(server).path, take(server).path)
        }
    }

    @Test
    fun temporaryArtistReleaseFailureRetriesTheSamePageOnlyOnce() = runBlocking {
        withRepository { server, repository ->
            fun unavailable() = errorResponse(503, "music_discovery_unavailable", true)
            server.enqueue(unavailable().setHeader("Retry-After", "1"))
            server.enqueue(success(page(ALBUM_PAGE, limit = 25, offset = 25)))
            val page = repository.discoveryArtistReleases(ARTIST, offset = 25)
            assertEquals(RELEASE, page.items.single().releaseId)
            val first = take(server)
            assertGet(first, "/api/v1/music/discovery/artists/$ARTIST/releases")
            assertQuery(first, mapOf("limit" to "25", "offset" to "25"))
            assertEquals(first.path, take(server).path)

            // The first retry is automatic in OkHttp. A new hint must not trigger a third request.
            server.enqueue(unavailable().setHeader("Retry-After", "0"))
            server.enqueue(unavailable())
            server.enqueue(success(ALBUM_PAGE))
            val failure = runCatching { repository.discoveryArtistReleases(ARTIST) }.exceptionOrNull()
            assertTrue(failure is ServerFeatureHttpException && failure.retriedByClient)
            assertEquals(4, server.requestCount)
        }
    }

    @Test
    fun artistPageDoesNotRetryPermanentErrorsOrIgnoreLongCooldowns() = runBlocking {
        withRepository { server, repository ->
            server.enqueue(errorResponse(503, "music_discovery_unavailable", false))
            server.enqueue(errorResponse(503, "music_discovery_busy", true).setHeader("Retry-After", "60"))
            server.enqueue(success(RECORDINGS_PAGE))
            for (code in listOf("music_discovery_unavailable", "music_discovery_busy")) {
                val failure = runCatching { repository.discoveryArtistTracks(ARTIST) }.exceptionOrNull()
                assertEquals(code, (failure as? ServerFeatureHttpException)?.errorCode)
            }
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun returningToAnArtistRequestsOnlyTheReleaseUpdateForItsSavedBaseline() = runBlocking {
        withRepository { server, repository ->
            val full = buildJsonObject {
                put("contract_version", "artist-overview-v1")
                put("artist_mbid", ARTIST)
                put("baseline_id", OPERATION)
                put("tracks", Json.parseToJsonElement(RECORDINGS_PAGE))
                put("releases", Json.parseToJsonElement(ALBUM_PAGE))
                put("latest", Json.parseToJsonElement(ALBUM_PAGE))
                put("latest_complete", true)
                put("refreshing", false)
            }
            server.enqueue(success(full.toString()))
            val saved = decodeArtistOverview(ARTIST, repository.artistOverview(ARTIST, null))
            assertGet(take(server), "/api/v1/music/discovery/artists/$ARTIST/overview")

            val changes = JsonObject((full - "tracks" - "releases") + ("latest" to
                Json.parseToJsonElement(ALBUM_PAGE.replace(RELEASE, OTHER_RELEASE))))
            server.enqueue(success(changes.toString()))
            val patch = repository.artistOverview(ARTIST, saved.baselineId)
            assertQuery(take(server), mapOf("baseline" to OPERATION))
            val merged = decodeArtistOverview(ARTIST, patch, saved)
            assertTrue(merged.tracks === saved.tracks && merged.releases === saved.releases)
            assertEquals(OTHER_RELEASE, merged.latest.items.single().releaseId)
            assertTrue(runCatching { decodeArtistOverview(ARTIST, patch, saved.copy(baselineId = OTHER_OPERATION)) }.isFailure)
        }
    }

    @Test
    fun followedReleaseUsesTheEleventhArtistIdWithoutHistoryAndKeepsLocalNavigation() = runBlocking {
        withRepository { server, repository ->
            val ranked = recommendedReleaseArtists((1..11).map { ArtistListeningTotal("Artist $it", 3_600_000L) })
            assertEquals(11, ranked.size)
            assertTrue("artist 11" in ranked)
            val today = LocalDate.parse("2026-12-09")
            fun overview(id: String, date: String) = buildJsonObject {
                put("contract_version", "artist-overview-v1")
                put("artist_mbid", id)
                put("baseline_id", OPERATION)
                put("tracks", Json.parseToJsonElement(RECORDINGS_PAGE))
                put("releases", Json.parseToJsonElement(ALBUM_PAGE))
                put("latest", Json.parseToJsonElement(ALBUM_PAGE.replace("2001", date)
                    .replace("Example Artist", "Artist 11")))
                put("latest_complete", true)
                put("refreshing", false)
            }
            server.enqueue(success("""{"artists":["$ARTIST"],"next":null}"""))
            val follow = repository.subscribedArtists().single()
            assertGet(take(server), "/api/v1/music/discovery/artist-subscriptions")
            server.enqueue(success(overview(follow, "2026-12-03").toString()))
            val saved = repository.artistOverview(follow, null)
            assertGet(take(server), "/api/v1/music/discovery/artists/$ARTIST/overview")
            assertEquals(RELEASE, homeCatalogueReleaseCards(saved, ranked, today).single().mbid)
            val noHistory = recommendedReleaseArtists(emptyList())
            assertTrue(noHistory.isEmpty())
            val card = homeCatalogueReleaseCards(saved, noHistory, today, follow).single()
            assertTrue(card.fromSubscription && card.catalogueOnly)
            assertEquals(card, homeCatalogueReleaseCards(saved, ranked, today, follow).single())
            assertTrue(runCatching { homeCatalogueReleaseCards(saved, ranked, today, OTHER_OPERATION) }.isFailure)
            assertEquals("2026-12", homeCatalogueReleaseCards(overview(follow, "2026-12"), emptySet(), today, follow)
                .single().releaseDateText)
            for (day in listOf("2026-12-02", "2026-12-10", "2026-11", "2026")) {
                assertTrue(homeCatalogueReleaseCards(overview(follow, day), emptySet(), today, follow).isEmpty())
            }
            val shared = homeCatalogueReleaseCards(overview(OTHER_OPERATION, "2026-12-03"), noHistory, today, OTHER_OPERATION)
            val local = card.copy(stableId = OTHER_RELEASE, ownedTrackCount = 1, catalogueOnly = false, fromSubscription = false)
            val ordinary = card.copy(fromSubscription = false)
            assertEquals(card, mergeHomeWeeklyReleases(emptyList(), listOf(ordinary), shared + card).single())
            assertEquals(local.copy(fromSubscription = true),
                mergeHomeWeeklyReleases(emptyList(), listOf(ordinary), shared + card, listOf(local)).single())
            server.enqueue(success("""{"artists":[],"next":null}"""))
            assertTrue(repository.subscribedArtists().isEmpty())
            assertEquals(local, mergeHomeWeeklyReleases(listOf(local), emptyList()).single())
        }
    }

    @Test
    fun artistLikeBypassesActivityButNeverActsAsASubscription() = runBlocking {
        withRepository { server, repository ->
            val favorite = CollectionPreferenceEvent(owner = "owner", kind = "artist", target = "mb:$ARTIST", liked = true)
            val favorites = listOf(favorite, favorite, favorite.copy(owner = "other", target = "mb:$OTHER_OPERATION"),
                favorite.copy(kind = "album", target = "mb:$RELEASE"), favorite.copy(target = "mb:bad"))
            val artists = likedReleaseArtists("owner", favorites)
            assertEquals(ARTIST, artists.single().mbid)
            assertTrue(likedReleaseArtists("owner", listOf(favorite.copy(liked = false))).isEmpty())
            val today = LocalDate.parse("2026-12-24")
            fun overview(day: String, id: String = ARTIST, refreshing: Boolean = false) = buildJsonObject {
                put("contract_version", "artist-overview-v1")
                put("artist_mbid", id)
                put("baseline_id", OPERATION)
                put("tracks", Json.parseToJsonElement(RECORDINGS_PAGE))
                put("releases", Json.parseToJsonElement(ALBUM_PAGE))
                put("latest", Json.parseToJsonElement(ALBUM_PAGE.replace("2001", day)))
                put("latest_complete", !refreshing)
                put("refreshing", refreshing)
            }
            for (age in listOf(0L, 6L, 7L, 13L, 14L)) {
                val doc = overview(today.minusDays(age).toString())
                val liked = homeCatalogueReleaseCards(doc, emptySet(), today, likedArtist = ARTIST).single()
                assertFalse(liked.fromSubscription)
                assertTrue(liked.catalogueOnly)
                val subscribed = homeCatalogueReleaseCards(doc, emptySet(), today, followedArtist = ARTIST)
                assertEquals(age <= 6, subscribed.isNotEmpty())
                val local = liked.copy(stableId = OTHER_RELEASE, catalogueOnly = false, ownedTrackCount = 1)
                val merged = mergeHomeWeeklyReleases(emptyList(), emptyList(), subscribed, listOf(local), listOf(liked, liked))
                assertEquals(local.copy(fromSubscription = age <= 6), merged.single())
            }
            assertEquals("2026-12", homeCatalogueReleaseCards(overview("2026-12"), emptySet(), today, likedArtist = ARTIST)
                .single().releaseDateText)
            for (day in listOf("2026-12-09", "2026-12-25", "2026-11", "2026")) {
                assertTrue(homeCatalogueReleaseCards(overview(day), emptySet(), today, likedArtist = ARTIST).isEmpty())
            }
            assertTrue(runCatching {
                homeCatalogueReleaseCards(overview("2026-12-24", OTHER_OPERATION), emptySet(), today, likedArtist = ARTIST)
            }.isFailure)

            val cache = mutableMapOf<String, CatalogPage>()
            var cards = emptyList<CoreReleaseSummary>()
            suspend fun load(day: LocalDate, online: Boolean = true) = loadLikedArtistReleases(
                artists, "owner", "profile", read = { cache[it] }, save = { cache[it.pageKey] = it },
                discard = { cache.remove(it.pageKey, it) },
                server = { if (online) repository else null },
                window = LikedReleaseWindow({ day.atStartOfDay().toInstant(ZoneOffset.UTC) }) { cards = it },
            )
            server.enqueue(success(overview("2026-10-01", refreshing = true).toString()))
            assertTrue(load(today))
            assertTrue(cards.isEmpty())
            assertGet(take(server), "/api/v1/music/discovery/artists/$ARTIST/overview")
            val key = artists.single().cacheKey("owner")
            assertNotEquals(key, artists.single().cacheKey("other"))
            cache[key] = cache.getValue(key).copy(observedAtMs = 0)
            server.enqueue(success(overview("2026-12-10").toString()))
            assertFalse(load(today))
            assertGet(take(server), "/api/v1/music/discovery/artists/$ARTIST/overview")
            assertEquals(RELEASE, cards.single().stableId)
            load(today, online = false)
            assertEquals(RELEASE, cards.single().stableId)
            load(today.plusDays(1), online = false)
            assertTrue(cards.isEmpty())
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun lateLikedOverviewUsesPublicationDayAndExpiresEarlierCards() = runBlocking {
        for (day in listOf("2026-12-06", "2026-12-21")) withRepository { server, repository ->
            val pages = cachedLikes("mb:$ARTIST", "mb:$OTHER_OPERATION")
            val second = pages.artists.last().cacheKey("owner")
            pages.cache.remove(second)
            var now = Instant.parse("2026-12-20T23:59:59Z")
            val snapshots = mutableListOf<List<String>>()
            val window = LikedReleaseWindow({ now }) { rows -> snapshots += rows.map { it.stableId } }
            val fresh = homeOverview(false, OTHER_RELEASE, OTHER_OPERATION).replace("2026-12-06", day)
            server.enqueue(success(fresh))
            val pending = loadLikedArtistReleases(
                pages.artists, "owner", "profile", read = { pages.cache[it] },
                save = { pages.cache[it.pageKey] = it }, discard = { error("No alias") },
                server = { now = now.plusSeconds(1); repository }, window = window,
            )
            assertFalse(pending)
            val expected = if (day == "2026-12-06") emptyList() else listOf(OTHER_RELEASE)
            assertEquals(listOf(listOf(RELEASE), expected), snapshots)
            assertEquals(1, server.requestCount)
            assertGet(take(server), "/api/v1/music/discovery/artists/$OTHER_OPERATION/overview")
            assertEquals(fresh, pages.cache.getValue(second).document)
        }
    }

    @Test
    fun openLikedWindowRollsOverAtUtcMidnightWithoutReloadingOrSurvivingCancellation() = runBlocking {
        val pages = cachedLikes("mb:$ARTIST", "mb:$OTHER_OPERATION")
        val key = pages.artists.last().cacheKey("owner")
        pages.cache[key] = pages.cache.getValue(key).copy(document =
            homeOverview(false, OTHER_RELEASE, OTHER_OPERATION).replace("2026-12-06", "2026-12-07"))
        var now = Instant.parse("2026-12-20T23:59:59.875Z")
        val snapshots = mutableListOf<List<String>>()
        val window = LikedReleaseWindow({ now }) { rows -> snapshots += rows.map { it.stableId } }
        var reads = 0
        val pending = loadLikedArtistReleases(
            pages.artists, "owner", "profile", read = { reads++; pages.cache[it] },
            save = { error("Fresh cache") }, discard = { error("No alias") },
            server = { error("No network") }, window = window,
        )
        assertFalse(pending)
        val nextWait = CompletableDeferred<Long>()
        val ticker = async {
            window.watchUtcDay { ms ->
                if (now == Instant.parse("2026-12-20T23:59:59.875Z")) {
                    assertEquals(125L, ms)
                    now = now.plusMillis(ms)
                } else {
                    nextWait.complete(ms)
                    kotlinx.coroutines.awaitCancellation()
                }
            }
        }
        assertEquals(86_400_000L, withTimeout(5_000) { nextWait.await() })
        ticker.cancelAndJoin()
        assertTrue(ticker.isCancelled)
        assertEquals(listOf(listOf(RELEASE, OTHER_RELEASE), listOf(OTHER_RELEASE)), snapshots)
        assertEquals(2, reads)
    }

    private fun homeOverview(
        pending: Boolean, release: String? = RELEASE, artist: String = ARTIST,
    ): String {
        val album = Json.parseToJsonElement(ALBUM_PAGE.replace("2001", "2026-12-06")
            .replace(RELEASE, release ?: RELEASE)).jsonObject
        val latest = if (release != null) album else JsonObject(album + mapOf(
            "items" to JsonArray(emptyList()), "total_count" to JsonPrimitive(0),
        ))
        return buildJsonObject {
            put("contract_version", "artist-overview-v1")
            put("artist_mbid", artist)
            put("baseline_id", OPERATION)
            put("tracks", Json.parseToJsonElement(RECORDINGS_PAGE))
            put("releases", Json.parseToJsonElement(ALBUM_PAGE))
            put("latest", latest)
            put("latest_complete", !pending)
            put("refreshing", pending)
        }.toString()
    }

    private class HomePages {
        val backoff = app.autplay.HomeReleaseBackoff()
        var clock = 5_000_000L
        val cache = mutableMapOf<String, CatalogPage>()
        val waits = mutableListOf<Long>()
        var cards = emptyList<CoreReleaseSummary>()
        var lastRelease: CoreReleaseSummary? = null
        var external = app.autplay.ExternalReleaseFeed()
        var today = LocalDate.parse("2026-12-09")
        val statuses = mutableListOf<HomeReleaseStatus>()

        suspend fun load(
            repository: ServerFeatureRepository, followed: Boolean = true,
            artists: List<String> = listOf(if (followed) ARTIST else "example artist"),
            explicit: Set<String>? = null,
            waiting: () -> Unit = {},
        ) {
            loadHomeCatalogueReleases(
                artists, followed, "owner", "profile", { today },
                explicitSubscriptions = explicit,
                backoff = backoff,
                read = { cache[it] }, save = { cache[it.pageKey] = it }, server = { repository },
                discard = { cache.remove(it.pageKey, it) },
                publish = { cards = it },
                publishLast = { lastRelease = it },
                publishExternal = { external = it },
                report = { statuses.add(it) },
                waitForRefresh = { ms ->
                    check(waits.size < 3)
                    waits += ms
                    waiting()
                    clock += ms
                },
                now = { clock },
            )
        }
    }

    @Test
    fun personalArtistsUseConfirmedIdentitiesAndKeepTheSubscriptionSeparate() = runBlocking {
        withRepository { server, repository ->
            server.enqueue(success("""{"artists":[{"artist_mbid":"$ARTIST","subscribed":false}],"next":null}"""))
            server.enqueue(success(homeOverview(pending = false, release = RELEASE)))
            val audience = repository.releaseAudience()
            assertEquals(mapOf(ARTIST to false), audience)
            val pages = HomePages()
            pages.load(repository, artists = audience.keys.toList(), explicit = audience.filterValues { it }.keys)
            assertFalse(pages.cards.single().fromSubscription)
            assertTrue(take(server).path!!.endsWith("/music/discovery/artist-release-audience"))
            assertTrue(take(server).path!!.endsWith("/music/discovery/artists/$ARTIST/overview"))
            pages.load(repository, explicit = setOf(ARTIST))
            assertTrue(pages.cards.single().fromSubscription)
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun serverD01FixtureReachesTheCorrectAlbumWithoutHistoryOrDuplicateCards() = runBlocking {
        withRepository { server, repository ->
            val response = requireNotNull(javaClass.getResourceAsStream("/artist-release.json"))
                .bufferedReader().use { it.readText() }
            val pages = HomePages().apply { today = LocalDate.parse("2026-12-06") }
            server.enqueue(success("""{"artists":["$ARTIST"],"next":null}"""))
            server.enqueue(success(homeOverview(pending = true, release = null)))
            server.enqueue(success(response))
            val artists = repository.subscribedArtists()
            pages.load(repository, artists = artists) {
                assertTrue(pages.cards.isEmpty())
                assertEquals(HomeReleaseStatus.Updating, pages.statuses.last())
            }
            assertEquals(HomeReleaseStatus.Ready, pages.statuses.last())
            val card = pages.cards.single()
            assertEquals("Amber Ridge", card.artistName)
            assertEquals("2026-11-30", card.releaseDateText)
            assertTrue(card.fromSubscription)
            fun target(owned: Map<String, String>) = buildHomeScreenUiState(
                localMode = false, recommendationLoading = false, offlineFallback = false,
                releases = mergeHomeWeeklyReleases(emptyList(), pages.cards, pages.cards, ownedIds = owned),
                recommendations = emptyList(), continueListening = null, recentlyPlayed = emptyList(),
                recentlyAdded = emptyList(), libraryTracks = emptyList(), problems = emptyList(),
                recommendationError = false, untitledTrack = "Unknown",
            ).releases.single().detailTarget()
            assertEquals(DetailKind.CatalogRelease, target(emptyMap()).kind)
            assertEquals(RELEASE, target(emptyMap()).stableId)
            val localId = editionTargetId(OTHER_RELEASE)
            val local = target(mapOf(RELEASE to localId))
            assertEquals(DetailKind.Release, local.kind)
            assertEquals(localId, local.stableId)
            pages.today = pages.today.plusDays(1)
            pages.load(repository)
            assertTrue(pages.cards.isEmpty())
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun busyCatalogueDefersTheWholeAudienceAndResumesWithoutLosingCards() = runBlocking {
        withRepository { server, repository ->
            val pages = HomePages()
            server.enqueue(success(homeOverview(false)))
            server.enqueue(errorResponse(503, "music_discovery_busy", true).setHeader("Retry-After", "2"))
            server.enqueue(success(homeOverview(false, OTHER_RELEASE, OTHER_OPERATION)))
            server.enqueue(success(homeOverview(false, null, OPERATION)))
            pages.load(repository, artists = listOf(ARTIST, OTHER_OPERATION, OPERATION)) {
                assertEquals(2, server.requestCount)
                assertEquals(RELEASE, pages.cards.single().mbid)
            }
            assertEquals(listOf(30_000L), pages.waits)
            assertEquals(HomeReleaseStatus.Ready, pages.statuses.last())
            assertEquals(3, pages.cache.size)
            for (id in listOf(ARTIST, OTHER_OPERATION, OTHER_OPERATION, OPERATION)) {
                assertGet(take(server), "/api/v1/music/discovery/artists/$id/overview")
            }
        }
    }

    @Test
    fun catalogueOutageHasOneRetryBudgetForHundredsOfArtists() = runBlocking {
        val artists = (1..250).map { java.util.UUID(0, it.toLong()).toString() }
        for (retryAfter in listOf("2", "60")) withRepository { server, repository ->
            val pages = HomePages()
            val attempts = if (retryAfter == "2") 3 else 1
            repeat(attempts) {
                server.enqueue(errorResponse(503, "music_discovery_unavailable", true).setHeader("Retry-After", retryAfter))
            }
            server.enqueue(errorResponse(429, "rate_limited", true))
            pages.load(repository, artists = artists) {
                assertEquals(pages.waits.size, server.requestCount)
            }
            assertEquals(attempts, server.requestCount)
            assertEquals(List(attempts - 1) { 30_000L }, pages.waits)
            assertEquals(HomeReleaseStatus.Unavailable, pages.statuses.last())
            assertTrue(pages.cache.isEmpty())
        }
    }

    @Test
    fun reopeningHomeHonoursTheRemainingCatalogueCooldown() = runBlocking {
        withRepository { server, repository ->
            val pages = HomePages()
            server.enqueue(errorResponse(503, "music_discovery_busy", true).setHeader("Retry-After", "60"))
            pages.load(repository)
            assertEquals(HomeReleaseStatus.Unavailable, pages.statuses.last())
            pages.clock += 12_000
            server.enqueue(success(homeOverview(false)))
            pages.load(repository) { assertEquals(1, server.requestCount) }
            assertEquals(listOf(48_000L), pages.waits)
            assertEquals(HomeReleaseStatus.Ready, pages.statuses.last())
        }
    }

    @Test
    fun newArtistPageBeatsCachedEmptyFeedAndSurvivesFailedSubscriptionPoll() = runBlocking {
        withRepository { server, repository ->
            val pages = HomePages()
            val home = "owner:home-follow-v1:$ARTIST"
            val artist = artistOverviewCacheKey("owner", ARTIST)
            pages.cache[home] = CatalogPage("profile", home, homeOverview(false, null), pages.clock - 100)
            pages.cache[artist] = CatalogPage("profile", artist, homeOverview(false), pages.clock - 5)
            server.enqueue(errorResponse(503, "music_discovery_unavailable", true))
            server.enqueue(success(homeOverview(false)))
            pages.load(repository) { assertEquals(RELEASE, pages.cards.single().mbid) }
            assertEquals(listOf(30_000L), pages.waits)
            assertEquals(HomeReleaseStatus.Ready, pages.statuses.last())
            assertEquals(RELEASE, pages.cards.single().mbid)
            assertEquals(2, server.requestCount)
            pages.load(repository, artists = emptyList())
            assertTrue(pages.cards.isEmpty())
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun optionalServicePollDoesNotHideOrdinaryReleasesOrReuseAnotherProfile() = runBlocking {
        val base = Json.parseToJsonElement(homeOverview(false)).jsonObject
        val pending = JsonObject(base + ("external_refreshing" to JsonPrimitive(true)))
        val card = buildJsonObject {
            put("source", "apple"); put("artist_mbid", ARTIST); put("artist_id", "1")
            put("release_id", "2"); put("artist", "Example Artist"); put("title", "Second"); put("date", "2026-12")
        }
        val ready = JsonObject(base + ("external_releases" to JsonArray(listOf(JsonNull, card))))
        for (fail in listOf(false, true)) withRepository { server, repository ->
            val pages = HomePages()
            val key = "owner:home-follow-v1:$ARTIST"
            pages.cache[key] = CatalogPage("other-profile", key, ready.toString(), pages.clock)
            server.enqueue(success(pending.toString()))
            server.enqueue(if (fail) errorResponse(503, "music_discovery_unavailable", true) else success(ready.toString()))
            pages.load(repository) {
                assertEquals(RELEASE, pages.cards.single().mbid)
                assertTrue(pages.external.recent.isEmpty())
            }
            assertEquals(2, server.requestCount)
            assertEquals(listOf(30_000L), pages.waits)
            assertEquals(RELEASE, pages.cards.single().mbid)
            assertEquals(HomeReleaseStatus.Ready, pages.statuses.last())
            if (fail) assertTrue(pages.external.recent.isEmpty())
            else {
                assertEquals("2", pages.external.recent.single().releaseId)
                pages.load(repository)
                assertEquals(2, server.requestCount)
                assertEquals("2", pages.external.recent.single().releaseId)
            }
        }
    }

    @Test
    fun emptyFeedSeparatesPartialDatesPendingIndexAndErrors() = runBlocking {
        withRepository { server, repository ->
            for ((day, state) in listOf(
                "2026-12" to HomeReleaseStatus.Ready, "2026" to HomeReleaseStatus.PartialDate,
                "2026-11" to HomeReleaseStatus.Ready, "2027-01" to HomeReleaseStatus.Ready,
                "2001" to HomeReleaseStatus.Ready, "2026-12-10" to HomeReleaseStatus.Ready,
                "2026-12-02" to HomeReleaseStatus.Ready, null to HomeReleaseStatus.PartialDate,
            )) {
                val pages = HomePages()
                val response = homeOverview(false).replace("\"2026-12-06\"", day?.let { "\"$it\"" } ?: "null")
                server.enqueue(success(response))
                pages.load(repository)
                assertEquals(listOfNotNull(day?.takeIf { it == "2026-12" }), pages.cards.map { it.releaseDateText })
                val previous = day?.takeIf { it == "2026-11" || it == "2026-12-02" }
                assertEquals(previous, pages.lastRelease?.releaseDateText)
                assertEquals(state, pages.statuses.last())
                pages.load(repository)
                assertEquals(previous, pages.lastRelease?.releaseDateText)
                assertEquals(state, pages.statuses.last())
            }
            val pending = HomePages()
            repeat(3) { server.enqueue(success(homeOverview(true, null).replace("\"refreshing\":true", "\"refreshing\":false"))) }
            pending.load(repository)
            assertEquals(HomeReleaseStatus.Delayed, pending.statuses.last())
            assertEquals(2, pending.waits.size)
            val blocked = HomePages()
            server.enqueue(errorResponse(429, "music_discovery_unavailable", true))
            blocked.load(repository)
            assertEquals(HomeReleaseStatus.Unavailable, blocked.statuses.last())
            assertTrue(blocked.waits.isEmpty())
        }
    }

    @Test
    fun homeRefreshesEmptyPendingRecommendationsAndSubscriptionsWithoutReopening() = runBlocking {
        for (followed in listOf(false, true)) withRepository { server, repository ->
            val pages = HomePages()
            if (!followed) server.enqueue(success("""{"artist_mbid":"$ARTIST"}"""))
            server.enqueue(success(homeOverview(pending = true, release = null)))
            server.enqueue(success(homeOverview(pending = false)))
            if (!followed) server.enqueue(success("""{"artist_mbid":"$ARTIST"}"""))
            server.enqueue(success(homeOverview(pending = false, release = OTHER_RELEASE)))
            pages.load(repository, followed) {
                assertTrue(pages.cards.isEmpty())
                assertEquals(if (followed) 1 else 2, server.requestCount)
            }
            assertEquals(listOf(30_000L), pages.waits)
            assertEquals(RELEASE, pages.cards.single().mbid)
            assertEquals(followed, pages.cards.single().fromSubscription)
            val count = if (followed) 2 else 3
            assertEquals(count, server.requestCount)
            if (!followed) {
                val identity = take(server)
                assertGet(identity, "/api/v1/music/discovery/artist-identity")
                assertQuery(identity, mapOf("name" to "example artist"))
            }
            repeat(2) { assertGet(take(server), "/api/v1/music/discovery/artists/$ARTIST/overview") }

            pages.clock += 3_599_999L
            pages.load(repository, followed)
            assertEquals(count, server.requestCount)
            assertEquals(RELEASE, pages.cards.single().mbid)
            pages.clock++
            pages.load(repository, followed)
            assertEquals(count + if (followed) 1 else 2, server.requestCount)
            if (!followed) assertGet(take(server), "/api/v1/music/discovery/artist-identity")
            assertGet(take(server), "/api/v1/music/discovery/artists/$ARTIST/overview")
            assertEquals(OTHER_RELEASE, pages.cards.single().mbid)
            assertEquals(listOf(30_000L), pages.waits)
        }
    }

    @Test
    fun homeWaitsOnlyForTheRemainingPendingTtlAndKeepsOtherArtistsReady() = runBlocking {
        withRepository { server, repository ->
            val pages = HomePages()
            val pending = "owner:home-follow-v1:$ARTIST"
            val ready = "owner:home-follow-v1:$OTHER_OPERATION"
            pages.cache[pending] = CatalogPage("profile", pending, homeOverview(true, null), pages.clock - 12_000)
            val previous = CatalogPage("profile", ready, homeOverview(false, OTHER_RELEASE, OTHER_OPERATION), pages.clock)
            pages.cache[ready] = previous
            server.enqueue(success(homeOverview(false)))
            server.enqueue(errorResponse(403, "forbidden", false))
            pages.load(repository, artists = listOf(ARTIST, OTHER_OPERATION)) {
                assertEquals(0, server.requestCount)
                assertEquals(OTHER_RELEASE, pages.cards.single().mbid)
            }
            assertEquals(listOf(18_000L), pages.waits)
            assertEquals(1, server.requestCount)
            assertGet(take(server), "/api/v1/music/discovery/artists/$ARTIST/overview")
            assertEquals(previous, pages.cache[ready])
            assertEquals(listOf(RELEASE, OTHER_RELEASE).sorted(), pages.cards.map { requireNotNull(it.mbid) }.sorted())
        }
    }

    @Test
    fun homeStopsAfterThreePendingOverviews() = runBlocking {
        withRepository { server, repository ->
            val pages = HomePages()
            repeat(3) { server.enqueue(success(homeOverview(true, null))) }
            server.enqueue(success(homeOverview(false)))
            pages.load(repository)
            assertEquals(listOf(30_000L, 30_000L), pages.waits)
            assertEquals(3, server.requestCount)
            assertTrue(pages.cards.isEmpty())
        }
    }

    @Test
    fun cancellingHomeDuringRefreshWaitCannotSendAnotherRequest() = runBlocking {
        withRepository { server, repository ->
            val pages = HomePages()
            server.enqueue(success(homeOverview(true)))
            server.enqueue(success(homeOverview(false, OTHER_RELEASE)))
            val failure = runCatching { pages.load(repository) { throw CancellationException("Left Home") } }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertEquals(listOf(30_000L), pages.waits)
            assertEquals(1, server.requestCount)
            assertEquals(RELEASE, pages.cards.single().mbid)
        }
    }

    @Test
    fun homeStopsOnRateLimitOrAccessDenialWithoutLosingAPendingCard() = runBlocking {
        for (status in listOf(429, 403)) withRepository { server, repository ->
            val pages = HomePages()
            server.enqueue(success(homeOverview(true)))
            server.enqueue(errorResponse(status, "music_discovery_unavailable", status == 429))
            server.enqueue(success(homeOverview(false, OTHER_RELEASE)))
            pages.load(repository)
            assertEquals(2, server.requestCount)
            assertEquals(listOf(30_000L), pages.waits)
            assertEquals(RELEASE, pages.cards.single().mbid)
            assertEquals(homeOverview(true), pages.cache.values.single().document)
        }
    }

    @Test
    fun rejectedHomeSessionStopsBeforeRequestingTheNextArtist() = runBlocking {
        val ids = listOf(ARTIST, OTHER_OPERATION)
        val liked = likedReleaseArtists("owner", ids.map {
            CollectionPreferenceEvent(owner = "owner", kind = "artist", target = "mb:$it", liked = true)
        })
        assertEquals(2, liked.size)
        for (likes in listOf(false, true)) {
            for (status in listOf(403, 429)) withRepository { server, repository ->
                val pages = HomePages()
                val key = if (likes) liked.first().cacheKey("owner") else "owner:home-follow-v1:$ARTIST"
                val previous = CatalogPage("profile", key, homeOverview(true), 0)
                pages.cache[key] = previous
                server.enqueue(errorResponse(status, "music_discovery_unavailable", status == 429))
                server.enqueue(success(homeOverview(false, OTHER_RELEASE, OTHER_OPERATION)))
                if (likes) {
                    val retry = loadLikedArtistReleases(
                        liked, "owner", "profile",
                        read = { pages.cache[it] }, save = { pages.cache[it.pageKey] = it },
                        discard = { pages.cache.remove(it.pageKey, it) },
                        server = { repository },
                        window = LikedReleaseWindow({ Instant.parse("2026-12-09T00:00:00Z") }) { pages.cards = it },
                    )
                    assertFalse(retry)
                } else {
                    pages.load(repository, artists = ids)
                }
                assertEquals(1, server.requestCount)
                assertGet(take(server), "/api/v1/music/discovery/artists/$ARTIST/overview")
                assertEquals(RELEASE, pages.cards.single().mbid)
                assertEquals(mapOf(key to previous), pages.cache)
                assertTrue(pages.waits.isEmpty())
            }
        }
    }

    @Test
    fun legacyArtistLikesRequireResolvedIdentitiesAndSkipAmbiguousNames() = runBlocking {
        withRepository { server, repository ->
            val tag = CollectionPreferenceEvent(owner = "me", kind = "artist", target = "tag:example artist", liked = true)
            val artists = likedReleaseArtists("me", listOf(tag, tag.copy(target = OTHER_OPERATION, label = "Example Artist")))
            server.enqueue(success("""{"artist_mbid":null}"""))
            assertNull(artists.first().resolve(repository))
            assertGet(take(server), "/api/v1/music/discovery/artist-identity")
            server.enqueue(success("""{"source":"ListenBrainz","artist_mbid":"$ARTIST"}"""))
            assertEquals(ARTIST, artists.last().resolve(repository))
            assertGet(take(server), "/api/v1/music/discovery/library-artists/$OTHER_OPERATION/ranking")
        }
    }

    @Test
    fun ambiguousLikedTagStopsShowingTheLastResolvedNamesake() = runBlocking {
        withRepository { server, repository ->
            val pages = cachedLikes("tag:example artist")
            server.enqueue(success("""{"artist_mbid":null}"""))
            pages.reload(repository)
            assertGet(take(server), "/api/v1/music/discovery/artist-identity")
            assertEquals(1, server.requestCount)
            assertTrue(pages.cards.isEmpty())
            assertTrue(pages.cache.isEmpty())
            pages.reload(null)
            assertTrue(pages.cards.isEmpty())
        }
    }

    @Test
    fun changedLibraryIdentityReplacesItsEarlierReleasesAndPersistsTheNewPage() = runBlocking {
        withRepository { server, repository ->
            val pages = cachedLikes(OPERATION)
            server.enqueue(success("""{"source":"ListenBrainz","artist_mbid":"$OTHER_OPERATION"}"""))
            val updated = homeOverview(false, OTHER_RELEASE, OTHER_OPERATION)
            server.enqueue(success(updated))
            pages.reload(repository)
            assertGet(take(server), "/api/v1/music/discovery/library-artists/$OPERATION/ranking")
            assertGet(take(server), "/api/v1/music/discovery/artists/$OTHER_OPERATION/overview")
            assertEquals(listOf(OTHER_RELEASE), pages.cards.map { it.mbid })
            assertEquals(updated, pages.cache.values.single().document)
            pages.reload(null)
            assertEquals(OTHER_RELEASE, pages.cards.single().mbid)
        }
    }

    @Test
    fun changedLikedTagCannotRestoreTheOldArtistWhenTheNewOverviewFails() = runBlocking {
        withRepository { server, repository ->
            val pages = cachedLikes("tag:example artist")
            server.enqueue(success("""{"artist_mbid":"$OTHER_OPERATION"}"""))
            server.enqueue(errorResponse(503, "music_discovery_unavailable", true))
            pages.reload(repository)
            assertEquals(2, server.requestCount)
            assertTrue(pages.cards.isEmpty())
            assertTrue(pages.cache.isEmpty())
            pages.reload(null)
            assertTrue(pages.cards.isEmpty())
        }
    }

    @Test
    fun resolvingOneLikedTagNeverRevokesASeparateExplicitArtistLike() = runBlocking {
        withRepository { server, repository ->
            val pages = cachedLikes("tag:example artist", "mb:$ARTIST")
            val explicitKey = pages.artists.last().cacheKey("owner")
            val saved = pages.cache.getValue(explicitKey)
            server.enqueue(success("""{"artist_mbid":null}"""))
            pages.reload(repository)
            assertEquals(1, server.requestCount)
            assertEquals(RELEASE, pages.cards.single().mbid)
            assertEquals(mapOf(explicitKey to saved), pages.cache)
        }
    }

    @Test
    fun unavailableArtistLookupDoesNotEraseAPreviouslyResolvedLikedTag() = runBlocking {
        withRepository { server, repository ->
            val pages = cachedLikes("tag:example artist")
            val old = pages.cache.toMap()
            server.enqueue(errorResponse(503, "music_discovery_unavailable", true))
            pages.reload(repository)
            assertEquals(1, server.requestCount)
            assertEquals(RELEASE, pages.cards.single().mbid)
            assertEquals(old, pages.cache)
            pages.reload(null)
            assertEquals(RELEASE, pages.cards.single().mbid)
        }
    }

    private fun cachedLikes(vararg targets: String) = CachedLikes(targets.toList())

    private inner class CachedLikes(targets: List<String>) {
        val artists = likedReleaseArtists("owner", targets.map {
            CollectionPreferenceEvent(owner = "owner", kind = "artist", target = it, liked = true, label = "Example Artist")
        })
        val cache = artists.associate { artist ->
            val key = artist.cacheKey("owner")
            val observed = if (artist.mbid == null) 0L else System.currentTimeMillis()
            key to CatalogPage("profile", key, homeOverview(false), observed)
        }.toMutableMap()
        var cards = emptyList<CoreReleaseSummary>()

        suspend fun reload(repository: ServerFeatureRepository?) {
            val pending = loadLikedArtistReleases(
                artists, "owner", "profile",
                read = { cache[it] }, save = { cache[it.pageKey] = it },
                discard = { cache.remove(it.pageKey, it) },
                server = { repository },
                window = LikedReleaseWindow({ Instant.parse("2026-12-09T00:00:00Z") }) { cards = it },
            )
            assertFalse(pending)
        }
    }

    @Test
    fun incompleteArtistResponseCannotInvalidateACachedLike() = runBlocking {
        withRepository { server, repository ->
            val pages = cachedLikes("tag:example artist")
            val prior = pages.cache.toMap()
            server.enqueue(success("{}"))
            pages.reload(repository)
            assertEquals(1, server.requestCount)
            assertEquals(RELEASE, pages.cards.single().mbid)
            assertEquals(prior, pages.cache)
        }
    }

    @Test
    fun expiredRecommendationStopsUsingAnAmbiguousNameButRetainsTheCardOnOutage() = runBlocking {
        for (outage in listOf(false, true)) withRepository { server, repository ->
            val pages = HomePages()
            server.enqueue(success("""{"artist_mbid":"$ARTIST"}"""))
            server.enqueue(success(homeOverview(false)))
            pages.load(repository, followed = false)
            assertEquals(2, server.requestCount)
            assertEquals(RELEASE, pages.cards.single().mbid)
            val before = pages.cache.toMap()
            pages.clock += 3_600_000L
            server.enqueue(if (outage) errorResponse(503, "music_discovery_unavailable", true)
                else success("""{"artist_mbid":null}"""))
            pages.load(repository, followed = false)
            assertEquals(3, server.requestCount)
            assertGet(take(server), "/api/v1/music/discovery/artist-identity")
            assertGet(take(server), "/api/v1/music/discovery/artists/$ARTIST/overview")
            assertGet(take(server), "/api/v1/music/discovery/artist-identity")
            if (outage) {
                assertEquals(RELEASE, pages.cards.single().mbid)
                assertEquals(before, pages.cache)
            } else {
                assertTrue(pages.cards.isEmpty())
                assertEquals("""{"artist_mbid":null}""", pages.cache.values.single().document)
                pages.load(repository, followed = false)
                assertEquals(3, server.requestCount)
            }
        }
    }

    @Test
    fun unresolvedArtistsBeyondTopTenAreCheckedOncePerHourAndCanBecomeResolvable() = runBlocking {
        withRepository { server, repository ->
            val pages = HomePages()
            val artists = (1..11).map { "artist $it" } + "example artist"
            for (name in artists) server.enqueue(success("""{"artist_mbid":null}"""))
            pages.load(repository, followed = false, artists = artists + artists)
            assertEquals(12, server.requestCount)
            assertTrue(pages.cards.isEmpty())
            assertTrue(pages.waits.isEmpty())
            assertEquals(HomeReleaseStatus.Ready, pages.statuses.last())
            pages.clock += 3_599_999
            pages.load(repository, followed = false, artists = artists)
            assertEquals(12, server.requestCount)
            pages.clock++
            server.enqueue(success("""{"artist_mbid":"$ARTIST"}"""))
            server.enqueue(success(homeOverview(false)))
            pages.load(repository, followed = false)
            assertEquals(14, server.requestCount)
            assertEquals(RELEASE, pages.cards.single().mbid)
        }
    }

    @Test
    fun expiredRecommendationRevokesTheOldIdentityBeforeRetryingANewPendingOverview() = runBlocking {
        withRepository { server, repository ->
            val pages = HomePages()
            server.enqueue(success("""{"artist_mbid":"$ARTIST"}"""))
            server.enqueue(success(homeOverview(false)))
            pages.load(repository, followed = false)
            pages.clock += 3_600_000L
            server.enqueue(success("""{"artist_mbid":"$OTHER_OPERATION"}"""))
            server.enqueue(success(homeOverview(true, null, OTHER_OPERATION)))
            server.enqueue(success(homeOverview(false, OTHER_RELEASE, OTHER_OPERATION)))
            pages.load(repository, followed = false) { assertTrue(pages.cards.isEmpty()) }
            assertEquals(5, server.requestCount)
            assertEquals(listOf(30_000L), pages.waits)
            assertEquals(OTHER_RELEASE, pages.cards.single().mbid)
            assertEquals(homeOverview(false, OTHER_RELEASE, OTHER_OPERATION), pages.cache.values.single().document)
            repeat(2) { take(server) }
            assertGet(take(server), "/api/v1/music/discovery/artist-identity")
            repeat(2) { assertGet(take(server), "/api/v1/music/discovery/artists/$OTHER_OPERATION/overview") }
        }
    }

    @Test
    fun homeCatalogueSuppliesANewAlbumWithoutALocalLibraryEntry() = runBlocking {
        withRepository { server, repository ->
            server.enqueue(success("""{"artist_mbid":"$ARTIST"}"""))
            assertEquals(ARTIST, repository.discoveryArtistIdentity("Example Artist"))
            val identityRequest = take(server)
            assertGet(identityRequest, "/api/v1/music/discovery/artist-identity")
            assertQuery(identityRequest, mapOf("name" to "Example Artist"))
            val today = LocalDate.parse("2026-12-09")
            val full = buildJsonObject {
                put("contract_version", "artist-overview-v1")
                put("artist_mbid", ARTIST)
                put("baseline_id", OPERATION)
                put("tracks", Json.parseToJsonElement(RECORDINGS_PAGE))
                put("releases", Json.parseToJsonElement(ALBUM_PAGE))
                put("latest", Json.parseToJsonElement(ALBUM_PAGE.replace("2001", "2026-12-06")))
                put("latest_complete", true)
                put("refreshing", false)
            }
            server.enqueue(success(full.toString()))
            val saved = repository.artistOverview(ARTIST, null)
            assertGet(take(server), "/api/v1/music/discovery/artists/$ARTIST/overview")
            val recent = homeCatalogueReleaseCards(saved, setOf("example artist"), today).single()
            assertEquals(RELEASE, recent.stableId)
            assertTrue(recent.catalogueOnly)
            assertTrue(homeCatalogueReleaseCards(saved, setOf("somebody else"), today).isEmpty())
            assertTrue(homeCatalogueReleaseCards(saved, setOf("example artist"), today.plusWeeks(1)).isEmpty())

            val local = recent.copy(stableId = OTHER_RELEASE, ownedTrackCount = 1, catalogueOnly = false)
            assertEquals(listOf(recent), mergeHomeWeeklyReleases(emptyList(), listOf(recent)))
            assertEquals(listOf(local), mergeHomeWeeklyReleases(listOf(local), listOf(recent)))
        }
    }

    @Test
    fun recommendedReleaseOpensTheOwnedEditionEvenWhenItsLocalDateIsIncomplete() {
        val card = CoreReleaseSummary(
            RELEASE, "New", "Example Artist", "2026-12-06", mbid = RELEASE, catalogueOnly = true,
        )
        val album = CoreReleaseSummary(
            OTHER_RELEASE, "Saved album", "Saved credit", ownedTrackCount = 4,
            artworkTrackId = OPERATION, mbid = card.mbid,
        )
        for (date in listOf(null, "2026", "2026-12", "2025-12-06")) {
            val saved = album.copy(releaseDateText = date)
            val result = mergeHomeWeeklyReleases(emptyList(), listOf(card, card), library = listOf(saved))
            assertEquals(listOf(album.copy(releaseDateText = card.releaseDateText)), result)
            assertEquals(date, saved.releaseDateText)
        }
        assertTrue(mergeHomeWeeklyReleases(emptyList(), emptyList(), library = listOf(album)).isEmpty())
    }

    @Test
    fun releaseRoutingRejectsAmbiguousEditionsAndNeverMatchesByTitleOrGroup() {
        val card = CoreReleaseSummary(
            RELEASE, "Same", "Same", "2026-12-06", mbid = RELEASE, releaseGroup = ARTIST, catalogueOnly = true,
        )
        val owned = card.copy(stableId = OPERATION, releaseDateText = null, catalogueOnly = false)
        val duplicate = owned.copy(stableId = OTHER_OPERATION)
        for (library in listOf(
            listOf(owned.copy(mbid = null)), listOf(owned.copy(mbid = OTHER_RELEASE)),
            listOf(owned, duplicate), listOf(duplicate, owned), listOf(owned.copy(catalogueOnly = true)),
        )) {
            assertEquals(listOf(card), mergeHomeWeeklyReleases(emptyList(), listOf(card), library = library))
        }
        val followed = card.copy(fromSubscription = true)
        assertEquals(listOf(followed),
            mergeHomeWeeklyReleases(emptyList(), listOf(card), listOf(followed), listOf(owned, duplicate)))
    }

    @Test
    fun releaseRoutingKeepsWeeklyLocalPriorityAndSubscriptionProvenance() {
        val recent = CoreReleaseSummary(RELEASE, "New", "Name", "2026-12-06", mbid = RELEASE, catalogueOnly = true)
        val local = recent.copy(stableId = OPERATION, title = "Local", releaseDateText = "2026-12-05", catalogueOnly = false)
        val followed = recent.copy(fromSubscription = true)
        assertEquals(listOf(local), mergeHomeWeeklyReleases(listOf(local), listOf(recent), library = listOf(local)))
        assertEquals(listOf(local.copy(fromSubscription = true, releaseDateText = recent.releaseDateText)),
            mergeHomeWeeklyReleases(listOf(local), listOf(recent), listOf(followed), listOf(local), listOf(recent)))
        assertEquals(listOf(local.copy(releaseDateText = recent.releaseDateText)),
            mergeHomeWeeklyReleases(emptyList(), listOf(recent), library = listOf(local, local), liked = listOf(recent)))
    }

    @Test
    fun hiddenEditionStillRoutesLocallyButCannotMakeAnAmbiguousVisibleMatchLookUnique() {
        val card = CoreReleaseSummary(RELEASE, "New", "Name", "2026-12-06", mbid = RELEASE, catalogueOnly = true)
        val saved = card.copy(stableId = OPERATION, releaseDateText = null, catalogueOnly = false)
        val first = List(200) { CoreReleaseSummary("other-$it", "Other", null) }
        val window = homeReleaseWindowOf(first + saved)
        assertEquals(first, window.visible)
        assertEquals(mapOf(RELEASE to OPERATION), window.ownedIds)
        for (follow in listOf(false, true)) {
            val followed = if (follow) listOf(card.copy(fromSubscription = true)) else emptyList()
            val merged = mergeHomeWeeklyReleases(emptyList(), listOf(card), followed, window.visible, ownedIds = window.ownedIds)
            assertEquals(listOf(saved.copy(releaseDateText = card.releaseDateText, fromSubscription = follow)), merged)
        }
        val conflict = homeReleaseWindowOf(listOf(saved) + first + saved.copy(stableId = OTHER_OPERATION) + saved)
        assertTrue(saved in conflict.visible)
        assertTrue(conflict.ownedIds.isEmpty())
        assertEquals(listOf(card), mergeHomeWeeklyReleases(
            emptyList(), listOf(card), library = conflict.visible, ownedIds = conflict.ownedIds,
        ))
        assertTrue(homeReleaseWindowOf(first).ownedIds.isEmpty())
    }

    @Test
    fun hiddenWeeklyEditionHasOneNavigationKeyAfterResolvingACatalogueCard() {
        val local = CoreReleaseSummary(OPERATION, "Local", "Name", "2026-12-05")
        val card = CoreReleaseSummary(RELEASE, "New", "Name", "2026-12-06", mbid = RELEASE, catalogueOnly = true)
        val weekly = RecentRelevantReleaseRow("profile", OPERATION, "Local", "Name", "2026-12-05", null, 1L, OTHER_RELEASE)
        for (target in listOf(OPERATION, editionTargetId(OTHER_RELEASE))) {
            val owned = mapOf(RELEASE to target)
            val results = mergeHomeWeeklyReleases(listOf(local), listOf(card), ownedIds = owned, weekly = listOf(weekly))
            assertEquals(listOf(local), results)
            val followed = mergeHomeWeeklyReleases(
                listOf(local), listOf(card), listOf(card.copy(fromSubscription = true)),
                liked = listOf(card), ownedIds = owned, weekly = listOf(weekly),
            )
            assertEquals(listOf(local.copy(mbid = RELEASE, releaseDateText = card.releaseDateText, fromSubscription = true)), followed)
        }
    }

    @Test
    fun onlyAServerEditionLinkCanJoinTwoLocalReleaseKeys() {
        val local = CoreReleaseSummary(OPERATION, "Same", "Same", "2026-12-06")
        val edition = local.copy(stableId = editionTargetId(OTHER_RELEASE), mbid = RELEASE)
        val weekly = RecentRelevantReleaseRow("profile", OPERATION, "Same", "Same", "2026-12-06", null, 1L)
        val both = listOf(local, edition)
        for (id in listOf(null, "", OTHER_OPERATION)) {
            assertEquals(both, mergeHomeWeeklyReleases(both, emptyList(), weekly = listOf(weekly.copy(serverReleaseId = id))))
        }
        val same = weekly.copy(serverReleaseId = OTHER_RELEASE)
        assertEquals(listOf(local), mergeHomeWeeklyReleases(both, emptyList(), weekly = listOf(same)))
    }

    @Test
    fun trackNavigationUsesExactIdentitiesAndKeepsRepeatedRecordingPositions() = runBlocking {
        withRepository { server, repository ->
            server.enqueue(success(page(RECORDINGS_PAGE, limit = 9, offset = 4)))
            server.enqueue(success(page(RELEASE_TRACKS_PAGE, limit = 8, offset = 6)))
            val artistTracks = repository.discoveryArtistTracks(ARTIST, 9, 4)
            val artistRequest = take(server)
            assertGet(artistRequest, "/api/v1/music/discovery/artists/$ARTIST/tracks")
            assertQuery(artistRequest, mapOf("limit" to "9", "offset" to "4"))
            assertEquals(RECORDING, artistTracks.items.single().trackLookup?.entityId)

            val releaseTracks = repository.discoveryReleaseTracks(RELEASE, 8, 6)
            val releaseRequest = take(server)
            assertGet(releaseRequest, "/api/v1/music/discovery/releases/$RELEASE/tracks")
            assertQuery(releaseRequest, mapOf("limit" to "8", "offset" to "6"))
            assertEquals(listOf(1, 2), releaseTracks.items.map { it.trackNumber })
            assertEquals(listOf(RELEASE_TRACK, OTHER_TRACK), releaseTracks.items.map { it.entityId })
            assertEquals(setOf(RECORDING), releaseTracks.items.map { it.recordingId }.toSet())
            assertTrue(releaseTracks.items.all { it.trackLookup?.searchQuery == "Example Artist Song (Live)" })
            assertTrue(releaseTracks.items.all { !it.directAcquisitionAllowed })
        }
    }

    @Test
    fun librarySearchSendsEveryTypedKindAndDefaultAllWhileReturningTrackRefs() = runBlocking {
        withRepository { server, repository ->
            val kinds = listOf(LibrarySearchKind.All, LibrarySearchKind.Track, LibrarySearchKind.Artist, LibrarySearchKind.Album)
            for (kind in kinds) {
                server.enqueue(success(LIBRARY_PAGE))
                val rows = repository.searchLibrary("  Artist & Album  ", limit = 17, kind = kind)
                val request = take(server)
                assertGet(request, "/api/v1/library/search")
                assertQuery(request, mapOf("q" to "Artist & Album", "kind" to kind.wireValue, "limit" to "17"))
                assertEquals(TRACK_REF, rows.single().userTrackRefId)
                assertEquals("VAULT", rows.single().source)
            }
            server.enqueue(success(LIBRARY_PAGE))
            repository.searchLibrary("Default", 11)
            val legacy = take(server)
            assertGet(legacy, "/api/v1/library/search")
            assertQuery(legacy, mapOf("q" to "Default", "kind" to "all", "limit" to "11"))
            assertEquals(5, server.requestCount)
        }
    }

    @Test
    fun releaseTrackContextPostsOnlySelectedIdentitiesAndMatchesHydratedReceipt() = runBlocking {
        withRepository { server, repository ->
            val response = contextResponse()
            server.enqueue(success(response.toString()))
            val selection = MusicCatalogueContextRequest.releaseTrack(RELEASE_TRACK, RELEASE)
            val receipt = repository.createMusicCatalogueContext(selection)
            val request = take(server)
            assertPost(request, "/api/v1/music/discovery/contexts")
            assertEquals(buildJsonObject {
                put("entity_type", "release_track"); put("entity_id", RELEASE_TRACK); put("release_id", RELEASE)
            }, body(request))
            assertEquals(setOf("entity_type", "entity_id", "release_id"), selection.document().keys)
            assertEquals(CONTEXT, receipt.catalogueContextId)
            assertEquals(response, receipt.rawPayload)
            assertTrue(receipt.matches(selection))
            assertFalse(receipt.directAcquisitionAllowed)
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun recordingContextCarriesNoImplicitAlbumOrReleaseAssociation() = runBlocking {
        withRepository { server, repository ->
            server.enqueue(success(contextResponse(recording = true).toString()))
            val selection = MusicCatalogueContextRequest.recording(RECORDING)
            val receipt = repository.createMusicCatalogueContext(selection)
            val request = take(server)
            assertPost(request, "/api/v1/music/discovery/contexts")
            assertEquals(buildJsonObject {
                put("entity_type", "recording"); put("entity_id", RECORDING); put("release_id", JsonNull)
            }, body(request))
            assertTrue(receipt.matches(selection))
            assertNull(receipt.lookupMetadata.releaseMbid)
            assertNull(receipt.lookupMetadata.album)
        }
    }

    @Test
    fun mismatchedHydratedReceiptIsRejectedWithoutStartingSourceSearch() = runBlocking {
        withRepository { server, repository ->
            val wrongRelease = contextResponse().withLookup(mapOf("release_mbid" to JsonPrimitive(OTHER_RELEASE)))
            val wrongTrack = contextResponse().withLookup(mapOf("entity_id" to JsonPrimitive(OTHER_TRACK)))
            for (response in listOf(wrongRelease, wrongTrack)) {
                server.enqueue(success(response.toString()))
                val failure = runCatching {
                    repository.createMusicCatalogueContext(MusicCatalogueContextRequest.releaseTrack(RELEASE_TRACK, RELEASE))
                }.exceptionOrNull()
                assertTrue(failure is IllegalStateException)
                assertEquals("SERVER_RESPONSE_INVALID", failure?.message)
                assertPost(take(server), "/api/v1/music/discovery/contexts")
            }
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun progressiveBarReadsSnapshotsAndAcceptsLegacyJson() = runBlocking {
        withRepository { server, repository ->
            fun frame(count: Int, done: Boolean) = internetSearchResponse(OPERATION, count).dropLast(1) +
                ",\"complete\":$done}\n"
            fun stream(text: String) = success(text).setHeader("Content-Type", "application/x-ndjson")
            server.enqueue(stream(frame(1, false) + frame(3, false) + frame(4, true)))
            val pages = repository.internetSearchPages(LOOKUP_QUERY, OPERATION).toList()
            assertEquals(listOf(1, 3, 4), pages.map { it.candidates.size })
            assertEquals(listOf(false, false, true), pages.map { it.complete })
            assertTrue(pages.flatMap { it.candidates }.all { it.actionSearchId == null })
            assertQuery(take(server), mapOf("limit" to "25", "search_bar" to "true",
                "progressive" to "true", "early_actions" to "true"))
            server.enqueue(success(internetSearchResponse(OPERATION, 2)))
            assertTrue(repository.internetSearchPages(LOOKUP_QUERY, OPERATION).toList().single().complete)
            take(server)
            for (bad in listOf(frame(1, false), frame(1, false) + frame(1, false),
                frame(1, true).replace(OPERATION, OTHER_SEARCH))) {
                server.enqueue(stream(bad))
                assertTrue(runCatching { repository.internetSearchPages(LOOKUP_QUERY, OPERATION).toList() }.isFailure)
                take(server)
            }
        }
    }

    @Test
    fun originalCoverHintsAreLocalToTheFinalBarPageAndNeverChangeSelection() = runBlocking {
        fun agent(number: Int) = "agent-" + number.toString(16).padStart(32, '0')
        fun row(id: String, hint: JsonElement? = null, cover: JsonElement = JsonPrimitive(true)) = buildJsonObject {
            put("candidate_id", id)
            put("title", "Song"); put("artist", "Artist"); put("provider", "Hitmo"); put("duration_ms", 180000)
            put("has_cover", cover)
            put("action_search_id", SEARCH)
            if (hint != null) put("original_cover_candidate_id", hint)
        }
        fun frame(complete: Boolean, vararg rows: JsonObject) = buildJsonObject {
            put("contract_version", "internet-music-v1"); put("search_id", OPERATION)
            put("complete", complete); put("candidates", JsonArray(rows.toList()))
        }.toString()
        val version = row(agent(1), JsonPrimitive(agent(2)))
        val original = row(agent(2))
        val last = frame(true, version, original)
        withRepository { server, repository ->
            val first = frame(false, version, original)
            server.enqueue(success("$first\n$last\n").setHeader("Content-Type", "application/x-ndjson"))
            val pages = repository.internetSearchPages(LOOKUP_QUERY, OPERATION).toList()
            take(server)
            assertTrue(pages.first().candidates.all { it.originalCoverCandidateId == null && it.actionSearchId == SEARCH })
            val finalPage = pages.last()
            assertEquals(listOf(agent(2), null), finalPage.candidates.map { it.originalCoverCandidateId })
            assertTrue(finalPage.candidates.all { it.actionSearchId == null && it.hasCover })
            server.enqueue(success("""{"contract_version":"internet-music-v1","acquisition_id":"$OTHER_SEARCH","state":"QUEUED"}"""))
            repository.selectInternetMusic(finalPage.id, finalPage.candidates.first().id)
            assertEquals(buildJsonObject { put("search_id", OPERATION); put("candidate_id", agent(1)) }, body(take(server)))

            server.enqueue(success(last))
            val ordinary = repository.searchInternetMusic(LOOKUP_QUERY, OPERATION, null)
            assertTrue(ordinary.candidates.all { it.originalCoverCandidateId == null })
            take(server)

            val invalid = listOf(
                version, // Original missing from this page.
                row(agent(3), JsonPrimitive(agent(3))),
                row(agent(4), JsonPrimitive(agent(5))), row(agent(5), JsonPrimitive(agent(4))),
                row(agent(6), JsonPrimitive(agent(7))), row(agent(7), JsonPrimitive(agent(8))), row(agent(8)),
                row(agent(9), JsonPrimitive(agent(10))), row(agent(10), cover = JsonPrimitive(false)),
                row(agent(11), JsonPrimitive(agent(8)), JsonPrimitive(false)),
                row(agent(12), JsonPrimitive("legacy")), row("legacy", JsonPrimitive(agent(8))),
                row(agent(13), JsonPrimitive(8)), row(agent(14), JsonArray(emptyList())),
                row(agent(15), JsonPrimitive(agent(16))), row(agent(16)), row(agent(16)),
                row(agent(17), JsonPrimitive(agent(8)), JsonPrimitive("true")),
            )
            server.enqueue(success(frame(true, *invalid.toTypedArray())))
            val page = repository.searchInternetFromBar(LOOKUP_QUERY, OPERATION)
            assertEquals(invalid.size, page.candidates.size)
            assertTrue(page.candidates.all { it.originalCoverCandidateId == null })
            assertEquals(agent(1), page.candidates.first().id)
            assertTrue(page.candidates.first().hasCover)
            take(server)
        }
    }

    @Test
    fun earlyCoverAndSelectionDoNotWaitForTheEndOfTheSearchStream() = runBlocking {
        val candidate = "agent-0123456789abcdef0123456789abcdef"
        val row = internetSearchResponse(OPERATION, 1).replace("candidate01", candidate)
            .replace("\"provider\"", "\"action_search_id\":\"$SEARCH\",\"has_cover\":true,\"provider\"")
        val first = row.dropLast(1) + ",\"complete\":false}\n"
        val last = row.dropLast(1) + ",\"complete\":true}\n"
        val releaseFinal = CountDownLatch(1)
        // Keep the search call open until both other requests finish. No timing sleeps.
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val response = chain.proceed(chain.request())
            if (response.body.contentType()?.subtype != "x-ndjson") response else {
                val source = object : ForwardingSource(response.body.source()) {
                    var left = first.toByteArray().size.toLong()
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        if (left <= 0) {
                            check(releaseFinal.await(10, TimeUnit.SECONDS))
                            return super.read(sink, byteCount)
                        }
                        return super.read(sink, minOf(byteCount, left)).also { left -= it }
                    }
                }
                response.newBuilder().body(source.buffer().asResponseBody(response.body.contentType())).build()
            }
        }.build()
        withRepository(client) { server, repository ->
            server.enqueue(success(first + last).setHeader("Content-Type", "application/x-ndjson"))
            server.enqueue(success("art").setHeader("Content-Type", "image/jpeg"))
            server.enqueue(success("""{"contract_version":"internet-music-v1","acquisition_id":"$OTHER_SEARCH","state":"QUEUED"}"""))
            var completed = false
            repository.internetSearchPages(LOOKUP_QUERY, OPERATION).collect { page ->
                val result = page.candidates.single()
                if (!page.complete) {
                    try {
                        assertPost(take(server), "/api/v1/music/internet/search")
                        val receipt = checkNotNull(result.actionSearchId)
                        assertEquals(SEARCH, receipt)
                        assertTrue(result.hasCover)
                        org.junit.Assert.assertArrayEquals("art".toByteArray(), repository.internetSearchCover(receipt, result.id))
                        assertGet(take(server), "/api/v1/music/internet/search/$SEARCH/covers/$candidate")
                        assertEquals("QUEUED", repository.selectInternetMusic(receipt, result.id).state)
                        val selection = take(server)
                        assertPost(selection, "/api/v1/music/internet/acquisitions")
                        assertEquals(buildJsonObject { put("search_id", SEARCH); put("candidate_id", candidate) }, body(selection))
                    } finally {
                        releaseFinal.countDown()
                    }
                } else {
                    assertNull(result.actionSearchId)
                    completed = true
                }
            }
            assertTrue(completed)
        }
    }

    @Test
    fun invalidEarlyReceiptsAreNeverSentToTheWorker() = runBlocking {
        withRepository { server, repository ->
            for (invalid in listOf(OPERATION, "../covers")) {
                val first = internetSearchResponse(OPERATION, 1)
                    .replace("candidate01", "agent-0123456789abcdef0123456789abcdef")
                    .replace("\"provider\"", "\"action_search_id\":\"$invalid\",\"provider\"")
                    .dropLast(1) + ",\"complete\":false}\n"
                val last = internetSearchResponse(OPERATION).dropLast(1) + ",\"complete\":true}\n"
                server.enqueue(success(first + last).setHeader("Content-Type", "application/x-ndjson"))
                val pages = mutableListOf<InternetMusicSearch>()
                assertTrue(runCatching { repository.internetSearchPages(LOOKUP_QUERY, OPERATION).toList(pages) }.isFailure)
                assertTrue(pages.isEmpty())
                take(server)
            }
        }
    }

    @Test
    fun onlyTheSearchBarRequestsMultipleSources() = runBlocking {
        withRepository { server, repository ->
            server.enqueue(success(internetSearchResponse(SEARCH, candidateCount = 1).replace("YouTube", "Hitmo")))
            val result = repository.searchInternetFromBar(LOOKUP_QUERY, OPERATION)
            val request = take(server)
            assertPost(request, "/api/v1/music/internet/search")
            assertQuery(request, mapOf("limit" to "25", "search_bar" to "true"))
            assertEquals(buildJsonObject { put("query", LOOKUP_QUERY); put("operation_id", OPERATION) }, body(request))
            assertEquals("Hitmo", result.candidates.single().provider)
            for (context in listOf(null, CONTEXT)) {
                server.enqueue(success(internetSearchResponse(OTHER_SEARCH)))
                repository.searchInternetMusic(LOOKUP_QUERY, OTHER_OPERATION, context)
                assertQuery(take(server), mapOf("limit" to "25"))
            }
        }
    }

    @Test
    fun selectedContextsBindSeparateExplicitSourceOperationsAndLegacySearchOmitsContext() = runBlocking {
        withRepository { server, repository ->
            server.enqueue(success(contextResponse().toString()))
            server.enqueue(success(internetSearchResponse(SEARCH)))
            server.enqueue(success(contextResponse(contextId = OTHER_CONTEXT).toString()))
            server.enqueue(success(internetSearchResponse(OTHER_SEARCH)))
            server.enqueue(success(internetSearchResponse(LEGACY_SEARCH, candidateCount = 25)))
            val selection = MusicCatalogueContextRequest.releaseTrack(RELEASE_TRACK, RELEASE)
            val first = repository.createMusicCatalogueContext(selection)
            assertPost(take(server), "/api/v1/music/discovery/contexts")
            val firstResult = repository.searchInternetMusic(LOOKUP_QUERY, OPERATION, first.catalogueContextId)
            val firstRequest = take(server)
            assertPost(firstRequest, "/api/v1/music/internet/search")
            assertEquals(buildJsonObject {
                put("query", LOOKUP_QUERY); put("operation_id", OPERATION); put("catalogue_context_id", CONTEXT)
            }, body(firstRequest))
            assertTrue(firstResult.candidates.isEmpty())

            val second = repository.createMusicCatalogueContext(selection)
            assertPost(take(server), "/api/v1/music/discovery/contexts")
            val secondResult = repository.searchInternetMusic(LOOKUP_QUERY, OTHER_OPERATION, second.catalogueContextId)
            val secondRequest = take(server)
            assertPost(secondRequest, "/api/v1/music/internet/search")
            assertEquals(buildJsonObject {
                put("query", LOOKUP_QUERY); put("operation_id", OTHER_OPERATION); put("catalogue_context_id", OTHER_CONTEXT)
            }, body(secondRequest))
            assertNotEquals(first.catalogueContextId, second.catalogueContextId)
            assertEquals(CONTEXT, first.catalogueContextId)
            assertNotEquals(firstResult.id, secondResult.id)
            assertNotEquals(bodyOperation(firstRequest), bodyOperation(secondRequest))

            val legacyResult = repository.searchInternetMusic(LOOKUP_QUERY, LEGACY_OPERATION)
            val legacyRequest = take(server)
            assertPost(legacyRequest, "/api/v1/music/internet/search")
            assertQuery(legacyRequest, mapOf("limit" to "25"))
            assertEquals(buildJsonObject { put("query", LOOKUP_QUERY); put("operation_id", LEGACY_OPERATION) }, body(legacyRequest))
            assertEquals((1..25).map { "candidate%02d".format(java.util.Locale.ROOT, it) }, legacyResult.candidates.map { it.id })
            assertTrue(legacyResult.candidates.all { it.provider == "YouTube" })
            assertEquals(5, server.requestCount)
        }
    }

    @Test
    fun expiredDisabledBusyMissingAndFutureErrorsKeepLegacyStatusAndPublicCode() = runBlocking {
        withRepository { server, repository ->
            val cases = listOf(
                HttpFailure(409, "music_catalogue_context_expired", false) {
                    it.searchInternetMusic(LOOKUP_QUERY, OPERATION, CONTEXT)
                },
                HttpFailure(503, "music_discovery_disabled", null) {
                    it.discoverMusic("Artist", InternetMetadataDiscoveryKind.ARTIST)
                },
                HttpFailure(503, "music_catalogue_busy", true) {
                    it.createMusicCatalogueContext(MusicCatalogueContextRequest.releaseTrack(RELEASE_TRACK, RELEASE))
                },
                HttpFailure(404, "music_catalogue_context_not_found", false) {
                    it.searchInternetMusic(LOOKUP_QUERY, OTHER_OPERATION, OTHER_CONTEXT)
                },
                HttpFailure(404, "music_catalogue_entity_not_found", false) {
                    it.createMusicCatalogueContext(MusicCatalogueContextRequest.recording(RECORDING))
                },
                HttpFailure(503, "future_catalogue_failure", null) {
                    it.discoveryReleaseTracks(RELEASE)
                },
            )
            for (case in cases) {
                server.enqueue(errorResponse(case.status, case.code, case.retryable))
                val failure = runCatching { case.invoke(repository) }.exceptionOrNull()
                assertTrue(failure is ServerFeatureHttpException)
                val error = failure as ServerFeatureHttpException
                assertEquals(case.status, error.status)
                assertEquals("SERVER_HTTP_${case.status}", error.message)
                assertEquals(case.code, error.errorCode)
                assertEquals(case.retryable, error.retryable)
                assertFalse(error.toString().contains("private-server-detail"))
                assertPrivate(take(server))
            }
            assertEquals(cases.size, server.requestCount)
        }
    }

    @Test
    fun malformedPublicErrorPayloadFallsBackToStatusWithoutLeakingServerDescription() = runBlocking {
        withRepository { server, repository ->
            val bodies = listOf("{malformed-private-server-detail", """{"error":{"code":"https://private-server-detail.invalid","retryable":"true"}}""")
            for (response in bodies) {
                server.enqueue(success(response).setResponseCode(503))
                val failure = runCatching { repository.discoveryArtistTracks(ARTIST) }.exceptionOrNull()
                assertTrue(failure is ServerFeatureHttpException)
                val error = failure as ServerFeatureHttpException
                assertEquals("SERVER_HTTP_503", error.message)
                assertNull(error.errorCode)
                assertNull(error.retryable)
                assertFalse(error.toString().contains("private-server-detail"))
                assertGet(take(server), "/api/v1/music/discovery/artists/$ARTIST/tracks")
            }
        }
    }

    @Test
    fun unauthorizedCatalogueRefreshesOnceThenReplaysPrivateRequest() = runBlocking {
        val store = Store(SessionCredentialEnvelopeCodec.encode(SessionCredentialEnvelope("stale-access", "refresh", 0)))
        withRepository(store = store) { server, repository ->
            server.enqueue(success("{}").setResponseCode(401))
            server.enqueue(success("""{"access_token":"fresh-access","refresh_token":"fresh-refresh"}"""))
            server.enqueue(success(ARTIST_PAGE))
            val page = repository.discoverMusic("Artist", InternetMetadataDiscoveryKind.ARTIST)
            assertEquals(ARTIST, page.items.single().entityId)
            val rejected = take(server)
            assertGet(rejected, "/api/v1/music/discovery/search", token = "stale-access")
            val refresh = take(server)
            assertEquals("/api/v1/auth/refresh", refresh.requestUrl?.encodedPath)
            val replay = take(server)
            assertGet(replay, "/api/v1/music/discovery/search", token = "fresh-access")
            assertEquals(rejected.path, replay.path)
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun forbiddenCatalogueRetainsSessionRequiredAndNeverReturnsAnEmptySuccess() = runBlocking {
        withRepository { server, repository ->
            server.enqueue(errorResponse(403, "permission_denied", false))
            val failure = runCatching { repository.discoverMusic("Artist", InternetMetadataDiscoveryKind.ARTIST) }.exceptionOrNull()
            assertTrue(failure is SessionRequiredException)
            assertEquals("SESSION_REQUIRED", failure?.message)
            assertGet(take(server), "/api/v1/music/discovery/search")
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun invalidBoundedQueriesPagingAndContextIdsAreRejectedBeforeNetwork() = runBlocking {
        withRepository { server, repository ->
            val invalid: List<suspend () -> Unit> = listOf(
                { repository.discoverMusic(" ", InternetMetadataDiscoveryKind.ARTIST) },
                { repository.discoverMusic("a".repeat(201), InternetMetadataDiscoveryKind.ALBUM) },
                { repository.discoverMusic("Artist", InternetMetadataDiscoveryKind.ARTIST, limit = 51) },
                { repository.discoverMusic("Album", InternetMetadataDiscoveryKind.ALBUM, offset = 1001) },
                { repository.discoveryArtistTracks("not-a-uuid") },
                { repository.discoveryReleaseTracks(RELEASE, limit = 0) },
                { repository.discoveryReleaseTracks(RELEASE, offset = -1) },
                { repository.searchLibrary(" ", kind = LibrarySearchKind.Album) },
                { repository.searchLibrary("Artist", limit = 101, kind = LibrarySearchKind.Artist) },
                { repository.searchInternetMusic(LOOKUP_QUERY, OPERATION, "not-a-context-uuid") },
            )
            for (call in invalid) {
                assertTrue(runCatching { call() }.exceptionOrNull() is IllegalArgumentException)
            }
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun cancellationAbortsCatalogueCallWaitingForHeaders() = runBlocking {
        val activeCall = AtomicReference<Call?>()
        val client = OkHttpClient.Builder().eventListener(object : EventListener() {
            override fun callStart(call: Call) { activeCall.set(call) }
        }).build()
        withRepository(client = client) { server, repository ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val request = async(Dispatchers.IO) { repository.discoverMusic("Artist", InternetMetadataDiscoveryKind.ARTIST) }
            try {
                assertGet(take(server), "/api/v1/music/discovery/search")
                withTimeout(2_000) { request.cancelAndJoin() }
                assertNotNull(activeCall.get())
                assertTrue(activeCall.get()!!.isCanceled())
                assertTrue(runCatching { request.await() }.exceptionOrNull() is CancellationException)
            } finally {
                request.cancelAndJoin()
            }
        }
    }

    private suspend fun withRepository(
        client: OkHttpClient = OkHttpClient(),
        store: CredentialStore = Store(ACCESS.toByteArray(Charsets.UTF_8)),
        block: suspend (MockWebServer, ServerFeatureRepository) -> Unit,
    ) {
        val server = MockWebServer()
        server.start()
        try {
            val repository = ServerFeatureRepository(server.url("/").toString(), server.url("/").toString(), PROFILE, store, client)
            block(server, repository)
        } finally {
            server.shutdown()
        }
    }

    private fun take(server: MockWebServer): RecordedRequest = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))

    private fun assertPrivate(request: RecordedRequest, token: String = ACCESS) {
        assertEquals("Bearer $token", request.getHeader("Authorization"))
        assertEquals("no-store", request.getHeader("Cache-Control"))
    }

    private fun assertGet(request: RecordedRequest, path: String, token: String = ACCESS) {
        assertPrivate(request, token)
        assertEquals("GET", request.method)
        assertEquals(path, request.requestUrl?.encodedPath)
        assertEquals(0L, request.bodySize)
    }

    private fun assertPost(request: RecordedRequest, path: String) {
        assertPrivate(request)
        assertEquals("POST", request.method)
        assertEquals(path, request.requestUrl?.encodedPath)
        assertTrue(request.getHeader("Content-Type").orEmpty().startsWith("application/json"))
    }

    private fun assertQuery(request: RecordedRequest, expected: Map<String, String>) {
        val url = checkNotNull(request.requestUrl)
        assertEquals(expected.keys, url.queryParameterNames)
        expected.forEach { (name, value) -> assertEquals(listOf(value), url.queryParameterValues(name)) }
    }

    private fun body(request: RecordedRequest): JsonObject = Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject

    private fun bodyOperation(request: RecordedRequest): JsonElement? = body(request)["operation_id"]

    private fun success(body: String): MockResponse = MockResponse().setResponseCode(200)
        .setHeader("Content-Type", "application/json").setHeader("Cache-Control", "private, no-store")
        .setHeader("Pragma", "no-cache").setBody(body)

    private fun errorResponse(status: Int, code: String, retryable: Boolean?): MockResponse = success(buildJsonObject {
        put("error", buildJsonObject {
            put("code", code); put("message", "private-server-detail")
            retryable?.let { put("retryable", it) }
        })
    }.toString()).setResponseCode(status)

    private fun page(fixture: String, limit: Int, offset: Int): String {
        val raw = Json.parseToJsonElement(fixture).jsonObject
        return JsonObject(raw + mapOf("limit" to JsonPrimitive(limit), "offset" to JsonPrimitive(offset),
            "total_count" to JsonPrimitive(offset + raw.getValue("items").jsonArray.size))).toString()
    }

    private fun contextResponse(contextId: String = CONTEXT, recording: Boolean = false): JsonObject = buildJsonObject {
        put("contract_version", "music-catalogue-context-v1"); put("catalogue_context_id", contextId)
        put("expires_at", "2026-10-07T12:00:00Z"); put("source", "MusicBrainz")
        put("availability", "METADATA_ONLY"); put("acquisition_allowed", false)
        put("lookup_metadata", buildJsonObject {
            put("schema_version", 1); put("entity_type", if (recording) "recording" else "release_track")
            put("entity_id", if (recording) RECORDING else RELEASE_TRACK); put("recording_mbid", RECORDING)
            put("release_mbid", if (recording) JsonNull else JsonPrimitive(RELEASE))
            put("title", if (recording) "Song (Live)" else "Song"); put("artist", "Example Artist")
            put("album", if (recording) JsonNull else JsonPrimitive("Example Album"))
            put("release_date", "2001"); put("duration_ms", 180000)
            put("disc_number", if (recording) JsonNull else JsonPrimitive(1))
            put("track_number", if (recording) JsonNull else JsonPrimitive(1))
            put("recording_title", "Song (Live)"); put("disambiguation", JsonNull)
        })
    }

    private fun JsonObject.withLookup(changes: Map<String, JsonElement>): JsonObject =
        JsonObject(this + ("lookup_metadata" to JsonObject(getValue("lookup_metadata").jsonObject + changes)))

    private fun internetSearchResponse(id: String, candidateCount: Int = 0): String = buildJsonObject {
        put("contract_version", "internet-music-v1"); put("search_id", id)
        put("candidates", JsonArray((1..candidateCount).map { number ->
            buildJsonObject {
                put("candidate_id", "candidate%02d".format(java.util.Locale.ROOT, number))
                put("title", "Song $number"); put("artist", "Example Artist")
                put("provider", "YouTube"); put("duration_ms", 180000)
            }
        }))
    }.toString()

    private class Store(initial: ByteArray) : CredentialStore {
        private var value: ByteArray? = initial.copyOf()
        override suspend fun read(profileId: ServerProfileId): ByteArray? = if (profileId == PROFILE) value?.copyOf() else null
        override suspend fun write(profileId: ServerProfileId, material: ByteArray) { require(profileId == PROFILE); value = material.copyOf() }
        override suspend fun clear(profileId: ServerProfileId) { if (profileId == PROFILE) { value?.fill(0); value = null } }
    }

    private data class HttpFailure(
        val status: Int,
        val code: String,
        val retryable: Boolean?,
        val invoke: suspend (ServerFeatureRepository) -> Unit,
    )

    private companion object {
        val PROFILE = ServerProfileId("11111111-1111-4111-8111-111111111111")
        const val ACCESS = "private-test-access"
        const val ARTIST = "00000000-0000-0000-0000-000000000001"
        const val RELEASE = "00000000-0000-0000-0000-000000000002"
        const val RECORDING = "00000000-0000-0000-0000-000000000003"
        const val RELEASE_TRACK = "00000000-0000-0000-0000-000000000004"
        const val OTHER_TRACK = "00000000-0000-0000-0000-000000000005"
        const val OTHER_RELEASE = "00000000-0000-0000-0000-000000000006"
        const val CONTEXT = "00000000-0000-0000-0000-000000000011"
        const val OTHER_CONTEXT = "00000000-0000-0000-0000-000000000012"
        const val OPERATION = "00000000-0000-0000-0000-000000000021"
        const val OTHER_OPERATION = "00000000-0000-0000-0000-000000000022"
        const val LEGACY_OPERATION = "00000000-0000-0000-0000-000000000023"
        const val SEARCH = "00000000-0000-0000-0000-000000000031"
        const val OTHER_SEARCH = "00000000-0000-0000-0000-000000000032"
        const val LEGACY_SEARCH = "00000000-0000-0000-0000-000000000033"
        const val TRACK_REF = "00000000-0000-0000-0000-000000000041"
        const val LOOKUP_QUERY = "Example Artist Song (Live)"
        const val LIBRARY_PAGE = """{"items":[{"library_entry_id":"00000000-0000-0000-0000-000000000042","user_track_ref_id":"00000000-0000-0000-0000-000000000041","source":"VAULT","availability_status":"AVAILABLE","row_version":1}],"next_cursor":null}"""

        // Cards and envelope frozen from contracts/metadata-discovery/v1/page-examples.json.
        const val ARTIST_PAGE = """{"contract_version":"music-discovery-v1","source":"MusicBrainz","source_scope":"INTERNET","availability":"METADATA_ONLY","acquisition_allowed":false,"capabilities":{"direct_acquisition":false,"track_source_search":true},"items":[{"id":"musicbrainz:artist:00000000-0000-0000-0000-000000000001","entity_type":"artist","entity_id":"00000000-0000-0000-0000-000000000001","title":"Example Artist","artist":null,"release_id":null,"recording_id":null,"release_date":null,"country":"GB","disambiguation":null,"duration_ms":null,"disc_number":null,"track_number":null,"recording_title":null,"source":"MusicBrainz","availability":"METADATA_ONLY","acquisition_allowed":false,"can_browse_tracks":true,"download_search_query":null}],"limit":25,"offset":0,"total_count":1,"next_offset":null,"truncated":false}"""
        const val ALBUM_PAGE = """{"contract_version":"music-discovery-v1","source":"MusicBrainz","source_scope":"INTERNET","availability":"METADATA_ONLY","acquisition_allowed":false,"capabilities":{"direct_acquisition":false,"track_source_search":true},"items":[{"id":"musicbrainz:release:00000000-0000-0000-0000-000000000002","entity_type":"release","entity_id":"00000000-0000-0000-0000-000000000002","title":"Example Album","artist":"Example Artist","release_id":"00000000-0000-0000-0000-000000000002","recording_id":null,"release_date":"2001","country":null,"disambiguation":null,"duration_ms":null,"disc_number":null,"track_number":null,"recording_title":null,"source":"MusicBrainz","availability":"METADATA_ONLY","acquisition_allowed":false,"can_browse_tracks":true,"download_search_query":null}],"limit":25,"offset":0,"total_count":1,"next_offset":null,"truncated":false}"""
        const val RECORDINGS_PAGE = """{"contract_version":"music-discovery-v1","source":"MusicBrainz","source_scope":"INTERNET","availability":"METADATA_ONLY","acquisition_allowed":false,"capabilities":{"direct_acquisition":false,"track_source_search":true},"items":[{"id":"musicbrainz:recording:00000000-0000-0000-0000-000000000003","entity_type":"recording","entity_id":"00000000-0000-0000-0000-000000000003","title":"Song (Live)","artist":"Example Artist","release_id":null,"recording_id":"00000000-0000-0000-0000-000000000003","release_date":null,"country":null,"disambiguation":null,"duration_ms":180000,"disc_number":null,"track_number":null,"recording_title":null,"source":"MusicBrainz","availability":"METADATA_ONLY","acquisition_allowed":false,"can_browse_tracks":false,"download_search_query":"Example Artist Song (Live)"}],"limit":25,"offset":0,"total_count":1,"next_offset":null,"truncated":false}"""
        const val RELEASE_TRACKS_PAGE = """{"contract_version":"music-discovery-v1","source":"MusicBrainz","source_scope":"INTERNET","availability":"METADATA_ONLY","acquisition_allowed":false,"capabilities":{"direct_acquisition":false,"track_source_search":true},"items":[{"id":"musicbrainz:release_track:00000000-0000-0000-0000-000000000004","entity_type":"release_track","entity_id":"00000000-0000-0000-0000-000000000004","title":"Song","artist":"Example Artist","release_id":"00000000-0000-0000-0000-000000000002","recording_id":"00000000-0000-0000-0000-000000000003","release_date":"2001","country":null,"disambiguation":null,"duration_ms":null,"disc_number":1,"track_number":1,"recording_title":"Song (Live)","source":"MusicBrainz","availability":"METADATA_ONLY","acquisition_allowed":false,"can_browse_tracks":false,"download_search_query":"Example Artist Song (Live)"},{"id":"musicbrainz:release_track:00000000-0000-0000-0000-000000000005","entity_type":"release_track","entity_id":"00000000-0000-0000-0000-000000000005","title":"Song","artist":"Example Artist","release_id":"00000000-0000-0000-0000-000000000002","recording_id":"00000000-0000-0000-0000-000000000003","release_date":"2001","country":null,"disambiguation":null,"duration_ms":null,"disc_number":1,"track_number":2,"recording_title":"Song (Live)","source":"MusicBrainz","availability":"METADATA_ONLY","acquisition_allowed":false,"can_browse_tracks":false,"download_search_query":"Example Artist Song (Live)"}],"limit":25,"offset":0,"total_count":2,"next_offset":null,"truncated":false}"""
    }
}
