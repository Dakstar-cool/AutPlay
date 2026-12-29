package app.autplay.application.library

import androidx.room3.withReadTransaction
import androidx.room3.withWriteTransaction
import app.autplay.application.importing.ContentUriInspection
import app.autplay.application.importing.ContentUriStatus
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.sync.P04ClientEventHashInput
import app.autplay.application.sync.P04ClientEventHasher
import app.autplay.application.sync.P07PayloadCodec
import app.autplay.application.sync.PlaylistOrderChoice
import app.autplay.application.sync.PlaylistOrderConflict
import app.autplay.application.sync.RemotePlaylistPosition
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.MomentReleaseListen
import app.autplay.data.local.entity.JournalLineageEntity
import app.autplay.data.local.entity.LibraryEntryEntity
import app.autplay.application.recommendation.variationSurface
import app.autplay.application.recommendation.WaveActivitySignal
import app.autplay.application.recommendation.waveVersion
import app.autplay.data.local.entity.ListeningEventEntity
import app.autplay.data.local.entity.LocalAudioStateEntity
import app.autplay.data.local.entity.LocalMutationOutboxEntity
import app.autplay.data.local.entity.OfflineJournalEventEntity
import app.autplay.data.local.entity.PlaylistEntity
import app.autplay.data.local.entity.PlaylistEntryEntity
import app.autplay.data.local.entity.UserTrackPreferenceEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.application.search.refreshTrackSearch
import app.autplay.data.local.entity.SyncConflictEntity
import app.autplay.data.local.entity.SyncCursorEntity
import app.autplay.domain.DeviceId
import app.autplay.domain.LocalId
import app.autplay.domain.UserId
import app.autplay.work.DeferredWorkKind
import app.autplay.work.DeferredWorkRequest
import app.autplay.work.DeferredWorkScheduler
import app.autplay.work.DeferredWorkSubject
import app.autplay.domain.library.PlaylistPositionKeys
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

enum class LocalSliceErrorCode { NOT_FOUND, REMOVED, INVALID_URI_STATE, TOO_MANY_ENTRIES }
class LocalSliceException(val code: LocalSliceErrorCode) : IllegalStateException(code.name)

/** Failure seam used by instrumented tests to prove aggregate and event roll back together. */
fun interface SliceFailureInjector { suspend fun afterAggregateWrite() }

data class SliceMutationResult(val changeId: LocalId, val journaled: Boolean, val deviceSequence: Long?)

/**
 * P07 local-first aggregate writer. Every public command enters one Room write transaction and
 * writes exactly one immutable Journal event when bound, otherwise one local mutation outbox.
 * No command makes a network call.
 */
