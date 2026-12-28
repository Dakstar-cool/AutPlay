package app.autplay.voice

import app.autplay.application.artist.ArtistExclusions
import app.autplay.application.playback.NewPlaybackQueueEntry
import app.autplay.application.recommendation.HomeFeed
import app.autplay.application.recommendation.HomeRecommendationItem
import app.autplay.application.recommendation.HomeWheelRanking
import app.autplay.application.recommendation.OfflineRecommendationRepository
import app.autplay.application.recommendation.PersonalWaveQueue
import app.autplay.application.recommendation.eligibleRecordings
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.voice.SimilarityCandidate
import app.autplay.application.voice.SimilarityTags
import app.autplay.application.voice.rankSimilar
import app.autplay.data.local.AutPlayDatabase
import app.autplay.domain.LocalId

/** Bounded local recommendation pass. Neither search text nor the source track is sent as a seed. */
internal class SimilarTrackSearch(
    private val database: AutPlayDatabase,
    private val binding: ClientEventBinding?,
    feed: HomeFeed?,
    private val online: Boolean,
) {
    private val scope = binding?.serverProfileId?.value
    private val profile = scope ?: "legacy-unscoped"
    private val library = database.libraryDao()
    private val blocks = ArtistExclusions(database)
    private val active = feed?.takeIf {
        binding != null && it.ownerProfileId == profile && it.ownerUserId == binding.userId.value &&
            it.ownerDeviceId == binding.deviceId.value && !it.isStaleFallback
    }

    private suspend fun tags(ids: List<String>): Map<String, SimilarityTags> = buildMap {
        for (page in ids.distinct().chunked(200)) {
            for (row in database.trackMetadataDao().forTracks(profile, page)) {
                val card = HomeWheelRanking.metadata(row.payloadJson) ?: continue
                put(row.localUserTrackRefId, SimilarityTags.from(card.genres(), card.moods()))
            }
        }
    }

    class Selection(val entry: NewPlaybackQueueEntry, val stillEligible: suspend () -> Boolean)

    suspend fun choose(snapshot: String, current: String, playable: suspend (String) -> Boolean): Selection? {
        val seed = tags(listOf(current))[current]?.takeIf { it.genres.isNotEmpty() } ?: return null
        val now = System.currentTimeMillis()
        val cached = binding?.let { PersonalWaveQueue(database).cachedHints(it, now) }
        val cachedRanks = cached?.ranks.orEmpty()
        val shown = active?.recommendationSections.orEmpty().values.flatten()
            .sortedByDescending { it.sourceRank }.associateBy { it.localUserTrackRefId }
        val libraryIds = library.similarLibraryCandidates(profile, binding != null && online,
            cachedRanks.keys.toList(), 500).toSet()
        val candidates = (libraryIds + shown.keys).distinct().filterNot { it == current }
        if (candidates.isEmpty()) return null
        val cards = tags(candidates)
        val recordings = candidates.chunked(400).flatMap { library.waveRecordings(profile, it) }
        val ranks = recordings.associate { row ->
            row.refId to minOf(row.catalogRecordingId?.let(cachedRanks::get) ?: Int.MAX_VALUE,
                shown[row.refId]?.takeIf { it.recordingId == row.catalogRecordingId }?.sourceRank ?: Int.MAX_VALUE)
        }
        fun ordered(tags: Map<String, SimilarityTags>) = seed.rankSimilar(tags.map { (id, tag) ->
            SimilarityCandidate(id, tag, ranks[id] ?: Int.MAX_VALUE)
        })
        val queue = library.queuedWaveRecordings(profile, snapshot)
        val queuedVersions = queue.associateBy { it.refId }
        val candidateVersions = recordings.associateBy { it.refId }
        if (current !in queuedVersions) return null
        val ranked = ordered(cards)
        // Keep version metadata for unranked relatives as evidence. Only ranked IDs can be played.
        val selected = database.eligibleRecordings(profile, ranked, now, wave = true, queued = queue,
            confirmedVariationRecordings = cached?.confirmedVariations.orEmpty(),
            lessFrequentRecordings = cached?.lessFrequent.orEmpty(),
            preloaded = recordings, queueSize = queue.size)
        // Re-evaluate the *actual* selected refs, including fresh metadata and exclusions.
        val selectedCards = tags(selected)
        for (id in ordered(selectedCards)) {
            if (id == current || !library.wavePlaybackAllowed(profile, id)) continue
            val version = candidateVersions[id] ?: continue
            val item = shown[id]?.takeIf { it.recordingId == version.catalogRecordingId }
            if (item == null && id !in libraryIds) continue
            if (!playable(id)) continue
            val attribution = item?.let { frozenPresentation(it) }
            if (attribution == null && id !in libraryIds) continue
            // Opening an audio source can suspend while the catalog relinks a local ref to
            // a different song. Recheck the version used for deduplication, not just its ID.
            suspend fun unchanged(): Boolean {
                if (library.waveRecordings(profile, listOf(id)).singleOrNull() != version) return false
                if (library.queuedWaveRecordings(profile, snapshot).associateBy { it.refId } != queuedVersions) return false
                val latest = tags(listOf(id, current))
                if (latest[current] != seed || latest[id] != selectedCards[id]) return false
                return if (attribution == null) library.isPersonalMember(profile, id)
                else frozenPresentation(item) == attribution
            }
            if (!unchanged() || !library.wavePlaybackAllowed(profile, id) ||
                blocks.blockedTracks(scope, listOf(id)).isNotEmpty()) continue
            val entry = NewPlaybackQueueEntry(LocalId.random(), LocalId(id),
                if (attribution == null) "WAVE" else "RECOMMENDED", "LOCAL_THEN_VAULT", attribution, automatic = true)
            return Selection(entry, ::unchanged)
        }
        return null
    }

    /** Reuse an existing confirmed display only. Local selection must never create a Sona impression. */
    private suspend fun frozenPresentation(item: HomeRecommendationItem): String? {
        val owner = binding ?: return null
        val presentation = active?.presentationId ?: return null
        val mapping = database.recommendationPackDao().presentation(profile, owner.userId.value,
            presentation, item.recommendationRequestId, item.sourceRank) ?: return null
        if (mapping.recordingId != item.recordingId || mapping.surface == "personal_wave") return null
        return try {
            OfflineRecommendationRepository(database).presentedAttribution(owner, LocalId(presentation), item,
                LocalId(mapping.impressionEventId), System.currentTimeMillis())
        } catch (_: IllegalArgumentException) {
            null
        } catch (error: IllegalStateException) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            null
        }
    }
}
