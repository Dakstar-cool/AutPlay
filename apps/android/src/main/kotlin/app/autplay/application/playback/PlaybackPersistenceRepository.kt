package app.autplay.application.playback

import androidx.room3.withWriteTransaction
import app.autplay.application.library.CoreProductRepository
import app.autplay.application.library.LibraryVerticalSliceRepository
import app.autplay.application.library.LocalSliceErrorCode
import app.autplay.application.library.LocalSliceException
import app.autplay.application.library.SliceMutationResult
import app.autplay.application.recommendation.AlbumWave
import app.autplay.application.recommendation.OfflineRecommendationRepository
import app.autplay.application.recommendation.PersonalWaveQueue
import app.autplay.application.search.VaultSearchProjector
import app.autplay.application.search.VaultSearchResult
import app.autplay.application.server.ServerRecommendationResult
import app.autplay.application.recommendation.eligibleRecordings
import app.autplay.application.recommendation.PersonalWaveSession
import app.autplay.application.recommendation.WavePath
import app.autplay.application.recommendation.WaveRefill
import app.autplay.application.recommendation.WaveActivities
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.sync.P07PayloadCodec
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.dao.WaveRecordingRow
import app.autplay.data.local.entity.QueueEntryEntity
import app.autplay.data.local.entity.QueueSnapshotEntity
import app.autplay.domain.LocalId
import app.autplay.playback.FinalizedListeningEvent
import app.autplay.playback.LogicalListeningCheckpoint
import app.autplay.playback.LogicalListeningSession
import app.autplay.playback.PlaybackQueueEntry
import app.autplay.playback.PlaybackQueueSnapshot
import app.autplay.playback.PlaybackRecommendationAttribution
import app.autplay.playback.PlaybackSessionOwnerBinding
import app.autplay.playback.QueueMediaItemMapper
import app.autplay.playback.QueueRestore
import app.autplay.domain.DeviceId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val FAVORITES_PLAYBACK_SOURCE = "FAVORITES_MANUAL"
private fun List<QueueEntryEntity>.lastNotNullWavePath() = asReversed().firstNotNullOfOrNull { it.wavePath }
private const val FAVORITES_START_PREFIX = "favorites-start:"

data class NewPlaybackQueueEntry(
    val queueEntryId: LocalId,
    val trackRefId: LocalId,
    val sourceOrigin: String,
    val sourceAudioPolicy: String,
    val recommendationAttributionJson: String? = null,
    val moment: String? = null,
    val automatic: Boolean = false,
)

/** Opt-in compare-and-replace boundary for a new personal queue. */
data class OrdinaryQueueReplacementGuard(
    val snapshotId: String?,
    val queueType: String?,
    val serverProfileId: String?,
    val editGuard: QueueEditGuard? = null,
)

data class RestoredPlaybackQueue(
    val snapshot: QueueSnapshotEntity,
    val entries: List<QueueEntryEntity>,
    val media: QueueRestore,
)

internal data class WaveContinuationRequest(
    val session: PersonalWaveSession,
    val excludedRecordingIds: List<String>,
)

data class PlaybackTasteExclusionState(
    val queueSnapshotId: String? = null,
    val queueEntryId: String? = null,
    val listeningEventId: String? = null,
    val listenExcluded: Boolean = false,
    val sessionExcluded: Boolean = false,
) {
    val listenActionAvailable: Boolean get() = listeningEventId != null
    val sessionActionAvailable: Boolean get() = queueSnapshotId != null
}

