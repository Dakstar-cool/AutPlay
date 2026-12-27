package app.autplay.application.recommendation

import app.autplay.application.library.TrackMetadata
import app.autplay.data.local.entity.TrackMetadataEntity
import app.autplay.application.statistics.metadataGenres
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import app.autplay.data.local.AutPlayDatabase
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
)

internal data class HomeWheelSuggestions(
    val weights: Map<String, Double> = emptyMap(),
    val mixes: Map<String, HomeWheelMix> = emptyMap(),
    val taste: HomeWheelTaste = HomeWheelTaste(),
)

internal object HomeWheelRanking {
    const val MIN_MIX_TRACKS = 2
    private const val METADATA_PAGE_SIZE = 200
    private const val MAX_TRACKS_PER_MIX = 100

    fun cardGenres(payload: String): Set<String> = metadataGenres(payload).mapNotNullTo(mutableSetOf()) { genre ->
        HomeWheelTags.genre(genre)
    }

    internal fun metadata(payload: String): TrackMetadata? {
        if (payload.length > 140_000) return null
        return runCatching { TrackMetadata.decode(Json.parseToJsonElement(payload).jsonObject) }.getOrNull()
    }

    private fun cardTags(metadata: TrackMetadata): Set<String> = buildSet {
        metadata.genres().mapNotNullTo(this, HomeWheelTags::genre)
        metadata.moods().mapNotNullTo(this, HomeWheelTags::mood)
    }

    fun cardTags(payload: String): Set<String> = metadata(payload)?.let(::cardTags).orEmpty()

    fun mixTags(payload: String): Set<String> = metadata(payload)?.let(::mixTags).orEmpty()

    private fun mixTags(metadata: TrackMetadata): Set<String> {
        val tags = cardTags(metadata)
        return buildSet {
            addAll(tags)
            tags.mapNotNullTo(this, HomeWheelTags::family)
            metadata.moods().mapNotNullTo(this, MueWheel::mood)
            addAll(MueWheel.matching(this))
            if (NamedWaveMix.available.isNotEmpty()) {
                val explicit = NamedWaveMix.explicitTags(metadata)
                for (mix in NamedWaveMix.available.values) if (mix.accepts(explicit)) add(mix.key)
            }
        }
    }

    /** Count only the same rows that actually entered the mix, after the library cap and eligibility checks. */
    private class Symbols(private val palette: Map<String, PulseEvidence>) {
        private val labels = mutableMapOf<String, Set<String>>()
        private val tagged = mutableMapOf<String, MutableSet<String>>()

