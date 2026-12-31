package app.autplay.application.artist

import android.util.LruCache
import androidx.room3.withReadTransaction
import app.autplay.application.library.names
import app.autplay.application.library.decoded
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.dao.LibraryArtistTrack
import app.autplay.data.local.entity.ArtistCreditProjectionEntity
import app.autplay.data.local.entity.ArtistProjectionEntity
import app.autplay.domain.ServerId
import app.autplay.domain.ServerProfileId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.text.Normalizer
import java.util.Locale
import java.util.UUID

@JvmInline
value class ArtistId(val value: String) {
    init { ServerId(value) }
}

@JvmInline
value class ArtistCreditId(val value: String) {
    init { ServerId(value) }
}

data class ArtistKey(val profileId: ServerProfileId, val artistId: ArtistId)

internal suspend fun <T : Any> firstWaveArtists(tracks: List<String>, lead: suspend (String) -> T?): List<T> {
    val artists = linkedSetOf<T>()
    for (track in tracks.distinct()) {
        lead(track)?.let { artists.add(it) }
        if (artists.size == 5) break
    }
    return artists.toList()
}

// Local-only artists use the nil UUID for browse keys. Their rows stay in the standalone Room scope.
private val standaloneArtistScope = ServerProfileId(UUID(0, 0).toString())

internal fun artistScope(profileId: String?): ServerProfileId = profileId?.let(::ServerProfileId) ?: standaloneArtistScope

private val ServerProfileId.artistStorageScope: String
    get() = if (this == standaloneArtistScope) "legacy-unscoped" else value

private val artistNameSpaces = Regex("[\\s\\p{Z}]+")

internal fun normalizedArtistName(name: String): String =
    Normalizer.normalize(name, Normalizer.Form.NFKC).trim().replace(artistNameSpaces, " ").lowercase(Locale.ROOT)

internal fun likedArtistKey(profile: ServerProfileId, name: String): ArtistKey {
    val id = UUID.nameUUIDFromBytes("library-liked-artist:${profile.artistStorageScope}:$name".toByteArray())
    return ArtistKey(profile, ArtistId(id.toString()))
}

/** Unknown server strings are retained verbatim instead of being coerced to client enums. */
data class ArtistSummary(
    val key: ArtistKey,
    val name: String,
    val sortName: String?,
    val artistType: String?,
    val disambiguation: String?,
    val countryCode: String?,
    val identityStatus: String?,
    val preferenceByName: Boolean = false,
    val portraitTrackIds: List<String> = emptyList(),
    val portraitArtistIds: List<String> = emptyList(),
)

data class ArtistCreditMember(
    val artistId: ArtistId,
    val position: Int,
    val creditedName: String,
    val joinPhrase: String,
    val role: String,
)

/** An empty [members] list is a valid unresolved legacy credit. */
data class ArtistCredit(
    val id: ArtistCreditId,
    val displayName: String?,
    val members: List<ArtistCreditMember>,
)

data class ArtistCreditSubjectLink(
    val subjectType: String,
    val subjectId: ServerId,
    val creditId: ArtistCreditId,
)

data class ArtistDetail(val summary: ArtistSummary, val credits: List<ArtistCredit>)

internal data class ListenedArtistPreview(val summary: ArtistSummary, val track: ArtistAppearance?)

sealed interface ArtistLocalTarget {
    data class Track(val localUserTrackRefId: String) : ArtistLocalTarget
    data class Release(val localReleaseId: String) : ArtistLocalTarget
}

/** Owner-visible catalog subject; unknown/new subject types remain non-navigable. */
data class ArtistAppearance(
    val creditId: ArtistCreditId?,
    val subjectType: String,
    val subjectId: ServerId?,
    val title: String?,
    val localTarget: ArtistLocalTarget?,
    val listenCount: Int = 0,
    val guest: Boolean = false,
    val releaseDate: String? = null,
    val releaseStatus: String? = null,
    val releaseMbid: String? = null,
    val performers: List<ArtistSummary> = emptyList(),
    val releaseGroup: String? = null,
    val albumArtist: String? = null,
) {
    val displayKey: String get() = subjectId?.value ?: "local:${(localTarget as ArtistLocalTarget.Track).localUserTrackRefId}"
}

