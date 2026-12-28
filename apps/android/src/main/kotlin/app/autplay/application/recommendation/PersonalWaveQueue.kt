package app.autplay.application.recommendation

import app.autplay.data.local.preferCollections
import androidx.room3.withWriteTransaction
import app.autplay.application.playback.NewPlaybackQueueEntry
import app.autplay.application.playback.OrdinaryQueueReplacementGuard
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.application.server.ServerFeatureHttpException
import app.autplay.application.server.ServerRecommendationResult
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.sync.SyncBindingInitializer
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.dao.WaveRecordingRow
import app.autplay.data.security.BindingAuthorityWriteGate
import app.autplay.data.security.SessionRequiredException
import app.autplay.domain.LocalId
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One personal queue, whether the P11 order arrived just now or in an offline pack. */
internal class PersonalWaveQueue(private val database: AutPlayDatabase) {
    private class Preparation(val owner: ClientEventBinding, val wave: PersonalWaveSession) {
        val created = android.os.SystemClock.elapsedRealtime()
        val result = CompletableDeferred<ServerRecommendationResult?>()
    }

    private var pending: Preparation? = null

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
            val result = fetchAvailable { fetch(binding, slot.wave) } ?: return
            val order = remoteOrder(result)
            slot.result.complete(result)
            if (order.items.isNotEmpty()) {
                // A fresh installation can receive its server ranking before the first library sync.
                val tracks = database.syncDao().observeCursor(binding.serverProfileId.value).map { cursor ->
                    if (synchronized(this) { pending !== slot }) return@map emptyList()
                    if (cursor?.deviceId != binding.deviceId.value ||
                        (binding.journalEpoch != null && cursor.journalEpoch != binding.journalEpoch.value)) return@map null
                    rankedEntries(binding, slot.wave, order, true, System.currentTimeMillis())
                        .take(3).map { it.trackRefId }.takeIf { it.isNotEmpty() }
                }.first { it != null }.orEmpty()
                if (tracks.isNotEmpty()) warmTracks(tracks)
            }
            // Keep the selection available while this screen is visible. A later tap checks its age.
            kotlinx.coroutines.awaitCancellation()
        } finally {
            synchronized(this) { if (pending === slot) pending = null }
            slot.result.complete(null)
        }
    }

    suspend fun start(
        binding: ClientEventBinding?,
        replacement: OrdinaryQueueReplacementGuard,
        online: Boolean,
        stillActive: () -> Boolean,
        mix: HomeWheelMix? = null,
        fetch: suspend (ClientEventBinding, PersonalWaveSession) -> ServerRecommendationResult,
    ): LocalId? {
        val profile = binding?.serverProfileId?.value
        if (mix?.packId != null && binding == null) return null
        val current = if (mix == null) newSession(profile) else PersonalWaveSession.start("GENERAL", genre = mix.genre)
        val slot = if (mix != null) null else synchronized(this) {
            pending.also { pending = null }?.takeIf {
                online && it.owner == binding && it.wave.mode == current.mode &&
                    it.wave.date == current.date && it.wave.hour == current.hour &&
                    android.os.SystemClock.elapsedRealtime() - it.created < 120_000
            }
        }
        val wave = slot?.wave ?: current
        val remote = when {
            mix != null -> null
            slot != null -> slot.result.await()
            online && binding != null -> fetchAvailable { fetch(binding, wave) }
            else -> null
        }
        return BindingAuthorityWriteGate.serialized {
            check(stillActive()) { "WAVE_OWNER_CHANGED" }
            database.withWriteTransaction {
                val journalBinding = binding?.let {
                    val cursor = SyncBindingInitializer(database).ensure(it)
                    check(it.journalEpoch == null || it.journalEpoch.value == cursor.journalEpoch)
                    it.copy(journalEpoch = LocalId(cursor.journalEpoch))
                }
                val now = System.currentTimeMillis()
                val pilotWeights = if (mix != null && WaveQuestions.pilot)
                    PlaylistWaveWeights.load(database, profile ?: "legacy-unscoped") else null
                val remoteRanking = remote?.let(::remoteOrder)
                val remoteEntries = if (binding != null && remoteRanking != null) {
                    rankedEntries(binding, wave, remoteRanking, online, now)
                } else emptyList()
                val cached = if (binding != null && remoteEntries.isEmpty() && (mix == null || mix.packId != null)) {
                    cachedOrder(binding, now)
                } else null
                val recommended = remoteEntries.ifEmpty {
                    if (binding != null && cached != null && (mix == null || cached.pack?.value == mix.packId)) {
                        rankedEntries(binding, wave, cached, false, now, mix, weights = pilotWeights)
                    } else emptyList()
                }
                val selected = if (mix != null && recommended.size < HomeWheelRanking.MIN_MIX_TRACKS) {
                    val available = if (mix.packId == null) mix.trackIds else mix.libraryFallbackIds
                    libraryMixEntries(profile, binding, online, mix.genre, available, now, pilotWeights)
                        .takeIf { it.size >= HomeWheelRanking.MIN_MIX_TRACKS } ?: return@withWriteTransaction null
                } else recommended
                val entries = selected.ifEmpty {
                    val owner = profile ?: "legacy-unscoped"
                    val library = database.libraryDao()
                    // A successful ranking without playable matches can still leave streamable account tracks.
                    // The playback resolver checks current Vault access for each selected ref.
                    val allowSyncedCatalog = online && remote != null
                    val sampled = library.playbackCandidates(
                        owner, vaultAvailable = allowSyncedCatalog, limit = 200,
                        randomOrder = remote != null,
                        includeSyncedCatalog = allowSyncedCatalog, balanceArtists = true, requireWaveAudio = true,
                    )
                    val ranking = remoteRanking ?: cached
                    database.eligibleRecordings(owner, database.preferCollections(binding?.userId?.value ?: database.portableAccountDao().scope(owner)?.accountId ?: owner, owner, sampled), now, wave = true,
                        confirmedVariationRecordings = ranking?.confirmedVariations.orEmpty(),
                        lessFrequentRecordings = ranking?.lessFrequent.orEmpty(), balanceArtists = true,
                        generalWave = wave.isGeneral).map {
                        NewPlaybackQueueEntry(LocalId.random(), LocalId(it), "WAVE", "LOCAL_THEN_VAULT", automatic = true)
                    }
                }
                if (entries.isEmpty()) return@withWriteTransaction null
                check(stillActive()) { "WAVE_OWNER_CHANGED" }
                PlaybackPersistenceRepository(database).activateQueue(
                    wave.id, entries, "USER", wave.queueContext(journalBinding), profile, wave.mode, now,
                    ordinaryReplacementGuard = replacement,
                )
                if (mix != null && pilotWeights != null) {
                    WaveQuestions.schedule(database, profile ?: "legacy-unscoped", wave.id.value,
                        mix.genre, entries, pilotWeights)
                }
                wave.id
            }
        }
    }

    private suspend fun libraryMixEntries(
        profileId: String?, binding: ClientEventBinding?, online: Boolean, genre: String,
        trackIds: Set<String>, now: Long, weights: PlaylistWaveWeights?,
    ): List<NewPlaybackQueueEntry> {
        if (trackIds.size < HomeWheelRanking.MIN_MIX_TRACKS) return emptyList()
        val profile = profileId ?: "legacy-unscoped"
        val library = database.libraryDao()
        val candidates = library.playbackCandidates(
            profile, binding != null && online, trackIds.size, balanceArtists = true, requireWaveAudio = true,
            onlyTrackIds = trackIds.toList(), includePlaylist = true,
        )
        val matching = database.wheelSelection(profile, genre, candidates, weights)
        val account = binding?.userId?.value ?: database.portableAccountDao().scope(profile)?.accountId ?: profile
        val preferred = database.preferCollections(account, profile, candidates.filter(matching::contains))
        val ranked = database.rankActivityTracks(profile, genre, matching.order(preferred), now)
        return database.eligibleRecordings(profile, ranked, now, wave = true, balanceArtists = true)
            .map { NewPlaybackQueueEntry(LocalId.random(), LocalId(it), "WAVE", "LOCAL_THEN_VAULT", automatic = true) }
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
                })
        }
        return null
    }

    private suspend fun rankedEntries(
        binding: ClientEventBinding, wave: PersonalWaveSession, order: WaveOrder, vaultAvailable: Boolean, now: Long,
        mix: HomeWheelMix? = null,
        queued: List<WaveRecordingRow> = emptyList(),
        queueSize: Int = 0,
        weights: PlaylistWaveWeights? = null,
    ): List<NewPlaybackQueueEntry> {
        require(order.items.all { it.rank in 1..100 && SECTION.matches(it.section) })
        require(order.items.distinctBy { it.recording }.size == order.items.size)
        require(order.items.distinctBy { it.rank }.size == order.items.size)
        val candidates = database.recommendationPackDao().localCandidates(
            binding.serverProfileId.value, binding.userId.value, order.items.map { it.recording.value }, 200,
            requireDeviceAudio = true, now = now,
        ).filter { (it.isLocallyAvailable || (vaultAvailable && it.hasVaultCandidate)) &&
            !it.excludedFromTaste && it.preference != "DISLIKED" }
        val genreRefs = wave.genre?.let { genre ->
            val refs = candidates.map { row -> row.localUserTrackRefId }
                .filter { mix == null || it in mix.trackIds }
            database.wheelSelection(binding.serverProfileId.value, genre, refs, weights)
        }
        val byRecording = candidates.filter { genreRefs == null || genreRefs.contains(it.localUserTrackRefId) }
            .groupBy { it.recordingId }
        val ranked = order.items.flatMap { item ->
            byRecording[item.recording.value].orEmpty().sortedByDescending { it.isLocallyAvailable }
                .map { it.localUserTrackRefId to item }
        }.toMap()
        val preferred = database.preferCollections(binding.userId.value, binding.serverProfileId.value, ranked.keys.toList())
        val topRecordings = order.items.sortedBy { it.rank }.take((order.items.size + 4) / 5)
            .mapTo(hashSetOf()) { it.recording }
        val topRankedRefs = ranked.filterValues { it.recording in topRecordings }.keys
        val activityOrder = database.rankActivityTracks(binding.serverProfileId.value, wave.genre,
            genreRefs?.order(preferred) ?: preferred, now)
        val eligible = database.eligibleRecordings(binding.serverProfileId.value, activityOrder, now, wave = true,
            confirmedVariationRecordings = order.confirmedVariations, lessFrequentRecordings = order.lessFrequent,
            queued = queued, queueSize = queueSize, topRankedRefs = topRankedRefs,
            generalWave = wave.isGeneral)
        return buildList {
            for (ref in eligible) {
                val item = ranked.getValue(ref)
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
    private data class WaveOrder(val request: LocalId, val pack: LocalId?, val items: List<WaveItem>) {
        val lessFrequent = items.filter { it.frequentWaveSkips }.mapTo(mutableSetOf()) { it.recording.value }
        val confirmedVariations = items.filter { it.confirmedVariation }.mapTo(mutableSetOf()) { it.recording.value }
    }

    companion object {
        private val SECTION = Regex("[a-z][a-z0-9_]{0,99}")

        suspend fun fetchContinuation(fetch: suspend () -> ServerRecommendationResult): ServerRecommendationResult? =
            fetchAvailable(continuation = true, fetch = fetch)

        private suspend fun fetchAvailable(
            continuation: Boolean = false,
            fetch: suspend () -> ServerRecommendationResult,
        ): ServerRecommendationResult? = try {
            withTimeoutOrNull(4_000) { fetch() }
        } catch (_: IOException) {
            null
        } catch (_: SessionRequiredException) {
            // Offline packs and local audio remain scoped to the current device binding.
            null
        } catch (error: ServerFeatureHttpException) {
            if (continuation || error.status == 429 || error.status in 500..599) null else throw error
        } catch (error: IllegalArgumentException) {
            if (continuation) null else throw error
        } catch (error: IllegalStateException) {
            if (continuation && error.message == "SERVER_PROFILE_NOT_ACTIVE") null else throw error
        }
    }
}
