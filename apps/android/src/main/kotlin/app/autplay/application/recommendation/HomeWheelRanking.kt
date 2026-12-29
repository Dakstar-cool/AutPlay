package app.autplay.application.recommendation

import androidx.room3.withReadTransaction
import app.autplay.application.library.TrackMetadata
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.entity.TrackMetadataEntity
import app.autplay.application.statistics.metadataGenres
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.dao.LibraryDao
import app.autplay.data.local.dao.WaveRecordingRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

data class HomeWheelMix(
    val genre: String,
    val packId: String?,
    val trackIds: Set<String>,
    val libraryFallbackIds: Set<String> = emptySet(),
    val pulseKeys: Set<String> = emptySet(),
    val recordingCount: Int = trackIds.size,
    val durationMs: Long = 0L,
    val ancestors: List<String> = emptyList(),
) {
    val isAvailable: Boolean get() = recordingCount >= HomeWheelRanking.MIN_MIX_TRACKS &&
        durationMs >= HomeWheelRanking.MIN_MIX_DURATION_MS
}

internal data class HomeWheelSuggestions(
    val weights: Map<String, Double> = emptyMap(),
    val mixes: Map<String, HomeWheelMix> = emptyMap(),
    val taste: HomeWheelTaste = HomeWheelTaste(),
    val packExpiresAtMs: Long? = null,
    val historyRefreshAtMs: Long? = null,
) {
    val nextRefreshAtMs: Long? get() = listOfNotNull(packExpiresAtMs, historyRefreshAtMs).minOrNull()
}

internal object HomeWheelRanking {
    const val MIN_MIX_TRACKS = 2
    const val MIN_MIX_DURATION_MS = 30 * 60 * 1000L
    private const val METADATA_PAGE_SIZE = 200
    const val INITIAL_MIX_SIZE = 100

    fun cardGenres(payload: String): Set<String> = metadataGenres(payload).mapNotNullTo(mutableSetOf()) { genre ->
        HomeWheelTags.genre(genre)
    }

    internal fun metadata(payload: String): TrackMetadata? {
        if (payload.length > 140_000) return null
        return runCatching { TrackMetadata.decode(Json.parseToJsonElement(payload).jsonObject) }.getOrNull()
    }

    private fun fieldTags(metadata: TrackMetadata): Set<String> = buildSet {
        metadata.genres().mapNotNullTo(this, HomeWheelTags::genre)
        metadata.moods().mapNotNullTo(this, HomeWheelTags::mood)
    }

    fun cardTags(payload: String): Set<String> = metadata(payload)?.let { fieldTags(it) + Qa167.read(it).axes }.orEmpty()

    fun mixTags(payload: String): Set<String> = metadata(payload)?.let { mixTags(WheelCard(it, Qa167.read(it))) }.orEmpty()

    fun mixTags(card: WheelCard): Set<String> {
        val metadata = card.metadata
        val tags = fieldTags(metadata)
        return buildSet {
            addAll(tags)
            tags.mapNotNullTo(this, HomeWheelTags::family)
            metadata.moods().mapNotNullTo(this, MueWheel::mood)
            addAll(MueWheel.matching(this))
            // Only independent field tags may form new combinations. QA167 supplies its own allowlist.
            addAll(card.qa.axes)
            addAll(card.qa.branches)
            val explicit = NamedWaveMix.explicitTags(metadata, card.qa)
            for (mix in NamedWaveMix.available.values) if (mix.accepts(explicit)) add(mix.key)
        }
    }

    /** A single recording may have independent evidence for several axes, pairs and triples. */
    private class Symbols(private val palette: Map<String, PulseEvidence>) {
        private val labels = mutableMapOf<String, Set<String>>()
        private val tagged = mutableMapOf<String, MutableSet<String>>()

        fun include(genre: String, row: TrackMetadataEntity, card: WheelCard) {
            tagged.getOrPut(genre) { mutableSetOf() }.add(row.localUserTrackRefId)
            labels.getOrPut(row.localUserTrackRefId) {
                PulsePalette.labels(card.metadata, palette[row.localUserTrackRefId]?.takeIf { it.matches(row) }) +
                    card.qa.branches.map(MueWheel::sign)
            }
        }

        fun marks(genre: String, ref: String) = ref in tagged[genre].orEmpty()