/** Local-first application seam; every read is scoped to a currently owned profile closure. */
interface ArtistCatalogPort {
    suspend fun browse(profileId: ServerProfileId, limit: Int): List<ArtistSummary>
    fun observeBrowse(profileId: ServerProfileId, limit: Int): Flow<List<ArtistSummary>>
    suspend fun detail(key: ArtistKey, creditLimit: Int, memberLimit: Int): ArtistDetail?
    suspend fun loadArtistPage(
        key: ArtistKey,
        creditLimit: Int,
        memberLimit: Int,
        onDetail: (ArtistDetail) -> Unit,
    ): List<ArtistAppearance>? {
        val artist = detail(key, creditLimit, memberLimit) ?: return null
        onDetail(artist)
        return allAppearances(key)
    }

    suspend fun credit(
        profileId: ServerProfileId,
        creditId: ArtistCreditId,
        memberLimit: Int,
    ): ArtistCredit?
    suspend fun subjectCredits(
        profileId: ServerProfileId,
        subjectType: String,
        subjectId: ServerId,
        limit: Int,
    ): List<ArtistCreditSubjectLink>
    suspend fun appearances(key: ArtistKey, limit: Int): List<ArtistAppearance>
    suspend fun allAppearances(key: ArtistKey): List<ArtistAppearance>
}

class RoomArtistCatalogPort(private val database: AutPlayDatabase) : ArtistCatalogPort {
    private data class ArtistGroup(val artist: ArtistSummary, val ids: List<String>, val extraTracks: List<LibraryArtistTrack>, val personal: Boolean = true)

    // Browse and detail may read the same tags through different collection filters.
    private val normalizedTrackNames = object : LruCache<LibraryArtistTrack, TrackNames>(8 * 1024 * 1024) {
        override fun sizeOf(key: LibraryArtistTrack, value: TrackNames): Int {
            val textLength = (key.nameInput?.length ?: 0) + (key.title?.length ?: 0) +
                (key.artist?.length ?: 0) + (value.title?.length ?: 0) + (value.artist?.length ?: 0)
            return 160 + 2 * textLength
        }
    }

    private fun nameKey(name: String): String = normalizedArtistName(name)

    private fun isUnresolvedArtistName(name: String): Boolean =
        isPlaceholderArtist(name) || nameKey(name) == "unknown"

    // Read membership once, then rebuild the display index without writing back
    // derived names. Evidence for a credit can come from a different page.
    private fun uncreditedTracks(profile: String, personal: Boolean): Flow<List<LibraryArtistTrack>> =
        database.invalidationTracker.createFlow(
            "track_metadata_projection", "user_track_ref", "recording_projection", "library_entry",
            "user_track_preference", "playlist", "playlist_entry", "catalog_artist_credit_link",
            "artist_credit_name_projection", "artist_projection", "catalog_artist_credit_link_owner",
        ).map {
            val dao = database.catalogProjectionDao()
            database.withReadTransaction {
                val ids = dao.trackIdsWithoutArtistCredit(profile, personal)
                val tracks = ArrayList<LibraryArtistTrack>(ids.size)
                for (page in ids.asSequence().chunked(MAX_PAGE)) {
                    currentCoroutineContext().ensureActive()
                    val rows = dao.libraryArtistTracks(profile, page).associateBy { it.trackId }
                    page.mapTo(tracks) { id -> rows.getValue(id) }
                }
                tracks
            }
        }