class LibraryVerticalSliceRepository(
    private val database: AutPlayDatabase,
    private val failureInjector: SliceFailureInjector = SliceFailureInjector {},
    private val idFactory: () -> LocalId = { LocalId.random() },
    private val syncScheduler: DeferredWorkScheduler? = null,
) {
    fun playlists(profileId: String? = null, limit: Int = 100): Flow<List<PlaylistEntity>> { require(limit in 1..1000); return profileId?.let { database.playlistDao().activePlaylistsForProfile(it, limit) } ?: database.playlistDao().activeLegacyPlaylists(limit) }
    fun history(profileId: String? = null, limit: Int = 100): Flow<List<ListeningEventEntity>> { require(limit in 1..1000); return profileId?.let { database.historyDao().recentForProfile(it, limit) } ?: database.historyDao().recentLegacy(limit) }
    internal fun containingPlaylists(profileId: String?, trackRefId: String): Flow<Set<String>> =
        database.playlistDao().observeContainingPlaylists(profileId ?: LEGACY_PROFILE_ID, trackRefId).map { it.toSet() }

    /** Explicit P09 seam: turns one standalone immutable intent into one new Journal event atomically. */
    suspend fun materializeStandalone(binding: ClientEventBinding, outboxChangeId: LocalId, eventId: LocalId, now: Long): SliceMutationResult {
        require(eventId != outboxChangeId)
        val result = database.withWriteTransaction {
            val source = database.journalDao().outbox(outboxChangeId.value) ?: missing()
            check(source.materializationState == "UNMATERIALIZED" && source.materializedEventId == null) { "OUTBOX_NOT_MATERIALIZABLE" }
            check(P07PayloadCodec.canonicalize(source.payloadJson) == source.payloadJson) { "OUTBOX_NON_CANONICAL" }
            val lineage = resolveLineage(binding, now)
            val sequence = database.journalDao().allocateSequence(lineage.lineageId)
            database.journalDao().insert(journal(lineage, binding, eventId, source.eventType, source.aggregateType, LocalId(source.aggregateLocalId), sequence, source.payloadJson, source.occurredAtMs, observedVersion(source.aggregateType, source.aggregateLocalId)))
            markMaterializedDomain(source.eventType, source.aggregateType, source.aggregateLocalId, source.payloadJson, sequence, binding.serverProfileId.value)
            if (source.eventType == "LISTENING_EVENT_RECORDED") {
                database.historyDao().moveCompactedRecommendation(source.aggregateLocalId, binding.serverProfileId.value, now)
                database.historyDao().moveMomentReleaseListen(source.aggregateLocalId, binding.serverProfileId.value, now)
                database.syncDao().markApplied(app.autplay.data.local.entity.AppliedServerEventEntity(
                    binding.serverProfileId.value, eventId.value, null, now,
                ))
            }
            check(database.journalDao().linkOutboxMaterialized(source.localChangeId, eventId.value, now) == 1) { "OUTBOX_LINK_RACE" }
            SliceMutationResult(eventId, true, sequence)
        }
        scheduleSync(binding, result)
        return result
    }

    suspend fun removeLibrary(binding: ClientEventBinding?, entryId: LocalId, changeId: LocalId, now: Long): SliceMutationResult =
        database.withWriteTransaction { writeRemoval(binding, entryId, changeId, now) }
            .also { scheduleSync(binding, it) }

    private suspend fun writeRemoval(binding: ClientEventBinding?, entryId: LocalId, changeId: LocalId, now: Long): SliceMutationResult =
        writeMutation(binding, changeId, "LIBRARY_ENTRY_UPSERTED", "LIBRARY_ENTRY", entryId, now, { "{\"library_entry_local_id\":${q(entryId.value)},\"removed_at_ms\":$now}" }) { sequence, bound ->
            val existing = database.libraryDao().entry(entryId.value) ?: missing()
            ensureOwned(binding, existing.serverProfileId)
            database.libraryDao().upsertEntry(existing.copy(removedAtMs = now, updatedAtMs = now, syncState = sync(bound), lastLocalSequence = sequence))
        }

    /** A grouped library row may play one reference but own its likes or personal saves on others. */
    internal suspend fun removeRecordingSelection(
        binding: ClientEventBinding?, row: CoreLibraryEntrySummary, likesOnly: Boolean, now: Long,
    ) {
        require(!row.serverRecordingId.isNullOrBlank() && row.sources.isNotEmpty())
        ensureOwned(binding, row.serverProfileId)
        val saves = row.sources.filter { !likesOnly && it.localLibraryEntryId != null }
        val targets = saves.ifEmpty { row.sources.filter { it.loved } }
        if (targets.isEmpty()) return // Playlist membership is never removed through the library row.
        val result = database.withWriteTransaction {
            val dao = database.libraryDao()
            // A sync may have reassigned a reference since the projection was rendered.
            for (source in row.sources) {
                val ref = dao.trackRef(source.localUserTrackRefId) ?: missing()
                check(ref.serverProfileId == row.serverProfileId && ref.deletedAtMs == null &&
                    ref.resolutionStatus == "RESOLVED" && ref.serverRecordingId == row.serverRecordingId)
            }
            targets.map { source ->
                val ref = source.localUserTrackRefId
                if (saves.isNotEmpty()) {
                    val entry = dao.entry(checkNotNull(source.localLibraryEntryId)) ?: missing()
                    check(entry.localUserTrackRefId == ref && entry.personalSave && entry.removedAtMs == null)
                    writeRemoval(binding, LocalId(entry.localLibraryEntryId), LocalId.random(), now)
                } else {
                    check(dao.preference(ref)?.preference == "LIKED")
                    writePreference(binding, LocalId(ref), LocalId.random(), "NEUTRAL", null, null, now)
                }
            }.last()
        }
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { scheduleSync(binding, result) }
    }

    suspend fun restoreLibrary(binding: ClientEventBinding?, entryId: LocalId, changeId: LocalId, now: Long): SliceMutationResult =
        mutate(binding, changeId, "LIBRARY_ENTRY_UPSERTED", "LIBRARY_ENTRY", entryId, now, "{\"library_entry_local_id\":${q(entryId.value)},\"removed_at_ms\":null}") { sequence, bound ->
            val existing = database.libraryDao().entry(entryId.value) ?: missing()
            ensureOwned(binding, existing.serverProfileId)
            database.libraryDao().upsertEntry(existing.copy(removedAtMs = null, personalSave = true, updatedAtMs = now, syncState = sync(bound), lastLocalSequence = sequence))
        }

    suspend fun setPreference(binding: ClientEventBinding?, trackRefId: LocalId, changeId: LocalId, preference: String, excluded: Boolean, attributionJson: String?, now: Long): SliceMutationResult =
        changePreference(binding, trackRefId, changeId, preference, excluded, attributionJson, now)

    private suspend fun changePreference(binding: ClientEventBinding?, trackRefId: LocalId, changeId: LocalId, preference: String, excluded: Boolean?, attributionJson: String?, now: Long): SliceMutationResult =
        database.withWriteTransaction { writePreference(binding, trackRefId, changeId, preference, excluded, attributionJson, now) }
            .also { scheduleSync(binding, it) }

    private suspend fun writePreference(binding: ClientEventBinding?, trackRefId: LocalId, changeId: LocalId, preference: String, excluded: Boolean?, attributionJson: String?, now: Long): SliceMutationResult {
        require(preference in setOf("NEUTRAL", "LIKED", "DISLIKED"))
        val attribution = attributionJson?.let(::validateAttribution)
        // Read both values in the same write transaction as the row and Journal event.
        val previous = database.libraryDao().preference(trackRefId.value)
        val resolvedExcluded = excluded ?: previous?.excludedFromTaste ?: false
        if (excluded == null && (previous?.preference ?: "NEUTRAL") == preference) {
            ensureOwned(binding, (database.libraryDao().trackRef(trackRefId.value) ?: missing()).serverProfileId)
            return SliceMutationResult(changeId, false, null)
        }
        val likedAtMs = when {
            preference != "LIKED" -> null
            previous?.preference == "LIKED" -> previous.likedAtMs
            else -> now
        }
        val payload: suspend () -> String = {
            val canonical = database.libraryDao().trackRef(trackRefId.value)?.serverUserTrackRefId
            kotlinx.serialization.json.buildJsonObject {
                put("attribution", attribution?.let { Json.parseToJsonElement(it) } ?: kotlinx.serialization.json.JsonNull)
                put("excluded_from_taste", JsonPrimitive(resolvedExcluded))
                if (preference == "LIKED") put("liked_at_ms", JsonPrimitive(likedAtMs))
                put("local_user_track_ref_id", JsonPrimitive(trackRefId.value))
                put("preference", JsonPrimitive(preference))
                canonical?.let { put("server_user_track_ref_id", JsonPrimitive(it)) }
            }.toString()
        }
        return writeMutation(binding, changeId, "USER_TRACK_PREFERENCE_SET", "USER_TRACK_PREFERENCE", trackRefId, now, payload) { sequence, bound ->
            val track = database.libraryDao().trackRef(trackRefId.value) ?: missing()
            ensureOwned(binding, track.serverProfileId)
            database.libraryDao().upsertPreference(
                UserTrackPreferenceEntity(
                    trackRefId.value,
                    preference,
                    previous?.rating,
                    resolvedExcluded,
                    sync(bound),
                    sequence,
                    now,
                    binding?.serverProfileId?.value ?: LEGACY_PROFILE_ID,
                    likedAtMs = likedAtMs,
                ),
            )
        }
    }

    /** Playback feedback changes Like/Dislike only; durable track-level Taste settings stay intact. */
    suspend fun setPlaybackPreference(
        binding: ClientEventBinding?,
        trackRefId: LocalId,
        changeId: LocalId,
        preference: String,
        attributionJson: String?,
        now: Long,
        onlyIfLiked: Boolean = false,
    ): SliceMutationResult = database.withWriteTransaction {
        if (onlyIfLiked && database.libraryDao().preference(trackRefId.value)?.preference != "LIKED") {
            return@withWriteTransaction SliceMutationResult(changeId, false, null)
        }
        writePreference(binding, trackRefId, changeId, preference, null, attributionJson, now)
    }.also { saved ->
        // The committed journal event must still wake sync after the controls are dismissed.
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { scheduleSync(binding, saved) }
    }

    suspend fun createPlaylist(binding: ClientEventBinding?, playlistId: LocalId, changeId: LocalId, name: String, description: String?, now: Long): SliceMutationResult =
        database.withWriteTransaction { writePlaylist(binding, playlistId, changeId, name, description, now) }
            .also { scheduleSync(binding, it) }

    /** The operation ID is generated once by the chooser and survives recreation. */
    suspend fun createPlaylistWithTrack(
        binding: ClientEventBinding?, operationId: LocalId, name: String, description: String?, trackRefId: LocalId, now: Long,
    ): LocalId {
        fun childId(kind: String) = LocalId(UUID.nameUUIDFromBytes("playlist:${operationId.value}:$kind".toByteArray()).toString())
        val entryId = childId("entry")
        val result = database.withWriteTransaction {
            val existing = database.playlistDao().entry(entryId.value)
            if (existing != null) {
                ensureOwned(binding, existing.serverProfileId)
                check(existing.localPlaylistId == operationId.value && existing.localUserTrackRefId == trackRefId.value)
                SliceMutationResult(childId("add"), binding != null, existing.lastLocalSequence)
            } else {
                writePlaylist(binding, operationId, childId("create"), name, description, now)
                writePlaylistEntry(binding, operationId, entryId, trackRefId, childId("add"), null, null, now)
            }
        }
        scheduleSync(binding, result)
        return operationId
    }

    suspend fun saveSharedPlaylist(
        binding: ClientEventBinding?, playlistId: LocalId, snapshot: SharedPlaylist, now: Long,
    ): LocalId = saveImportedPlaylist(binding, playlistId, PlaylistImportFile(snapshot), now)

    suspend fun saveImportedPlaylist(
        binding: ClientEventBinding?, playlistId: LocalId, snapshot: PlaylistImportFile, now: Long,
    ): LocalId {
        fun child(key: String) = LocalId(UUID.nameUUIDFromBytes(
            "shared-playlist:${playlistId.value}:$key".toByteArray()).toString())
        // Standalone intents with the same timestamp are materialized in change-ID order.
        // Keep parent creation and the append order stable when a local recipient later signs in.
        val changeSeed = UUID.fromString(child("changes").value)
        fun change(order: Int) = LocalId(UUID(changeSeed.mostSignificantBits,
            (changeSeed.leastSignificantBits and -65536L) or order.toLong()).toString())
        val profile = binding?.serverProfileId?.value ?: LEGACY_PROFILE_ID
        val result = database.withWriteTransaction {
            val existing = database.playlistDao().playlist(playlistId.value)
            if (existing != null) {
                ensureOwned(binding, existing.serverProfileId)
                return@withWriteTransaction SliceMutationResult(change(0), binding != null, existing.lastLocalSequence)
            }
            val created = writePlaylist(binding, playlistId, change(0), snapshot.name, snapshot.description, now, ownerNamed = false)
            val knownByLabel = if (snapshot.shareToken == null) {
                snapshot.tracks.mapNotNull { it.title }.distinct().chunked(400)
                    .flatMap { database.libraryDao().tracksByImportTitles(profile, it) }
                    .distinctBy { it.localUserTrackRefId }
                    .groupBy { it.rawArtist?.lowercase() to it.rawTitle?.lowercase() }
            } else emptyMap()
            val refs = snapshot.tracks.mapIndexed { index, track ->
                val known = track.recordingId?.let { database.libraryDao().trackRefByRecording(profile, it) }
                    ?: knownByLabel[track.artist?.lowercase() to track.title?.lowercase()]?.singleOrNull()
                if (known != null) return@mapIndexed known
                val id = child("track-$index")
                val payload = kotlinx.serialization.json.buildJsonObject {
                    put("title", JsonPrimitive(track.title))
                    put("artist", JsonPrimitive(track.artist))
                    put("duration_ms", JsonPrimitive(track.durationMs?.takeIf { it > 0 }))
                    if (snapshot.shareToken != null) {
                        put("shared_playlist_id", JsonPrimitive(snapshot.shareToken))
                        put("shared_track_index", JsonPrimitive(index))
                    }
                }.toString()
                writeMutation(binding, change(1 + index), "USER_TRACK_REF_CREATED", "USER_TRACK_REF",
                    id, now, { payload }) { sequence, bound ->
                    database.libraryDao().upsertTrackRef(UserTrackRefEntity(
                        id.value, null, null, null, "CATALOG_ONLY", track.title, track.artist, null,
                        track.durationMs, null, sync(bound), null, sequence, now, now, null, profile))
                }
                checkNotNull(database.libraryDao().trackRef(id.value))
            }
            val entryIds = snapshot.entries.indices.map { child("entry-$it").value }
            val positions = PlaylistPositionKeys.rebalance(entryIds)
            snapshot.entries.forEachIndexed { index, trackIndex ->
                val entryId = LocalId(entryIds[index])
                val ref = refs[trackIndex]
                val payload = kotlinx.serialization.json.buildJsonObject {
                    put("local_playlist_entry_id", JsonPrimitive(entryId.value))
                    put("local_playlist_id", JsonPrimitive(playlistId.value))
                    if (ref.serverUserTrackRefId == null) put("local_user_track_ref_id", JsonPrimitive(ref.localUserTrackRefId))
                    else put("user_track_ref_id", JsonPrimitive(ref.serverUserTrackRefId))
                }.toString()
                writeMutation(binding, change(1 + snapshot.tracks.size + index), "PLAYLIST_ENTRY_UPSERTED", "PLAYLIST_ENTRY",
                    entryId, now, { payload }) { sequence, bound ->
                    val position = positions.getValue(entryId.value)
                    database.playlistDao().insertEntry(PlaylistEntryEntity(entryId.value, null, playlistId.value,
                        ref.localUserTrackRefId, position, position, null, now, sync(bound), null, sequence, null, profile))
                }
            }
            created
        }
        scheduleSync(binding, result)
        return playlistId
    }

    private suspend fun writePlaylist(binding: ClientEventBinding?, playlistId: LocalId, changeId: LocalId, name: String, description: String?, now: Long, ownerNamed: Boolean = true): SliceMutationResult {
        val metadata = validatedPlaylistMetadata(name, description)
        return writeMutation(binding, changeId, "PLAYLIST_CREATED", "PLAYLIST", playlistId, now, { "{\"description\":${metadata.description?.let(::q) ?: "null"},\"name\":${q(metadata.name)}}" }) { sequence, bound ->
            database.playlistDao().insertPlaylist(
                PlaylistEntity(
                    playlistId.value, null, metadata.name, metadata.description, "PRIVATE", "MANUAL", null, null,
                    sync(bound), null, sequence, now, now, null,
                    binding?.serverProfileId?.value ?: LEGACY_PROFILE_ID, ownerNamed,
                ),
            )
        }
    }

    suspend fun updatePlaylistMetadata(binding: ClientEventBinding?, playlistId: LocalId, changeId: LocalId, name: String, description: String?, now: Long): SliceMutationResult {
        val metadata = validatedPlaylistMetadata(name, description)
        return mutate(binding, changeId, "PLAYLIST_METADATA_PATCHED", "PLAYLIST", playlistId, now, "{\"description\":${metadata.description?.let(::q) ?: "null"},\"name\":${q(metadata.name)}}") { sequence, bound ->
            val row = database.playlistDao().playlist(playlistId.value) ?: missing()
            ensureOwned(binding, row.serverProfileId)
            database.playlistDao().upsertPlaylist(row.copy(name = metadata.name, description = metadata.description,
                ownerNamed = row.ownerNamed || row.name != metadata.name,
                waveAnalysisJson = row.waveAnalysisJson?.takeIf { row.name == metadata.name },
                updatedAtMs = now, syncState = sync(bound), lastLocalSequence = sequence))
        }
    }

    suspend fun deletePlaylist(binding: ClientEventBinding?, playlistId: LocalId, changeId: LocalId, now: Long): SliceMutationResult =
        mutate(binding, changeId, "AGGREGATE_DELETED", "PLAYLIST", playlistId, now, "{}") { sequence, bound ->
            val row = database.playlistDao().playlist(playlistId.value) ?: missing()
            ensureOwned(binding, row.serverProfileId)
            database.playlistDao().upsertPlaylist(row.copy(deletedAtMs = now, updatedAtMs = now,
                waveAnalysisJson = null, syncState = sync(bound), lastLocalSequence = sequence))
            val entries = database.playlistDao().activeEntryList(playlistId.value, MAX_PLAYLIST_ENTRIES)
            database.playlistDao().upsertEntries(entries.map { it.copy(removedAtMs = now, activePositionKey = null, syncState = sync(bound), lastLocalSequence = sequence) })
        }

    suspend fun addPlaylistEntry(
        binding: ClientEventBinding?, playlistId: LocalId, entryId: LocalId, trackRefId: LocalId, changeId: LocalId,
        beforeEntryId: LocalId?, attributionJson: String?, now: Long, prepend: Boolean = false,
    ): SliceMutationResult = database.withWriteTransaction {
        require(!prepend || beforeEntryId == null)
        val before = if (prepend) {
            database.playlistDao().activeEntryList(playlistId.value, 1).firstOrNull()
                ?.let { LocalId(it.localPlaylistEntryId) }
        } else beforeEntryId
        writePlaylistEntry(binding, playlistId, entryId, trackRefId, changeId, before, attributionJson, now)
    }.also { scheduleSync(binding, it) }

    private suspend fun writePlaylistEntry(binding: ClientEventBinding?, playlistId: LocalId, entryId: LocalId, trackRefId: LocalId, changeId: LocalId, beforeEntryId: LocalId?, attributionJson: String?, now: Long): SliceMutationResult {
        val attribution = attributionJson?.let(::validateAttribution)
        val dao = database.playlistDao()
        val playlist = dao.playlist(playlistId.value) ?: missing()
        ensureOwned(binding, playlist.serverProfileId)
        if (playlist.deletedAtMs != null) removed()
        val track = database.libraryDao().trackRef(trackRefId.value) ?: missing()
        ensureOwned(binding, track.serverProfileId)
        if (track.deletedAtMs != null) removed()
        val before = beforeEntryId?.let { beforeEntry(playlistId.value, playlist.serverProfileId, it) }
        val payload = kotlinx.serialization.json.buildJsonObject {
            put("attribution", attribution?.let(Json::parseToJsonElement) ?: kotlinx.serialization.json.JsonNull)
            put("local_playlist_entry_id", JsonPrimitive(entryId.value))
            if (playlist.serverPlaylistId == null) put("local_playlist_id", JsonPrimitive(playlistId.value))
            if (track.serverUserTrackRefId == null) put("local_user_track_ref_id", JsonPrimitive(trackRefId.value))
            put("before_local_playlist_entry_id", JsonPrimitive(beforeEntryId?.value))
            playlist.serverPlaylistId?.let { put("playlist_id", JsonPrimitive(it)) }
            track.serverUserTrackRefId?.let { put("user_track_ref_id", JsonPrimitive(it)) }
            before?.serverPlaylistEntryId?.let { put("before_playlist_entry_id", JsonPrimitive(it)) }
        }.toString()
        return writeMutation(binding, changeId, "PLAYLIST_ENTRY_UPSERTED", "PLAYLIST_ENTRY", entryId, now, { payload }) { sequence, bound ->
            if (dao.activeEntryCount(playlistId.value) >= MAX_PLAYLIST_ENTRIES) tooMany()
            val key = positionForPlaylistEdit(playlistId.value, before, movingId = null)
            database.playlistDao().insertEntry(
                PlaylistEntryEntity(
                    entryId.value, null, playlistId.value, trackRefId.value, key, key, null, now,
                    sync(bound), null, sequence, null,
                    binding?.serverProfileId?.value ?: LEGACY_PROFILE_ID,
                ),
            )
            if (playlist.waveAnalysisJson != null) {
                dao.invalidateAnalysis(playlist.serverProfileId, playlistId.value, trackRefId.value, entryId.value)
            }
        }
    }

    suspend fun removePlaylistEntry(binding: ClientEventBinding?, entryId: LocalId, changeId: LocalId, now: Long): SliceMutationResult =
        mutate(binding, changeId, "AGGREGATE_DELETED", "PLAYLIST_ENTRY", entryId, now, "{\"local_playlist_entry_id\":${q(entryId.value)}}") { sequence, bound ->
            val row = database.playlistDao().entry(entryId.value) ?: missing()
            ensureOwned(binding, row.serverProfileId)
            database.playlistDao().upsertEntry(row.copy(removedAtMs = now, activePositionKey = null, syncState = sync(bound), lastLocalSequence = sequence))
            if (app.autplay.application.recommendation.PlaylistAnalysis.enabled) {
                database.playlistDao().invalidateAnalysis(row.serverProfileId, row.localPlaylistId, row.localUserTrackRefId, entryId.value)
            }
        }

    suspend fun reorderPlaylistEntry(binding: ClientEventBinding?, entryId: LocalId, beforeEntryId: LocalId?, changeId: LocalId, now: Long): SliceMutationResult =
        database.withWriteTransaction {
            val dao = database.playlistDao()
            val row = dao.entry(entryId.value) ?: missing()
            ensureOwned(binding, row.serverProfileId)
            if (row.removedAtMs != null || dao.playlist(row.localPlaylistId)?.deletedAtMs != null) removed()
            require(beforeEntryId != entryId)
            val before = beforeEntryId?.let { beforeEntry(row.localPlaylistId, row.serverProfileId, it) }
            val key = if (before?.serverPlaylistEntryId != null) "before_playlist_entry_id" else "before_local_playlist_entry_id"
            val value = before?.serverPlaylistEntryId ?: beforeEntryId?.value
            val payload = kotlinx.serialization.json.buildJsonObject { put(key, JsonPrimitive(value)) }.toString()
            writeMutation(binding, changeId, "PLAYLIST_ENTRY_MOVED", "PLAYLIST_ENTRY", entryId, now, { payload }) { sequence, bound ->
                val position = positionForPlaylistEdit(row.localPlaylistId, before, movingId = entryId.value)
                dao.upsertEntry(row.copy(positionKey = position, activePositionKey = position,
                    syncState = sync(bound), lastLocalSequence = sequence))
            }
        }.also { scheduleSync(binding, it) }

    internal fun observePlaylistOrderConflicts(profile: String): Flow<List<PlaylistOrderConflict>> =
        database.syncDao().observePlaylistOrderConflicts(profile).map { conflicts ->
            database.withReadTransaction { conflicts.mapNotNull { playlistOrderPreview(it) } }
        }

    private suspend fun playlistOrderPreview(conflict: SyncConflictEntity): PlaylistOrderConflict? {
        val remote = RemotePlaylistPosition.decode(conflict.serverSnapshotJson) ?: return null
        val dao = database.playlistDao()
        val entry = dao.entry(conflict.aggregateLocalId) ?: return null
        val playlist = dao.playlist(entry.localPlaylistId) ?: return null
        val local = entry.activePositionKey ?: return null
        if (entry.serverProfileId != conflict.serverProfileId || entry.serverPlaylistEntryId == null ||
            playlist.serverProfileId != conflict.serverProfileId || playlist.deletedAtMs != null ||
            entry.syncState != "DIRTY" || entry.serverRowVersion?.let { it > remote.version } == true ||
            database.syncDao().hasBlockingPlaylistConflict(conflict.serverProfileId, entry.localPlaylistEntryId)
        ) return null
        val localNext = dao.nextEntryAtPosition(entry.localPlaylistId, entry.localPlaylistEntryId, local)
        val serverNext = dao.nextEntryAtPosition(entry.localPlaylistId, entry.localPlaylistEntryId, remote.key)
        suspend fun title(trackRefId: String?): String? = trackRefId?.let {
            database.libraryDao().trackRef(it)?.rawTitle?.takeIf(String::isNotBlank)
        }
        return PlaylistOrderConflict(
            conflict.syncConflictId, playlist.name, title(entry.localUserTrackRefId), local, remote,
            dao.positionInPlaylist(entry.localPlaylistId, entry.localPlaylistEntryId, local),
            dao.positionInPlaylist(entry.localPlaylistId, entry.localPlaylistEntryId, remote.key),
            localNext?.localPlaylistEntryId, title(localNext?.localUserTrackRefId),
            serverNext?.localPlaylistEntryId, title(serverNext?.localUserTrackRefId),
        )
    }

    internal suspend fun resolvePlaylistOrder(
        binding: ClientEventBinding,
        expected: PlaylistOrderConflict,
        choice: PlaylistOrderChoice,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val profile = binding.serverProfileId.value
        var queued: SliceMutationResult? = null
        val resolved = database.withWriteTransaction {
            val conflicts = database.syncDao()
            val conflict = conflicts.conflict(profile, expected.id) ?: return@withWriteTransaction false
            if (conflict.reasonCode != "PLAYLIST_ORDER" || conflict.status != "OPEN" ||
                playlistOrderPreview(conflict) != expected
            ) return@withWriteTransaction false
            val dao = database.playlistDao()
            val entryId = conflict.aggregateLocalId
            val row = dao.entry(entryId) ?: return@withWriteTransaction false
            if (database.journalDao().hasPendingPlaylistEntryChange(profile, entryId)) {
                return@withWriteTransaction false
            }
            val remote = expected.remotePosition
            when (choice) {
                PlaylistOrderChoice.Server -> {
                    val next = dao.nextEntryAtPosition(row.localPlaylistId, entryId, remote.key)
                    if (next?.activePositionKey == remote.key) return@withWriteTransaction false
                    dao.upsertEntry(row.copy(positionKey = remote.key, activePositionKey = remote.key,
                        serverRowVersion = remote.version, syncState = "CLEAN"))
                }
                PlaylistOrderChoice.Local -> {
                    val next = expected.localNextId?.let { dao.entry(it) }
                    val before = next?.serverPlaylistEntryId
                    if (expected.localNextId != null && (before == null || next.serverProfileId != profile)) {
                        return@withWriteTransaction false
                    }
                    val payload = JsonObject(mapOf("before_playlist_entry_id" to JsonPrimitive(before))).toString()
                    // Journal a new move with the version the user reviewed. The original intent stays immutable.
                    dao.upsertEntry(row.copy(serverRowVersion = remote.version))
                    queued = writeMutation(binding, idFactory(), "PLAYLIST_ENTRY_MOVED", "PLAYLIST_ENTRY",
                        LocalId(entryId), now, { payload }) { sequence, _ ->
                        dao.upsertEntry(row.copy(serverRowVersion = remote.version, lastLocalSequence = sequence))
                    }
                }
            }
            val resolution = if (choice == PlaylistOrderChoice.Local) "LOCAL_WON_EXPLICIT" else "SERVER_WON_EXPLICIT"
            conflicts.supersedeLegacyPlaylistOrderConflicts(profile, entryId, now)
            conflicts.upsertConflict(conflict.copy(status = "RESOLVED",
                resolutionJson = JsonObject(mapOf("resolution_state" to JsonPrimitive(resolution))).toString(),
                resolvedAtMs = now))
            true
        }
        queued?.let { scheduleSync(binding, it) }
        return resolved
    }

    private suspend fun beforeEntry(playlistId: String, profile: String, id: LocalId): PlaylistEntryEntity {
        val entry = database.playlistDao().entry(id.value) ?: missing()
        require(entry.localPlaylistId == playlistId && entry.serverProfileId == profile && entry.removedAtMs == null)
        return entry
    }

    private suspend fun positionForPlaylistEdit(playlistId: String, before: PlaylistEntryEntity?, movingId: String?): String {
        val upper = before?.let { checkNotNull(it.activePositionKey) }
        val lower = database.playlistDao().previousActivePosition(playlistId, upper, movingId)
        return checkNotNull(playlistEditPositionBetween(lower, upper)) { "PLAYLIST_POSITION_LIMIT" }
    }

    suspend fun recordListening(
        binding: ClientEventBinding?,
        listeningEventId: LocalId,
        trackRefId: LocalId,
        playedMs: Long,
        durationMs: Long?,
        excluded: Boolean,
        origin: String,
        attributionJson: String? = null,
        context: String = "GENERAL",
        now: Long,
        startedAtMs: Long = now,
        sessionStartPositionMs: Long? = null,
        sessionEndPositionMs: Long? = null,
        personalWaveFallback: Boolean = false,
        playbackSource: String? = null,
        waveActivityId: String? = null,
        waveSessionId: String? = null,
        waveMetadataRevision: Long? = null,
        waveEndReason: String? = null,
        momentRange: String? = null,
        momentEnd: String? = null,
        allowMomentReleaseActivity: Boolean = false,
    ): SliceMutationResult {
        require(playedMs in 0..604_800_000 && (durationMs == null || durationMs in 1..604_800_000))
        require(startedAtMs in 0..now)
        require(sessionStartPositionMs == null || sessionStartPositionMs >= 0)
        require(sessionEndPositionMs == null || sessionEndPositionMs >= 0)
        require(Regex("^[A-Z][A-Z0-9_]{0,99}$").matches(origin))
        require(Regex("^[A-Z][A-Z0-9_]{0,49}$").matches(context))
        database.journalDao().event(listeningEventId.value)?.let {
            return SliceMutationResult(listeningEventId, true, it.deviceSequence)
        }
        database.journalDao().outbox(listeningEventId.value)?.let {
            return SliceMutationResult(listeningEventId, false, null)
        }
        val attribution = attributionJson?.let(::validateAttribution)
        require(origin != "RECOMMENDED" || attribution != null)
        val track = database.libraryDao().trackRef(trackRefId.value) ?: missing()
        ensureOwned(binding, track.serverProfileId)
        val surface = variationSurface(origin, attribution?.let { Json.parseToJsonElement(it).jsonObject["surface"]?.jsonPrimitive?.content }, personalWaveFallback)
        val kind = surface?.let { database.libraryDao().waveRecordings(track.serverProfileId, listOf(trackRefId.value))
            .singleOrNull()?.let { row -> waveVersion(row).kind } }
        val variationFields = buildString {
            WaveActivitySignal.fromLocal(origin, excluded, waveActivityId, waveSessionId, waveMetadataRevision, waveEndReason)
                ?.let { append(",\"wave_activity\":").append(it.wire()) }
            if (surface != null) append(",\"variation_surface\":" + q(surface))
            if (kind != null) append(",\"variation_kind\":" + q(kind))
            if (playbackSource != null) append(",\"playback_source\":" + q(playbackSource))
        }
        val ratio = durationMs?.let { (playedMs.toDouble() / it).coerceIn(0.0, 1.0) }
        val payload = "{\"completion_ratio\":${ratio ?: "null"},\"context\":${q(context)},\"event_origin\":${q(origin)},\"excluded_from_taste\":$excluded,\"explicit_feedback\":\"NONE\",\"interaction_type\":\"LISTENING_EVENT_RECORDED\",\"local_user_track_ref_id\":${q(trackRefId.value)},\"started_at_ms\":$startedAtMs$variationFields,\"played_ms\":$playedMs,\"recommendation\":${attribution ?: "null"},\"recording_id\":${track.serverRecordingId?.let(::q) ?: "null"},\"server_user_track_ref_id\":${track.serverUserTrackRefId?.let(::q) ?: "null"},\"track_duration_ms\":${durationMs ?: "null"}}"
        return mutate(binding, listeningEventId, "LISTENING_EVENT_RECORDED", "LISTENING_EVENT", listeningEventId, now, payload) { sequence, bound ->
            val requestId = attribution?.let { Json.parseToJsonElement(it).jsonObject.getValue("recommendation_request_id").jsonPrimitive.content }
            database.historyDao().insert(
                ListeningEventEntity(
                    listeningEventId.value,
                    trackRefId.value,
                    track.serverRecordingId,
                    startedAtMs,
                    playedMs,
                    durationMs,
                    ratio,
                    origin,
                    context,
                    requestId,
                    "NONE",
                    excluded,
                    sync(bound),
                    now,
                    attribution,
                    sessionStartPositionMs,
                    sessionEndPositionMs,
                    binding?.serverProfileId?.value ?: LEGACY_PROFILE_ID,
                    surface, kind,
                    waveActivityId, waveSessionId, waveMetadataRevision, waveEndReason,
                    momentRange, momentEnd,
                ),
            )
            val profile = binding?.serverProfileId?.value ?: LEGACY_PROFILE_ID
            database.historyDao().expireMomentReleaseListens(profile, now)
            // Only the original recording can supply the 80% denominator. Never use the clip window.
            if (momentRange != null && allowMomentReleaseActivity &&
                (playedMs >= 30_000L || track.rawDurationMs?.let { it > 0 && playedMs * 5 >= it * 4 } == true)) {
                database.historyDao().insertMomentReleaseListen(
                    MomentReleaseListen(listeningEventId.value, profile, trackRefId.value, startedAtMs),
                )
            }
        }
    }

    suspend fun importUri(binding: ClientEventBinding?, trackRefId: LocalId, libraryEntryId: LocalId, audioStateId: LocalId, changeId: LocalId, title: String, artist: String, inspection: ContentUriInspection, persistedPermission: Boolean, now: Long): SliceMutationResult {
        if (inspection.status == ContentUriStatus.INVALID) throw LocalSliceException(LocalSliceErrorCode.INVALID_URI_STATE)
        val payload = "{\"artist\":${q(artist)},\"library_entry_local_id\":${q(libraryEntryId.value)},\"title\":${q(title)}}"
        return mutate(binding, changeId, "USER_TRACK_REF_CREATED", "USER_TRACK_REF", trackRefId, now, payload) { sequence, bound ->
            val status = when (inspection.status) { ContentUriStatus.AVAILABLE -> "AVAILABLE"; ContentUriStatus.MISSING -> "MISSING"; ContentUriStatus.PERMISSION_REVOKED -> "PERMISSION_REVOKED"; ContentUriStatus.INVALID -> error("checked") }
            database.libraryDao().upsertTrackRef(
                UserTrackRefEntity(
                    trackRefId.value, null, null, null, "UNRESOLVED", title, artist, null, null,
                    null, sync(bound), null, sequence, now, now, null,
                    binding?.serverProfileId?.value ?: LEGACY_PROFILE_ID,
                ),
            )
            val availability = when (inspection.status) { ContentUriStatus.AVAILABLE -> "LOCAL"; ContentUriStatus.MISSING -> "NOT_FOUND"; ContentUriStatus.PERMISSION_REVOKED -> "PENDING"; ContentUriStatus.INVALID -> error("checked") }
            database.libraryDao().upsertEntry(
                LibraryEntryEntity(
                    libraryEntryId.value, null, trackRefId.value, now, "IMPORT", availability,
                    sync(bound), null, sequence, null, now,
                    binding?.serverProfileId?.value ?: LEGACY_PROFILE_ID,
                ),
            )
            database.localAudioDao().upsertState(LocalAudioStateEntity(audioStateId.value, trackRefId.value, null, null, inspection.uri, persistedPermission, null, null, null, null, null, null, null, null, null, null, status, "USER_IMPORT", inspection.byteSize, null, now, now, now))
            database.refreshTrackSearch(trackRefId.value)
        }
    }

    private suspend fun mutate(binding: ClientEventBinding?, changeId: LocalId, eventType: String, aggregateType: String, aggregateId: LocalId, now: Long, rawPayload: String, aggregate: suspend (Long, Boolean) -> Unit): SliceMutationResult {
        return mutate(binding, changeId, eventType, aggregateType, aggregateId, now, { rawPayload }, aggregate)
    }

    private suspend fun mutate(binding: ClientEventBinding?, changeId: LocalId, eventType: String, aggregateType: String, aggregateId: LocalId, now: Long, rawPayload: suspend () -> String, aggregate: suspend (Long, Boolean) -> Unit): SliceMutationResult =
        database.withWriteTransaction { writeMutation(binding, changeId, eventType, aggregateType, aggregateId, now, rawPayload, aggregate) }
            .also { scheduleSync(binding, it) }

    private suspend fun writeMutation(binding: ClientEventBinding?, changeId: LocalId, eventType: String, aggregateType: String, aggregateId: LocalId, now: Long, rawPayload: suspend () -> String, aggregate: suspend (Long, Boolean) -> Unit): SliceMutationResult {
        require(now >= 0)
        val payload = P07PayloadCodec.canonicalize(rawPayload())
        val lineage = binding?.let { resolveLineage(it, now) }
        val sequence = lineage?.let { database.journalDao().allocateSequence(it.lineageId) } ?: 0L
        // Capture the observed remote version before the local row becomes DIRTY. Existing
        // journal records are immutable. An offline move keeps its null base; the server
        // checks the preceding device ACK for that entry before applying the move.
        val baseVersion = lineage?.let { observedVersion(aggregateType, aggregateId.value) }
        aggregate(sequence, lineage != null)
        failureInjector.afterAggregateWrite()
        return if (lineage == null) {
            database.journalDao().insertOutbox(LocalMutationOutboxEntity(changeId.value, eventType, 1, aggregateType, aggregateId.value, payload, now, "UNMATERIALIZED"))
            SliceMutationResult(changeId, false, null)
        } else {
            val resolvedBinding = checkNotNull(binding)
            markMaterializedDomain(eventType, aggregateType, aggregateId.value, payload, sequence, resolvedBinding.serverProfileId.value)
            database.journalDao().insert(journal(lineage, resolvedBinding, changeId, eventType, aggregateType, aggregateId, sequence, payload, now, baseVersion))
            SliceMutationResult(changeId, true, sequence)
        }
    }

    private fun validateAttribution(raw: String): String {
        val canonical = P07PayloadCodec.canonicalize(raw)
        val value = Json.parseToJsonElement(canonical) as? JsonObject
            ?: throw IllegalArgumentException("RECOMMENDATION_ATTRIBUTION_INVALID")
        fun requiredString(name: String): String {
            val primitive = value[name] as? JsonPrimitive
                ?: throw IllegalArgumentException("RECOMMENDATION_ATTRIBUTION_INVALID")
            if (!primitive.isString) throw IllegalArgumentException("RECOMMENDATION_ATTRIBUTION_INVALID")
            return primitive.content
        }
        runCatching { UUID.fromString(requiredString("recommendation_request_id")) }
            .getOrElse { throw IllegalArgumentException("RECOMMENDATION_ATTRIBUTION_INVALID") }
        runCatching { UUID.fromString(requiredString("recording_id")) }
            .getOrElse { throw IllegalArgumentException("RECOMMENDATION_ATTRIBUTION_INVALID") }
        val rank = (value["source_rank"] as? JsonPrimitive)?.intOrNull
            ?: throw IllegalArgumentException("RECOMMENDATION_ATTRIBUTION_INVALID")
        require(rank in 1..1_000) { "RECOMMENDATION_ATTRIBUTION_INVALID" }
        val safeToken = Regex("^[a-z][a-z0-9_]{0,99}$")
        require(safeToken.matches(requiredString("source"))) { "RECOMMENDATION_ATTRIBUTION_INVALID" }
        require(safeToken.matches(requiredString("surface"))) { "RECOMMENDATION_ATTRIBUTION_INVALID" }
        return canonical
    }

    private suspend fun resolveLineage(binding: ClientEventBinding, now: Long): JournalLineageEntity {
        val dao = database.journalDao()
        val existing = dao.lineageByDeviceId(binding.deviceId.value)
        if (existing != null) {
            check(existing.userId == binding.userId.value) { "JOURNAL_LINEAGE_USER_MISMATCH" }
            ensureCursor(binding, existing, now)
            return existing
        }
        val epoch = binding.journalEpoch ?: idFactory()
        check(dao.lineageByJournalEpoch(epoch.value) == null) { "JOURNAL_EPOCH_DEVICE_MISMATCH" }
        return JournalLineageEntity(idFactory().value, binding.userId.value, binding.deviceId.value, epoch.value, 1, now).also { dao.insertLineage(it); ensureCursor(binding, it, now) }
    }

    /** Fail-closed event allowlist and in-transaction dirty/sequence materialization. */
    private suspend fun markMaterializedDomain(eventType: String, aggregateType: String, aggregateId: String, payload: String, sequence: Long, profileId: String) {
        val parsed = Json.parseToJsonElement(payload).jsonObject
        when (eventType to aggregateType) {
            "USER_TRACK_REF_CREATED" to "USER_TRACK_REF" -> {
                val track = database.libraryDao().trackRef(aggregateId) ?: missing()
                database.libraryDao().upsertTrackRef(track.copy(syncState = "DIRTY", lastLocalSequence = sequence, serverProfileId = profileId))
                parsed["library_entry_local_id"]?.jsonPrimitive?.content?.let { entryId ->
                    val entry = database.libraryDao().entry(entryId) ?: missing()
                    database.libraryDao().upsertEntry(entry.copy(syncState = "DIRTY", lastLocalSequence = sequence, serverProfileId = profileId))
                }
            }
            "LIBRARY_ENTRY_UPSERTED" to "LIBRARY_ENTRY", "AGGREGATE_DELETED" to "LIBRARY_ENTRY" -> {
                val entry = database.libraryDao().entry(aggregateId) ?: missing()
                database.libraryDao().upsertEntry(entry.copy(syncState = "DIRTY", lastLocalSequence = sequence, serverProfileId = profileId))
            }
            "USER_TRACK_PREFERENCE_SET" to "USER_TRACK_PREFERENCE" -> {
                val preference = database.libraryDao().preference(aggregateId) ?: missing()
                database.libraryDao().upsertPreference(preference.copy(syncState = "DIRTY", lastLocalSequence = sequence, serverProfileId = profileId))
            }
            "PLAYLIST_CREATED" to "PLAYLIST", "PLAYLIST_METADATA_PATCHED" to "PLAYLIST", "AGGREGATE_DELETED" to "PLAYLIST" -> {
                val playlist = database.playlistDao().playlist(aggregateId) ?: missing()
                database.playlistDao().upsertPlaylist(playlist.copy(syncState = "DIRTY", lastLocalSequence = sequence, serverProfileId = profileId))
            }
            "PLAYLIST_ENTRY_UPSERTED" to "PLAYLIST_ENTRY", "PLAYLIST_ENTRY_MOVED" to "PLAYLIST_ENTRY", "AGGREGATE_DELETED" to "PLAYLIST_ENTRY" -> {
                val entry = database.playlistDao().entry(aggregateId) ?: missing()
                database.playlistDao().upsertEntry(entry.copy(syncState = "DIRTY", lastLocalSequence = sequence, serverProfileId = profileId))
            }
            "LISTENING_EVENT_RECORDED" to "LISTENING_EVENT" -> {
                val history = database.historyDao()
                val event = history.event(aggregateId)
                if (event != null) {
                    history.upsert(event.copy(syncState = "DIRTY", serverProfileId = profileId))
                } else {
                    // The immutable outbox is still available after the recent history row has been folded.
                    val source = database.journalDao().outbox(aggregateId)
                    if (source != null) {
                        val played = parsed.getValue("played_ms").jsonPrimitive.long
                        if (played > 0) {
                            val track = parsed.getValue("local_user_track_ref_id").jsonPrimitive.content
                            val recording = parsed["recording_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            check(history.removeCompactedStandaloneListen(track, recording, played) == 1)
                            history.removeEmptyStandaloneTotals(track, recording)
                            history.addCompactedListen(profileId, track, recording, played, parsed.getValue("started_at_ms").jsonPrimitive.long)
                        }
                        database.portableAccountDao().movePendingListen(aggregateId, profileId)
                    } else {
                        check(database.syncDao().isServerEventApplied(profileId, aggregateId))
                    }
                }
            }
            else -> error("OUTBOX_UNSUPPORTED_EVENT")
        }
    }

    private suspend fun ensureCursor(binding: ClientEventBinding, lineage: JournalLineageEntity, now: Long) {
        val existing = database.syncDao().cursor(binding.serverProfileId.value)
        check(existing == null || (existing.journalLineageId == lineage.lineageId && existing.deviceId == lineage.deviceId && existing.journalEpoch == lineage.journalEpoch)) { "SERVER_PROFILE_LINEAGE_MISMATCH" }
        if (existing == null) database.syncDao().upsertCursor(SyncCursorEntity(binding.serverProfileId.value, lineage.lineageId, lineage.deviceId, lineage.journalEpoch, null, 0, 0, null, "NOT_STARTED", null, now))
    }

    private suspend fun journal(lineage: JournalLineageEntity, binding: ClientEventBinding, id: LocalId, eventType: String, aggregateType: String, aggregateId: LocalId, sequence: Long, payload: String, now: Long, baseVersion: Long?): OfflineJournalEventEntity {
        val serverId = when (aggregateType) {
            "PLAYLIST" -> database.playlistDao().playlist(aggregateId.value)?.serverPlaylistId
            "PLAYLIST_ENTRY" -> database.playlistDao().entry(aggregateId.value)?.serverPlaylistEntryId
            else -> null
        }
        val hash = P04ClientEventHasher.sha256(P04ClientEventHashInput(id, id.value, binding.copy(userId = UserId(lineage.userId), deviceId = DeviceId(lineage.deviceId)), sequence, eventType, aggregateType, aggregateId, serverId, baseVersion, Instant.ofEpochMilli(now).toString(), payload))
        return OfflineJournalEventEntity(id.value, lineage.lineageId, id.value, lineage.userId, lineage.deviceId, binding.serverProfileId.value, sequence, eventType, 1, aggregateType, aggregateId.value, serverId, baseVersion, payload, hash, now, "PENDING", 0, null, null, null, null, null)
    }

    private suspend fun observedVersion(aggregateType: String, aggregateId: String): Long? = when (aggregateType) {
        "USER_TRACK_REF" -> database.libraryDao().trackRef(aggregateId)?.serverRowVersion
        "LIBRARY_ENTRY" -> database.libraryDao().entry(aggregateId)?.serverRowVersion
        // Preferences have no independent server row-version in the P05 physical schema.
        "USER_TRACK_PREFERENCE" -> null
        "PLAYLIST" -> database.playlistDao().playlist(aggregateId)?.serverRowVersion
        "PLAYLIST_ENTRY" -> database.playlistDao().entry(aggregateId)?.serverRowVersion
        else -> null
    }

    private fun sync(bound: Boolean) = if (bound) "DIRTY" else "LOCAL_ONLY"
    private fun ensureOwned(binding: ClientEventBinding?, rowProfileId: String) {
        if (rowProfileId != (binding?.serverProfileId?.value ?: LEGACY_PROFILE_ID)) missing()
    }
    /** Runs only after Room commits; WorkManager enqueue failure cannot roll back local intent. */
    private suspend fun scheduleSync(binding: ClientEventBinding?, result: SliceMutationResult) {
        if (!result.journaled || binding == null) return
        syncScheduler?.enqueue(DeferredWorkRequest(DeferredWorkKind.SYNC, DeferredWorkSubject.Device(binding.deviceId), binding.serverProfileId))
    }
    private fun q(value: String): String = kotlinx.serialization.json.JsonPrimitive(value).toString()
    /** Manual playlist metadata is normalized at the application boundary before journaling. */
    private fun validatedPlaylistMetadata(name: String, description: String?): PlaylistMetadata {
        val normalizedName = name.trim()
        require(normalizedName.length in 1..120) { "PLAYLIST_NAME_INVALID" }
        val normalizedDescription = description?.trim()?.takeIf(String::isNotEmpty)
        require(normalizedDescription == null || normalizedDescription.length <= 500) {
            "PLAYLIST_DESCRIPTION_INVALID"
        }
        return PlaylistMetadata(normalizedName, normalizedDescription)
    }
    private data class PlaylistMetadata(val name: String, val description: String?)
    private fun missing(): Nothing = throw LocalSliceException(LocalSliceErrorCode.NOT_FOUND)
    private fun removed(): Nothing = throw LocalSliceException(LocalSliceErrorCode.REMOVED)
    private fun tooMany(): Nothing = throw LocalSliceException(LocalSliceErrorCode.TOO_MANY_ENTRIES)
    private companion object {
        const val MAX_PLAYLIST_ENTRIES = 10_000
        const val LEGACY_PROFILE_ID = "legacy-unscoped"
    }
}