        fun common(genre: String, refs: Set<String>): Set<String> {
            val first = refs.firstOrNull() ?: return emptySet()
            // A playlist-only member has no artwork evidence for this particular wave.
            if (!tagged[genre].orEmpty().containsAll(refs)) return emptySet()
            return labels[first].orEmpty().filterTo(mutableSetOf()) { key ->
                PulsePalette.key(genre) in key.split('+') && refs.all { key in labels[it].orEmpty() }
            }
        }
    }

    internal suspend fun suggestions(
        database: AutPlayDatabase, owner: String, feed: HomeFeed?, vaultAvailable: Boolean = false,
        seeds: WheelSeeds = WheelSeeds(), now: Long = System.currentTimeMillis(),
        palette: Map<String, PulseEvidence> = emptyMap(),
        binding: ClientEventBinding? = null,
    ): HomeWheelSuggestions =
        withContext(Dispatchers.IO) {
            val taste = HomeWheelTaste.load(database.trackMetadataDao(), owner, seeds, now)
            // Verify the M04 roster and read its playable members from the same Room snapshot.
            val (personal, playlistTracks) = database.withReadTransaction {
                val weights = PlaylistWaveWeights.load(database, owner, taste.related, binding)
                val tracks = weights.byTrack.keys.chunked(METADATA_PAGE_SIZE).flatMap { ids ->
                    database.libraryDao().playbackCandidates(owner, vaultAvailable, ids.size, randomOrder = false,
                        requireWaveAudio = true, onlyTrackIds = ids, includePlaylist = true,
                        confirmedPlaylistIds = weights.confirmedPlaylists(ids))
                }
                weights to tracks
            }
            val preferences = database.libraryDao().preferencesForProfile(owner, 100).first()
            val excluded = preferences.filter { it.excludedFromTaste || it.preference == "DISLIKED" }
                .mapTo(hashSetOf()) { it.localUserTrackRefId }
            val liked = preferences.filter { !it.excludedFromTaste && it.preference == "LIKED" }
                .mapTo(hashSetOf()) { it.localUserTrackRefId }
            val ownerFeed = feed?.takeIf { it.ownerProfileId == owner }
            val pack = ownerFeed?.let { PersonalWaveQueue(database).wheelPack(it, now) }
            val packRefs = pack?.playableRefs.orEmpty()
            val ranks = ownerFeed?.recommendationSections.orEmpty()
                .values.flatten().associate { it.localUserTrackRefId to it.sourceRank }
            val refs = (liked + ranks.keys) - excluded
            val recordings = WheelRecordings()
            recordings.load(database, owner, refs)
            val preview = if (PulsePalette.qaSnapshotsEnabled) palette else emptyMap()
            val symbols = Symbols(preview)
            val genreTracks = mutableMapOf<String, WheelRecordings.Candidates>()
            val signals = mutableMapOf<String, MutableMap<String, Double>>()
            for (bound in database.trackMetadataDao().waveMetadata(owner, refs.toList())) {
                val row = bound.metadata
                val id = row.localUserTrackRefId
                val weight = (if (id in liked) 2.0 else 0.0) + (ranks[id]?.let { 1.5 / it.coerceAtLeast(1) } ?: 0.0)
                val card = WheelCard.read(bound) ?: continue
                for (genre in mixTags(card)) {
                    if (personal.rejects(id, genre)) continue
                    signals.getOrPut(genre) { mutableMapOf() }[id] = weight
                    if (id in ranks && id in packRefs && genreTracks.getOrPut(genre) { recordings.Candidates() }.add(id)) {
                        symbols.include(genre, row, card)
                    }
                }
            }
            for (id in ranks.keys) {
                if (id !in packRefs) continue
                for (genre in personal.byTrack[id].orEmpty().keys) {
                    genreTracks.getOrPut(genre) { recordings.Candidates() }.add(id)
                }
            }
            val scores = signals.mapValuesTo(mutableMapOf()) { (_, values) ->
                recordings.contribution(values.keys) { id -> values.getValue(id) }
            }
            val fromLibrary = libraryMixes(database, owner, vaultAvailable, symbols, personal, recordings, playlistTracks)
            val fromPack = if (pack == null) emptyMap() else genreTracks.mapNotNull { (genre, tracks) ->
                tracks.mix(genre, pack.packId, pulseKeys = symbols.common(genre, tracks.refs))?.let { genre to it }
            }.toMap()
            val listens = database.historyDao().activityListens(owner, now - ActivityListening.WINDOW_MS, now, null)
            val playable = playableMixes(database.libraryDao(), owner, now, fromLibrary, fromPack, pack) { genre, id ->
                symbols.marks(genre, id) || personal.marks(id, genre)
            }
            for ((genre, mix) in playable.mixes) {
                val contribution = recordings.contribution(mix.trackIds + mix.libraryFallbackIds) {
                    personal.byTrack[it]?.get(genre) ?: 0.0
                }
                if (contribution > 0) scores[genre] = (scores[genre] ?: 0.0) + contribution
            }
            playable.copy(weights = scores, taste = taste.copy(activityScores = ActivityListening.preferences(listens, now)))
        }