    private fun artistGroups(profile: ServerProfileId, personal: Boolean): Flow<List<ArtistGroup>> {
        val dao = database.catalogProjectionDao()
        val catalog = if (personal) dao.observeOwnedArtists(profile.artistStorageScope, Int.MAX_VALUE)
            else dao.observeAccessibleArtists(profile.artistStorageScope, Int.MAX_VALUE)
        return combine(catalog, uncreditedTracks(profile.artistStorageScope, personal)) { rows, tracks ->
            val context = currentCoroutineContext()
            val namedTracks = tracks.map { row ->
                context.ensureActive()
                namedTrack(row)
            }
            val commaArtists = CommaArtistCredits(
                rows.filter { it.identityStatus != "PROVISIONAL" }.map { it.name },
                rows.map { it.name } + namedTracks.mapNotNull { it.artist },
            )
            val catalogNames = rows.flatMap { row ->
                val names = if (row.identityStatus == "PROVISIONAL") displayArtists(row.name, commaArtists) else listOf(artistDisplayName(row.name))
                names.filterNot { name ->
                    row.identityStatus == "PROVISIONAL" && isUnresolvedArtistName(name) &&
                        row.countryCode.isNullOrBlank() && row.disambiguation.isNullOrBlank() &&
                        (row.artistType == null || row.artistType == "UNKNOWN")
                }.map { name -> Triple(name, row, names.size == 1) }
            }.groupBy { nameKey(it.first) }
            val tags = groupUncreditedTracks(namedTracks, commaArtists)
            val result = mutableListOf<ArtistGroup>()
            for (key in catalogNames.keys + tags.keys) {
                val credits = catalogNames[key].orEmpty()
                val (identified, provisional) = credits.partition { it.second.identityStatus != "PROVISIONAL" }
                val extras = tags[key].orEmpty()
                // Explicitly distinct catalog identities stay individually addressable.
                if (identified.size > 1) {
                    identified.forEach { (_, row) -> result += ArtistGroup(row.toSummary(profile), listOf(row.serverArtistId), emptyList(), personal) }
                }
                val groups = provisional.groupBy { (_, row) ->
                    listOf(row.disambiguation, row.countryCode, row.artistType?.takeUnless { it == "UNKNOWN" }).map { nameKey(it.orEmpty()) }
                }
                val compatible = identified.singleOrNull()?.second
                val matchingGroups = groups.values.filter { members ->
                    val row = members.first().second
                    compatible != null && listOf(row.disambiguation to compatible.disambiguation, row.countryCode to compatible.countryCode,
                        row.artistType to compatible.artistType).all { (a, b) -> a.isNullOrBlank() || b.isNullOrBlank() ||
                            a == "UNKNOWN" || b == "UNKNOWN" || a.equals(b, ignoreCase = true) }
                }
                // A canonical row with sparse evidence can match two mutually exclusive namesakes.
                val joined = matchingGroups.singleOrNull().orEmpty()
                // Group unresolved display credits only when there is one compatible destination.
                // The tracks retain their original identifiers and recording credits.
                val takeTags = identified.size <= 1 && groups.size <= 1 &&
                    (compatible == null || joined.size == provisional.size)
                if (compatible != null) result += ArtistGroup(compatible.toSummary(profile),
                    listOf(compatible.serverArtistId) + joined.map { it.second.serverArtistId },
                    if (takeTags) extras.map { it.second } else emptyList(), personal)
                for (members in groups.values) {
                    val remaining = members - joined.toSet()
                    if (remaining.isEmpty()) continue
                    val single = remaining.filter { it.third }.minByOrNull { it.second.serverArtistId }
                    val name = remaining.first().first
                    val distinctName = identified.isEmpty() && groups.size == 1
                    val syntheticKey = if (distinctName) key else key + ":" + remaining.minOf { it.second.serverArtistId }
                    val summary = single?.second?.toSummary(profile)?.copy(name = name, preferenceByName = distinctName)
                        ?: ArtistSummary(likedArtistKey(profile, syntheticKey), name, null, null, null, null, null, distinctName)
                    result += ArtistGroup(summary, remaining.map { it.second.serverArtistId },
                        if (identified.isEmpty() && takeTags) extras.map { it.second } else emptyList(), personal)
                }
                if (extras.isNotEmpty() && (credits.isEmpty() || !takeTags)) {
                    result += ArtistGroup(ArtistSummary(likedArtistKey(profile, key), extras.first().first,
                        null, null, null, null, null, credits.isEmpty()), emptyList(), extras.map { it.second }, personal)
                }
            }
            result.map { group ->
                val artist = group.artist.copy(
                    portraitTrackIds = group.extraTracks.map { it.trackId }, portraitArtistIds = group.ids,
                )
                nameKey(artist.name) to group.copy(artist = artist)
            }.sortedWith(compareBy({ it.first }, { it.second.artist.key.artistId.value })).map { it.second }
        }.flowOn(Dispatchers.Default)
    }

