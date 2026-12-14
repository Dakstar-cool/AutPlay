package app.autplay.application.recommendation

import app.autplay.application.library.TrackMetadata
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

    fun cardTags(payload: String): Set<String> {
        if (payload.length > 140_000) return emptySet()
        val metadata = runCatching { TrackMetadata.decode(Json.parseToJsonElement(payload).jsonObject) }.getOrNull()
            ?: return emptySet()
        return buildSet {
            metadata.genres().mapNotNullTo(this, HomeWheelTags::genre)
            metadata.moods().mapNotNullTo(this, HomeWheelTags::mood)
        }
    }

    fun mixTags(payload: String): Set<String> {
        val tags = cardTags(payload)
        return tags + tags.mapNotNull(HomeWheelTags::family)
    }

    suspend fun suggestions(
        database: AutPlayDatabase, owner: String, feed: HomeFeed?, vaultAvailable: Boolean = false,
        seeds: WheelSeeds = WheelSeeds(), now: Long = System.currentTimeMillis(),
    ): HomeWheelSuggestions =
        withContext(Dispatchers.IO) {
            val preferences = database.libraryDao().preferencesForProfile(owner, 100).first()
            val excluded = preferences.filter { it.excludedFromTaste || it.preference == "DISLIKED" }
                .mapTo(hashSetOf()) { it.localUserTrackRefId }
            val liked = preferences.filter { !it.excludedFromTaste && it.preference == "LIKED" }
                .mapTo(hashSetOf()) { it.localUserTrackRefId }
            val ownerFeed = feed?.takeIf { it.ownerProfileId == owner }
            val ranks = ownerFeed?.recommendationSections.orEmpty()
                .values.flatten().associate { it.localUserTrackRefId to it.sourceRank }
            val refs = (liked + ranks.keys) - excluded
            val genreTracks = mutableMapOf<String, MutableSet<String>>()
            val scores = mutableMapOf<String, Double>()
            for (row in database.trackMetadataDao().forTracks(owner, refs.toList())) {
                val id = row.localUserTrackRefId
                val weight = (if (id in liked) 2.0 else 0.0) + (ranks[id]?.let { 1.5 / it.coerceAtLeast(1) } ?: 0.0)
                for (genre in mixTags(row.payloadJson)) {
                    scores[genre] = scores.getOrDefault(genre, 0.0) + weight
                    if (id in ranks) genreTracks.getOrPut(genre) { mutableSetOf() }.add(id)
                }
            }
            val fromLibrary = libraryMixes(database, owner, vaultAvailable)
            val packId = ownerFeed?.takeUnless { it.isStaleFallback }?.packId
            val fromPack = if (packId == null) emptyMap() else genreTracks.filterValues { it.size >= MIN_MIX_TRACKS }
                .mapValues { (genre, refs) ->
                    HomeWheelMix(genre, packId, refs, libraryFallbackIds = fromLibrary[genre]?.trackIds.orEmpty())
                }
            val listens = database.historyDao().activityListens(owner, now - ActivityListening.WINDOW_MS, now, null)
            val taste = HomeWheelTaste.load(database.trackMetadataDao(), owner, seeds, now)
                .copy(activityScores = ActivityListening.preferences(listens, now))
            HomeWheelSuggestions(scores, fromLibrary + fromPack, taste)
        }

    private suspend fun libraryMixes(
        database: AutPlayDatabase, profile: String, vaultAvailable: Boolean,
    ): Map<String, HomeWheelMix> {
        val byGenre = mutableMapOf<String, MutableSet<String>>()
        var afterTrackId = ""
        do {
            val page = database.trackMetadataDao().taggedLibraryTracks(profile, afterTrackId, METADATA_PAGE_SIZE)
            if (page.isEmpty()) break
            afterTrackId = page.last().localUserTrackRefId
            val tags = page.associate { it.localUserTrackRefId to mixTags(it.payloadJson) }
                .filterValues { genres -> genres.any { (byGenre[it]?.size ?: 0) < MAX_TRACKS_PER_MIX } }
            if (tags.isNotEmpty()) {
                val eligible = database.libraryDao().playbackCandidates(
                    profile, vaultAvailable, tags.size, randomOrder = false,
                    requireWaveAudio = true, onlyTrackIds = tags.keys.toList(),
                )
                for (id in eligible) {
                    for (genre in tags.getValue(id)) {
                        val tracks = byGenre.getOrPut(genre) { linkedSetOf() }
                        if (tracks.size < MAX_TRACKS_PER_MIX) tracks.add(id)
                    }
                }
            }
        } while (page.size == METADATA_PAGE_SIZE)
        return byGenre.filterValues { it.size >= MIN_MIX_TRACKS }
            .mapValues { (genre, refs) -> HomeWheelMix(genre, packId = null, trackIds = refs) }
    }

    fun ring(hour: Int, genreWeights: Map<String, Double> = emptyMap(), playable: Set<String> = emptySet(),
             taste: HomeWheelTaste = HomeWheelTaste()): List<String> {
        val weights = genreWeights.toMutableMap()
        taste.activityScores.forEach { (id, value) -> weights[id] = weights.getOrDefault(id, 0.0) + value }
        val available = playable.filterTo(mutableSetOf()) { id ->
            WaveWheel.genre(id) == id || HomeWheelTags.customLabel(id) != null || WaveActivities.fromTag(id) == id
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