    /** The pack and its fallback must each qualify on their own. Keep alternate
     * references for the final transactional check, but count the songs the queue can play. */
    internal suspend fun playableMixes(
        dao: LibraryDao, owner: String, now: Long, library: Map<String, HomeWheelMix>,
        ranked: Map<String, HomeWheelMix>, pack: PersonalWaveQueue.WheelPack?,
        marked: (String, String) -> Boolean = { _, _ -> true },
    ): HomeWheelSuggestions {
        val pool = (library.values + ranked.values).flatMap { it.trackIds }.distinct()
        val durations = dao.wheelDurations(owner, pool)
        val rows = mutableMapOf<String, WaveRecordingRow>()
        val loaded = hashSetOf<String>()
        suspend fun loadRows(ids: List<String>) {
            for (page in ids.filter(loaded::add).chunked(METADATA_PAGE_SIZE)) {
                for (row in dao.waveRecordings(owner, page)) rows[row.refId] = row
            }
        }
        loadRows(library.values.flatMap { it.trackIds.take(INITIAL_MIX_SIZE) } + ranked.values.flatMap { it.trackIds })
        val history = WaveSelectionHistory(dao, owner, now, pool)
        val selections = mutableMapOf<Pair<Boolean, List<String>>, List<String>>()
        suspend fun measure(mix: HomeWheelMix, ids: List<String>): HomeWheelMix? {
            fun time(id: String) = if (marked(mix.genre, id)) durations[id] ?: 0L else 0L
            if (ids.sumOf(::time) < MIN_MIX_DURATION_MS) return null
            val hints = pack?.takeIf { mix.packId != null }
            val selected = selections.getOrPut((hints != null) to ids) {
                loadRows(ids)
                dao.selectSongRefs(owner, ids, now, wave = true,
                    confirmedVariationRecordings = hints?.confirmedVariations.orEmpty(),
                    lessFrequentRecordings = hints?.lessFrequent.orEmpty(),
                    topRankedRefs = hints?.topRankedRefs, balanceArtists = hints == null,
                    preloaded = ids.mapNotNull(rows::get), evidence = history)
            }
            // Count only the references that survived de-duplication, version and history rules.
            val duration = selected.sumOf(::time)
            // A sufficient preview proves availability. Keep the entire parent pool,
            // including late matches from refinements that didn't qualify themselves.
            val measured = mix.copy(recordingCount = selected.size, durationMs = duration)
            return measured.takeIf { it.isAvailable }
        }
        suspend fun playable(mix: HomeWheelMix): HomeWheelMix? {
            // Keep the normal preview small, but a short or unmeasured first page must
            // not hide a theme that reaches the minimum farther into the library.
            if (mix.packId == null) {
                var limit = INITIAL_MIX_SIZE
                while (limit < mix.trackIds.size) {
                    measure(mix, mix.trackIds.take(limit))?.let { return it }
                    limit *= 2
                }
            }
            return measure(mix, mix.trackIds.toList())
        }
        val result = mutableMapOf<String, HomeWheelMix>()
        for ((genre, mix) in library) playable(mix)?.let { result[genre] = it }
        for ((genre, mix) in ranked) {
            val primary = playable(mix) ?: continue
            val fallback = result[genre]
            result[genre] = if (fallback == null) primary else primary.copy(libraryFallbackIds = fallback.trackIds,
                pulseKeys = primary.pulseKeys intersect fallback.pulseKeys)
        }
        return HomeWheelSuggestions(
            mixes = result,
            packExpiresAtMs = pack?.expiresAtMs?.takeIf { result.values.any { mix -> mix.packId != null } },
            historyRefreshAtMs = history.nextRefreshAtMs(),
        )
    }