    private fun namedTrack(row: LibraryArtistTrack): LibraryArtistTrack {
        // Reuse text normalization across aliases while retaining every original track reference.
        val metadata = row.copy(trackId = "", recordingId = null)
        val names = normalizedTrackNames.get(metadata) ?: trackNames(
            row.nameInput, row.artist, row.title, row.hasTitle, row.hasArtist,
            row.cleanSourceTitle, row.cleanSourceArtist,
            projectedSourceTitle = row.projectedSourceTitle, displayOnly = true,
        ).also { normalizedTrackNames.put(metadata, it) }
        return row.copy(title = names.title, artist = names.artist)
    }

    private suspend fun groupUncreditedTracks(
        tracks: List<LibraryArtistTrack>,
        commaArtists: CommaArtistCredits,
    ): Map<String, List<Pair<String, LibraryArtistTrack>>> {
        val artistsByCredit = LruCache<String, List<Pair<String, String>>>(512)
        val groups = mutableMapOf<String, MutableList<Pair<String, LibraryArtistTrack>>>()
        val context = currentCoroutineContext()
        for (track in tracks) {
            context.ensureActive()
            val credit = track.artist.orEmpty()
            val artists = artistsByCredit.get(credit) ?: displayArtists(credit, commaArtists)
                .filterNot(::isUnresolvedArtistName).map { nameKey(it) to it }
                .also { artistsByCredit.put(credit, it) }
            for ((key, name) in artists) {
                groups.getOrPut(key, ::mutableListOf).add(name to track)
            }
        }
        return groups
    }

    private suspend fun group(key: ArtistKey): ArtistGroup? = group(key, artistGroups(key.profileId, personal = false).first())

    private fun group(key: ArtistKey, groups: List<ArtistGroup>): ArtistGroup? {
        return groups.firstOrNull { key == it.artist.key }
            ?: groups.firstOrNull { key.artistId.value in it.ids }
            ?: groups.singleOrNull { likedArtistKey(key.profileId, nameKey(it.artist.name)) == key }
    }

    fun observeTrackArtists(profile: ServerProfileId, trackId: String): Flow<List<ArtistSummary>> =
        combine(database.catalogProjectionDao().observeTrackArtists(profile.artistStorageScope, trackId),
            artistGroups(profile, personal = false)) { credits, groups ->
            trackArtists(trackId, credits, groups)
        }.flowOn(Dispatchers.Default)

    /** Resolve the ranked leads from a single snapshot, with the same tag and identity
     * rules as the artist page. No page-cache insertions or remote catalog requests. */
    internal suspend fun waveArtworkTracks(profile: ServerProfileId, ranked: List<String>): List<String> =
        withContext(Dispatchers.Default) {
            val groups = artistGroups(profile, personal = false).first()
            val dao = database.catalogProjectionDao()
            val scope = profile.artistStorageScope
            val leads = firstWaveArtists(ranked) { track ->
                val credits = dao.observeTrackArtists(scope, track).first()
                trackArtists(track, credits, groups).firstOrNull()?.key
            }
            val tracks = linkedSetOf<String>()
            for (key in leads) {
                val artist = group(key, groups) ?: continue
                artist.extraTracks.mapTo(tracks) { it.trackId }
                for (ids in artist.ids.chunked(200)) {
                    var offset = 0
                    do {
                        val rows = dao.ownedSubjectLinksForArtist(scope, ids, MAX_PAGE, false, offset)
                        val recordings = rows.filter { it.link.subjectType == SUBJECT_RECORDING }
                            .map { it.link.subjectServerId }.distinct()
                        if (recordings.isNotEmpty()) database.libraryDao()
                            .trackRefsByServerRecordings(scope, recordings, recordings.size)
                            .mapTo(tracks) { it.localUserTrackRefId }
                        offset += rows.size
                    } while (rows.size == MAX_PAGE)
                }
            }
            tracks.toList()
        }

