package app.autplay.application.recommendation

import app.autplay.data.local.preferCollections
import app.autplay.application.library.WaveArtworkRequest
import androidx.room3.withWriteTransaction
import app.autplay.application.playback.NewPlaybackQueueEntry
import app.autplay.application.playback.OrdinaryQueueReplacementGuard
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.application.server.ServerRecommendationResult
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.sync.SyncBindingInitializer
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.dao.LocalRecommendationCandidateRow
import app.autplay.data.local.dao.WaveRecordingRow
import app.autplay.data.security.BindingAuthorityWriteGate
import app.autplay.domain.LocalId
import app.autplay.domain.DeviceId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One personal queue, whether the P11 order arrived just now or in an offline pack. */
internal class PersonalWaveQueue(
    private val database: AutPlayDatabase,
    private val stillConnected: () -> Boolean = { true },
) {
    private class Preparation(val owner: ClientEventBinding, val wave: PersonalWaveSession) {
        val created = android.os.SystemClock.elapsedRealtime()
        val result = CompletableDeferred<PersonalWaveFetch>()
    }

    private var pending: Preparation? = null
    internal val artwork = MutableStateFlow<WaveArtworkRequest?>(null)

    private suspend fun newSession(profile: String?): PersonalWaveSession {
        val previous = database.queueDao().activeSnapshotOnce()
        return PersonalWaveSession.start(previous?.takeIf { it.serverProfileId == profile }?.listeningContext)
    }

    /** Owned by the visible Home screen. Only start() may activate a queue or record impressions. */
    suspend fun prepare(
        binding: ClientEventBinding,
        fetch: suspend (ClientEventBinding, PersonalWaveSession) -> ServerRecommendationResult,
        warmTracks: suspend (List<LocalId>) -> Unit,
    ) {
        val slot = Preparation(binding, newSession(binding.serverProfileId.value))
        synchronized(this) { pending = slot }
        try {
            val result = PersonalWaveFetch.load { fetch(binding, slot.wave) }
            slot.result.complete(result)
            val order = remoteOrder(result.response ?: return)
            if (order.items.isNotEmpty()) {
                // A fresh installation can receive its server ranking before the first library sync.
                val tracks = database.syncDao().observeCursor(binding.serverProfileId.value).map { cursor ->
                    if (synchronized(this) { pending !== slot }) return@map emptyList()
                    if (cursor?.deviceId != binding.deviceId.value ||
                        (binding.journalEpoch != null && cursor.journalEpoch != binding.journalEpoch.value)) return@map null
                    rankedEntries(binding, slot.wave, order, true, System.currentTimeMillis())
                        .map { it.trackRefId }.takeIf { it.isNotEmpty() }
                }.first { it != null }.orEmpty()
                if (tracks.isNotEmpty() && synchronized(this) { pending === slot }) {
                    artwork.value = WaveArtworkRequest(binding, tracks.map { it.value })
                    warmTracks(tracks.take(3))
                }
            }
            // Keep the selection available while this screen is visible. A later tap checks its age.
            kotlinx.coroutines.awaitCancellation()
        } finally {
            synchronized(this) { if (pending === slot) pending = null }
            slot.result.complete(PersonalWaveFetch.local)
        }
    }

    suspend fun start(
        binding: ClientEventBinding?,
        replacement: OrdinaryQueueReplacementGuard,
        online: Boolean,
        stillActive: () -> Boolean,
        mix: HomeWheelMix? = null,
        unfamiliarOnly: Boolean = false,
        fetch: suspend (ClientEventBinding, PersonalWaveSession) -> ServerRecommendationResult,
    ): LocalId? {
        require(!unfamiliarOnly || mix == null)
        val profile = binding?.serverProfileId?.value
        if (mix?.packId != null && binding == null) return null
        val current = when {
            unfamiliarOnly -> PersonalWaveSession.start("GENERAL", unfamiliarOnly = true)
            mix != null -> PersonalWaveSession.start("GENERAL", genre = mix.genre)
            else -> newSession(profile)
        }
        val slot = if (mix != null) null else synchronized(this) {
            pending.also { pending = null }?.takeIf {
                online && it.owner == binding && it.wave.mode == current.mode && !unfamiliarOnly &&
                    it.wave.date == current.date && it.wave.hour == current.hour &&
                    android.os.SystemClock.elapsedRealtime() - it.created < 120_000
            }
        }
        val wave = slot?.wave ?: current
        val result = when {
            mix != null -> PersonalWaveFetch.local
            slot != null -> slot.result.await()
            online && binding != null -> PersonalWaveFetch.load(unfamiliarOnly = wave.unfamiliarOnly) {
                fetch(binding, wave)
            }
            else -> PersonalWaveFetch.local
        }
        // An ordinary pack or a library sample cannot prove a QA167 match.
        check(!unfamiliarOnly || result.response != null) { "UNFAMILIAR_WAVE_UNAVAILABLE" }
        var covers: WaveArtworkRequest? = null
        val activated = BindingAuthorityWriteGate.serialized {
            check(stillActive()) { "WAVE_OWNER_CHANGED" }
            database.withWriteTransaction {
                val journalBinding = binding?.let {
                    val cursor = SyncBindingInitializer(database).ensure(it)
                    check(it.journalEpoch == null || it.journalEpoch.value == cursor.journalEpoch)
                    it.copy(journalEpoch = LocalId(cursor.journalEpoch))
                }
                val now = System.currentTimeMillis()
                val playlistWeights = if (mix != null)
                    PlaylistWaveWeights.load(database, profile ?: "legacy-unscoped", binding = journalBinding) else null
                val connected = online && binding != null && stillConnected()
                val vault = result.useVault(connected)
                val remoteRanking = result.response?.let(::remoteOrder)
                val remoteEntries = if (binding != null && remoteRanking != null) {
                    rankedEntries(binding, wave, remoteRanking, vault, now)
                } else emptyList()
                if (unfamiliarOnly && remoteEntries.isEmpty()) return@withWriteTransaction null
                val cached = if (binding != null && remoteEntries.isEmpty() && (mix == null || mix.packId != null)) {
                    cachedOrder(binding, now)
                } else null
                // Without a fresh ranking, admit confirmed library audio only. The client
                // must still resolve and authorize each stream when playback starts.
                val recover = wave.isGeneral && vault && remoteEntries.isEmpty()
                val owner = profile ?: "legacy-unscoped"
                suspend fun sample() = database.libraryDao().playbackCandidates(
                    owner, vaultAvailable = vault, limit = 200, randomOrder = vault,
                    includeSyncedCatalog = vault && remoteRanking != null, balanceArtists = true, requireWaveAudio = true,
                )
                val recommended = remoteEntries.ifEmpty {
                    if (binding != null && cached != null && (mix == null || cached.pack?.value == mix.packId)) {
                        rankedEntries(binding, wave, cached, false, now, mix, weights = playlistWeights,
                            supplement = if (recover) sample() else emptyList())
                    } else emptyList()
                }
                val selected = if (mix != null && recommended.size < HomeWheelRanking.MIN_MIX_TRACKS) {
                    val available = if (mix.packId == null) mix.trackIds else mix.libraryFallbackIds
                    libraryMixEntries(profile, binding, connected, mix, available, now, playlistWeights)
                        .takeIf { it.size >= HomeWheelRanking.MIN_MIX_TRACKS } ?: return@withWriteTransaction null
                } else recommended
                val chosen = selected.ifEmpty {
                    val sampled = sample()
                    val ranking = remoteRanking ?: cached
                    database.eligibleRecordings(owner, database.preferCollections(binding?.userId?.value ?: database.portableAccountDao().scope(owner)?.accountId ?: owner, owner, sampled), now, wave = true,
                        confirmedVariationRecordings = ranking?.confirmedVariations.orEmpty(),
                        lessFrequentRecordings = ranking?.lessFrequent.orEmpty(), balanceArtists = true,
                        generalWave = wave.isGeneral).map(::fallbackEntry)
                }
                // Recheck Sona at the first refill instead of saving up to 200 provisional songs.
                val entries = if (recover) chosen.take(WAVE_PREVIEW_SIZE) else chosen
                if (entries.isEmpty()) return@withWriteTransaction null
                check(stillActive()) { "WAVE_OWNER_CHANGED" }
                PlaybackPersistenceRepository(database).activateQueue(
                    wave.id, entries, "USER", wave.queueContext(journalBinding), profile, wave.mode, now,
                    ordinaryReplacementGuard = replacement, wavePath = mix?.let { WavePath.start(it).encoded },
                )
                if (mix != null && playlistWeights != null) {
                    WaveQuestions.schedule(database, profile ?: "legacy-unscoped", wave.id.value,
                        mix.genre, entries, playlistWeights)
                }
                // Queue writes suspend. A newer manual choice must still roll back this whole transaction.
                check(stillActive()) { "WAVE_OWNER_CHANGED" }
                if (binding != null && connected) covers = WaveArtworkRequest(binding, entries.map { it.trackRefId.value })
                wave.id
            }
        }
        if (activated != null) artwork.value = covers
        return activated
    }

    private fun fallbackEntry(ref: String) =
        NewPlaybackQueueEntry(LocalId.random(), LocalId(ref), "WAVE", "LOCAL_THEN_VAULT", automatic = true)

    private suspend fun libraryMixEntries(
        profileId: String?, binding: ClientEventBinding?, online: Boolean, mix: HomeWheelMix,
        trackIds: Set<String>, now: Long, weights: PlaylistWaveWeights?,
    ): List<NewPlaybackQueueEntry> {
        if (trackIds.size < HomeWheelRanking.MIN_MIX_TRACKS) return emptyList()
        val genre = mix.genre
        val profile = profileId ?: "legacy-unscoped"
        val library = database.libraryDao()
        val account = binding?.userId?.value ?: database.portableAccountDao().scope(profile)?.accountId ?: profile
        // A wheel entry is a snapshot. Recheck after late exclusions or a lost source
        // before replacing the current queue. Direct, non-catalogue playback has no time gate.
        val pool = if (trackIds.size > HomeWheelRanking.INITIAL_MIX_SIZE) trackIds.shuffled() else trackIds.toList()
        val candidates = mutableListOf<String>()
        var limit = HomeWheelRanking.INITIAL_MIX_SIZE
        var offset = 0
        while (offset < pool.size) {
            val end = minOf(limit, pool.size)
            for (refs in pool.subList(offset, end).chunked(200)) {
                candidates += library.playbackCandidates(
                    profile, binding != null && online, refs.size, balanceArtists = true, requireWaveAudio = true,
                    onlyTrackIds = refs, includePlaylist = true,
                    confirmedPlaylistIds = weights?.confirmedPlaylists(refs).orEmpty(),
                )
            }
            val matching = database.wheelSelection(profile, genre, candidates, weights)
            val preferred = database.preferCollections(account, profile, candidates.filter(matching::contains))
            val ranked = database.rankActivityTracks(profile, genre, matching.order(preferred), now)
            val rows = if (ranked.size > 200) ranked.chunked(200).flatMap { library.waveRecordings(profile, it) } else null
            val selected = database.eligibleRecordings(profile, ranked, now, wave = true, balanceArtists = true, preloaded = rows)
                .take(PlaybackPersistenceRepository.MAX_QUEUE_ENTRIES)
            if (selected.size >= HomeWheelRanking.MIN_MIX_TRACKS &&
                (!mix.isAvailable || matching.hasMinimumDuration(database, profile, genre, selected, weights))) {
                return selected.map {
                    NewPlaybackQueueEntry(LocalId.random(), LocalId(it), "WAVE", "LOCAL_THEN_VAULT", automatic = true)
                }
            }
            offset = end
            limit *= 2
        }
        return emptyList()
    }

    suspend fun startShared(
        binding: ClientEventBinding,
        replacement: OrdinaryQueueReplacementGuard,
        order: List<SharedWaveTrack>,
        stillActive: () -> Boolean,
    ): LocalId? {
        if (order.isEmpty()) return null
        val profile = binding.serverProfileId.value
        return BindingAuthorityWriteGate.serialized {
            check(stillActive()) { "WAVE_OWNER_CHANGED" }
            database.withWriteTransaction {
                val cursor = SyncBindingInitializer(database).ensure(binding)
                check(binding.journalEpoch == null || binding.journalEpoch.value == cursor.journalEpoch)
                val byRecording = database.recommendationPackDao().localCandidates(
                    profile, binding.userId.value, order.map(SharedWaveTrack::recordingId), 500, activeLibraryOnly = true,
                ).groupBy { it.recordingId }
                val denied = app.autplay.application.artist.ArtistExclusions(database).blockedTracks(
                    profile, byRecording.values.flatten().map { it.localUserTrackRefId },
                )
                val entries = order.mapNotNull { item ->
                    val selected = byRecording[item.recordingId].orEmpty()
                        .filterNot { it.localUserTrackRefId in denied }
                        .filter { it.isLocallyAvailable || item.vault }
                        .maxByOrNull { it.isLocallyAvailable }
                        ?: return@mapNotNull null
                    NewPlaybackQueueEntry(
                        LocalId.random(), LocalId(selected.localUserTrackRefId),
                        "WAVE", "LOCAL_THEN_VAULT", automatic = true,
                    )
                }
                if (entries.isEmpty()) return@withWriteTransaction null
                check(stillActive()) { "WAVE_OWNER_CHANGED" }
                val snapshotId = LocalId.random()
                PlaybackPersistenceRepository(database).activateQueue(
                    snapshotId, entries, "USER", null, profile, "GENERAL", System.currentTimeMillis(),
                    ordinaryReplacementGuard = replacement,
                    initialSessionTasteExcluded = true,
                )
                snapshotId
            }
        }
    }

    private fun remoteOrder(result: ServerRecommendationResult): WaveOrder {
        require(result.replay == "served" && result.items.size <= OfflineRecommendationPackCodec.MAX_ITEMS)
        return WaveOrder(LocalId(result.requestId), null, result.items.map { item ->
            WaveItem(LocalId(item.recordingId), item.sourceRank, item.section, item.confirmedVariation, item.frequentWaveSkips)
        })
    }

    suspend fun continuationEntries(
        binding: ClientEventBinding,
        wave: PersonalWaveSession,
        response: ServerRecommendationResult,
        queued: List<WaveRecordingRow>,
        now: Long,
        queueSize: Int,
    ): List<NewPlaybackQueueEntry> =
        rankedEntries(binding, wave, remoteOrder(response), true, now, queued = queued,
            queueSize = queueSize)

    internal data class CachedHints(
        val ranks: Map<String, Int>,
        val confirmedVariations: Set<String>,
        val lessFrequent: Set<String>,
    )

    internal suspend fun cachedHints(binding: ClientEventBinding, now: Long): CachedHints? =
        cachedOrder(binding, now)?.let { order ->
            CachedHints(order.items.associate { it.recording.value to it.rank },
                order.confirmedVariations, order.lessFrequent)
        }

    internal data class WheelPack(
        val packId: String,
        val expiresAtMs: Long,
        val playableRefs: Set<String>,
        val confirmedVariations: Set<String>,
        val lessFrequent: Set<String>,
        val topRankedRefs: Set<String>,
    )

    /** A Home card may survive a pack refresh or loss of local audio. Use the same
     * fresh pack and device-only selection as start(), without creating a queue. */
    internal suspend fun wheelPack(feed: HomeFeed, now: Long): WheelPack? {
        val id = feed.packId ?: return null
        if (feed.isStaleFallback || feed.recommendationSections.isEmpty()) return null
        val binding = ClientEventBinding(UserId(feed.ownerUserId), DeviceId(feed.ownerDeviceId), ServerProfileId(feed.ownerProfileId))
        val order = cachedOrder(binding, now)?.takeIf { it.pack?.value == id } ?: return null
        val candidates = rankedCandidates(binding, order, vaultAvailable = false, now = now)
        val top = order.topRecordings()
        return WheelPack(id, requireNotNull(order.expiresAtMs), candidates.mapTo(hashSetOf()) { it.localUserTrackRefId },
            order.confirmedVariations, order.lessFrequent,
            candidates.filter { it.recordingId in top }.mapTo(hashSetOf()) { it.localUserTrackRefId })
    }

    private suspend fun cachedOrder(binding: ClientEventBinding, now: Long): WaveOrder? {
        val packs = database.recommendationPackDao().latest(binding.serverProfileId.value, binding.userId.value, 8)
        for (row in packs) {
            val pack = try {
                OfflineRecommendationPackCodec.decode(row, binding, now, OfflinePackExpiryPolicy.FreshOnly)
            } catch (_: OfflinePackException) {
                continue
            }
            val useSkipHints = currentSkipHints(pack.createdAtMs, now)
            return WaveOrder(LocalId(pack.recommendationRequestId), LocalId(pack.offlinePackId),
                pack.items.sortedBy { it.packPosition }.map {
                    WaveItem(LocalId(it.recordingId), it.sourceRank, it.section, LIKED_ORIGINAL_VERSION in it.reasonCodes, useSkipHints && "FREQUENT_WAVE_SKIPS" in it.reasonCodes)
                }, expiresAtMs = pack.expiresAtMs)
        }
        return null
    }

    private suspend fun rankedCandidates(
        binding: ClientEventBinding, order: WaveOrder, vaultAvailable: Boolean, now: Long,
    ): List<LocalRecommendationCandidateRow> {
        require(order.items.all { it.rank in 1..100 && SECTION.matches(it.section) })
        require(order.items.distinctBy { it.recording }.size == order.items.size)
        require(order.items.distinctBy { it.rank }.size == order.items.size)
        return database.recommendationPackDao().localCandidates(
            binding.serverProfileId.value, binding.userId.value, order.items.map { it.recording.value }, 200,
            requireDeviceAudio = true, now = now,
        ).filter { (it.isLocallyAvailable || (vaultAvailable && it.hasVaultCandidate)) &&
            !it.excludedFromTaste && it.preference != "DISLIKED" }
    }

    private suspend fun rankedEntries(
        binding: ClientEventBinding, wave: PersonalWaveSession, order: WaveOrder, vaultAvailable: Boolean, now: Long,
        mix: HomeWheelMix? = null,
        queued: List<WaveRecordingRow> = emptyList(),
        queueSize: Int = 0,
        weights: PlaylistWaveWeights? = null,
        supplement: List<String> = emptyList(),
    ): List<NewPlaybackQueueEntry> {
        val playable = rankedCandidates(binding, order, vaultAvailable, now)
        val candidates = if (wave.unfamiliarOnly && playable.isNotEmpty()) {
            val known = database.recommendationPackDao().knownRecordings(
                binding.serverProfileId.value, playable.map { it.recordingId }.distinct(),
            ).toHashSet()
            playable.filterNot { it.recordingId in known }
        } else playable
        val genreRefs = wave.genre?.let { genre ->
            val refs = candidates.map { row -> row.localUserTrackRefId }
                .filter { mix == null || it in mix.trackIds }
            val personal = weights ?: PlaylistWaveWeights.load(database, binding.serverProfileId.value, binding = binding)
            database.wheelSelection(binding.serverProfileId.value, genre, refs, personal)
        }
        val byRecording = candidates.filter { genreRefs == null || genreRefs.contains(it.localUserTrackRefId) }
            .groupBy { it.recordingId }
        val ranked = order.items.flatMap { item ->
            byRecording[item.recording.value].orEmpty().sortedByDescending { it.isLocallyAvailable }
                .map { it.localUserTrackRefId to item }
        }.toMap()
        val preferred = database.preferCollections(binding.userId.value, binding.serverProfileId.value,
            (ranked.keys + supplement).toList())
        val topRecordings = order.topRecordings()
        val topRankedRefs = ranked.filterValues { it.recording.value in topRecordings }.keys
        val activityOrder = database.rankActivityTracks(binding.serverProfileId.value, wave.genre,
            genreRefs?.order(preferred) ?: preferred, now)
        val eligible = database.eligibleRecordings(binding.serverProfileId.value, activityOrder, now, wave = true,
            confirmedVariationRecordings = order.confirmedVariations, lessFrequentRecordings = order.lessFrequent,
            queued = queued, queueSize = queueSize, topRankedRefs = topRankedRefs,
            generalWave = wave.isGeneral, balanceArtists = supplement.isNotEmpty())
        if (mix?.isAvailable == true && genreRefs != null &&
            !genreRefs.hasMinimumDuration(database, binding.serverProfileId.value, mix.genre, eligible, weights)) return emptyList()
        return buildList {
            for (ref in eligible) {
                val item = ranked[ref]
                if (item == null) {
                    add(fallbackEntry(ref))
                    continue
                }
                val position = size + 1
                val attribution = buildJsonObject {
                    put("recommendation_request_id", order.request.value)
                    put("recording_id", item.recording.value)
                    put("source_rank", item.rank)
                    put("display_position", position)
                    put("section_key", item.section)
                    put("source", if (order.pack == null) "online" else "offline_pack")
                    put("surface", "personal_wave")
                    put("presentation_id", wave.id.value)
                    put("impression_event_local_id", LocalId.random().value)
                    order.pack?.let { put("offline_pack_id", it.value) }
                }
                add(NewPlaybackQueueEntry(LocalId.random(), LocalId(ref),
                    "RECOMMENDED", "LOCAL_THEN_VAULT", attribution.toString(), automatic = true))
            }
        }
    }

    private data class WaveItem(val recording: LocalId, val rank: Int, val section: String, val confirmedVariation: Boolean, val frequentWaveSkips: Boolean)
    private data class WaveOrder(val request: LocalId, val pack: LocalId?, val items: List<WaveItem>, val expiresAtMs: Long? = null) {
        fun topRecordings() = items.sortedBy { it.rank }.take((items.size + 4) / 5)
            .mapTo(hashSetOf()) { it.recording.value }
        val lessFrequent = items.filter { it.frequentWaveSkips }.mapTo(mutableSetOf()) { it.recording.value }
        val confirmedVariations = items.filter { it.confirmedVariation }.mapTo(mutableSetOf()) { it.recording.value }
    }

    companion object {
        private val SECTION = Regex("[a-z][a-z0-9_]{0,99}")
    }
}