    private suspend fun libraryMixes(
        database: AutPlayDatabase, profile: String, vaultAvailable: Boolean, symbols: Symbols,
        personal: PlaylistWaveWeights, recordings: WheelRecordings, playable: List<String>,
    ): Map<String, HomeWheelMix> {
        val byGenre = mutableMapOf<String, WheelRecordings.Candidates>()
        // Include tracks with no metadata row. Rank before measuring playable time.
        recordings.load(database, profile, playable)
        val weighted = mutableMapOf<String, MutableList<String>>()
        for (id in playable) for (genre in personal.byTrack.getValue(id).keys) {
            weighted.getOrPut(genre) { mutableListOf() }.add(id)
        }
        var afterTrackId = ""
        do {
            val page = database.trackMetadataDao().taggedLibraryTracks(profile, afterTrackId, METADATA_PAGE_SIZE)
            if (page.isEmpty()) break
            afterTrackId = page.last().metadata.localUserTrackRefId
            val cards = mutableMapOf<String, Pair<TrackMetadataEntity, WheelCard>>()
            val candidates = buildMap {
                for (bound in page) {
                    val row = bound.metadata
                    val card = WheelCard.read(bound) ?: continue
                    val genres = mixTags(card).filterNotTo(mutableSetOf()) { personal.rejects(row.localUserTrackRefId, it) }
                    if (genres.isNotEmpty()) {
                        put(row.localUserTrackRefId, genres)
                        cards[row.localUserTrackRefId] = row to card
                    }
                }
            }
            if (candidates.isNotEmpty()) {
                val eligible = database.libraryDao().playbackCandidates(
                    profile, vaultAvailable, candidates.size, randomOrder = false,
                    requireWaveAudio = true, onlyTrackIds = candidates.keys.toList(),
                )
                recordings.load(database, profile, eligible)
                for (id in eligible) {
                    for (genre in candidates.getValue(id)) {
                        val tracks = byGenre.getOrPut(genre) { recordings.Candidates() }
                        if (tracks.add(id)) {
                            cards[id]?.let { (row, card) -> symbols.include(genre, row, card) }
                        }
                    }
                }
            }
        } while (page.size == METADATA_PAGE_SIZE)
        for ((genre, ids) in weighted) {
            val tagged = byGenre[genre]?.refs.orEmpty()
            ids.sortByDescending { personal.byTrack.getValue(it)[genre] }
            val selected = recordings.Candidates()
            for (id in ids.asSequence() + tagged.asSequence()) {
                selected.add(id)
            }
            byGenre[genre] = selected
        }
        return byGenre.mapNotNull { (genre, tracks) ->
            tracks.mix(genre, pulseKeys = symbols.common(genre, tracks.refs))?.let { genre to it }
        }.toMap()
    }

    fun ring(hour: Int, genreWeights: Map<String, Double> = emptyMap(), playable: Set<String> = emptySet(),
             taste: HomeWheelTaste = HomeWheelTaste()): List<String> {
        val weights = genreWeights.toMutableMap()
        taste.activityScores.forEach { (id, value) -> weights[id] = weights.getOrDefault(id, 0.0) + value }
        val available = playable.filterTo(mutableSetOf()) { id ->
            id in NamedWaveMix.available || PlaylistThemes.supported(id)
        }
        val base = WaveWheel.ring(hour, weights, available)
        val arranged = taste.arrange(base, available)
        val preferred = base.first()
        val order = if (taste.activityScores.getOrDefault(preferred, 0.0) >= 3.0) {
            listOf(preferred) + arranged.filterNot { it == preferred }
        } else arranged
        val happy = taste.activityScores.getOrDefault("happy", 0.0)
        val sad = taste.activityScores.getOrDefault("sad", 0.0)
        // Hide only the wheel card. Search still uses the complete mix catalogue.
        return if (happy >= 8.0 && happy > 4 * (sad + 1)) order - "sad" else order
    }
}