    internal suspend fun listenedArtistPreviews(
        profile: ServerProfileId,
        trackByArtist: Map<String, String?>,
    ): Map<String, ListenedArtistPreview> = withContext(Dispatchers.Default) {
        val groups = artistGroups(profile, personal = false).first()
        val byName = groups.groupBy { artistSearchKey(it.artist.name) }
        trackByArtist.mapNotNull { (name, trackId) ->
            val nameKeys = (listOf(name) + displayArtists(name)).map(::artistSearchKey).distinct()
            val track = trackId?.let { database.libraryDao().trackRef(it) }
                ?.takeIf { it.serverProfileId == profile.artistStorageScope && it.deletedAtMs == null }
            val performers = if (track == null) emptyList() else {
                val credits = database.catalogProjectionDao().observeTrackArtists(profile.artistStorageScope, track.localUserTrackRefId).first()
                trackArtists(track.localUserTrackRefId, credits, groups)
            }
            val performer = nameKeys.firstNotNullOfOrNull { key -> performers.singleOrNull { artistSearchKey(it.name) == key } }
                ?: performers.singleOrNull()
            val summary = performer ?: nameKeys.firstNotNullOfOrNull { byName[it]?.singleOrNull()?.artist }
                ?: return@mapNotNull null
            val appearance = track?.takeIf { performer != null }?.let {
                val metadata = database.trackMetadataDao().forTracks(profile.artistStorageScope, listOf(it.localUserTrackRefId)).firstOrNull()
                val names = metadata?.decoded().names(it.rawTitle, it.rawArtist)
                val listens = database.catalogProjectionDao().trackListenCounts(profile.artistStorageScope, listOf(it.localUserTrackRefId))
                    .firstOrNull()?.plays ?: 0
                ArtistAppearance(null, SUBJECT_RECORDING, it.serverRecordingId?.let(::ServerId),
                    names.title, ArtistLocalTarget.Track(it.localUserTrackRefId), listenCount = listens, performers = performers)
            }
            name to ListenedArtistPreview(summary, appearance)
        }.toMap()
    }

    private fun trackArtists(
        trackId: String,
        credits: List<ArtistProjectionEntity>,
        groups: List<ArtistGroup>,
    ): List<ArtistSummary> {
        val byCredit = credits.flatMap { row ->
            orderedPerformers(row.name, groups.filter { row.serverArtistId in it.ids }.map { it.artist })
        }
        val tagged = groups.filter { group -> group.extraTracks.any { it.trackId == trackId } }
        val raw = tagged.firstOrNull()?.extraTracks?.firstOrNull { it.trackId == trackId }?.artist
        return (byCredit + orderedPerformers(raw, tagged.map { it.artist })).distinctBy { it.key }
    }

    internal fun searchArtists(profile: ServerProfileId, personal: Boolean = false): Flow<List<ArtistSummary>> =
        artistGroups(profile, personal).map { groups -> groups.map { it.artist } }

    internal fun matchingArtists(query: String, artists: List<ArtistSummary>): List<ArtistSummary> =
        artists.filter { artistNameMatches(it.name, query) }
            .sortedByDescending { it.name.equals(query.trim(), ignoreCase = true) }.take(MAX_PAGE)

    fun search(profile: ServerProfileId, query: String, personal: Boolean = false): Flow<List<ArtistSummary>> =
        searchArtists(profile, personal).map { matchingArtists(query, it) }.flowOn(Dispatchers.Default)

    internal suspend fun personalMatches(
        profile: ServerProfileId,
        matches: (ArtistSummary) -> Boolean,
    ): List<ArtistSummary> {
        val context = currentCoroutineContext()
        return artistGroups(profile, personal = true).first().asSequence().map {
            context.ensureActive()
            it.artist
        }.filter(matches).take(MAX_PAGE).toList()
    }

    override suspend fun browse(profileId: ServerProfileId, limit: Int): List<ArtistSummary> {
        return observeBrowse(profileId, limit).first()
    }

    override fun observeBrowse(profileId: ServerProfileId, limit: Int): Flow<List<ArtistSummary>> {
        require(limit in 1..MAX_PAGE)
        return artistGroups(profileId, personal = true).map { groups -> groups.take(limit).map { it.artist } }
    }

    override suspend fun detail(
        key: ArtistKey,
        creditLimit: Int,
        memberLimit: Int,
    ): ArtistDetail? {
        checkDetailLimits(creditLimit, memberLimit)
        val group = group(key) ?: return null
        return readDetail(key, group, creditLimit, memberLimit)
    }

    override suspend fun loadArtistPage(
        key: ArtistKey,
        creditLimit: Int,
        memberLimit: Int,
        onDetail: (ArtistDetail) -> Unit,
    ): List<ArtistAppearance>? {
        checkDetailLimits(creditLimit, memberLimit)
        val groups = artistGroups(key.profileId, personal = false).first()
        val group = withContext(Dispatchers.Default) { group(key, groups) } ?: return null
        onDetail(ArtistDetail(group.artist, emptyList()))
        val detail = withContext(Dispatchers.Default) { readDetail(key, group, creditLimit, memberLimit) }
        if (detail.credits.isNotEmpty()) onDetail(detail)
        return withContext(Dispatchers.Default) { projectAppearances(key, groups, group, null) }
    }

