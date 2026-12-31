package app.autplay.application.server

import app.autplay.data.network.SearchTiming
import app.autplay.data.network.ServerHttpClients

import app.autplay.application.library.ArtistWelcomeStatus
import app.autplay.application.library.WelcomeArtist
import app.autplay.application.library.ExternalCollection
import app.autplay.application.library.YandexArtistResults
import app.autplay.application.library.MusicShareLink
import app.autplay.application.library.PlaylistImportFile
import app.autplay.application.library.SharedPlaylist
import app.autplay.application.recommendation.PersonalWaveFetch
import app.autplay.application.recommendation.PersonalWaveSession
import app.autplay.application.recommendation.WaveRequests
import app.autplay.application.recommendation.SharedWave
import app.autplay.application.recommendation.SharedWaveLink
import app.autplay.application.recommendation.SharedWaveTrack
import app.autplay.application.recommendation.LIKED_ORIGINAL_VERSION
import app.autplay.data.security.CredentialStore
import app.autplay.application.search.LibrarySearchKind
import app.autplay.data.security.RefreshingSessionCredentials
import app.autplay.data.security.M5SessionRotationClient
import app.autplay.data.security.SessionAccess
import app.autplay.data.security.SessionRequiredException
import app.autplay.data.network.withAutPlayRedirectPolicy
import app.autplay.data.network.readCancellable
import app.autplay.domain.ServerProfileId
import app.autplay.playback.PlaybackNetworkPriority
import app.autplay.playback.VaultPlaybackAdmission
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class ServerHealth(
    val apiReady: Boolean,
    val streamLive: Boolean,
)

data class RemoteLibrarySearchPage(val items: List<RemoteLibraryEntry>, val nextCursor: String?)

data class RemoteLibraryEntry(
    val libraryEntryId: String,
    val userTrackRefId: String,
    val source: String,
    val availabilityStatus: String,
    val rowVersion: Long,
    val catalogId: String? = null,
    val recordingId: String? = null,
    val title: String? = null,
    val artist: String? = null,
    val durationMs: Long? = null,
    val album: String? = null,
)

data class RemotePlaylist(
    val playlistId: String,
    val name: String,
    val description: String?,
    val rowVersion: Long,
)

data class RemoteHistoryEntry(
    val listeningEventId: String,
    val userTrackRefId: String,
    val recordingId: String?,
    val playedMs: Long,
    val eventOrigin: String,
    val startedAt: Instant,
)

data class RemoteHistoryPage(val items: List<RemoteHistoryEntry>, val nextCursor: String?)

data class RemoteLibrarySnapshot(
    val entries: List<RemoteLibraryEntry>,
    val playlists: List<RemotePlaylist>,
    val history: List<RemoteHistoryEntry>,
)

data class RemoteImportStart(
    val importJobId: String,
    val deliveryJobId: String,
    val replayed: Boolean,
)

data class RemoteImportEntry(
    val sourceRowKey: String,
    val importEntryId: String,
    val status: String,
    val resolverState: String?,
    val decisionId: String?,
    val candidateCount: Int,
    val errorCode: String?,
)

data class RemoteImportReport(
    val importJobId: String,
    val state: String,
    val progressCurrent: Int,
    val progressTotal: Int,
    val counts: Map<String, Int>,
    val entries: List<RemoteImportEntry>,
    val nextAfter: String?,
)

data class VaultUploadResult(
    val uploadId: String,
    val offset: Long,
    val expectedSize: Long,
    val state: String,
)

data class ServerRecommendationItem(
    val recordingId: String,
    val sourceRank: Int,
    val score: Double,
    val reasonCode: String,
    val section: String,
    val confirmedVariation: Boolean = false,
    val frequentWaveSkips: Boolean = false,
)

data class ServerRecommendationResult(
    val requestId: String,
    val replay: String,
    val items: List<ServerRecommendationItem>,
)

data class RemoteDiscoveryPolicy(
    val policyId: String,
    val canonicalArtistId: String,
    val providerArtistId: String,
    val discoveryMode: String,
    val importMode: String,
    val automationEnabled: Boolean,
    val revision: Int,
    val lastCheckedAt: String?,
    val nextEligibleAt: String?,
)

data class RemoteDiscoveryRun(
    val runId: String,
    val policyId: String,
    val policyRevision: Int,
    val state: String,
    val observedCount: Int,
    val selectedCount: Int,
    val pageCount: Int,
    val createdAt: String,
    val completedAt: String?,
    val errorCode: String?,
)

data class RemoteDiscoveryCandidate(
    val candidateId: String,
    val runId: String,
    val title: String,
    val artist: String,
    val album: String?,
    val releasedAt: String?,
    val disposition: String,
    val acquisitionState: String,
    val selectedAutomatically: Boolean,
)

data class RemoteDiscoverySnapshot(
    val policies: List<RemoteDiscoveryPolicy>,
    val runs: List<RemoteDiscoveryRun>,
)

data class DiscoveryPolicyCommand(
    val canonicalArtistId: String,
    val providerArtistId: String,
    val discoveryMode: String,
    val importMode: String,
    val expectedRevision: Int?,
)

/**
 * Typed access to the already-delivered server surfaces that are not owned by Sync or Wave.
 * Local Room projections remain authoritative for normal Android rendering and mutation.
 */