        fun include(genre: String, row: TrackMetadataEntity, card: TrackMetadata) {
            tagged.getOrPut(genre) { mutableSetOf() }.add(row.localUserTrackRefId)
            labels.getOrPut(row.localUserTrackRefId) {
                PulsePalette.labels(card, palette[row.localUserTrackRefId]?.takeIf { it.matches(row) })
            }
        }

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
    ): HomeWheelSuggestions =
        withContext(Dispatchers.IO) {
            val taste = HomeWheelTaste.load(database.trackMetadataDao(), owner, seeds, now)
            val personal = PlaylistWaveWeights.load(database, owner, taste.related)
            val preferences = database.libraryDao().preferencesForProfile(owner, 100).first()
            val excluded = preferences.filter { it.excludedFromTaste || it.preference == "DISLIKED" }
                .mapTo(hashSetOf()) { it.localUserTrackRefId }
            val liked = preferences.filter { !it.excludedFromTaste && it.preference == "LIKED" }
                .mapTo(hashSetOf()) { it.localUserTrackRefId }
            val ownerFeed = feed?.takeIf { it.ownerProfileId == owner }
            val ranks = ownerFeed?.recommendationSections.orEmpty()
                .values.flatten().associate { it.localUserTrackRefId to it.sourceRank }
            val refs = (liked + ranks.keys) - excluded
            val recordings = WheelRecordings()
            recordings.load(database.libraryDao(), owner, refs)
            val preview = if (PulsePalette.qaSnapshotsEnabled) palette else emptyMap()
            val symbols = Symbols(preview)
            val genreTracks = mutableMapOf<String, WheelRecordings.Candidates>()
            val signals = mutableMapOf<String, MutableMap<String, Double>>()
            for (row in database.trackMetadataDao().forTracks(owner, refs.toList())) {
                val id = row.localUserTrackRefId
                val weight = (if (id in liked) 2.0 else 0.0) + (ranks[id]?.let { 1.5 / it.coerceAtLeast(1) } ?: 0.0)
                val card = metadata(row.payloadJson) ?: continue
                for (genre in mixTags(card)) {
                    if (personal.rejects(id, genre)) continue
                    signals.getOrPut(genre) { mutableMapOf() }[id] = weight
                    if (id in ranks && genreTracks.getOrPut(genre) { recordings.Candidates() }.add(id)) {
                        symbols.include(genre, row, card)
                    }
                }
            }
            for (id in ranks.keys) {
                for (genre in personal.byTrack[id].orEmpty().keys) {
                    genreTracks.getOrPut(genre) { recordings.Candidates() }.add(id)
                }
            }
            val scores = signals.mapValuesTo(mutableMapOf()) { (_, values) ->
                recordings.contribution(values.keys) { id -> values.getValue(id) }
            }
            val fromLibrary = libraryMixes(database, owner, vaultAvailable, Symbols(preview), personal, recordings)
            val packId = ownerFeed?.takeUnless { it.isStaleFallback }?.packId
            val fromPack = if (packId == null) emptyMap() else genreTracks.mapNotNull { (genre, tracks) ->
                tracks.mix(genre, packId, fromLibrary[genre], symbols.common(genre, tracks.refs))?.let { genre to it }
            }.toMap()
            val listens = database.historyDao().activityListens(owner, now - ActivityListening.WINDOW_MS, now, null)
            val mixes = fromLibrary + fromPack
            for ((genre, mix) in mixes) {
                val contribution = recordings.contribution(mix.trackIds + mix.libraryFallbackIds) {
                    personal.byTrack[it]?.get(genre) ?: 0.0
                }
                if (contribution > 0) scores[genre] = (scores[genre] ?: 0.0) + contribution
            }
            HomeWheelSuggestions(scores, mixes, taste.copy(activityScores = ActivityListening.preferences(listens, now)))
        }

    private suspend fun libraryMixes(
        database: AutPlayDatabase, profile: String, vaultAvailable: Boolean, symbols: Symbols,
        personal: PlaylistWaveWeights, recordings: WheelRecordings,
    ): Map<String, HomeWheelMix> {
        val byGenre = mutableMapOf<String, WheelRecordings.Candidates>()
        // Include tracks with no metadata row. Rank before applying the per-mix cap.
        val playable = personal.byTrack.keys.chunked(METADATA_PAGE_SIZE).flatMap { ids ->
            database.libraryDao().playbackCandidates(profile, vaultAvailable, ids.size, randomOrder = false,
                requireWaveAudio = true, onlyTrackIds = ids, includePlaylist = true)
        }
        recordings.load(database.libraryDao(), profile, playable)
        val weighted = mutableMapOf<String, MutableList<String>>()
        for (id in playable) for (genre in personal.byTrack.getValue(id).keys) {
            weighted.getOrPut(genre) { mutableListOf() }.add(id)
        }
        var afterTrackId = ""
        do {
            val page = database.trackMetadataDao().taggedLibraryTracks(profile, afterTrackId, METADATA_PAGE_SIZE)
            if (page.isEmpty()) break
            afterTrackId = page.last().localUserTrackRefId
            val cards = mutableMapOf<String, Pair<TrackMetadataEntity, TrackMetadata>>()
            val candidates = buildMap {
                for (row in page) {
                    val card = metadata(row.payloadJson) ?: continue
                    val genres = mixTags(card).filterNotTo(mutableSetOf()) { personal.rejects(row.localUserTrackRefId, it) }
                    if (genres.any { byGenre[it]?.full != true }) {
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
                recordings.load(database.libraryDao(), profile, eligible)
                for (id in eligible) {
                    for (genre in candidates.getValue(id)) {
                        val tracks = byGenre.getOrPut(genre) { recordings.Candidates(MAX_TRACKS_PER_MIX) }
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
            val selected = recordings.Candidates(MAX_TRACKS_PER_MIX)
            for (id in ids.asSequence() + tagged.asSequence()) {
                selected.add(id)
                if (selected.full) break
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