    private fun checkDetailLimits(creditLimit: Int, memberLimit: Int) {
        require(
            creditLimit in 1..MAX_PAGE && memberLimit in 1..MAX_MEMBERS &&
                creditLimit.toLong() * memberLimit <= MAX_DETAIL_MEMBERS
        )
    }

    private suspend fun readDetail(key: ArtistKey, group: ArtistGroup, creditLimit: Int, memberLimit: Int): ArtistDetail {
        val dao = database.catalogProjectionDao()
        val creditRows = group.ids.chunked(MAX_PAGE).flatMap {
            dao.ownedCreditsForArtist(key.profileId.artistStorageScope, it, creditLimit)
        }.distinctBy { it.serverArtistCreditId }.take(creditLimit)
        val membersByCredit = if (creditRows.isEmpty()) emptyMap() else dao.namesForCredits(
            key.profileId.artistStorageScope,
            creditRows.map { it.serverArtistCreditId },
            memberLimit,
        ).groupBy { it.serverArtistCreditId }
        val credits = creditRows.map { it.toCredit(membersByCredit[it.serverArtistCreditId].orEmpty()) }
        return ArtistDetail(group.artist, credits)
    }

    override suspend fun credit(
        profileId: ServerProfileId,
        creditId: ArtistCreditId,
        memberLimit: Int,
    ): ArtistCredit? {
        require(memberLimit in 1..MAX_MEMBERS)
        val dao = database.catalogProjectionDao()
        return dao.ownedArtistCredit(profileId.artistStorageScope, creditId.value)?.let { credit ->
            credit.toCredit(dao.namesForCredit(profileId.artistStorageScope, creditId.value, memberLimit))
        }
    }

    override suspend fun subjectCredits(
        profileId: ServerProfileId,
        subjectType: String,
        subjectId: ServerId,
        limit: Int,
    ): List<ArtistCreditSubjectLink> {
        require(subjectType.length in 1..100 && limit in 1..MAX_PAGE)
        return database.catalogProjectionDao().creditLinksForSubject(
            profileId.artistStorageScope,
            subjectType,
            subjectId.value,
            limit,
        ).map {
            ArtistCreditSubjectLink(
                it.subjectType,
                ServerId(it.subjectServerId),
                ArtistCreditId(it.serverArtistCreditId),
            )
        }
    }

    override suspend fun appearances(key: ArtistKey, limit: Int): List<ArtistAppearance> {
        require(limit in 1..MAX_PAGE)
        val groups = artistGroups(key.profileId, personal = false).first()
        val group = group(key, groups) ?: return emptyList()
        return withContext(Dispatchers.Default) { projectAppearances(key, groups, group, limit) }
    }

    override suspend fun allAppearances(key: ArtistKey): List<ArtistAppearance> {
        val groups = artistGroups(key.profileId, personal = false).first()
        val group = group(key, groups) ?: return emptyList()
        return withContext(Dispatchers.Default) { projectAppearances(key, groups, group, null) }
    }

    private fun orderedPerformers(credit: String?, artists: List<ArtistSummary>): List<ArtistSummary> {
        if (artists.size < 2) return artists
        val order = displayArtists(credit.orEmpty(), CommaArtistCredits(artists.map { it.name }, emptyList()))
            .map(::artistSearchKey)
        return artists.sortedBy { order.indexOf(artistSearchKey(it.name)).takeIf { i -> i >= 0 } ?: Int.MAX_VALUE }
    }

