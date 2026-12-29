package app.autplay.voice

import app.autplay.application.artist.ArtistKey
import app.autplay.application.artist.ArtistLocalTarget
import app.autplay.application.artist.RoomArtistCatalogPort
import app.autplay.application.artist.TrackTitleQuery
import app.autplay.application.artist.artistScope
import app.autplay.application.library.CoreProductRepository
import app.autplay.application.library.MomentRepository
import app.autplay.application.library.MomentSelection
import app.autplay.application.library.playlistPlaybackOrder
import app.autplay.application.search.LibrarySearchKind
import app.autplay.application.search.LocalTrackSearchRepository
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.voice.VoiceIntent.Find
import app.autplay.application.voice.VoiceIntent.Kind
import app.autplay.application.voice.VoiceNames
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.MomentPlaylist
import app.autplay.localAlbumRows
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first

internal data class LibraryChoice(
    val kind: Kind, val id: String, val label: String, val score: Int, val artistKey: ArtistKey? = null,
    val momentList: MomentPlaylist? = null,
)

internal data class LibraryMatches(
    val items: List<LibraryChoice>,
    val clipped: Boolean,
) {
    val automatic: LibraryChoice?
        get() = if (clipped) null else items.singleOrNull()?.takeIf { it.score == 0 }
}

internal data class LibrarySelection(
    val label: String,
    val rows: List<Pair<String, String>>,
    val collection: String? = null,
    val album: Boolean = false,
    val playlist: Boolean = false,
    val favorites: Boolean = false,
    val moments: MomentSelection? = null,
)