class ServerFeatureRepository(
    serverBaseUrl: String,
    streamBaseUrl: String,
    private val profileId: ServerProfileId,
    private val credentials: CredentialStore,
    client: OkHttpClient = ServerHttpClients.api,
    private val m5Rotation: M5SessionRotationClient? = null,
    private val beforeRequest: suspend () -> Unit = {},
) : InternetMetadataDiscoveryPort {
    private val client = client.withAutPlayRedirectPolicy()
    // Let the worker check cancellation and the server offset before resending audio.
    private val uploadChunkClient by lazy { this.client.newBuilder().retryOnConnectionFailure(false).build() }
    // A status read may have borrowed another connection that the peer just closed.
    private val freshChunkClient by lazy {
        uploadChunkClient.newBuilder().connectionPool(ConnectionPool(0, 1, java.util.concurrent.TimeUnit.SECONDS)).build()
    }
    // Resolving an album can require several sequential catalogue lookups before the first byte.
    private val albumTracklistClient by lazy {
        this.client.newBuilder().readTimeout(REQUEST_TIMEOUT).callTimeout(REQUEST_TIMEOUT).build()
    }
    private val collectionSaveClient by lazy {
        this.client.newBuilder().readTimeout(Duration.ofMinutes(2)).callTimeout(Duration.ofMinutes(2)).build()
    }
    private val serverRoot = serverBaseUrl.trimEnd('/')
    private val streamRoot = streamBaseUrl.trimEnd('/')
    private val apiBaseUrl = "$serverRoot/api/v1"
    private val sessionCredentials = RefreshingSessionCredentials(apiBaseUrl, credentials, client, m5Rotation = m5Rotation, beforeRequest = beforeRequest)

    /** Best effort only. Never resolve a session or send the search text before submission. */
    internal suspend fun prepareSearchConnection() = withContext(Dispatchers.IO) {
        val origin = serverRoot.toHttpUrl()
        if (!origin.isHttps || origin.encodedPath != "/" || origin.username.isNotEmpty() ||
            origin.password.isNotEmpty() || origin.query != null || origin.fragment != null ||
            client.connectionPool.idleConnectionCount() > 0) return@withContext
        val request = Request.Builder()
            .url(origin.newBuilder().encodedPath("/.well-known/assetlinks.json").build())
            .head().build()
        val probe = client.newBuilder().retryOnConnectionFailure(false)
            .callTimeout(Duration.ofSeconds(3)).build()
        beforeRequest()
        SearchTiming.measured(probe, warming = true).newCall(request).readCancellable { Unit }
    }

    suspend fun checkAccountConnection() {
        page("/library/entries", 1)
    }

    suspend fun health(): ServerHealth = withContext(Dispatchers.IO) {
        ServerHealth(
            apiReady = executePublic("$serverRoot/health/ready") in 200..299,
            streamLive = executePublic("$streamRoot/health/live") in 200..299,
        )
    }

    suspend fun prepareMusicUpload(refId: String): String {
        requireUuidLike(refId)
        return authorized(emptyPost("/music/user-tracks/$refId/prepare-upload")).jsonObject.requiredString("recording_id", UUID_TEXT_LENGTH)
    }

    suspend fun trackMetadata(refId: String): JsonObject = PlaybackNetworkPriority.current.afterAudio {
        metadataDocument(refId)
    }

    // The enabled ReplayGain processor needs this value before it can prepare the decoder.
    internal suspend fun playbackGainMetadata(refId: String): JsonObject = metadataDocument(refId)

    private suspend fun metadataDocument(refId: String): JsonObject {
        requireUuidLike(refId)
        return authorized(Request.Builder().url("$apiBaseUrl/music/user-tracks/$refId/metadata").get().build()).jsonObject
    }

    suspend fun metadataCommand(refId: String, body: JsonObject): JsonObject {
        requireUuidLike(refId)
        return musicPost("/music/user-tracks/$refId/metadata", body)
    }

    suspend fun metadataBackfill(): Int = musicPost("/music/metadata/backfill", JsonObject(emptyMap())).requiredInt("queued")

    suspend fun catalogCover(id: String): ByteArray {
        catalogueUuid(id)
        return checkNotNull(catalogueArtwork("releases/$id/cover").bytes)
    }

    suspend fun discogsCover(id: String): ByteArray {
        require(id.matches(Regex("[1-9][0-9]{0,15}")))
        return checkNotNull(catalogueArtwork("discogs/releases/$id/cover").bytes)
    }

    internal suspend fun catalogArtistPortrait(id: String): Pair<ByteArray, String?> {
        catalogueUuid(id)
        val result = catalogueArtwork("artists/$id/portrait", automaticPortrait = true)
        val credit = result.headers.entries.firstOrNull { it.key.equals("X-AutPlay-Image-Credit", ignoreCase = true) }?.value
        return checkNotNull(result.bytes) to credit
    }

    internal suspend fun artistPortraitAccess(target: ArtistPortraitTarget): ArtistPortraitAccess {
        catalogueUuid(target.id)
        val url = "$apiBaseUrl/music/discovery/artist-portraits/access?artist_id=${target.id}&musicbrainz=${target.musicbrainz}"
        val root = authorized(Request.Builder().url(url).build()).jsonObject
        return ArtistPortraitAccess(
            canEdit = root["can_edit"]?.jsonPrimitive?.booleanOrNull == true,
            locked = root["locked"]?.jsonPrimitive?.booleanOrNull == true,
        )
    }

    internal suspend fun artistPortraitOverride(target: ArtistPortraitTarget, includeCatalog: Boolean = false): ByteArray? {
        val url = artistPortraitUrl(target, "/image") + if (includeCatalog) "&include_catalog=true" else ""
        val result = artwork(Request.Builder().url(url).build())
        return result.bytes?.takeIf { result.status != 204 && it.isNotEmpty() }
    }

    internal suspend fun artistPortraitChoices(target: ArtistPortraitTarget, offset: Int = 0): ArtistPortraitChoices {
        require(offset in 0..1_000_000)
        val root = authorized(Request.Builder().url(artistPortraitUrl(target, "/choices") + "&offset=$offset").build()).jsonObject
        return ArtistPortraitChoices(
            root.requiredArray("items", 24).map { row ->
                val ref = row.requiredString("track_ref_id", UUID_TEXT_LENGTH).also(::catalogueUuid)
                val sha = row.requiredString("sha256", 64).also { require(SHA256_REGEX.matches(it)) }
                ArtistPortraitCover(ref, sha, row.requiredString("title", 256))
            },
            root["next_offset"]?.jsonPrimitive?.intOrNull?.takeIf { it > offset && it <= 1_000_000 },
            locked = root.optionalString("selected_sha256", 64) != null ||
                root["locked"]?.jsonPrimitive?.booleanOrNull == true,
        )
    }

    internal suspend fun selectArtistPortrait(target: ArtistPortraitTarget, cover: ArtistPortraitCover) {
        catalogueUuid(cover.trackRefId)
        require(SHA256_REGEX.matches(cover.sha256))
        val body = buildJsonObject {
            put("track_ref_id", cover.trackRefId)
            put("sha256", cover.sha256)
        }
        authorizedRaw(Request.Builder().url(artistPortraitUrl(target))
            .put(body.toString().toRequestBody(JSON_MEDIA_TYPE)).build(), expectBody = false)
    }

    private fun artistPortraitUrl(target: ArtistPortraitTarget, action: String = ""): String {
        catalogueUuid(target.id)
        return "$apiBaseUrl/music/discovery/artist-portraits/${target.id}$action?musicbrainz=${target.musicbrainz}"
    }

    private suspend fun catalogueArtwork(path: String, automaticPortrait: Boolean = false): HttpResult {
        val suffix = if (automaticPortrait) "&automatic=true" else ""
        val request = Request.Builder().url("$apiBaseUrl/music/discovery/$path?deferred=true$suffix").get().build()
        val result = artwork(request)
        if (result.status == 202) {
            val seconds = result.headers.entries.firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }
                ?.value?.toLongOrNull()?.coerceIn(1, 6) ?: 2
            throw CatalogArtworkPending(seconds * 1_000L)
        }
        return result
    }

    suspend fun metadataArtwork(refId: String, sha: String): ByteArray {
        requireUuidLike(refId)
        require(SHA256_REGEX.matches(sha))
        val request = Request.Builder().url("$apiBaseUrl/music/user-tracks/$refId/artwork/$sha").get().build()
        return checkNotNull(artwork(request).bytes)
    }

    private suspend fun artwork(request: Request): HttpResult = PlaybackNetworkPriority.current.afterAudio {
        authorizedRaw(request, expectBody = true, binary = true)
    }

    suspend fun publishMusicUpload(refId: String, uploadId: String): String {
        requireUuidLike(refId)
        requireUuidLike(uploadId)
        return musicPost("/music/user-tracks/$refId/publish-upload", buildJsonObject { put("upload_id", uploadId) })
            .requiredString("audio_variant_id", UUID_TEXT_LENGTH)
    }

    override suspend fun searchInternetMusic(query: String, operationId: String, catalogueContextId: String?): InternetMusicSearch =
        internetSearch(query, operationId, catalogueContextId, fromBar = false)

    override suspend fun searchInternetFromBar(query: String, operationId: String): InternetMusicSearch =
        internetSearch(query, operationId, null, fromBar = true)

    override fun internetSearchPages(query: String, operationId: String): Flow<InternetMusicSearch> = channelFlow {
        SearchTiming.mark("flow")
        val body = buildJsonObject { put("query", query); put("operation_id", operationId) }
        val request = Request.Builder()
            .url("$apiBaseUrl/music/internet/search?limit=25&search_bar=true&progressive=true&early_actions=true")
            .header("Accept", "application/x-ndjson, application/json")
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE)).build()
        authorizedRaw(request, expectBody = false, requestClient = SearchTiming.measured(client), onSuccess = { response ->
            val stream = response.contentType()?.subtype == "x-ndjson"
            if (!stream) {
                val root = Json.parseToJsonElement(response.readBoundedUtf8(MAX_RESPONSE_BYTES)).jsonObject
                check(trySend(decodeInternetSearch(root, true)).isSuccess)
            } else {
                val source = response.source()
                var remaining = MAX_RESPONSE_BYTES.toLong()
                var previous = 0
                var complete = false
                while (!complete) {
                    val end = source.indexOf(10.toByte(), 0, remaining)
                    SearchTiming.mark("line")
                    check(end > 0) { "SERVER_RESPONSE_INVALID" }
                    val root = Json.parseToJsonElement(source.readUtf8(end)).jsonObject
                    source.skip(1)
                    remaining -= end + 1
                    complete = root.requiredBoolean("complete")
                    val page = decodeInternetSearch(root, fromBar = true, complete = complete)
                    check(page.id == operationId && (complete || page.candidates.size > previous)) {
                        "SERVER_RESPONSE_INVALID"
                    }
                    previous = page.candidates.size
                    SearchTiming.mark(if (complete) "decoded_final" else "decoded_preview")
                    check(trySend(page).isSuccess)
                }
            }
        })
    }

    override suspend fun internetSearchCover(searchId: String, candidateId: String): ByteArray? {
        requireUuidLike(searchId)
        require(AGENT_CANDIDATE.matches(candidateId))
        val url = "$apiBaseUrl/music/internet/search/$searchId/covers/$candidateId"
        return artwork(Request.Builder().url(url).get().build()).bytes
    }

    private suspend fun internetSearch(query: String, operationId: String, catalogueContextId: String?, fromBar: Boolean): InternetMusicSearch {
        catalogueContextId?.let(::catalogueUuid)
        val scope = if (fromBar) "&search_bar=true" else ""
        val root = musicPost("/music/internet/search?limit=25$scope", buildJsonObject {
            put("query", query); put("operation_id", operationId)
            catalogueContextId?.let { put("catalogue_context_id", it) }
        })
        return decodeInternetSearch(root, fromBar)
    }

    private fun decodeInternetSearch(root: JsonObject, fromBar: Boolean, complete: Boolean = true): InternetMusicSearch {
        check(root.requiredString("contract_version", 40) == "internet-music-v1")
        val searchId = root.requiredString("search_id", UUID_TEXT_LENGTH)
        val rows = root.requiredArray("candidates", 25)
        val candidates = rows.map {
            val id = it.requiredString("candidate_id", 40)
            // Until the final page, only a separate committed receipt enables a selection.
            val actionId = if (fromBar && !complete && AGENT_CANDIDATE.matches(id)) {
                it.optionalString("action_search_id", UUID_TEXT_LENGTH)?.also { receipt ->
                    requireUuidLike(receipt)
                    check(!receipt.equals(searchId, ignoreCase = true)) { "SERVER_RESPONSE_INVALID" }
                }
            } else null
            InternetMusicCandidate(id, it.requiredString("title", 500),
                  it.requiredString("artist", 500), it.requiredString("provider", 40), it.requiredLong("duration_ms"),
                  fromBar && (it["has_cover"] as? JsonPrimitive)?.booleanOrNull == true, actionId)
        }
        if (!fromBar || !complete) return InternetMusicSearch(searchId, candidates, complete)

        // A cover hint is local to this final page. Never follow it through another hint.
        val idCounts = candidates.groupingBy { it.id }.eachCount()
        val eligible = candidates.mapIndexedNotNull { index, candidate ->
            candidate.id.takeIf { id ->
                idCounts[id] == 1 && AGENT_CANDIDATE.matches(id) && rows[index]["has_cover"] == JsonPrimitive(true)
            }
        }.toSet()
        val links = candidates.mapIndexedNotNull { index, candidate ->
            val hint = rows[index]["original_cover_candidate_id"] as? JsonPrimitive
            if (candidate.id in eligible && hint?.isString == true && hint.content in eligible) {
                candidate.id to hint.content
            } else null
        }.toMap()
        val linked = candidates.map { candidate ->
            val original = links[candidate.id]
            if (original != null && original !in links && candidate.id !in links.values) {
                candidate.copy(originalCoverCandidateId = original)
            } else candidate
        }
        return InternetMusicSearch(searchId, linked, complete)
    }

    suspend fun selectInternetMusic(searchId: String, candidateId: String): InternetMusicAcquisition = decodeMusicAcquisition(
        musicPost("/music/internet/acquisitions", buildJsonObject { put("search_id", searchId); put("candidate_id", candidateId) }),
    )

    suspend fun internetMusicStatus(id: String): InternetMusicAcquisition {
        requireUuidLike(id)
        return decodeMusicAcquisition(authorized(Request.Builder().url("$apiBaseUrl/music/internet/acquisitions/$id").get().build()).jsonObject)
    }

    private fun decodeMusicAcquisition(root: JsonObject): InternetMusicAcquisition {
        check(root.requiredString("contract_version", 40) == "internet-music-v1")
        return InternetMusicAcquisition(root.requiredString("acquisition_id", UUID_TEXT_LENGTH), root.requiredString("state", 40),
            root.optionalString("user_track_ref_id", UUID_TEXT_LENGTH), root.optionalString("audio_variant_id", UUID_TEXT_LENGTH))
    }

    suspend fun artistWelcomeStatus(): ArtistWelcomeStatus = ArtistWelcomeStatus.decode(
        authorized(Request.Builder().url("$apiBaseUrl/artist-onboarding").get().build()).jsonObject,
    )

    suspend fun welcomeArtists(parent: String?, query: String, seen: List<String>): List<WelcomeArtist> =
        WelcomeArtist.decode(musicPost("/artist-onboarding/browse", WelcomeArtist.browse(parent, query, seen)))

    suspend fun finishArtistWelcome(selected: List<String>, requireMinimum: Boolean) {
        musicPost("/artist-onboarding/finish", WelcomeArtist.choices(selected, requireMinimum))
    }

    internal suspend fun playlistThemes(titles: JsonObject, readOnly: Boolean): JsonObject =
        musicPost("/artist-onboarding/playlist-themes", buildJsonObject {
            put("titles", titles)
            if (readOnly) put("read_only", true)
        }).getValue("playlists").jsonObject

    internal suspend fun wheelProfile(): JsonObject = try {
        authorized(Request.Builder().url("$apiBaseUrl/artist-onboarding/wheel-profile").get().build()).jsonObject
    } catch (error: IllegalStateException) {
        if (error.message != "SERVER_HTTP_404") throw error
        val artists = savedWelcomeArtists()
        buildJsonObject {
            put("genres", buildJsonObject {})
            put("artists", buildJsonObject { artists.forEach { put(it.name, 1) } })
        }
    }

    suspend fun savedWelcomeArtists(): List<WelcomeArtist> = WelcomeArtist.decode(
        authorized(Request.Builder().url("$apiBaseUrl/artist-onboarding/preferences").get().build()).jsonObject,
    )

    suspend fun updateWelcomeArtists(selected: List<String>) {
        val body = WelcomeArtist.choices(selected, requireMinimum = false).toString().toRequestBody(JSON_MEDIA_TYPE)
        authorized(Request.Builder().url("$apiBaseUrl/artist-onboarding/preferences").put(body).build())
    }

    internal suspend fun yandexArtists(name: String): YandexArtistResults {
        val body = YandexArtistResults.query(name)
        return YandexArtistResults.decode(musicPost("/music/discovery/yandex/artists", body))
    }

    suspend fun startCollection(link: String, favorites: Boolean, operation: String, newCopy: Boolean): ExternalCollection =
        ExternalCollection.decode(musicPost("/collection-imports", ExternalCollection.startBody(link, favorites, operation, newCopy)))

    suspend fun resumeCollection(operation: String): ExternalCollection {
        requireUuidLike(operation)
        return ExternalCollection.decode(musicPost("/collection-imports/$operation/resume", JsonObject(emptyMap())))
    }

    suspend fun confirmCollection(preview: ExternalCollection): ExternalCollection {
        val request = Request.Builder().url("$apiBaseUrl/collection-imports/${preview.operation}/confirm")
            .post(buildJsonObject {
                put("revision", preview.revision)
                preview.selectionKey?.let { put("selection_key", it) }
            }.toString().toRequestBody(JSON_MEDIA_TYPE)).build()
        return try {
            ExternalCollection.decode(authorized(request, requestClient = collectionSaveClient).jsonObject)
        } catch (error: Exception) {
            val ambiguous = error is IOException ||
                (error is ServerFeatureHttpException && (error.status == 408 || error.status >= 500))
            if (!ambiguous) throw error
            // The server can commit a save before the client receives its response.
            val current = try {
                collectionPage(preview.operation, 0)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                throw error
            }
            if (current.state == "SAVED") current else throw error
        }
    }

    suspend fun collectionPage(operation: String, offset: Int): ExternalCollection {
        requireUuidLike(operation)
        require(offset in 0..10000)
        val request = Request.Builder().url("$apiBaseUrl/collection-imports/$operation?offset=$offset").get().build()
        return ExternalCollection.decode(authorized(request).jsonObject)
    }

    suspend fun cancelCollection(operation: String): ExternalCollection {
        requireUuidLike(operation)
        return ExternalCollection.decode(musicPost("/collection-imports/$operation/cancel", JsonObject(emptyMap())))
    }

    suspend fun recentCollections(favoritesOnly: Boolean = false): List<Pair<String, String>> =
        authorized(Request.Builder().url("$apiBaseUrl/collection-imports").get().build()).jsonObject
            .getValue("imports").jsonArray.mapNotNull { it.jsonObject.run {
                if (favoritesOnly && get("action")?.jsonPrimitive?.contentOrNull != "FAVORITES") return@mapNotNull null
                getValue("operation_id").jsonPrimitive.content to getValue("name").jsonPrimitive.content
            } }

    internal suspend fun sharedWaves(): List<SharedWave> =
        waveShareGet(SharedWaveLink.API).requiredArray("shares", 200).map(::decodeSharedWave)

    internal suspend fun issueSharedWave(friend: String, request: Boolean): SharedWave {
        require(SharedWaveLink.isId(friend))
        return decodeSharedWave(musicPost(SharedWaveLink.API, buildJsonObject {
            put("friend_account_id", friend)
            put("action", if (request) "request" else "share")
        }))
    }

    internal suspend fun changeSharedWave(id: String, action: String): SharedWave? {
        require(SharedWaveLink.isId(id) && action in setOf("approve", "decline", "revoke"))
        val result = musicPost(SharedWaveLink.API + "/$id/change", buildJsonObject { put("action", action) })
        return if (action == "approve") decodeSharedWave(result) else null
    }

    internal fun sharedWaveUrl(id: String): String {
        require(SharedWaveLink.isId(id))
        return apiBaseUrl + SharedWaveLink.API + "/open/$id"
    }

    internal suspend fun sharedWaveOwner(id: String): String {
        require(SharedWaveLink.isId(id))
        return waveShareGet(SharedWaveLink.API + "/$id").requiredString("owner_display_name", 120)
    }

    internal suspend fun sharedWaveTracks(id: String): List<SharedWaveTrack> {
        require(SharedWaveLink.isId(id))
        val root = authorized(emptyPost(SharedWaveLink.API + "/$id/play")).jsonObject
        return root.requiredArray("items", MAX_RECOMMENDATION_ITEMS).map {
            SharedWaveTrack(it.waveShareId("recording_id"), it.waveShareFlag("vault"))
        }.also { items -> require(items.distinctBy(SharedWaveTrack::recordingId).size == items.size) }
    }

    private suspend fun waveShareGet(path: String) =
        authorized(Request.Builder().url(apiBaseUrl + path).get().build()).jsonObject

    private fun decodeSharedWave(value: JsonObject): SharedWave = SharedWave(
        id = value.waveShareId("share_id"),
        friendAccountId = value.waveShareId("friend_account_id"),
        owner = value.waveShareFlag("owner"),
        active = when (value.requiredString("state", MAX_SHORT_TEXT)) {
            "ACTIVE" -> true
            "REQUESTED" -> false
            else -> error("SERVER_RESPONSE_INVALID")
        },
        expiresAt = Instant.parse(value.requiredString("expires_at", MAX_TIMESTAMP_TEXT)),
    )

    private fun JsonObject.waveShareId(key: String): String =
        requiredString(key, UUID_TEXT_LENGTH).also { require(SharedWaveLink.isId(it)) }

    private fun JsonObject.waveShareFlag(key: String): Boolean =
        (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            ?: error("SERVER_RESPONSE_INVALID")

    suspend fun publishPlaylist(snapshot: JsonObject): String {
        val result = musicPost("/playlist-shares", snapshot)
        val token = java.util.UUID.fromString(result.getValue("token").jsonPrimitive.content)
        return "$apiBaseUrl/playlist-shares/$token"
    }

    internal fun isMusicShareOrigin(link: MusicShareLink): Boolean {
        val configured = apiBaseUrl.toHttpUrl()
        return link.web.scheme == configured.scheme && link.web.host == configured.host &&
            link.web.port == configured.port
    }

    internal suspend fun publishMusicShare(snapshot: JsonObject): String {
        require(apiBaseUrl.toHttpUrl().isHttps)
        val result = musicPost("/music-shares", snapshot)
        val token = result.getValue("token").jsonPrimitive.content
        return MusicShareLink.fromPublished(apiBaseUrl, token).web.toString()
    }

    suspend fun openPlaylistLink(value: String): PlaylistImportFile {
        val url = value.trim().toHttpUrl()
        val configured = apiBaseUrl.toHttpUrl()
        val sameServer = url.scheme == configured.scheme && url.host == configured.host && url.port == configured.port
        require((sameServer || url.isHttps) && url.username.isEmpty() && url.password.isEmpty() &&
            url.query == null && url.fragment == null)
        val path = url.encodedPath.trimEnd('/').removeSuffix("/file")
        val token = java.util.UUID.fromString(path.substringAfterLast('/')).toString()
        require(path.endsWith("/api/v1/playlist-shares/$token"))
        val document = client.newCall(Request.Builder().url(url.newBuilder().encodedPath("$path/file").build())
            .get().build()).readCancellable { response ->
            require(response.isSuccessful)
            SharedPlaylist.decode(response.body.readBoundedBytes(SharedPlaylist.MAX_FILE_BYTES))
        }
        require(document.token == token)
        val copy = PlaylistImportFile(document)
        return if (sameServer && path == configured.encodedPath + "/playlist-shares/$token") copy
            else copy.copy(shareToken = null, tracks = copy.tracks.map { it.copy(recordingId = null) })
    }

    private suspend fun musicPost(path: String, body: JsonObject): JsonObject = authorized(Request.Builder()
        .url(apiBaseUrl + path).post(body.toString().toRequestBody(JSON_MEDIA_TYPE)).build()).jsonObject

    override suspend fun discoverMusic(query: String, kind: InternetMetadataDiscoveryKind,
        limit: Int, offset: Int): InternetMetadataDiscoveryPage {
        val normalized = query.trim()
        require(normalized.isNotEmpty() && normalized.length <= 200)
        require(limit in 1..50 && offset in 0..1000)
        val url = "$apiBaseUrl/music/discovery/search".toHttpUrl().newBuilder()
            .addQueryParameter("q", normalized).addQueryParameter("kind", kind.wireValue)
            .addQueryParameter("limit", limit.toString()).addQueryParameter("offset", offset.toString()).build()
        return discoveryPage(Request.Builder().url(url).get().build())
    }

    internal suspend fun discoveryArtistIdentity(name: String): String? {
        val url = "$apiBaseUrl/music/discovery/artist-identity".toHttpUrl().newBuilder()
            .addQueryParameter("name", name.take(500)).build()
        val response = authorized(Request.Builder().url(url).get().build()).jsonObject
        check("artist_mbid" in response) { "SERVER_RESPONSE_INVALID" }
        return response.optionalString("artist_mbid", UUID_TEXT_LENGTH)?.let(::catalogueUuid)
    }

    override suspend fun discoveryArtistReleases(id: String, limit: Int, offset: Int): InternetMetadataDiscoveryPage =
        discoveryTracks("artists", id, limit, offset, "releases")

    override suspend fun discoveryArtistTracks(id: String, limit: Int, offset: Int): InternetMetadataDiscoveryPage =
        discoveryTracks("artists", id, limit, offset)

    override suspend fun discoveryReleaseTracks(id: String, limit: Int, offset: Int): InternetMetadataDiscoveryPage =
        discoveryTracks("releases", id, limit, offset)

    suspend fun albumTracklist(mbid: String?, discogsId: String?, title: String?, artist: String?, year: String?): AlbumTracklist =
        decodeAlbumTracklist(albumTracklistDocument(mbid, discogsId, title, artist, year))

    suspend fun albumTracklistDocument(mbid: String?, discogsId: String?, title: String?, artist: String?, year: String?): JsonObject {
        val url = "$apiBaseUrl/music/discovery/album-tracklist".toHttpUrl().newBuilder()
        mbid?.let { url.addQueryParameter("mbid", it) }
        discogsId?.let { url.addQueryParameter("discogs_id", it) }
        title?.let { url.addQueryParameter("title", it.take(500)) }
        artist?.let { url.addQueryParameter("artist", it.take(500)) }
        year?.let { url.addQueryParameter("year", it) }
        return authorized(Request.Builder().url(url.build()).get().build(), requestClient = albumTracklistClient).jsonObject
    }

    private suspend fun discoveryTracks(collection: String, id: String, limit: Int, offset: Int, resource: String = "tracks"): InternetMetadataDiscoveryPage {
        catalogueUuid(id)
        require(limit in 1..50 && offset in 0..1_000_000)
        val url = "$apiBaseUrl/music/discovery/$collection/$id/$resource".toHttpUrl().newBuilder()
            .addQueryParameter("limit", limit.toString()).addQueryParameter("offset", offset.toString()).build()
        return discoveryPage(Request.Builder().url(url).get().build(), artistPage = collection == "artists")
    }

    private suspend fun discoveryPage(request: Request, artistPage: Boolean = false): InternetMetadataDiscoveryPage {
        var attempts = 0
        while (true) {
            try {
                val body = authorizedRaw(request, expectBody = true).body ?: error("SERVER_RESPONSE_INVALID")
                return InternetMetadataDiscoveryCodec.decode(body)
            } catch (failure: ServerFeatureHttpException) {
                val busy = failure.errorCode in setOf("music_discovery_busy", "music_catalogue_busy")
                val transientArtistRead = artistPage && failure.status == 503 &&
                    failure.errorCode == "music_discovery_unavailable" && failure.retryable == true
                // OkHttp already retried a 503 with Retry-After: 0 inside this call.
                if (artistPage && failure.retriedByClient) throw failure
                if (failure.retryable == false || attempts >= 2 ||
                    (!busy && !(transientArtistRead && attempts == 0))) throw failure
                attempts++
                // Keep the existing backoff budget. A longer cooldown must not cause an early retry.
                val wait = if (artistPage) failure.retryAfterMs ?: (attempts * 2_000L) else attempts * 2_000L
                if (wait > 4_000L) throw failure
                kotlinx.coroutines.delay(wait)
            }
        }
    }

    suspend fun catalogDownloadPreview(operation: String, kind: String, id: String, alternatives: Boolean,
        deepCheck: Boolean = false): JsonObject {
        catalogueUuid(operation)
        catalogueUuid(id)
        return musicPost("/music/discovery/downloads/preview", buildJsonObject {
            put("operation_id", operation); put("target_kind", kind); put("entity_id", id); put("alternatives", alternatives)
            if (deepCheck) put("deep_check", true)
        })
    }

    suspend fun catalogDownload(operation: String, action: String): JsonObject {
        catalogueUuid(operation)
        val path = "/music/discovery/downloads/$operation"
        return when (action) {
            "status" -> authorized(Request.Builder().url(apiBaseUrl + path).get().build()).jsonObject
            "start", "advance", "pause", "resume", "cancel" -> musicPost("$path/$action", buildJsonObject {})
            else -> error("Unknown catalogue operation")
        }
    }

    internal suspend fun artistSubscription(
        artist: String, subscribe: Boolean? = null, expected: String? = null,
    ): String? {
        val id = catalogueUuid(artist)
        val request = Request.Builder().url("$apiBaseUrl/music/discovery/artist-subscriptions/$id")
        if (subscribe != null) {
            val command = buildJsonObject {
                put("subscribed", subscribe)
                if (!subscribe) put("expected", catalogueUuid(requireNotNull(expected)))
            }
            request.put(command.toString().toRequestBody(JSON_MEDIA_TYPE))
        }
        val response = authorized(request.build()).jsonObject
        require(response.getValue("artist_mbid") == JsonPrimitive(id))
        val current = response.getValue("subscription_id")
        val version = if (current == JsonNull) null else catalogueUuid(current.jsonPrimitive.content)
        require(subscribe == null || subscribe == (version != null))
        return version
    }

    internal suspend fun subscribedArtists(): List<String> = releaseArtistPages(false).keys.toList()

    /** Confirmed MusicBrainz IDs only. Listening is never a write to the follow list. */
    internal suspend fun releaseAudience(): Map<String, Boolean> = releaseArtistPages(true)

    private suspend fun releaseArtistPages(includeListening: Boolean): Map<String, Boolean> {
        val result = linkedMapOf<String, Boolean>()
        val path = if (includeListening) "artist-release-audience" else "artist-subscriptions"
        var after: String? = null
        var previous = ""
        do {
            val url = "$apiBaseUrl/music/discovery/$path".toHttpUrl().newBuilder()
            after?.let { url.addQueryParameter("after", it) }
            val response = authorized(Request.Builder().url(url.build()).build()).jsonObject
            val page = response.getValue("artists").jsonArray
            require(page.size <= 100)
            for (entry in page) {
                val artist = if (includeListening) entry.jsonObject else null
                val id = catalogueUuid((artist?.getValue("artist_mbid") ?: entry).jsonPrimitive.content)
                require(id > previous)
                previous = id
                result[id] = if (artist == null) true else {
                    val flag = artist.getValue("subscribed").jsonPrimitive
                    require(!flag.isString)
                    requireNotNull(flag.booleanOrNull)
                }
            }
            val cursor = response.getValue("next")
            after = if (cursor == JsonNull) null else catalogueUuid(cursor.jsonPrimitive.content)
            require(after == null || (page.size == 100 && after == previous))
        } while (after != null)
        return result
    }

    suspend fun artistOverview(artistId: String, baseline: String?): JsonObject {
        catalogueUuid(artistId)
        val url = "$apiBaseUrl/music/discovery/artists/$artistId/overview".toHttpUrl().newBuilder()
        if (baseline != null) url.addQueryParameter("baseline", catalogueUuid(baseline))
        return authorized(Request.Builder().url(url.build()).get().build()).jsonObject
    }

    suspend fun artistRanking(artistId: String, name: String? = null, country: String? = null, note: String? = null): JsonObject {
        catalogueUuid(artistId)
        val url = "$apiBaseUrl/music/discovery/library-artists/$artistId/ranking".toHttpUrl().newBuilder()
        name?.let { url.addQueryParameter("name", it) }
        country?.let { url.addQueryParameter("country", it) }
        note?.let { url.addQueryParameter("note", it) }
        val result = authorized(Request.Builder().url(url.build()).get().build()).jsonObject
        check(result.requiredString("source", 30) == "ListenBrainz")
        return result
    }

    override suspend fun catalogueTrackReference(contextId: String): CatalogueTrackReference {
        catalogueUuid(contextId)
        val root = musicPost("/music/discovery/contexts/$contextId/track-reference", buildJsonObject {})
        return decodeCatalogueReference(root)
    }

    internal suspend fun catalogDownloadFiles(operation: String, offset: Int): CatalogDevicePage {
        catalogueUuid(operation)
        val root = musicPost("/music/discovery/downloads/$operation/device-files?offset=$offset", buildJsonObject {})
        val files = root.getValue("files").jsonArray.map { value ->
            val file = value.jsonObject
            decodeCatalogueReference(file) to catalogueUuid(file.requiredString("audio_variant_id", UUID_TEXT_LENGTH))
        }
        val unavailable = root.getValue("unavailable").jsonArray.size
        val next = root.getValue("next_offset").jsonPrimitive.intOrNull
        check(files.size + unavailable <= 50 && (next == null || next == offset + 50))
        return CatalogDevicePage(files, unavailable, next)
    }

    private fun decodeCatalogueReference(root: JsonObject): CatalogueTrackReference =
        CatalogueTrackReference(catalogueUuid(root.requiredString("user_track_ref_id", UUID_TEXT_LENGTH)),
            root.requiredLong("row_version"), root.optionalString("recording_id", UUID_TEXT_LENGTH)?.let(::catalogueUuid),
            root.requiredString("title", 2000), root.optionalString("artist", 2000), root.optionalString("album", 2000),
            root["duration_ms"]?.jsonPrimitive?.longOrNull, root.requiredString("resolution_status", 80))

    override suspend fun createMusicCatalogueContext(selection: MusicCatalogueContextRequest): MusicCatalogueContext {
        val request = Request.Builder().url("$apiBaseUrl/music/discovery/contexts")
            .post(selection.document().toString().toRequestBody(JSON_MEDIA_TYPE)).build()
        val receipt = MusicCatalogueContextCodec.decode(authorizedRaw(request, expectBody = true).body ?: error("SERVER_RESPONSE_INVALID"))
        check(receipt.matches(selection)) { "SERVER_RESPONSE_INVALID" }
        return receipt
    }

    suspend fun librarySnapshot(limit: Int = 50): RemoteLibrarySnapshot {
        require(limit in 1..100)
        val entries = page("/library/entries", limit).map { value ->
            RemoteLibraryEntry(
                libraryEntryId = value.requiredString("library_entry_id", UUID_TEXT_LENGTH),
                userTrackRefId = value.requiredString("user_track_ref_id", UUID_TEXT_LENGTH),
                source = value.requiredString("source", MAX_SHORT_TEXT),
                availabilityStatus = value.requiredString("availability_status", MAX_SHORT_TEXT),
                rowVersion = value.requiredLong("row_version"),
            )
        }
        val playlists = page("/library/playlists", limit).map { value ->
            RemotePlaylist(
                playlistId = value.requiredString("playlist_id", UUID_TEXT_LENGTH),
                name = value.requiredString("name", MAX_DISPLAY_TEXT),
                description = value.optionalString("description", MAX_DISPLAY_TEXT),
                rowVersion = value.requiredLong("row_version"),
            )
        }
        return RemoteLibrarySnapshot(entries, playlists, historyPage(limit).items)
    }

    suspend fun historyPage(limit: Int, cursor: String? = null): RemoteHistoryPage {
        require(limit in 1..100)
        val url = "$apiBaseUrl/library/history".toHttpUrl().newBuilder()
            .addQueryParameter("limit", limit.toString())
            .apply { if (cursor != null) addQueryParameter("cursor", cursor) }
            .build()
        val response = authorized(Request.Builder().url(url).get().build()).jsonObject
        val history = response.requiredArray("items", limit).map { value ->
            RemoteHistoryEntry(
                listeningEventId = value.requiredString("listening_event_id", UUID_TEXT_LENGTH),
                userTrackRefId = value.requiredString("user_track_ref_id", UUID_TEXT_LENGTH),
                recordingId = value.optionalString("recording_id", UUID_TEXT_LENGTH),
                playedMs = value.requiredLong("played_ms"),
                eventOrigin = value.requiredString("event_origin", MAX_SHORT_TEXT),
                startedAt = Instant.parse(value.requiredString("started_at", MAX_TIMESTAMP_TEXT)),
            )
        }
        return RemoteHistoryPage(history, response.optionalString("next_cursor", 200))
    }

    suspend fun searchLibrary(query: String, limit: Int = 50, kind: LibrarySearchKind = LibrarySearchKind.All, includeCatalog: Boolean = false): List<RemoteLibraryEntry> =
        searchLibraryPage(query, limit, kind, includeCatalog).items

    suspend fun searchLibraryPage(query: String, limit: Int, kind: LibrarySearchKind,
        includeCatalog: Boolean, cursor: String? = null): RemoteLibrarySearchPage {
        val normalized = query.trim()
        require(normalized.isNotEmpty() && normalized.length <= 200)
        require(limit in 1..100)
        val url = "$apiBaseUrl/library/search".toHttpUrl().newBuilder()
            .addQueryParameter("q", normalized)
            .addQueryParameter("kind", kind.wireValue)
            .apply {
                if (includeCatalog) {
                    addQueryParameter("include_catalog", "true")
                    addQueryParameter("paged", "true")
                    if (cursor != null) addQueryParameter("cursor", cursor)
                }
            }
            .addQueryParameter("limit", limit.toString())
            .build()
        val response = authorized(Request.Builder().url(url).get().build()).jsonObject
        val items = response.requiredArray("items", limit)
            .map { value ->
                val catalogId = value.optionalString("catalog_id", UUID_TEXT_LENGTH)
                RemoteLibraryEntry(
                    libraryEntryId = catalogId ?: value.requiredString("library_entry_id", UUID_TEXT_LENGTH),
                    catalogId = catalogId,
                    recordingId = value.optionalString("recording_id", UUID_TEXT_LENGTH),
                    title = value.optionalString("title", MAX_DISPLAY_TEXT),
                    artist = value.optionalString("artist", MAX_DISPLAY_TEXT),
                    album = value.optionalString("album", MAX_DISPLAY_TEXT),
                    durationMs = (value["duration_ms"] as? JsonPrimitive)?.longOrNull,
                    userTrackRefId = value.requiredString("user_track_ref_id", UUID_TEXT_LENGTH),
                    source = value.requiredString("source", MAX_SHORT_TEXT),
                    availabilityStatus = value.requiredString("availability_status", MAX_SHORT_TEXT),
                    rowVersion = value.requiredLong("row_version"),
                )
            }
        return RemoteLibrarySearchPage(items, response.optionalString("next_cursor", 2048))
    }

    suspend fun prepareCatalogPlayback(ids: List<String>): Set<String> {
        require(ids.size in 1..100)
        val response = musicPost("/library/search/playback", buildJsonObject {
            put("publications", JsonArray(ids.map(::JsonPrimitive)))
        })
        return response.getValue("refs").jsonArray.also { require(it.size <= ids.size) }
            .mapTo(mutableSetOf()) { it.jsonPrimitive.content }
    }

    /** Reads the Web-admin decision for the authenticated device; the app cannot mutate it. */
    suspend fun developerModeEnabled(): Boolean = authorized(
        Request.Builder().url("$apiBaseUrl/profile/developer-mode").get().build(),
    ).jsonObject.requiredBoolean("enabled")

    /** Resolves only an owner-authorized stable Variant ID; URLs and credentials stay runtime-only. */
    suspend fun playbackVariantId(serverUserTrackRefId: String): String? {
        requireUuidLike(serverUserTrackRefId)
        val root = try {
            authorized(
                Request.Builder()
                    .url("$apiBaseUrl/vault/user-tracks/$serverUserTrackRefId/playback-variant")
                    .get()
                    .build(),
            ).jsonObject
        } catch (error: IllegalStateException) {
            if (error.message == "SERVER_HTTP_404") return null
            throw error
        }
        return root.requiredString("audio_variant_id", UUID_TEXT_LENGTH).also(::requireUuidLike)
    }

    suspend fun startImport(
        payload: ByteArray,
        format: String,
        materialize: Boolean,
    ): RemoteImportStart {
        require(payload.isNotEmpty() && payload.size <= MAX_IMPORT_BYTES)
        require(format in setOf("CSV", "JSON", "HTML"))
        val url = "$apiBaseUrl/imports".toHttpUrl().newBuilder()
            .addQueryParameter("format", format)
            .addQueryParameter("schema_version", "1")
            .addQueryParameter("mode", if (materialize) "MATERIALIZE" else "LIBRARY_ONLY")
            .build()
        val root = authorized(
            Request.Builder()
                .url(url)
                .post(payload.toRequestBody("application/octet-stream".toMediaType()))
                .build(),
        ).jsonObject
        return RemoteImportStart(
            importJobId = root.requiredString("import_job_id", UUID_TEXT_LENGTH),
            deliveryJobId = root.requiredString("delivery_job_id", UUID_TEXT_LENGTH),
            replayed = root.requiredBoolean("replayed"),
        )
    }

    suspend fun importReport(importJobId: String, after: String? = null): RemoteImportReport {
        requireUuidLike(importJobId)
        val url = "$apiBaseUrl/imports/$importJobId".toHttpUrl().newBuilder()
            .addQueryParameter("limit", MAX_IMPORT_REPORT_ENTRIES.toString())
            .apply { after?.let { require(it.length <= 1_000); addQueryParameter("after", it) } }
            .build()
        return decodeImportReport(authorized(Request.Builder().url(url).get().build()).jsonObject)
    }

    suspend fun cancelImport(importJobId: String) {
        requireUuidLike(importJobId)
        authorized(emptyPost("/imports/$importJobId/cancel"))
    }

    suspend fun resumeImport(importJobId: String): RemoteImportStart {
        requireUuidLike(importJobId)
        val root = authorized(emptyPost("/imports/$importJobId/resume")).jsonObject
        return RemoteImportStart(
            root.requiredString("import_job_id", UUID_TEXT_LENGTH),
            root.requiredString("delivery_job_id", UUID_TEXT_LENGTH),
            root.requiredBoolean("replayed"),
        )
    }

    suspend fun reviewImport(
        importJobId: String,
        entry: RemoteImportEntry,
        action: String,
        selectedRank: Int? = null,
    ) {
        requireUuidLike(importJobId)
        requireUuidLike(entry.importEntryId)
        val predecessor = requireNotNull(entry.decisionId) { "SERVER_IMPORT_DECISION_REQUIRED" }
        require(action in setOf("ACCEPT", "REJECT", "KEEP_UNRESOLVED", "CREATE_RECORDING"))
        require(selectedRank == null || selectedRank in 1..100)
        val body = buildJsonObject {
            put("predecessor_decision_id", predecessor)
            put("action", action)
            put("selected_rank", selectedRank?.let(::JsonPrimitive) ?: JsonNull)
            put("idempotency_key", "android:${entry.importEntryId}:$predecessor:$action:${selectedRank ?: 0}")
        }.toString()
        authorized(
            Request.Builder()
                .url("$apiBaseUrl/imports/$importJobId/entries/${entry.importEntryId}/review")
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build(),
        )
    }

    suspend fun createVaultUpload(
        recordingId: String,
        expectedSize: Long,
        declaredSha256: String,
        idempotencyKey: String,
    ): VaultUploadResult {
        requireUuidLike(recordingId)
        require(expectedSize in 1..MAX_UPLOAD_BYTES)
        require(SHA256_REGEX.matches(declaredSha256))
        require(idempotencyKey.isNotBlank() && idempotencyKey.length <= 200)
        return createUpload(recordingId, expectedSize, declaredSha256, idempotencyKey)
    }

    suspend fun vaultUploadStatus(uploadId: String): VaultUploadResult {
        requireUuidLike(uploadId)
        return decodeUpload(
            authorized(Request.Builder().url("$apiBaseUrl/vault/uploads/$uploadId").get().build()).jsonObject,
        )
    }

    internal suspend fun openUploadAdmission(
        context: android.content.Context,
        binding: String,
        intentId: String,
        uploadId: String,
        onWait: () -> Unit,
    ): VaultPlaybackAdmission.Lease? {
        var rejected: Long? = null
        while (true) {
            beforeResourceRequest()
            val access = if (rejected == null) sessionCredentials.access(profileId)
                else sessionCredentials.refreshAfterRejection(profileId, rejected)
            try {
                return VaultPlaybackAdmission.openTransfer(
                    context, profileId.value, serverRoot, binding, access.token.toString(StandardCharsets.UTF_8),
                    VaultPlaybackAdmission.Purpose.UPLOAD_INTENT, intentId, uploadId, onWait,
                )
            } catch (error: VaultPlaybackAdmission.Rejected) {
                if (error.status != 401 || rejected != null) throw ServerFeatureHttpException.from(error.status, null)
                rejected = access.generation
            } finally {
                access.close()
            }
        }
    }

    internal suspend fun appendVaultUpload(
        uploadId: String,
        offset: Long,
        chunkIndex: Long,
        chunk: ByteArray,
        admission: VaultPlaybackAdmission.Lease? = null,
        freshConnection: Boolean = false,
    ): Long {
        requireUuidLike(uploadId)
        require(offset >= 0 && chunkIndex >= 0 && chunk.isNotEmpty() && chunk.size <= MAX_UPLOAD_CHUNK_BYTES)
        return appendUpload(uploadId, offset, chunkIndex, chunk, admission, freshConnection)
    }

    suspend fun completeVaultUpload(uploadId: String): VaultUploadResult {
        requireUuidLike(uploadId)
        return completeUpload(uploadId)
    }

    suspend fun cancelVaultUpload(uploadId: String) {
        requireUuidLike(uploadId)
        authorized(
            Request.Builder().url("$apiBaseUrl/vault/uploads/$uploadId").delete().build(),
            expectBody = false,
        )
    }

    suspend fun recommendations(limit: Int = 25, wave: PersonalWaveSession? = null): ServerRecommendationResult =
        recommendationRequest(limit, wave)

    internal suspend fun startWave(wave: PersonalWaveSession): ServerRecommendationResult =
        recommendationRequest(50, wave)

    internal suspend fun continueWave(
        wave: PersonalWaveSession,
        excludedRecordingIds: List<String>,
    ): ServerRecommendationResult = recommendationRequest(50, wave, excludedRecordingIds)

    suspend fun homeRecommendations(limit: Int = 25): ServerRecommendationResult {
        require(limit in 1..100)
        val body = recommendationBody(limit)
        val root = authorized(
            Request.Builder().url("$apiBaseUrl/home").post(body.toRequestBody(JSON_MEDIA_TYPE)).build(),
        ).jsonObject
        val requestId = root.requiredString("recommendation_request_id", UUID_TEXT_LENGTH)
        val items = root.requiredArray("sections", MAX_RECOMMENDATION_SECTIONS).flatMap { section ->
            section.requiredArray("items", limit).map(::decodeRecommendationItem)
        }.take(limit)
        return ServerRecommendationResult(requestId, "served", items)
    }

    suspend fun exactRecommendationReplay(requestId: String): ServerRecommendationResult {
        requireUuidLike(requestId)
        return decodeRecommendationResult(
            authorized(Request.Builder().url("$apiBaseUrl/recommendations/$requestId").get().build()).jsonObject,
        )
    }

    suspend fun algorithmicRecommendationReplay(requestId: String): ServerRecommendationResult {
        requireUuidLike(requestId)
        return decodeRecommendationResult(authorized(emptyPost("/recommendations/$requestId/replay")).jsonObject)
    }

    suspend fun discoveryAutomationSnapshot(): RemoteDiscoverySnapshot {
        val root = authorized(
            Request.Builder().url("$apiBaseUrl/discovery/automation/snapshot").get().build(),
        ).jsonObject
        root.requireDiscoveryContract()
        return RemoteDiscoverySnapshot(
            policies = root.requiredArray("policies", MAX_DISCOVERY_POLICIES).map(::decodeDiscoveryPolicy),
            runs = root.requiredArray("runs", MAX_DISCOVERY_RUNS).map(::decodeDiscoveryRun),
        )
    }

    suspend fun discoveryCandidates(runId: String): List<RemoteDiscoveryCandidate> {
        requireUuidLike(runId)
        val root = authorized(
            Request.Builder()
                .url("$apiBaseUrl/discovery/automation/runs/$runId/candidates")
                .get()
                .build(),
        ).jsonObject
        root.requireDiscoveryContract()
        return root.requiredArray("candidates", MAX_DISCOVERY_CANDIDATES).map(::decodeDiscoveryCandidate)
    }

    suspend fun setDiscoveryPolicy(command: DiscoveryPolicyCommand, operationId: String) {
        requireUuidLike(command.canonicalArtistId)
        requireUuidLike(operationId)
        require(command.providerArtistId.matches(Regex("[0-9]{1,20}")))
        require(command.discoveryMode in setOf("DISABLED", "MANUAL_ONLY", "SCHEDULED"))
        require(command.importMode in setOf("REVIEW_REQUIRED", "AUTO_IMPORT"))
        require(command.expectedRevision == null || command.expectedRevision >= 1)
        val body = buildJsonObject {
            put("contract_version", DISCOVERY_CONTRACT_VERSION)
            put("schema_version", 1)
            put("operation_id", operationId)
            put("action", "SET_ARTIST_POLICY")
            put("canonical_artist_id", command.canonicalArtistId)
            put("provider_artist_id", command.providerArtistId)
            put("discovery_mode", command.discoveryMode)
            put("import_mode", command.importMode)
            put("automation_enabled", command.discoveryMode == "SCHEDULED")
            put("expected_policy_revision", command.expectedRevision?.let(::JsonPrimitive) ?: JsonNull)
            put(
                "consequence_confirmation",
                if (command.importMode == "AUTO_IMPORT") JsonPrimitive(AUTO_IMPORT_CONFIRMATION) else JsonNull,
            )
        }.toString()
        discoveryCommand(body)
    }

    suspend fun startDiscovery(policyId: String, operationId: String) {
        requireUuidLike(policyId)
        requireUuidLike(operationId)
        discoveryCommand(
            buildJsonObject {
                put("contract_version", DISCOVERY_CONTRACT_VERSION)
                put("schema_version", 1)
                put(
                    "operation_id",
                    operationId,
                )
                put("action", "START_DISCOVERY")
                put("policy_id", policyId)
            }.toString(),
        )
    }

    suspend fun actOnDiscoveryCandidate(candidateId: String, action: String, operationId: String) {
        requireUuidLike(candidateId)
        requireUuidLike(operationId)
        require(action in setOf("SELECT_CANDIDATE", "RETRY_CANDIDATE", "IGNORE_CANDIDATE"))
        discoveryCommand(
            buildJsonObject {
                put("contract_version", DISCOVERY_CONTRACT_VERSION)
                put("schema_version", 1)
                put(
                    "operation_id",
                    operationId,
                )
                put("action", action)
                put("candidate_id", candidateId)
            }.toString(),
        )
    }

    suspend fun logout() {
        sessionAction(emptyPost("/auth/logout"))
    }

    suspend fun logoutAll() {
        sessionAction(emptyPost("/auth/logout-all"))
    }

    suspend fun revokeDevice(deviceId: String) {
        requireUuidLike(deviceId)
        sessionAction(emptyPost("/devices/$deviceId/revoke"))
    }

    private suspend fun sessionAction(request: Request) {
        try {
            authorized(request, expectBody = false)
        } catch (_: SessionRequiredException) {
            // The server already considers this local credential unusable.
        } catch (error: IllegalStateException) {
            if (error.message != "SERVER_HTTP_401") throw error
        }
        credentials.clear(profileId)
    }

    private suspend fun page(path: String, limit: Int): List<JsonObject> {
        val url = "$apiBaseUrl$path".toHttpUrl().newBuilder()
            .addQueryParameter("limit", limit.toString())
            .build()
        return authorized(Request.Builder().url(url).get().build()).jsonObject.requiredArray("items", limit)
    }

    private suspend fun recommendationRequest(
        limit: Int,
        wave: PersonalWaveSession?,
        excludedRecordingIds: List<String>? = null,
    ): ServerRecommendationResult = WaveRequests.run(profileId) {
        require(limit in 1..100)
        // P11 has no wave_session capability. Keep the calendar on the device.
        val root = authorized(
            Request.Builder().url("$apiBaseUrl/recommendations")
                .post(recommendationBody(limit, wave, excludedRecordingIds).toRequestBody(JSON_MEDIA_TYPE))
                .build(),
            // Let the wave deadline cover the full ranking request, including the first response byte.
            requestClient = if (wave?.unfamiliarOnly == true) {
                client.newBuilder().readTimeout(Duration.ofMillis(PersonalWaveFetch.UNFAMILIAR_TIMEOUT_MS)).build()
            } else client,
        ).jsonObject
        if (wave != null) {
            if (wave.unfamiliarOnly) {
                require(root["unfamiliar_only"] == JsonPrimitive(true)) { "SERVER_RESPONSE_INVALID" }
            }
            val requestId = root.requiredString("recommendation_request_id", UUID_TEXT_LENGTH)
            require(root.requiredArray("items", limit).all {
                it.requiredString("recommendation_request_id", UUID_TEXT_LENGTH) == requestId
            }) { "SERVER_RESPONSE_INVALID" }
        }
        decodeRecommendationResult(root)
    }

    private fun recommendationBody(
        limit: Int, wave: PersonalWaveSession? = null,
        excludedRecordingIds: List<String>? = null,
    ): String = buildJsonObject {
        put("context", wave?.mode ?: "GENERAL")
        put("limit", limit)
        put("exploration", 0.2)
        put("seed", wave?.seed ?: 0)
        put("pipeline_key", "cpu-baseline")
        put("pipeline_version", JsonNull)
        put("shadow", false)
        if (wave?.unfamiliarOnly == true) put("unfamiliar_only", true)
        if (!excludedRecordingIds.isNullOrEmpty()) {
            put("exclude_recording_ids", JsonArray(excludedRecordingIds.map(::JsonPrimitive)))
        }
    }.toString()

    private fun decodeRecommendationResult(root: JsonObject): ServerRecommendationResult =
        ServerRecommendationResult(
            requestId = root.requiredString("recommendation_request_id", UUID_TEXT_LENGTH),
            replay = root.requiredString("replay", MAX_SHORT_TEXT),
            items = root.requiredArray("items", MAX_RECOMMENDATION_ITEMS).map(::decodeRecommendationItem),
        )

    private fun decodeRecommendationItem(value: JsonObject): ServerRecommendationItem = ServerRecommendationItem(
        recordingId = value.requiredString("recording_id", UUID_TEXT_LENGTH),
        sourceRank = value.requiredInt("source_rank"),
        score = value.requiredDouble("score"),
        reasonCode = value.requiredString("reason_code", MAX_SHORT_TEXT),
        section = value.requiredString("section", MAX_SHORT_TEXT),
        frequentWaveSkips = (value["reason_codes"] as? JsonArray)?.contains(JsonPrimitive("FREQUENT_WAVE_SKIPS")) == true,
        confirmedVariation = (value["reason_codes"] as? JsonArray)?.contains(JsonPrimitive(LIKED_ORIGINAL_VERSION)) == true,
    )

    private suspend fun discoveryCommand(body: String) {
        authorized(
            Request.Builder()
                .url("$apiBaseUrl/discovery/automation/commands")
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build(),
        ).jsonObject.requireDiscoveryContract()
    }

    private fun JsonObject.requireDiscoveryContract() {
        require(requiredString("contract_version", MAX_SHORT_TEXT) == DISCOVERY_CONTRACT_VERSION) {
            "SERVER_RESPONSE_INVALID"
        }
        require(requiredInt("schema_version") == 1) { "SERVER_RESPONSE_INVALID" }
    }

    private fun decodeDiscoveryPolicy(value: JsonObject) = RemoteDiscoveryPolicy(
        policyId = value.requiredString("policy_id", UUID_TEXT_LENGTH),
        canonicalArtistId = value.requiredString("canonical_artist_id", UUID_TEXT_LENGTH),
        providerArtistId = value.requiredString("provider_artist_id", 20),
        discoveryMode = value.requiredString("discovery_mode", MAX_SHORT_TEXT),
        importMode = value.requiredString("import_mode", MAX_SHORT_TEXT),
        automationEnabled = value.requiredBoolean("automation_enabled"),
        revision = value.requiredInt("revision"),
        lastCheckedAt = value.optionalString("last_checked_at", MAX_TIMESTAMP_TEXT),
        nextEligibleAt = value.optionalString("next_eligible_at", MAX_TIMESTAMP_TEXT),
    )

    private fun decodeDiscoveryRun(value: JsonObject) = RemoteDiscoveryRun(
        runId = value.requiredString("run_id", UUID_TEXT_LENGTH),
        policyId = value.requiredString("policy_id", UUID_TEXT_LENGTH),
        policyRevision = value.requiredInt("policy_revision"),
        state = value.requiredString("state", MAX_SHORT_TEXT),
        observedCount = value.requiredInt("observed_count"),
        selectedCount = value.requiredInt("selected_count"),
        pageCount = value.requiredInt("page_count"),
        createdAt = value.requiredString("created_at", MAX_TIMESTAMP_TEXT),
        completedAt = value.optionalString("completed_at", MAX_TIMESTAMP_TEXT),
        errorCode = value.optionalString("error_code", MAX_SHORT_TEXT),
    )

    private fun decodeDiscoveryCandidate(value: JsonObject) = RemoteDiscoveryCandidate(
        candidateId = value.requiredString("candidate_id", UUID_TEXT_LENGTH),
        runId = value.requiredString("run_id", UUID_TEXT_LENGTH),
        title = value.requiredString("title", MAX_DISPLAY_TEXT),
        artist = value.requiredString("artist", MAX_DISPLAY_TEXT),
        album = value.optionalString("album", MAX_DISPLAY_TEXT),
        releasedAt = value.optionalString("released_at", MAX_TIMESTAMP_TEXT),
        disposition = value.requiredString("disposition", MAX_SHORT_TEXT),
        acquisitionState = value.requiredString("acquisition_state", MAX_SHORT_TEXT),
        selectedAutomatically = value.requiredBoolean("selected_automatically"),
    )

    private fun decodeImportReport(root: JsonObject): RemoteImportReport = RemoteImportReport(
        importJobId = root.requiredString("import_job_id", UUID_TEXT_LENGTH),
        state = root.requiredString("state", MAX_SHORT_TEXT),
        progressCurrent = root.requiredInt("progress_current"),
        progressTotal = root.requiredInt("progress_total"),
        counts = root.requiredObject("counts").mapValues { (_, value) -> value.jsonPrimitive.int },
        entries = root.requiredArray("entries", MAX_IMPORT_REPORT_ENTRIES).map { entry ->
            RemoteImportEntry(
                sourceRowKey = entry.requiredString("source_row_key", MAX_DISPLAY_TEXT),
                importEntryId = entry.requiredString("import_entry_id", UUID_TEXT_LENGTH),
                status = entry.requiredString("status", MAX_SHORT_TEXT),
                resolverState = entry.optionalString("resolver_state", MAX_SHORT_TEXT),
                decisionId = entry.optionalString("decision_id", UUID_TEXT_LENGTH),
                candidateCount = entry.requiredInt("candidate_count"),
                errorCode = entry.optionalString("error_code", MAX_SHORT_TEXT),
            )
        },
        nextAfter = root.optionalString("next_after", 1_000),
    )

    private suspend fun createUpload(
        recordingId: String,
        size: Long,
        sha256: String,
        key: String,
    ): VaultUploadResult {
        val body = buildJsonObject {
            put("recording_id", recordingId)
            put("expected_size", size)
            put("declared_sha256", sha256)
        }.toString()
        val root = authorized(
            Request.Builder()
                .url("$apiBaseUrl/vault/uploads")
                .header("Idempotency-Key", key)
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build(),
        ).jsonObject
        return decodeUpload(root)
    }

    private suspend fun appendUpload(
        uploadId: String,
        offset: Long,
        chunkIndex: Long,
        chunk: ByteArray,
        admission: VaultPlaybackAdmission.Lease?,
        freshConnection: Boolean,
    ): Long {
        val result = authorizedRaw(
            Request.Builder()
                .url("$apiBaseUrl/vault/uploads/$uploadId")
                .header("Upload-Offset", offset.toString())
                .header("Upload-Chunk-Index", chunkIndex.toString())
                .header("X-Chunk-SHA256", sha256(chunk))
                .apply { admission?.headers?.forEach { (key, value) -> header(key, value) } }
                .patch(chunk.toRequestBody(OFFSET_MEDIA_TYPE))
                .build(),
            expectBody = false,
            requestClient = if (freshConnection) freshChunkClient else uploadChunkClient,
        )
        return result.headers.entries
            .firstOrNull { (name, _) -> name.equals("Upload-Offset", ignoreCase = true) }
            ?.value
            ?.toLongOrNull()
            ?: error("VAULT_UPLOAD_OFFSET_MISSING")
    }

    private suspend fun completeUpload(uploadId: String): VaultUploadResult =
        decodeUpload(authorized(emptyPost("/vault/uploads/$uploadId/complete")).jsonObject)

    private fun decodeUpload(root: JsonObject): VaultUploadResult = VaultUploadResult(
        uploadId = root.requiredString("upload_id", UUID_TEXT_LENGTH),
        offset = root.requiredLong("offset"),
        expectedSize = root.requiredLong("expected_size"),
        state = root.requiredString("state", MAX_SHORT_TEXT),
    )

    internal suspend fun onlinePlayback(
        action: String? = null,
        leaseId: String? = null,
        checkpoint: app.autplay.application.playback.OnlinePlaybackCheckpoint? = null,
    ): app.autplay.application.playback.OnlinePlaybackReply {
        val request = Request.Builder().url("$apiBaseUrl/online-playback")
        if (action != null) {
            val body = buildJsonObject {
                put("action", action)
                put("lease_id", leaseId)
                checkpoint?.let { put("checkpoint", it.toJson()) }
            }
            request.post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
        }
        return app.autplay.application.playback.OnlinePlaybackReply.fromJson(authorized(request.build()).jsonObject)
    }

    private fun emptyPost(path: String): Request = Request.Builder()
        .url(apiBaseUrl + path)
        .post(ByteArray(0).toRequestBody(null))
        .build()

    private suspend fun authorized(request: Request, expectBody: Boolean = true, requestClient: OkHttpClient = client) =
        authorizedRaw(request, expectBody, requestClient = requestClient).body?.let(Json::parseToJsonElement)
            ?: JsonObject(emptyMap())

    // Wait outside credential rotation locks so an optional read can never block the stream.
    private suspend fun beforeResourceRequest() {
        val priority = coroutineContext[PlaybackNetworkPriority]
        if (priority == null) beforeRequest() else priority.awaitAudio(beforeRequest)
    }

    private suspend fun authorizedRaw(
        request: Request,
        expectBody: Boolean,
        binary: Boolean = false,
        requestClient: OkHttpClient = client,
        onSuccess: ((okhttp3.ResponseBody) -> Unit)? = null,
    ): HttpResult =
        withContext(Dispatchers.IO) {
            if (onSuccess != null) SearchTiming.mark("check")
            beforeResourceRequest()
            if (onSuccess != null) SearchTiming.mark("credentials")
            var access = sessionCredentials.access(profileId)
            if (onSuccess != null) SearchTiming.mark("access")
            try {
                var result = executeOnce(requestClient, request, access, expectBody, binary, onSuccess)
                if (result.status == 401) {
                    val rejectedGeneration = access.generation
                    access.close()
                    beforeResourceRequest()
                    access = sessionCredentials.refreshAfterRejection(profileId, rejectedGeneration)
                    result = executeOnce(requestClient, request, access, expectBody, binary, onSuccess)
                }
                if (result.status == 401 || result.status == 403) throw SessionRequiredException()
                if (result.status !in 200..299) throw ServerFeatureHttpException.from(result.status, result.body,
                    result.headers.entries.firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }?.value,
                    retriedByClient = result.retriedByClient)
                result
            } finally {
                access.close()
            }
        }

    private suspend fun executeOnce(
        requestClient: OkHttpClient,
        request: Request,
        access: SessionAccess,
        expectBody: Boolean,
        binary: Boolean,
        onSuccess: ((okhttp3.ResponseBody) -> Unit)?,
    ): HttpResult {
        val authorized = request.newBuilder()
            .header("Authorization", "Bearer ${access.token.toString(StandardCharsets.UTF_8)}")
            .header("Cache-Control", "no-store")
            .build()
        suspend fun read() = requestClient.newCall(authorized).readCancellable { response ->
            if (response.isSuccessful) onSuccess?.invoke(response.body)
            HttpResult(
                response.code,
                if ((expectBody || onSuccess != null && !response.isSuccessful) && !binary)
                    response.body.readBoundedUtf8(MAX_RESPONSE_BYTES) else null,
                response.headers.toMap(),
                if (expectBody && binary) response.body.readBoundedBytes(MAX_RESPONSE_BYTES) else null,
                retriedByClient = response.priorResponse?.code == 503,
            )
        }
        // Cancel only the optional body transfer, never credential rotation or a mutating call.
        val priority = coroutineContext[PlaybackNetworkPriority]
        if (binary && request.method == "GET" && priority != null) {
            return priority.readArtwork(beforeRequest, ::read)
        }
        beforeResourceRequest()
        return read()
    }

    private suspend fun executePublic(url: String): Int = client.newCall(Request.Builder().url(url).get().build())
        .readCancellable { response -> response.code }

    private fun JsonObject.requiredArray(name: String, maxItems: Int): List<JsonObject> {
        val array = this[name] as? JsonArray ?: error("SERVER_RESPONSE_INVALID")
        require(array.size <= maxItems) { "SERVER_RESPONSE_INVALID" }
        return array.map { it as? JsonObject ?: error("SERVER_RESPONSE_INVALID") }
    }

    private fun JsonObject.requiredObject(name: String): JsonObject =
        this[name] as? JsonObject ?: error("SERVER_RESPONSE_INVALID")

    private fun JsonObject.requiredString(name: String, maxLength: Int): String {
        val value = this[name] as? JsonPrimitive
        if (value == null || !value.isString || value.content.isEmpty() || value.content.length > maxLength) {
            error("SERVER_RESPONSE_INVALID")
        }
        return value.content
    }

    private fun JsonObject.optionalString(name: String, maxLength: Int): String? {
        val value = this[name] ?: return null
        if (value is JsonNull) return null
        val primitive = value as? JsonPrimitive
        if (primitive == null || !primitive.isString || primitive.content.length > maxLength) {
            error("SERVER_RESPONSE_INVALID")
        }
        return primitive.content
    }

    private fun JsonObject.requiredLong(name: String): Long {
        val value = (this[name] as? JsonPrimitive)?.longOrNull ?: error("SERVER_RESPONSE_INVALID")
        require(value >= 0) { "SERVER_RESPONSE_INVALID" }
        return value
    }

    private fun JsonObject.requiredInt(name: String): Int {
        val value = (this[name] as? JsonPrimitive)?.content?.toIntOrNull()
            ?: error("SERVER_RESPONSE_INVALID")
        require(value >= 0) { "SERVER_RESPONSE_INVALID" }
        return value
    }

    private fun JsonObject.requiredDouble(name: String): Double {
        val value = (this[name] as? JsonPrimitive)?.content?.toDoubleOrNull()
            ?: error("SERVER_RESPONSE_INVALID")
        require(value.isFinite()) { "SERVER_RESPONSE_INVALID" }
        return value
    }

    private fun JsonObject.requiredBoolean(name: String): Boolean =
        (this[name] as? JsonPrimitive)?.content?.toBooleanStrictOrNull()
            ?: error("SERVER_RESPONSE_INVALID")

    private fun okhttp3.ResponseBody.readBoundedUtf8(maxBytes: Int): String {
        return readBoundedBytes(maxBytes).toString(StandardCharsets.UTF_8)
    }

    private fun okhttp3.ResponseBody.readBoundedBytes(maxBytes: Int): ByteArray {
        val length = contentLength()
        if (length > maxBytes) error("SERVER_RESPONSE_TOO_LARGE")
        val output = ByteArrayOutputStream(minOf(maxBytes, if (length > 0) length.toInt() else 8_192))
        byteStream().use { input ->
            val buffer = ByteArray(8_192)
            var total = 0
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > maxBytes) error("SERVER_RESPONSE_TOO_LARGE")
                output.write(buffer, 0, count)
            }
        }
        return output.toByteArray()
    }

    private fun requireUuidLike(value: String) {
        require(UUID_REGEX.matches(value)) { "SERVER_IDENTIFIER_INVALID" }
    }

    private fun sha256(value: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(value).toHex()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private data class HttpResult(
        val status: Int, val body: String?, val headers: Map<String, String>, val bytes: ByteArray? = null,
        val retriedByClient: Boolean = false,
    )

    private companion object {
        val REQUEST_TIMEOUT = Duration.ofSeconds(45)
        val JSON_MEDIA_TYPE = "application/json".toMediaType()
        val OFFSET_MEDIA_TYPE = "application/offset+octet-stream".toMediaType()
        val UUID_REGEX = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
        val SHA256_REGEX = Regex("[0-9a-f]{64}")
        val AGENT_CANDIDATE = Regex("agent-[0-9a-f]{32}")
        const val UUID_TEXT_LENGTH = 36
        const val MAX_SHORT_TEXT = 200
        const val MAX_DISPLAY_TEXT = 4_096
        const val MAX_IMPORT_BYTES = 2 * 1_024 * 1_024
        const val MAX_IMPORT_REPORT_ENTRIES = 200
        const val MAX_UPLOAD_CHUNK_BYTES = 1 * 1_024 * 1_024
        const val MAX_UPLOAD_BYTES = 2L * 1_024 * 1_024 * 1_024
        const val MAX_RESPONSE_BYTES = 2 * 1_024 * 1_024
        const val MAX_RECOMMENDATION_ITEMS = 100
        const val MAX_RECOMMENDATION_SECTIONS = 20
        const val MAX_DISCOVERY_POLICIES = 100
        const val MAX_DISCOVERY_RUNS = 50
        const val MAX_DISCOVERY_CANDIDATES = 50
        const val MAX_TIMESTAMP_TEXT = 64
        const val DISCOVERY_CONTRACT_VERSION = "release-discovery-v1"
        const val AUTO_IMPORT_CONFIRMATION =
            "AUTO_IMPORT_ADDS_AUTHORIZED_TRACKS_WITHOUT_PER_TRACK_REVIEW_V1"
    }
}