    private suspend fun projectAppearances(key: ArtistKey, groups: List<ArtistGroup>, group: ArtistGroup, limit: Int?): List<ArtistAppearance> {
        val dao = database.catalogProjectionDao()
        val byId = groups.flatMap { member -> member.ids.map { it to member.artist } }.groupBy({ it.first }, { it.second })
        val extraTrackIds = group.extraTracks.mapTo(hashSetOf()) { it.trackId }
        val byTrack = if (extraTrackIds.isEmpty()) emptyMap() else groups.asSequence().flatMap { member ->
            member.extraTracks.asSequence().filter { it.trackId in extraTrackIds }.map { it.trackId to member.artist }
        }.groupBy({ it.first }, { it.second })
        val pages = mutableListOf<ArtistAppearance>()
        for (ids in group.ids.chunked(MAX_PAGE)) {
            var offset = 0
            val pageSize = limit ?: MAX_PAGE
            do {
                val rows = dao.ownedSubjectLinksForArtist(key.profileId.artistStorageScope, ids, pageSize, group.personal, offset)
                if (rows.isEmpty()) break
                val names = dao.namesForCredits(key.profileId.artistStorageScope, rows.map { it.link.serverArtistCreditId }.distinct(), MAX_MEMBERS)
                    .groupBy { it.serverArtistCreditId }
                pages += projectPage(key, rows).map { row ->
                    val performers = names[row.creditId?.value].orEmpty().flatMap { name ->
                        val linked = byId[name.serverArtistId].orEmpty()
                        val artist = linked.singleOrNull()
                        if (artist?.identityStatus == "ACTIVE") listOf(artist.copy(name = musicDisplayTitle(name.creditedName)))
                        else orderedPerformers(name.creditedName, linked)
                    }.distinctBy { it.key }
                    val provisionalCredit = names[row.creditId?.value].orEmpty()
                        .filter { byId[it.serverArtistId].orEmpty().size > 1 }.map { it.creditedName }
                    row.copy(performers = performers, guest = row.guest ||
                        provisionalCredit.any { hasFeaturedCredit(group.artist.name, it, performers = performers.map { member -> member.name }) })
                }
                offset += rows.size
            } while (limit == null && rows.size == pageSize)
        }
        val plays = extraTrackIds.chunked(MAX_PAGE).flatMap { dao.trackListenCounts(key.profileId.artistStorageScope, it) }
            .associate { it.trackId to it.plays }
        val extraTracks = group.extraTracks.map { track ->
            val performers = orderedPerformers(track.artist, byTrack[track.trackId].orEmpty())
            ArtistAppearance(null, SUBJECT_RECORDING, track.recordingId?.let(::ServerId), track.title, ArtistLocalTarget.Track(track.trackId),
                listenCount = plays[track.trackId] ?: 0,
                guest = hasFeaturedCredit(group.artist.name, track.artist, track.title, performers = performers.map { it.name }),
                performers = performers)
        }
        val merged = (extraTracks.sortedByDescending { it.listenCount } + pages).distinctBy { it.subjectType to it.displayKey }
        return if (limit == null) merged else merged.take(limit)
    }