/** Owns Room queue/session transactions; it never persists a URL, token, or byte progress. */
class PlaybackPersistenceRepository(
    private val database: AutPlayDatabase,
    private val history: LibraryVerticalSliceRepository = LibraryVerticalSliceRepository(database),
) {
    internal val selectedQueues by lazy {
        val dao = database.queueDao()
        QueueSelectionCommit(
            transaction = { block -> database.withWriteTransaction { block() } },
            active = dao::activeSnapshotOnce, snapshot = dao::snapshot, save = dao::upsertSnapshot,
        )
    }

    suspend fun activateQueue(
        snapshotId: LocalId,
        entries: List<NewPlaybackQueueEntry>,
        queueType: String,
        sourceContextId: String?,
        serverProfileId: String?,
        listeningContext: String,
        nowMs: Long,
        startEntryId: LocalId? = null,
        ordinaryReplacementGuard: OrdinaryQueueReplacementGuard? = null,
        initialSessionTasteExcluded: Boolean = false,
        startsFromFavorites: Boolean = false,
        roomReturnSnapshotId: String? = null,
        roomReturnAutoplay: Boolean = false,
        startPositionMs: Long = 0,
        startRepeatMode: String = "OFF",
        wavePath: String? = null,
    ) {
        require(entries.isNotEmpty() && entries.size <= MAX_QUEUE_ENTRIES)
        require(startPositionMs >= 0 && startRepeatMode in setOf("OFF", "ONE", "ONCE", "ALL"))
        require(entries.map { it.queueEntryId }.distinct().size == entries.size)
        require(TOKEN_UPPER.matches(queueType) && TOKEN_UPPER.matches(listeningContext))
        val rows = entries.mapIndexed { index, entry ->
            queueEntry(snapshotId.value, entry, index, nowMs, wavePath)
        }
        val currentEntryId = startEntryId?.value ?: rows.first().queueEntryId
        require(rows.any { it.queueEntryId == currentEntryId })
        require(!startsFromFavorites || (queueType == "LIBRARY" && sourceContextId == null &&
            rows.first { it.queueEntryId == currentEntryId }.sourceOrigin == "LIBRARY"))
        val queueContext = if (startsFromFavorites) FAVORITES_START_PREFIX + currentEntryId else sourceContextId
        database.withWriteTransaction {
            ordinaryReplacementGuard?.let { expected ->
                val previous = database.queueDao().activeSnapshotOnce()
                check(
                    expected.serverProfileId == serverProfileId &&
                        previous?.queueSnapshotId == expected.snapshotId &&
                        previous?.queueType == expected.queueType &&
                        (previous == null || (previous.serverProfileId == expected.serverProfileId &&
                            previous.queueType in setOf("USER", "LIBRARY", "SEARCH", "PLAYLIST"))),
                ) { "ORDINARY_QUEUE_AUTHORITY_CHANGED" }
                expected.editGuard?.let { guard ->
                    val ids = previous?.let { snapshot ->
                        database.queueDao().entries(snapshot.queueSnapshotId, MAX_QUEUE_ENTRIES).map { it.queueEntryId }
                    }.orEmpty()
                    guard.verify(previous?.currentEntryId, ids)
                    for (page in rows.map { it.localUserTrackRefId }.distinct().chunked(500)) {
                        val tracks = database.libraryDao().trackRefs(page, page.size)
                        check(tracks.size == page.size && tracks.all {
                            it.serverProfileId == (serverProfileId ?: "legacy-unscoped") && it.deletedAtMs == null
                        }) { "ORDINARY_QUEUE_AUTHORITY_CHANGED" }
                    }
                    guard.checkLive()
                }
            }
            val automatic = rows.filter { it.automatic }.map { it.localUserTrackRefId }
            if (automatic.isNotEmpty()) {
                check(app.autplay.application.artist.ArtistExclusions(database)
                    .blockedTracks(serverProfileId, automatic).isEmpty()) { "QUEUE_TRACK_EXCLUDED" }
                ordinaryReplacementGuard?.editGuard?.checkLive()
            }
            database.queueDao().deactivateOtherSnapshots(snapshotId.value, nowMs)
            database.queueDao().insertSnapshot(
                QueueSnapshotEntity(
                    queueSnapshotId = snapshotId.value,
                    queueType = queueType,
                    sourceContextId = queueContext,
                    currentEntryId = currentEntryId,
                    currentPositionMs = startPositionMs,
                    shuffleMode = "OFF",
                    repeatMode = startRepeatMode,
                    seed = null,
                    generationVersion = "p08-v1",
                    isActive = true,
                    activeSlot = "ACTIVE",
                    createdAtMs = nowMs,
                    updatedAtMs = nowMs,
                    serverProfileId = serverProfileId,
                    listeningContext = listeningContext,
                    sessionExcludedFromTaste = initialSessionTasteExcluded,
                    roomReturnSnapshotId = roomReturnSnapshotId,
                    roomReturnAutoplay = roomReturnAutoplay,
                ),
            )
            database.queueDao().insertEntries(rows)
            ordinaryReplacementGuard?.editGuard?.checkLive()
        }
    }

    /** Dispatch failed before the service accepted the wave. Keep the existing player and its position. */
    internal suspend fun restoreAfterUnsentWave(
        waveId: LocalId, previous: OrdinaryQueueReplacementGuard, stillActive: () -> Boolean,
    ) {
        val previousId = previous.snapshotId ?: return
        database.withWriteTransaction {
            val queues = database.queueDao()
            val wave = queues.activeSnapshotOnce() ?: return@withWriteTransaction
            if (wave.queueSnapshotId != waveId.value || wave.serverProfileId != previous.serverProfileId ||
                wave.queueType != "USER" || !PersonalWaveSession.isPersonalQueue(wave.sourceContextId) ||
                wave.activeListeningEventId != null) return@withWriteTransaction
            val old = queues.snapshot(previousId) ?: return@withWriteTransaction
            if (old.serverProfileId != previous.serverProfileId || old.queueType != previous.queueType ||
                old.isActive || !stillActive()) return@withWriteTransaction
            queues.upsertSnapshot(wave.copy(isActive = false, activeSlot = null))
            queues.upsertSnapshot(old.copy(isActive = true, activeSlot = "ACTIVE"))
        }
    }

    /** A transfer may only replace the same ordinary queue that was active before source lookup. */
    internal suspend fun activateOnlineCheckpoint(
        state: OnlinePlaybackCheckpoint,
        owner: ClientEventBinding,
        canStart: suspend (LocalId) -> Boolean,
    ): LocalId? {
        val profile = owner.serverProfileId.value
        val replacement = CoreProductRepository(database).ordinaryPlaybackReplacementGuard(profile) ?: return null
        val library = database.libraryDao()
        val candidates = state.items.mapNotNull { item ->
            val remoteRef = item.trackRefId ?: return@mapNotNull null
            VaultSearchResult(item.entryId, remoteRef, item.title, item.artist,
                "SERVER_CATALOG", "VAULT", null, recordingId = item.recordingId)
        }
        val projected = VaultSearchProjector(database).playbackRows(profile, candidates, emptySet()).toMap()
        val recordings = state.items.mapNotNull { it.recordingId }.distinct().chunked(200)
            .flatMap { ids -> library.trackRefsByServerRecordings(profile, ids, ids.size) }
            .associateBy { it.serverRecordingId }
        val waveMode = if (state.unfamiliarOnly) "GENERAL" else state.waveMode
        val entries = state.items.mapNotNull { item ->
            val id = projected[item.entryId] ?: recordings[item.recordingId]?.localUserTrackRefId
                ?: return@mapNotNull null
            item.entryId to NewPlaybackQueueEntry(LocalId.random(), LocalId(id),
                if (item.albumTrack || waveMode == null) "LIBRARY" else "WAVE", "LOCAL_THEN_VAULT")
        }
        val current = entries.firstOrNull { it.first == state.currentEntryId }?.second ?: return null
        if (!canStart(current.trackRefId)) return null
        val album = state.albumTitle?.let { AlbumWave(it, state.albumArtist) }
        val wave = waveMode?.let {
            PersonalWaveSession.start(it, genre = state.genre, album = album, unfamiliarOnly = state.unfamiliarOnly)
        }
        val snapshot = wave?.id ?: LocalId.random()
        try {
            activateQueue(
                snapshot, entries.map { it.second }, "USER", wave?.queueContext(owner), profile, wave?.mode ?: "GENERAL",
                System.currentTimeMillis(), startEntryId = current.queueEntryId, startPositionMs = state.positionMs,
                startRepeatMode = state.repeatMode, ordinaryReplacementGuard = replacement,
            )
        } catch (failure: IllegalStateException) {
            if (failure.message != "ORDINARY_QUEUE_AUTHORITY_CHANGED") throw failure
            return null
        }
        return snapshot
    }

    /**
     * Startup recovery finalizes sessions orphaned when a replacement queue was committed before
     * the service could receive its stop callback. The old snapshot retains owner and context, so
     * recovery never retargets the event to the new active queue/profile.
     */
    suspend fun restoreActive(
        nowMs: Long = System.currentTimeMillis(),
        liveListeningEventId: LocalId? = null,
    ): RestoredPlaybackQueue? {
        // The service still holds the uncheckpointed time for a live, departing queue.
        recoverStaleInactiveSessions(nowMs, liveListeningEventId)
        val snapshot = database.queueDao().activeSnapshotOnce() ?: return null
        val entries = database.queueDao().entries(snapshot.queueSnapshotId, MAX_QUEUE_ENTRIES)
        if (entries.isEmpty()) return null
        // Room suspends its queries, but mapping/validating a full library queue is CPU work.
        val media = withContext(Dispatchers.Default) {
            val core = PlaybackQueueSnapshot(
                snapshotId = LocalId(snapshot.queueSnapshotId),
                entries = entries.map(::toCore),
                currentEntryId = snapshot.currentEntryId?.let(::LocalId),
                currentPositionMs = snapshot.currentPositionMs,
            )
            QueueMediaItemMapper.restore(core)
        }
        return RestoredPlaybackQueue(snapshot, entries, media)
    }

    internal suspend fun prepareWaveContinuation(
        queue: RestoredPlaybackQueue,
        binding: ClientEventBinding,
    ): WaveContinuationRequest? {
        if (queue.entries.size >= MAX_QUEUE_ENTRIES) return null
        val owner = waveOwner(binding) ?: return null
        val context = WavePath.contextFor(queue.snapshot.sourceContextId, queue.entries.lastNotNullWavePath())
        val session = PersonalWaveSession.restore(context, owner) ?: return null
        val excluded = database.queueDao().recordingIds(
            queue.snapshot.queueSnapshotId, binding.serverProfileId.value, MAX_QUEUE_ENTRIES,
        )
        return WaveContinuationRequest(session, excluded)
    }

    private suspend fun waveOwner(binding: ClientEventBinding): ClientEventBinding? {
        val cursor = database.syncDao().cursor(binding.serverProfileId.value)
        if (cursor?.deviceId != binding.deviceId.value ||
            (binding.journalEpoch != null && binding.journalEpoch.value != cursor.journalEpoch)) return null
        return binding.copy(journalEpoch = LocalId(cursor.journalEpoch))
    }

    internal suspend fun extendWave(
        snapshotId: String, lastEntry: String, size: Int, binding: ClientEventBinding?, online: Boolean,
        remote: ServerRecommendationResult? = null,
        appendCheck: app.autplay.data.local.WaveAppendCheck? = null,
        playingEntryId: String? = null, allowRecycling: Boolean = true,
    ): List<QueueEntryEntity> =
        database.withWriteTransaction {
            val dao = database.queueDao()
            val snapshot = dao.activeSnapshotOnce() ?: return@withWriteTransaction emptyList()
            if (snapshot.queueSnapshotId != snapshotId || snapshot.queueType != "USER" ||
                snapshot.serverProfileId != binding?.serverProfileId?.value || size >= MAX_QUEUE_ENTRIES)
                return@withWriteTransaction emptyList()
            val owner = binding?.let { waveOwner(it) ?: return@withWriteTransaction emptyList() }
            val initial = PersonalWaveSession.restore(snapshot.sourceContextId, owner) ?: return@withWriteTransaction emptyList()
            val entries = dao.entries(snapshotId, MAX_QUEUE_ENTRIES)
            if (entries.size != size || entries.lastOrNull()?.queueEntryId != lastEntry) {
                return@withWriteTransaction emptyList()
            }
            val profile = snapshot.serverProfileId ?: "legacy-unscoped"
            val encoded = entries.lastNotNullWavePath()
            var path = when {
                initial.album != null || initial.genre == null || initial.mode != "GENERAL" -> null
                encoded == null -> WavePath.direct(initial.genre)
                else -> WavePath.decode(encoded) ?: return@withWriteTransaction emptyList()
            }
            var wave = if (path == null) initial else initial.copy(genre = path.genre)
            val library = database.libraryDao()
            val byRef = library.queuedWaveRecordings(profile, snapshotId).associateBy { it.refId }
            // The Room query has no playback ordering. Keep the actual tail for artist spacing.
            val queued = entries.mapNotNull { byRef[it.localUserTrackRefId] }
            val now = System.currentTimeMillis()
            val sameArtist = wave.album?.artist?.takeIf(String::isNotBlank)?.let { artist ->
                val candidates = library.playbackCandidates(
                    profile, owner != null && online, 200, randomOrder = false, excludeSnapshot = snapshotId,
                    includeSyncedCatalog = owner != null && online, onlyArtist = artist, requireWaveAudio = true,
                )
                database.eligibleRecordings(profile, candidates, now, wave = true, queued = queued, queueSize = size)
                    .map { NewPlaybackQueueEntry(LocalId.random(), LocalId(it), "WAVE", "LOCAL_THEN_VAULT", automatic = true) }
            }.orEmpty()
            val vaultAvailable = owner != null && online
            var thematic: WaveRefill? = null
            var next = sameArtist
            while (next.isEmpty()) {
                if (remote != null && owner != null && online) {
                    next = PersonalWaveQueue(database).continuationEntries(owner, wave, remote, queued, now, size)
                    if (next.isNotEmpty()) break
                }
                // No other source, including replaying the previous page, satisfies this filter.
                if (wave.unfamiliarOnly) return@withWriteTransaction emptyList()
                val genre = wave.genre
                val ids = if (genre == null) {
                    val candidates = library.playbackCandidates(
                        profile, vaultAvailable, 200, excludeSnapshot = snapshotId,
                        includeSyncedCatalog = vaultAvailable && remote != null, balanceArtists = true, requireWaveAudio = true,
                    )
                    database.eligibleRecordings(profile, candidates, now, wave = true, queued = queued,
                        queueSize = size, balanceArtists = true, generalWave = wave.isGeneral)
                } else {
                    val pool = thematic ?: WaveRefill.load(database, profile, snapshotId, vaultAvailable,
                        owner, path?.themes ?: setOf(genre)).also { thematic = it }
                    pool.remaining(genre, queued, size, now)
                }
                if (ids.isNotEmpty()) {
                    next = ids.map { NewPlaybackQueueEntry(LocalId.random(), LocalId(it), "WAVE", "LOCAL_THEN_VAULT", automatic = true) }
                    break
                }
                // Skip an empty parent, never a playable parent and never jump to a sibling.
                val broader = path?.parent() ?: break
                path = broader
                wave = initial.copy(genre = broader.genre)
            }
            val refill = next.ifEmpty {
                // Exhaust new songs first. The live Media3 position can be ahead of
                // the persisted checkpoint during a transition or an HTTP request.
                if (!wave.isGeneral || !allowRecycling || snapshot.shuffleMode != "OFF") return@ifEmpty emptyList()
                val current = entries.indexOfFirst { it.queueEntryId == (playingEntryId ?: snapshot.currentEntryId) }
                if (current < 0) return@ifEmpty emptyList()
                val pending = entries.drop(current).mapNotNull { byRef[it.localUserTrackRefId] }
                val vault = owner != null && online
                // Rank by last occurrence, oldest first, even before a listen has been synced.
                val played = entries.take(current).asReversed().map { it.localUserTrackRefId }
                    .distinct().asReversed().take(200)
                suspend fun replay(ids: List<String>, exclude: List<WaveRecordingRow>): List<String> {
                    if (ids.isEmpty()) return emptyList()
                    val allowed = library.playbackCandidates(
                        profile, vault, ids.size, randomOrder = false, includeSyncedCatalog = vault && remote != null,
                        requireWaveAudio = true, onlyTrackIds = ids,
                    ).toHashSet()
                    return database.eligibleRecordings(profile, ids.filter(allowed::contains), now, wave = true,
                        queued = exclude, queueSize = size, generalWave = true)
                }
                replay(played, pending).ifEmpty {
                    // With just one playable song, append one new occurrence at the end.
                    if (current == entries.lastIndex) replay(listOf(entries[current].localUserTrackRefId), emptyList())
                    else emptyList()
                }.map { NewPlaybackQueueEntry(LocalId.random(), LocalId(it), "WAVE", "LOCAL_THEN_VAULT", automatic = true) }
            }
            val additions = refill.take(minOf(20, MAX_QUEUE_ENTRIES - size)).mapIndexed { index, entry ->
                queueEntry(snapshotId, entry, size + index, now, path?.encoded)
            }
            if (additions.isNotEmpty()) {
                dao.insertEntries(additions)
                if (appendCheck != null) {
                    // This indexed read is opt-in. The normal append must not depend on diagnostic success.
                    appendCheck.unchanged = try {
                        dao.activeSnapshotOnce() == snapshot
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    }
                }
            }
            additions
        }

    private fun queueEntry(
        snapshotId: String,
        entry: NewPlaybackQueueEntry,
        position: Int,
        nowMs: Long,
        wavePath: String? = null,
    ): QueueEntryEntity {
        val attribution = entry.recommendationAttributionJson?.let(P07PayloadCodec::canonicalize)
        val parsed = attribution?.let(::parseAttribution)
        require((entry.sourceOrigin == "RECOMMENDED") == (parsed != null))
        return QueueEntryEntity(
            queueEntryId = entry.queueEntryId.value,
            queueSnapshotId = snapshotId,
            localUserTrackRefId = entry.trackRefId.value,
            position = position.toLong(),
            sourceOrigin = entry.sourceOrigin,
            recommendationRequestId = parsed?.recommendationRequestId,
            sourceAudioPolicy = entry.sourceAudioPolicy,
            createdAtMs = nowMs,
            recommendationAttributionJson = attribution,
            moment = entry.moment,
            automatic = entry.automatic,
            wavePath = wavePath,
        )
    }

    suspend fun startSession(
        entryId: LocalId,
        positionMs: Long,
        nowMs: Long,
        ownerBinding: PlaybackSessionOwnerBinding?,
    ): LogicalListeningCheckpoint = checkNotNull(startSessionTransaction(null, entryId, positionMs, nowMs, ownerBinding))

    /** A delayed player callback must never start a listen in a replacement queue. */
    suspend fun startSessionIfActive(
        expectedSnapshotId: LocalId,
        entryId: LocalId,
        positionMs: Long,
        nowMs: Long,
        ownerBinding: PlaybackSessionOwnerBinding?,
    ): LogicalListeningCheckpoint? = startSessionTransaction(expectedSnapshotId, entryId, positionMs, nowMs, ownerBinding)

    private suspend fun startSessionTransaction(
        expectedSnapshotId: LocalId?,
        entryId: LocalId,
        positionMs: Long,
        nowMs: Long,
        ownerBinding: PlaybackSessionOwnerBinding?,
    ): LogicalListeningCheckpoint? {
        return database.withWriteTransaction {
            val active = database.queueDao().activeSnapshotOnce()
            if (expectedSnapshotId != null && active?.queueSnapshotId != expectedSnapshotId.value) return@withWriteTransaction null
            val snapshot = requireNotNull(active) { "ACTIVE_QUEUE_NOT_FOUND" }
            // Media3 can deliver a transition after the active account has changed.
            // Never checkpoint a profile's listen as a standalone or another profile's event.
            if (expectedSnapshotId != null && snapshot.serverProfileId != ownerBinding?.serverProfileId) {
                return@withWriteTransaction null
            }
            val candidate = database.queueDao().entry(entryId.value)
            if (expectedSnapshotId != null && candidate?.queueSnapshotId != snapshot.queueSnapshotId) return@withWriteTransaction null
            val entry = requireNotNull(candidate) { "QUEUE_ENTRY_NOT_FOUND" }
            require(entry.queueSnapshotId == snapshot.queueSnapshotId)
            // A re-pair or local import can leave a playable item in a different namespace.
            // Never open a listening event for a track the session owner cannot journal.
            val track = ownedTrack(entry.localUserTrackRefId, ownerBinding?.serverProfileId)
                ?: return@withWriteTransaction null
            val attribution = entry.recommendationAttributionJson?.let { Json.parseToJsonElement(it).jsonObject }
            if (attribution?.get("surface")?.jsonPrimitive?.content == "personal_wave") {
                if (ownerBinding == null || ownerBinding.serverProfileId != snapshot.serverProfileId) {
                    return@withWriteTransaction null
                }
                val cursor = database.syncDao().cursor(ownerBinding.serverProfileId) ?: return@withWriteTransaction null
                if (cursor.deviceId != ownerBinding.deviceId) return@withWriteTransaction null
                val binding = ClientEventBinding(UserId(ownerBinding.userId), DeviceId(ownerBinding.deviceId),
                    ServerProfileId(ownerBinding.serverProfileId), LocalId(cursor.journalEpoch))
                val wave = PersonalWaveSession.forListening(snapshot.sourceContextId, binding) ?: return@withWriteTransaction null
                check(attribution.getValue("presentation_id").jsonPrimitive.content == wave.id.value)
                if (track.deletedAtMs != null ||
                    track.serverRecordingId != attribution.getValue("recording_id").jsonPrimitive.content) {
                    return@withWriteTransaction null
                }
                OfflineRecommendationRepository(database).recordWavePlaybackImpression(binding, attribution, nowMs)
            }
            val favoriteEntry = snapshot.sourceContextId?.takeIf { snapshot.queueType == "LIBRARY" }
                ?.takeIf { it.startsWith(FAVORITES_START_PREFIX) }?.removePrefix(FAVORITES_START_PREFIX)
            if (favoriteEntry != null) {
                require(database.queueDao().promoteActiveSnapshot(snapshot.queueSnapshotId, "LIBRARY", null, nowMs) == 1)
            }
            val context = WavePath.contextFor(snapshot.sourceContextId, entry.wavePath)
            val revision = if (WaveActivities.categoryOf(context) != null) {
                database.trackMetadataDao().get(snapshot.serverProfileId ?: "legacy-unscoped", entry.localUserTrackRefId)?.revision
            } else null
            require(database.queueDao().beginActiveListenTasteExclusion(snapshot.queueSnapshotId, nowMs, revision) == 1)
            val checkpoint = LogicalListeningSession.start(
                toCore(entry),
                if (favoriteEntry == entry.queueEntryId) favoriteListeningId(entry.queueEntryId) else LocalId.random(),
                nowMs,
                positionMs,
                ownerBinding,
                excludedFromTaste = false,
            )
            persistCheckpoint(snapshot, checkpoint, positionMs, nowMs)
            checkpoint
        }
    }

    suspend fun recoverSession(): LogicalListeningCheckpoint? {
        val snapshot = database.queueDao().activeSnapshotOnce() ?: return null
        return checkpointFromSnapshot(snapshot)
    }

    /** Finalizes every persisted session on an inactive snapshot using its stable event identity. */
    suspend fun recoverStaleInactiveSessions(nowMs: Long, liveListeningEventId: LocalId? = null): List<SliceMutationResult> {
        require(nowMs >= 0)
        return database.queueDao().inactiveSnapshotsWithActiveSessions(MAX_STALE_SESSIONS, liveListeningEventId?.value).map { snapshot ->
            val checkpoint = checkpointFromSnapshot(snapshot) ?: return@map null
            finalizeSession(
                current = checkpoint,
                endPositionMs = snapshot.currentPositionMs,
                durationMs = null,
                observedPlaybackDeltaMs = 0,
                nowMs = nowMs,
            )
        }.filterNotNull()
    }

    private suspend fun checkpointFromSnapshot(snapshot: QueueSnapshotEntity): LogicalListeningCheckpoint? {
        val eventId = snapshot.activeListeningEventId ?: return null
        val entryId = snapshot.currentEntryId ?: return null
        val entry = database.queueDao().entry(entryId) ?: return null
        val ownerValues = listOf(
            snapshot.activeSessionUserId,
            snapshot.activeSessionDeviceId,
            snapshot.activeSessionServerProfileId,
        )
        require(ownerValues.all { it == null } || ownerValues.all { it != null }) { "PLAYBACK_SESSION_OWNER_INCOMPLETE" }
        if (ownedTrack(entry.localUserTrackRefId, snapshot.activeSessionServerProfileId) == null) {
            // Retire only this stale marker. Keep the selection, position and any committed history.
            database.queueDao().clearFinalizedSession(snapshot.queueSnapshotId, eventId, entryId,
                snapshot.currentPositionMs, snapshot.updatedAtMs)
            return null
        }
        return LogicalListeningCheckpoint(
            listeningEventId = LocalId(eventId),
            queueEntryId = LocalId(entryId),
            trackRefId = LocalId(entry.localUserTrackRefId),
            startedAtMs = snapshot.activeSessionStartedAtMs ?: return null,
            startPositionMs = snapshot.activeSessionStartPositionMs ?: return null,
            lastObservedPositionMs = snapshot.currentPositionMs,
            accumulatedPlayedMs = snapshot.activeSessionObservedPlayedMs ?: 0,
            attribution = entry.recommendationAttributionJson?.let(::parseAttribution),
            ownerBinding = snapshot.activeSessionUserId?.let { userId ->
                PlaybackSessionOwnerBinding(
                    userId,
                    requireNotNull(snapshot.activeSessionDeviceId),
                    requireNotNull(snapshot.activeSessionServerProfileId),
                )
            },
            excludedFromTaste = snapshot.activeListenExcludedFromTaste,
        )
    }

    suspend fun setCurrentListenTasteExcluded(
        current: LogicalListeningCheckpoint,
        excluded: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): LogicalListeningCheckpoint {
        val entry = requireNotNull(database.queueDao().entry(current.queueEntryId.value)) { "QUEUE_ENTRY_NOT_FOUND" }
        require(
            database.queueDao().setActiveListenTasteExclusion(
                entry.queueSnapshotId,
                current.queueEntryId.value,
                current.listeningEventId.value,
                excluded,
                nowMs,
            ) == 1,
        ) { "TASTE_LISTEN_STALE" }
        return current.copy(excludedFromTaste = excluded)
    }

    suspend fun setSessionTasteExcluded(
        snapshotId: LocalId,
        current: LogicalListeningCheckpoint?,
        excluded: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): LogicalListeningCheckpoint? = database.withWriteTransaction {
        val snapshot = requireNotNull(database.queueDao().activeSnapshotOnce()) { "ACTIVE_QUEUE_NOT_FOUND" }
        require(snapshot.queueSnapshotId == snapshotId.value) { "TASTE_SESSION_STALE" }
        require(database.queueDao().setSessionTasteExclusion(snapshotId.value, excluded, nowMs) == 1)
        current
    }

    suspend fun checkpoint(
        current: LogicalListeningCheckpoint,
        positionMs: Long,
        observedPlaybackDeltaMs: Long,
        shuffleMode: String,
        repeatMode: String,
        seed: Long?,
        nowMs: Long,
    ): LogicalListeningCheckpoint {
        val next = LogicalListeningSession.checkpoint(current, positionMs, observedPlaybackDeltaMs)
        val entry = requireNotNull(database.queueDao().entry(next.queueEntryId.value))
        val snapshot = requireNotNull(database.queueDao().snapshot(entry.queueSnapshotId))
        require(database.queueDao().checkpoint(
            snapshot.queueSnapshotId,
            next.queueEntryId.value,
            positionMs,
            shuffleMode,
            repeatMode,
            seed,
            next.listeningEventId.value,
            next.startedAtMs,
            next.startPositionMs,
            next.accumulatedPlayedMs,
            next.ownerBinding?.userId,
            next.ownerBinding?.deviceId,
            next.ownerBinding?.serverProfileId,
            nowMs,
        ) == 1)
        return next
    }

    /** Teardown may update only the still-active session after all former service writes settle. */
    suspend fun checkpointExistingSession(
        current: LogicalListeningCheckpoint,
        positionMs: Long,
        observedPlaybackDeltaMs: Long,
        shuffleMode: String,
        repeatMode: String,
        seed: Long?,
        nowMs: Long,
    ): Boolean = database.withWriteTransaction {
        val snapshot = database.queueDao().activeSnapshotOnce() ?: return@withWriteTransaction false
        if (snapshot.activeListeningEventId != current.listeningEventId.value ||
            snapshot.currentEntryId != current.queueEntryId.value) return@withWriteTransaction false
        if (database.historyDao().event(current.listeningEventId.value) != null) {
            database.queueDao().clearFinalizedSession(snapshot.queueSnapshotId, current.listeningEventId.value,
                current.queueEntryId.value, positionMs, nowMs)
            return@withWriteTransaction false
        }
        checkpoint(current, positionMs, observedPlaybackDeltaMs, shuffleMode, repeatMode, seed, nowMs)
        true
    }

    /**
     * The player can prepare the next moment before the transition callback commits to Room.
     * Called after the old service has joined. Preserve only the paused selection, never a timer.
     */
    internal suspend fun finishMomentRest(
        snapshotId: String, from: String, next: String, current: LogicalListeningCheckpoint?,
        deltaMs: Long, nowMs: Long,
    ) = database.withWriteTransaction {
        val dao = database.queueDao()
        val snapshot = dao.activeSnapshotOnce() ?: return@withWriteTransaction
        if (snapshot.queueSnapshotId != snapshotId || snapshot.listeningContext != "MOMENT" ||
            snapshot.currentEntryId != from || dao.entry(next)?.queueSnapshotId != snapshotId) return@withWriteTransaction
        val event = snapshot.activeListeningEventId
        if (event != null) {
            if (current == null || current.listeningEventId.value != event || current.queueEntryId.value != from)
                return@withWriteTransaction
            val clip = app.autplay.playback.MomentClip.decode(dao.entry(from)?.moment) ?: return@withWriteTransaction
            val length = clip.endMs - clip.startMs
            // A cancellation can land between the history insert and clearing the active event.
            if (database.historyDao().event(event) == null) {
                finalizeSession(current, length, length, deltaMs, nowMs, "AUTO")
            } else {
                dao.clearFinalizedSession(snapshotId, event, from, length, nowMs)
            }
        }
        dao.selectIdleEntry(snapshotId, next, 0, snapshot.shuffleMode, snapshot.repeatMode, snapshot.seed, nowMs)
    }

    /** Persists a paused Media3 selection without inventing a logical listening session. */
    suspend fun selectIdleEntry(
        snapshotId: LocalId,
        entryId: LocalId,
        positionMs: Long,
        shuffleMode: String,
        repeatMode: String,
        seed: Long?,
        nowMs: Long,
    ) = database.queueDao().selectIdleEntry(
        snapshotId.value, entryId.value, positionMs.coerceAtLeast(0), shuffleMode, repeatMode, seed, nowMs,
    )

    private suspend fun ownedTrack(trackId: String, profileId: String?) =
        database.libraryDao().trackRef(trackId)?.takeIf { it.serverProfileId == (profileId ?: "legacy-unscoped") }

    /** A null result means the track moved out of the captured owner's scope. */
    suspend fun finalizeSession(
        current: LogicalListeningCheckpoint,
        endPositionMs: Long,
        durationMs: Long?,
        observedPlaybackDeltaMs: Long,
        nowMs: Long,
        transitionReason: String = "EXIT",
    ): SliceMutationResult? {
        val (_, event) = LogicalListeningSession.finalizeOnce(
            current,
            endPositionMs,
            durationMs,
            observedPlaybackDeltaMs,
        )
        val finalized = requireNotNull(event)
        val queueEntry = requireNotNull(database.queueDao().entry(finalized.queueEntryId.value))
        val snapshot = requireNotNull(database.queueDao().snapshot(queueEntry.queueSnapshotId))
        val result = try {
            recordFinalizedListen(current, finalized, queueEntry, snapshot, nowMs, transitionReason)
        } catch (error: LocalSliceException) {
            // The track may have moved during playback. Do not retry under a different
            // account or suppress a failure for an event that still belongs to this one.
            if (error.code != LocalSliceErrorCode.NOT_FOUND ||
                ownedTrack(finalized.trackRefId.value, current.ownerBinding?.serverProfileId) != null) throw error
            null
        }
        database.queueDao().clearFinalizedSession(
            snapshot.queueSnapshotId,
            finalized.listeningEventId.value,
            finalized.queueEntryId.value,
            endPositionMs,
            nowMs,
        )
        return result
    }

    private suspend fun recordFinalizedListen(
        current: LogicalListeningCheckpoint,
        finalized: FinalizedListeningEvent,
        queueEntry: QueueEntryEntity,
        snapshot: QueueSnapshotEntity,
        nowMs: Long,
        transitionReason: String,
    ): SliceMutationResult {
        // UI queue sources are not wire origins. Normalize known presentation aliases
        // before creating the immutable listening event; preserve future unknown values.
        val origin = when (queueEntry.sourceOrigin) {
            "HOME", "LIBRARY" -> "ORGANIC"
            else -> queueEntry.sourceOrigin
        }
        val activity = WaveActivities.localCategoryOf(WavePath.contextFor(snapshot.sourceContextId, queueEntry.wavePath))
            ?.takeIf { origin == "WAVE" || origin == "RECOMMENDED" }
        // The observed clock already stops when isPlaying becomes false. Keep one event and
        // never send the segment length as a song duration or a partial song as a skip.
        val moment = app.autplay.playback.MomentClip.decode(queueEntry.moment)
        return history.recordListening(
            momentRange = moment?.encode(),
            momentEnd = transitionReason.takeIf { moment != null },
            allowMomentReleaseActivity = moment != null && !snapshot.sessionExcludedFromTaste &&
                !snapshot.activeListenExcludedFromTaste && !current.excludedFromTaste,
            waveActivityId = activity,
            waveSessionId = activity?.let { snapshot.queueSnapshotId },
            waveMetadataRevision = snapshot.activeWaveMetadataRevision.takeIf { activity != null },
            waveEndReason = transitionReason.takeIf { activity != null },
            binding = current.ownerBinding?.toClientBinding(),
            listeningEventId = finalized.listeningEventId,
            trackRefId = finalized.trackRefId,
            playedMs = finalized.playedMs,
            durationMs = finalized.durationMs.takeIf { moment == null },
            // Title weighting belongs solely to M03. Old taste consumers infer skips from
            // short plays even with no duration, so exclude the clip event from implicit votes.
            excluded = moment != null || snapshot.sessionExcludedFromTaste || snapshot.activeListenExcludedFromTaste,
            origin = origin,
            personalWaveFallback = origin == "WAVE" && PersonalWaveSession.isPersonalQueue(snapshot.sourceContextId),
            attributionJson = queueEntry.recommendationAttributionJson,
            context = if (moment == null) snapshot.listeningContext else "GENERAL",
            now = nowMs,
            startedAtMs = finalized.startedAtMs,
            sessionStartPositionMs = current.startPositionMs + (moment?.startMs ?: 0L),
            sessionEndPositionMs = finalized.endPositionMs + (moment?.startMs ?: 0L),
            playbackSource = FAVORITES_PLAYBACK_SOURCE.takeIf {
                queueEntry.sourceOrigin == "LIBRARY" && finalized.listeningEventId == favoriteListeningId(queueEntry.queueEntryId)
            },
        )
    }

    private suspend fun persistCheckpoint(
        snapshot: QueueSnapshotEntity,
        checkpoint: LogicalListeningCheckpoint,
        positionMs: Long,
        nowMs: Long,
    ) {
        require(database.queueDao().checkpoint(
            snapshot.queueSnapshotId,
            checkpoint.queueEntryId.value,
            positionMs,
            snapshot.shuffleMode,
            snapshot.repeatMode,
            snapshot.seed,
            checkpoint.listeningEventId.value,
            checkpoint.startedAtMs,
            checkpoint.startPositionMs,
            checkpoint.accumulatedPlayedMs,
            checkpoint.ownerBinding?.userId,
            checkpoint.ownerBinding?.deviceId,
            checkpoint.ownerBinding?.serverProfileId,
            nowMs,
        ) == 1)
    }

    // Keep the one-shot source recoverable from the existing checkpoint after process death.
    private fun favoriteListeningId(entryId: String): LocalId =
        LocalId(UUID.nameUUIDFromBytes("$FAVORITES_START_PREFIX$entryId".toByteArray(Charsets.UTF_8)).toString())

    private fun toCore(row: QueueEntryEntity): PlaybackQueueEntry = PlaybackQueueEntry(
        queueEntryId = LocalId(row.queueEntryId),
        trackRefId = LocalId(row.localUserTrackRefId),
        position = row.position,
        attribution = row.recommendationAttributionJson?.let(::parseAttribution),
    )

    private fun parseAttribution(raw: String): PlaybackRecommendationAttribution {
        val canonical = P07PayloadCodec.canonicalize(raw)
        val value: JsonObject = Json.parseToJsonElement(canonical).jsonObject
        return PlaybackRecommendationAttribution(
            recommendationRequestId = value.required("recommendation_request_id"),
            recordingId = value.required("recording_id"),
            sourceRank = value.required("source_rank").toInt(),
            source = value.required("source"),
            surface = value.required("surface"),
            localImpressionId = LocalId(value.required("impression_event_local_id")),
            serverImpressionId = value["impression_event_server_id"]?.jsonPrimitive?.content
                ?.takeUnless { it == "null" },
        )
    }

    private fun JsonObject.required(name: String): String =
        requireNotNull(this[name]) { "RECOMMENDATION_ATTRIBUTION_INVALID" }.jsonPrimitive.content

    private fun PlaybackSessionOwnerBinding.toClientBinding(): ClientEventBinding = ClientEventBinding(
        UserId(userId),
        DeviceId(deviceId),
        ServerProfileId(serverProfileId),
    )

    companion object {
        internal const val MAX_QUEUE_ENTRIES = 10_000
        private const val MAX_STALE_SESSIONS = 100
        private val TOKEN_UPPER = Regex("^[A-Z][A-Z0-9_]{0,99}$")
    }
}