/** Only the personal projections are reachable here. A catalog or FTS hit alone cannot authorize a track. */
internal class VoiceLibrarySearch(
    private val database: AutPlayDatabase,
    binding: ClientEventBinding?,
    private val choiceLabel: (Kind, String, Long?) -> String = { _, label, _ -> label },
    private val hiddenEntries: (String) -> Set<String>,
) {
    private val core = CoreProductRepository(database)
    private val artists = RoomArtistCatalogPort(database)
    private val profile = binding?.serverProfileId?.value
    private val moments = MomentRepository(database, profile ?: "legacy-unscoped")
    private val user = binding?.userId?.value
    private val personal = core.libraryEntries(profile, 10001, user)

    suspend fun find(command: Find): LibraryMatches {
        val query = command.query
        if (command.kind == Kind.Favorites && query.isEmpty()) {
            val label = choiceLabel(Kind.Favorites, "", null)
            return LibraryMatches(listOf(LibraryChoice(Kind.Favorites, "", label, 0)), false)
        }
        val candidates = mutableListOf<LibraryChoice>()
        val context = currentCoroutineContext()
        var clipped = false
        fun accepts(kind: Kind) = if (command.next) kind == Kind.Track
            else command.kind == Kind.Any || command.kind == kind

        if (accepts(Kind.Track)) {
            val hits = LocalTrackSearchRepository(database).search(query, profile, 200, LibrarySearchKind.Track)
            val titleQuery = TrackTitleQuery(query)
            val ids = hits.mapTo(hashSetOf()) { it.localUserTrackRefId }
            val rows = personal.first()
            clipped = rows.size > 10000 || hits.size == 200
            for (row in rows) {
                context.ensureActive()
                val id = row.localUserTrackRefId
                val rank = VoiceNames.rank(query, row.title, false) ?: if (id in ids || titleQuery.matches(row.title) ||
                    row.sources.any { it.localUserTrackRefId in ids || titleQuery.matches(it.title) }) 3 else continue
                val label = listOfNotNull(row.title, row.artistName).joinToString(" — ")
                candidates += LibraryChoice(Kind.Track, id, label, rank)
            }
        }
        if (accepts(Kind.Artist) || command.kind == Kind.Favorites) {
            val rows = artists.personalMatches(artistScope(profile)) { artist ->
                VoiceNames.rank(query, artist.name, true) != null
            }
            clipped = clipped || rows.size == 500
            for (row in rows) {
                val rank = VoiceNames.rank(query, row.name, true) ?: continue
                val label = listOfNotNull(row.name, row.disambiguation, row.countryCode).joinToString(" · ")
                candidates += LibraryChoice(Kind.Artist, row.key.artistId.value,
                    choiceLabel(Kind.Artist, label, null), rank, row.key)
            }
        }
        if (accepts(Kind.Album)) {
            val rows = core.releaseSummaries(profile, 1000).first()
            clipped = clipped || rows.size >= 1000
            for (row in rows) {
                if (row.catalogueOnly || row.ownedTrackCount == 0) continue
                val rank = VoiceNames.rank(query, row.title, false) ?: continue
                val label = listOfNotNull(row.title, row.artistName, row.releaseDateText).joinToString(" · ")
                candidates += LibraryChoice(Kind.Album, row.stableId, choiceLabel(Kind.Album, label, null), rank)
            }
        }
        if (accepts(Kind.Playlist)) {
            val rows = core.playlists(profile, 500).first()
            clipped = clipped || rows.size == 500
            for (row in rows) {
                val rank = VoiceNames.rank(query, row.title, false) ?: continue
                candidates += LibraryChoice(Kind.Playlist, row.stableId,
                    choiceLabel(Kind.Playlist, row.title, null), rank)
            }
            val lists = moments.playlists.first()
            clipped = clipped || lists.size > 500
            for (list in lists.take(500)) {
                val rank = VoiceNames.rank(query, list.name, false) ?: continue
                candidates += LibraryChoice(Kind.Playlist, list.id,
                    choiceLabel(Kind.Playlist, list.name, null), rank, momentList = list)
            }
        }
        val top = candidates.minOfOrNull { it.score } ?: return LibraryMatches(emptyList(), clipped)
        val ranked = candidates.asSequence().filter { it.score == top }
            .distinctBy { Triple(it.kind, it.id, it.momentList != null) }.take(8).toList()
        val trackIds = ranked.filter { it.kind == Kind.Track }.map { it.id }
        val versions = if (trackIds.isEmpty()) emptyMap() else database.libraryDao()
            .waveRecordings(profile ?: "legacy-unscoped", trackIds).associateBy { it.refId }
        val choices = ranked.map { item ->
            if (item.kind != Kind.Track) return@map item
            val row = core.trackDetail(item.id, profile)
            val version = versions[item.id]
            val label = listOfNotNull(item.label, row?.albumName, version?.versionText ?: version?.recordingKind)
                .joinToString(" · ")
            item.copy(label = choiceLabel(Kind.Track, label, row?.durationMs))
        }
        val duplicateLabels = choices.groupingBy { it.label }.eachCount()
        return LibraryMatches(choices.map { item ->
            if (duplicateLabels.getValue(item.label) == 1) item
            else item.copy(label = item.label + " · " + item.id.takeLast(8))
        }, clipped)
    }

    suspend fun resolve(command: Find, item: LibraryChoice): LibrarySelection {
        item.momentList?.let { list ->
            require(!command.next && command.kind in setOf(Kind.Any, Kind.Playlist) && item.kind == Kind.Playlist)
            require(list.profile == moments.profile && list.id == item.id)
            val clips = moments.dao.snapshot(moments.profile, list.id).filter { it.ref != null }
            return LibrarySelection(item.label, clips.map { it.entry.id to checkNotNull(it.ref) },
                collection = list.id, playlist = true, moments = MomentSelection(list, clips))
        }
        val favorite = command.kind == Kind.Favorites
        val rows = when (item.kind) {
            Kind.Album -> {
                // A saved release may also describe unsaved catalog tracks. Never expand to those.
                val owned = core.libraryEntries(profile, ownerUserId = user).first()
                    .flatMapTo(hashSetOf()) { row -> row.sources.ifEmpty { listOf(row) }.map { it.localUserTrackRefId } }
                localAlbumRows(core.releaseDetail(item.id, profile)?.tracks.orEmpty()).filter { it.second in owned }
            }
            Kind.Playlist -> playlistPlaybackOrder(core.playlistOrder(item.id, profile), hiddenEntries(item.id), false)
            else -> {
                val appearances = item.artistKey?.let { key ->
                    artists.allAppearances(key).mapNotNullTo(hashSetOf()) {
                        (it.localTarget as? ArtistLocalTarget.Track)?.localUserTrackRefId
                    }
                }
                personal.first().asSequence().filter { row ->
                    (!favorite || row.loved) &&
                        (item.kind != Kind.Track || row.localUserTrackRefId == item.id) &&
                        (appearances == null || row.localUserTrackRefId in appearances ||
                            row.sources.any { it.localUserTrackRefId in appearances })
                }.distinctBy { it.localUserTrackRefId }.map {
                    it.localUserTrackRefId to it.localUserTrackRefId
                }.take(10000).toList()
            }
        }
        return LibrarySelection(item.label, rows, item.id.takeIf { item.kind in setOf(Kind.Album, Kind.Playlist) },
            item.kind == Kind.Album, item.kind == Kind.Playlist, favorite)
    }
}