    private suspend fun projectPage(key: ArtistKey, rows: List<app.autplay.data.local.dao.ArtistAppearanceRow>): List<ArtistAppearance> {
        val links = rows.map { it.link }
        val recordingIds = links.asSequence().filter { it.subjectType == SUBJECT_RECORDING }
            .map { it.subjectServerId }.distinct().toList()
        val releaseIds = links.asSequence().filter { it.subjectType == SUBJECT_RELEASE }
            .map { it.subjectServerId }.distinct().toList()
        val trackRefs = if (recordingIds.isEmpty()) emptyMap() else {
            database.libraryDao().trackRefsByServerRecordings(
                key.profileId.artistStorageScope,
                recordingIds,
                recordingIds.size,
            ).groupBy { checkNotNull(it.serverRecordingId) }.mapValues { (_, rows) -> rows.first() }
        }
        val descriptions = trackRefs.values.map { it.localUserTrackRefId }.chunked(MAX_PAGE).flatMap {
            database.trackMetadataDao().forTracks(key.profileId.artistStorageScope, it)
        }.associateBy { it.localUserTrackRefId }
        val recordings = if (recordingIds.isEmpty()) emptyMap() else {
            database.catalogProjectionDao().recordingsByServerIds(recordingIds, recordingIds.size)
                .associateBy { checkNotNull(it.serverRecordingId) }
        }
        val releases = if (releaseIds.isEmpty()) emptyMap() else {
            database.catalogProjectionDao().releasesByServerIdsForProfile(
                key.profileId.artistStorageScope,
                releaseIds,
                releaseIds.size,
            )
                .associateBy { checkNotNull(it.serverReleaseId) }
        }
        val editions = releaseIds.chunked(MAX_PAGE).flatMap { database.catalogProjectionDao().editionTracks(key.profileId.artistStorageScope, it) }
            .associateBy { it.releaseId }
        return rows.map { (link, plays, guest) ->
            val trackRef = trackRefs[link.subjectServerId]
            val recording = recordings[link.subjectServerId]
            val release = releases[link.subjectServerId]
            ArtistAppearance(
                creditId = ArtistCreditId(link.serverArtistCreditId),
                subjectType = link.subjectType,
                subjectId = ServerId(link.subjectServerId),
                title = when (link.subjectType) {
                    SUBJECT_RECORDING -> descriptions[trackRef?.localUserTrackRefId]?.decoded().names(
                        trackRef?.rawTitle ?: recording?.title, trackRef?.rawArtist ?: recording?.displayArtist).title
                    SUBJECT_RELEASE -> editions[link.subjectServerId]?.album ?: release?.title
                    else -> null
                },
                listenCount = plays,
                guest = guest,
                releaseDate = editions[link.subjectServerId]?.releaseDate ?: release?.releaseDateText,
                releaseStatus = editions[link.subjectServerId]?.releaseStatus,
                releaseMbid = editions[link.subjectServerId]?.releaseMbid,
                releaseGroup = editions[link.subjectServerId]?.releaseGroupId ?: release?.serverReleaseGroupId,
                albumArtist = editions[link.subjectServerId]?.albumArtist ?: release?.displayArtist,
                localTarget = when (link.subjectType) {
                    SUBJECT_RECORDING -> trackRef?.let { ArtistLocalTarget.Track(it.localUserTrackRefId) }
                    SUBJECT_RELEASE -> release?.let { ArtistLocalTarget.Release(it.localReleaseId) }
                        ?: editions[link.subjectServerId]?.let { ArtistLocalTarget.Release(app.autplay.application.library.editionTargetId(it.releaseId)) }
                    else -> null
                },
            )
        }

    }

    private fun ArtistCreditProjectionEntity.toCredit(
        rows: List<app.autplay.data.local.entity.ArtistCreditNameProjectionEntity>,
    ): ArtistCredit {
        val members = rows.map {
            ArtistCreditMember(
                ArtistId(it.serverArtistId),
                it.position,
                it.creditedName,
                it.joinPhrase,
                it.role,
            )
        }
        return ArtistCredit(ArtistCreditId(serverArtistCreditId), displayName, members)
    }

    private fun ArtistProjectionEntity.toSummary(profileId: ServerProfileId) = ArtistSummary(
        ArtistKey(profileId, ArtistId(serverArtistId)),
        if (identityStatus == "PROVISIONAL") musicDisplayCredit(name) else artistDisplayName(name),
        sortName,
        artistType,
        disambiguation,
        countryCode,
        identityStatus,
    )

    private companion object {
        const val MAX_PAGE = 500
        const val MAX_MEMBERS = 1_000
        const val MAX_DETAIL_MEMBERS = 5_000L
        const val SUBJECT_RECORDING = "RECORDING"
        const val SUBJECT_RELEASE = "RELEASE"
    }
}

internal fun artistNameMatches(name: String, query: String): Boolean {
    val needle = artistSearchKey(StageCredits.display(query.trim()))
    val label = artistSearchKey(StageCredits.display(name.trim()))
    if (needle.isEmpty()) return false
    if (needle in label) return true
    if (needle.length < 4) return false
    val edits = if (needle.length >= 8) 2 else 1
    return (listOf(label) + label.split(' ')).any { word ->
        if (kotlin.math.abs(needle.length - word.length) > edits) return@any false
        var previous = IntArray(needle.length + 1) { it }
        var beforePrevious = previous
        for (i in word.indices) {
            val current = IntArray(needle.length + 1)
            current[0] = i + 1
            for (j in needle.indices) {
                current[j + 1] = minOf(previous[j + 1] + 1, current[j] + 1,
                    previous[j] + if (word[i] == needle[j]) 0 else 1)
                if (i > 0 && j > 0 && word[i] == needle[j - 1] && word[i - 1] == needle[j]) {
                    current[j + 1] = minOf(current[j + 1], beforePrevious[j - 1] + 1)
                }
            }
            if (current.min() > edits) return@any false
            beforePrevious = previous
            previous = current
        }
        previous.last() <= edits
    }
}
