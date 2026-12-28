package app.autplay.application.portableaccount

import androidx.room3.withReadTransaction
import androidx.room3.withWriteTransaction
import app.autplay.data.local.*
import java.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.*

data class PortableUploadPage(val records: List<PortableDataRecord>, val throughRevision: Long)

/** Durable normalized metadata, isolated by the proven stable root account UUID. */
class PortableAccountDataRepository(private val database: AutPlayDatabase) {
    private val dao = database.portableAccountDao()
    internal val moments = PortableMoments(database, this)

    /** Call before logout clears its captured binding. Never infer ownership from an endpoint. */
    suspend fun persistOwnership(accountId: String, profileId: String?, ownerSinceMs: Long = 0): Unit = database.withWriteTransaction {
        PortableAccountDataCodec.uuid(accountId)
        require(ownerSinceMs >= 0)
        val profile = profileId ?: STANDALONE_PROFILE
        if (profileId != null) PortableAccountDataCodec.uuid(profileId)
        dao.addScope(PortableAccountScopeEntity(profile, accountId, ownerSinceMs))
        val existing = requireNotNull(dao.scope(profile))
        check(existing.accountId == accountId && existing.ownerSinceMs == ownerSinceMs) { "ACCOUNT_SCOPE_IDENTITY_CONFLICT" }
    }

    /** Metadata cleanup is permitted only while the selected local account has no user data. */
    suspend fun removeEmptyLocalAccount(accountId: String): Unit = database.withWriteTransaction {
        PortableAccountDataCodec.uuid(accountId)
        check(!dao.hasDataBeforeLocalRemoval(accountId)) { "ACCOUNT_LOCAL_DATA_PRESENT" }
        dao.removeEmptyLocalCursors(accountId)
        dao.removeEmptyLocalScope(accountId)
    }

    /** Paged read for account statistics: each logical listening record appears once. */
    suspend fun listeningPage(accountId: String, afterId: String = "", limit: Int = 32): List<PortableDataRecord> {
        PortableAccountDataCodec.uuid(accountId); require(limit in 1..32)
        return dao.kindPage(accountId, "LISTENING", afterId, limit).map(::decode)
    }

    fun observeListening(accountId: String): Flow<List<PortableAccountRecordEntity>> {
        PortableAccountDataCodec.uuid(accountId)
        return dao.observeListening(accountId)
    }

    suspend fun scopes(accountId: String): List<PortableAccountScopeEntity> = dao.scopes(PortableAccountDataCodec.uuid(accountId))

    /** Offline cache capture uses its own durable pass; it needs neither endpoint nor credential. */
    suspend fun captureLocal(accountId: String, maxPages: Int = 12, deadlineMs: Long = 2_000): PortableAccountDataSyncOutcome {
        PortableAccountDataCodec.uuid(accountId); require(maxPages in 1..32 && deadlineMs in 1..60_000)
        val destination = stableId(accountId, "local-cache:v1")
        beginPass(accountId, destination)
        val owned = scopes(accountId)
        check(owned.size <= 32) { "ACCOUNT_SCOPE_LIMIT_REACHED" }
        val started = System.nanoTime()
        var pages = 0
        for (scope in owned.sortedBy { it.profileId }) for (kind in localKinds) {
            while (!cursor(accountId, destination, "local:${scope.profileId}:$kind").complete) {
                if (pages >= maxPages || System.nanoTime() - started >= java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(deadlineMs)) return PortableAccountDataSyncOutcome.CONTINUE
                capturePage(accountId, destination, scope, kind); pages++
            }
        }
        for (scope in owned) {
            while (true) {
                if (pages >= maxPages || System.nanoTime() - started >= java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(deadlineMs))
                    return PortableAccountDataSyncOutcome.CONTINUE
                if (!moments.capture(accountId, scope)) break
                pages++
            }
        }
        finishPass(accountId, destination)
        return PortableAccountDataSyncOutcome.COMPLETE
    }

    suspend fun cursor(accountId: String, profileId: String, source: String): PortableAccountCursorEntity =
        dao.cursor(accountId, profileId, source) ?: PortableAccountCursorEntity(accountId, profileId, source)

    /** A completed pass can start again on foreground/mutation; continuation resumes its exact pass. */
    suspend fun beginPass(accountId: String, profileId: String): Unit = database.withWriteTransaction {
        val marker = dao.cursor(accountId, profileId, PASS)
        if (marker == null || marker.complete) {
            dao.cursors(accountId, profileId).filter { it.source.startsWith("local:") || it.source.startsWith("remote:") }
                .forEach { old ->
                    if (old.source == "remote:history" && old.complete) markHistoryAvailable(accountId, profileId)
                    dao.putCursor(if (old.source.startsWith("local:")) old.copy(cursorId = "", complete = false)
                        else old.copy(complete = false))
                }
            dao.putCursor(PortableAccountCursorEntity(accountId, profileId, PASS))
        }
    }

    suspend fun finishPass(accountId: String, profileId: String): Unit = database.withWriteTransaction {
        dao.putCursor(cursor(accountId, profileId, PASS).copy(complete = true))
    }

    internal suspend fun bindExclusions(account: String, profile: String) {
        app.autplay.application.artist.ArtistExclusions(database).bindVerified(account, profile)
    }

    internal suspend fun exclusionPage(account: String, profile: String): PortableUploadPage? = database.withReadTransaction {
        check(dao.scope(profile)?.accountId == account)
        val rows = dao.exclusionPage(account, cursor(account, profile, EXCLUSION_UPLOAD).uploadedRevision)
        if (rows.isEmpty()) null else PortableUploadPage(rows.map(::decode), rows.last().revision)
    }

    internal suspend fun acknowledgeExclusions(
        account: String, profile: String, page: PortableUploadPage, winners: List<PortableDataRecord>,
    ): Unit = database.withWriteTransaction {
        check(dao.scope(profile)?.accountId == account && dao.cursor(account, profile, PASS)?.complete == false)
        val sent = page.records.associateBy { it.recordId }
        require(winners.size == sent.size && winners.map { it.recordId }.toSet() == sent.keys)
        for (winner in winners) {
            require(winner.kind == PortableAccountDataCodec.ARTIST_EXCLUSION &&
                PortableAccountDataCodec.merge(sent.getValue(winner.recordId), winner) == winner)
            check(dao.record(account, winner.recordId) != null)
            upsert(account, winner)
        }
        // A newer local edit made while the POST was in flight must remain in the outbox.
        val state = cursor(account, profile, EXCLUSION_UPLOAD)
        dao.putCursor(state.copy(uploadedRevision = maxOf(state.uploadedRevision, page.throughRevision)))
    }

    /** Reads at most one bounded page and commits the normalized records with its local cursor. */
    suspend fun capturePage(accountId: String, destinationProfile: String, scope: PortableAccountScopeEntity, kind: String): Boolean = database.withWriteTransaction {
        check(dao.scope(scope.profileId) == scope && scope.accountId == accountId) { "ACCOUNT_SCOPE_IDENTITY_CONFLICT" }
        val source = "local:${scope.profileId}:$kind"
        val state = cursor(accountId, destinationProfile, source)
        if (state.complete) return@withWriteTransaction true
        val after = state.cursorId.takeUnless { it == PortableAccountDataCodec.ZERO_ID }.orEmpty()
        val since = scope.ownerSinceMs
        val page: List<Pair<String, PortableDataRecord?>> = when (kind) {
            "LISTENING" -> dao.localListeningPage(scope.profileId, since, after, 32).map { it.eventId to PortableAccountDataCodec.listening(it) }
            "PREFERENCE" -> dao.localPreferencePage(scope.profileId, since, after, 32).map { row ->
                row.id to PortableAccountDataCodec.checked(stableId(accountId, "preference:v1:" + row.trackKey), kind, buildJsonObject {
                    put("version", 1); put("updated_at_ms", row.updatedAtMs); put("track_key", row.trackKey)
                    putNullable("title", PortableAccountDataCodec.safeDescription(row.title, 2000)); putNullable("artist", PortableAccountDataCodec.safeDescription(row.artist, 2000))
                    put("preference", row.preference); put("rating", row.rating?.let(::JsonPrimitive) ?: JsonNull); put("excluded_from_taste", row.excluded)
                    row.likedAtMs?.let { put("liked_at_ms", it) }
                })
            }
            "PLAYLIST" -> dao.localPlaylistPage(scope.profileId, since, after, 32).map { row ->
                row.localPlaylistId to PortableAccountDataCodec.checked(row.serverPlaylistId ?: row.localPlaylistId, kind, buildJsonObject {
                    put("version", 1); put("updated_at_ms", row.updatedAtMs); put("name", PortableAccountDataCodec.safeDescription(row.name, 500) ?: "Playlist")
                    putNullable("description", PortableAccountDataCodec.safeDescription(row.description, 2000)); put("deleted", row.deletedAtMs != null)
                })
            }
            "PLAYLIST_ENTRY" -> dao.localEntryPage(scope.profileId, since, after, 32).map { row ->
                row.id to PortableAccountDataCodec.checked(row.recordId, kind, buildJsonObject {
                    put("version", 1); put("updated_at_ms", row.updatedAtMs); put("playlist_id", row.playlistId); put("track_key", row.trackKey)
                    putNullable("title", PortableAccountDataCodec.safeDescription(row.title, 2000)); putNullable("artist", PortableAccountDataCodec.safeDescription(row.artist, 2000))
                    put("position_key", row.positionKey); put("deleted", row.deleted)
                })
            }
            "TASTE" -> dao.localTastePage(scope.profileId, since, after, 32).map { row ->
                // Unknown recommendation payloads remain intact in their original table.
                val p = Json.parseToJsonElement(row.payloadJson) as? JsonObject
                val recommendation = p?.get("recommendation") as? JsonObject
                val key = (recommendation?.get("recording_id") as? JsonPrimitive)?.contentOrNull
                val feedback = (p?.get("feedback_type") as? JsonPrimitive)?.contentOrNull
                val interaction = when (feedback) { "SELECTED" -> "LIKE"; "DISMISSED" -> "DISLIKE"; else -> null }
                row.eventId to if (row.eventType == "RECOMMENDATION_FEEDBACK_RECORDED" && key != null && interaction != null) {
                    PortableAccountDataCodec.checked(row.eventId, kind, buildJsonObject {
                        put("version", 1); put("updated_at_ms", row.createdAtMs); put("track_key", key); put("interaction", interaction)
                        put("weight", if (feedback == "SELECTED") 1000 else -1000)
                    })
                } else null
            }
            else -> error("ACCOUNT_DATA_INVALID")
        }
        page.mapNotNull { it.second }.forEach { upsert(accountId, it) }
        if (kind == "LISTENING" && page.isNotEmpty()) dao.removeCapturedListens(scope.profileId, page.map { it.first })
        val complete = page.size < 32
        dao.putCursor(state.copy(cursorId = page.lastOrNull()?.first ?: state.cursorId, complete = complete))
        complete
    }

    suspend fun uploadPage(accountId: String, profileId: String, artistPreferences: Boolean = false): PortableUploadPage? = database.withReadTransaction {
        val source = if (artistPreferences) ARTIST_UPLOAD else UPLOAD
        val rows = dao.uploadPage(accountId, cursor(accountId, profileId, source).uploadedRevision, 32, artistPreferences)
        if (rows.isEmpty()) return@withReadTransaction null
        normalizeUpload(accountId, profileId, rows)
    }

    private suspend fun normalizeUpload(accountId: String, profileId: String,
        rows: List<PortableAccountRecordEntity>, datesOnly: Boolean = false): PortableUploadPage {
        val records = rows.map(::decode)
        val preferenceKeys = records.filter { it.kind == "PREFERENCE" }.map(::trackKey)
        // Previous versions may already have staged a profile-local ID for upload.
        val identities = if (preferenceKeys.isEmpty()) emptyMap() else
            dao.uploadTrackIdentities(accountId, profileId, preferenceKeys).associate { it.localId to it.serverId }
        val normalized = LinkedHashMap<String, PortableDataRecord>()
        for (record in records) {
            val serverId = if (record.kind == "PREFERENCE") identities[trackKey(record)] else null
            val outgoing = if (serverId == null) record else PortableAccountDataCodec.checked(
                stableId(accountId, "preference:v1:$serverId"), record.kind,
                JsonObject(record.document + ("track_key" to JsonPrimitive(serverId))),
            )
            // A staged local alias can outlive a later unlike on its canonical track.
            val current = if (datesOnly && serverId != null) dao.record(accountId, outgoing.recordId) else null
            val resolved = if (current == null) outgoing else PortableAccountDataCodec.merge(outgoing, decode(current))
            normalized.merge(resolved.recordId, resolved, PortableAccountDataCodec::merge)
        }
        val result = normalized.values.filter { !datesOnly || "liked_at_ms" in it.document }
        return PortableUploadPage(result, rows.last().revision)
    }

    private fun trackKey(record: PortableDataRecord): String = record.document.getValue("track_key").jsonPrimitive.content

    suspend fun acknowledgeUpload(accountId: String, profileId: String, revision: Long,
        artistPreferences: Boolean = false, omittedWave: Boolean = false, omittedLikeDates: Boolean = false): Unit = database.withWriteTransaction {
        val state = cursor(accountId, profileId, if (artistPreferences) ARTIST_UPLOAD else UPLOAD)
        if (omittedWave && dao.cursor(accountId, profileId, WAVE_RETRY)?.complete != false) {
            dao.putCursor(PortableAccountCursorEntity(accountId, profileId, WAVE_RETRY, uploadedRevision = state.uploadedRevision))
        }
        if (omittedLikeDates) {
            // Save the skipped interval atomically with the normal ACK. Later supported
            // uploads and newly edited preferences must not enter this replay.
            if (dao.cursor(accountId, profileId, LIKE_DATE_RETRY)?.complete != false) {
                dao.putCursor(PortableAccountCursorEntity(accountId, profileId, LIKE_DATE_RETRY, uploadedRevision = state.uploadedRevision))
            }
            val last = cursor(accountId, profileId, LIKE_DATE_END)
            dao.putCursor(last.copy(uploadedRevision = maxOf(last.uploadedRevision, revision)))
        }
        dao.putCursor(state.copy(uploadedRevision = maxOf(state.uploadedRevision, revision)))
    }

    internal suspend fun pendingLikeDatePage(accountId: String, profileId: String): PortableUploadPage? = database.withWriteTransaction {
        val state = dao.cursor(accountId, profileId, LIKE_DATE_RETRY)?.takeUnless { it.complete } ?: return@withWriteTransaction null
        val through = cursor(accountId, profileId, LIKE_DATE_END).uploadedRevision
        val rows = dao.pendingLikeDatePage(accountId, state.uploadedRevision, through)
        if (rows.isEmpty()) {
            dao.putCursor(state.copy(complete = true))
            return@withWriteTransaction null
        }
        normalizeUpload(accountId, profileId, rows, datesOnly = true)
    }

    internal suspend fun acknowledgeLikeDatePage(accountId: String, profileId: String, revision: Long): Unit = database.withWriteTransaction {
        val state = cursor(accountId, profileId, LIKE_DATE_RETRY)
        dao.putCursor(state.copy(uploadedRevision = maxOf(state.uploadedRevision, revision)))
    }

    /** A legacy Sona acknowledged the listen only. Replay its attribution after a capability upgrade. */
    internal suspend fun pendingWavePage(accountId: String, profileId: String): PortableUploadPage? = database.withWriteTransaction {
        val state = dao.cursor(accountId, profileId, WAVE_RETRY)?.takeUnless { it.complete } ?: return@withWriteTransaction null
        val through = cursor(accountId, profileId, UPLOAD).uploadedRevision
        val rows = dao.pendingWavePage(accountId, state.uploadedRevision, through)
        if (rows.isEmpty()) {
            dao.putCursor(state.copy(complete = true))
            return@withWriteTransaction null
        }
        PortableUploadPage(rows.map(::decode), rows.last().revision)
    }

    internal suspend fun acknowledgeWavePage(accountId: String, profileId: String, revision: Long): Unit = database.withWriteTransaction {
        val state = cursor(accountId, profileId, WAVE_RETRY)
        dao.putCursor(state.copy(uploadedRevision = maxOf(state.uploadedRevision, revision)))
    }

    suspend fun applyPage(accountId: String, profileId: String, source: String, page: PortableDataPage): Unit = database.withWriteTransaction {
        PortableAccountDataCodec.uuid(accountId); PortableAccountDataCodec.uuid(profileId)
        val artistSource = source == PortableAccountDataCodec.ARTIST_PREFERENCES_SOURCE
        val exclusions = source == PortableAccountDataCodec.EXCLUSIONS_SOURCE
        require((source in PortableAccountDataCodec.sources || artistSource || exclusions) && page.records.size <= 32 &&
            page.records.all { PortableAccountDataCodec.accepts(source, it.kind) }) { "ACCOUNT_DATA_INVALID" }
        if (exclusions) check(dao.scope(profileId)?.accountId == accountId &&
            dao.cursor(accountId, profileId, PASS)?.complete == false) { "ACCOUNT_IDENTITY_CONFLICT" }
        check(page.accountId == accountId) { "ACCOUNT_IDENTITY_CONFLICT" }
        val state = cursor(accountId, profileId, "remote:$source")
        page.records.forEach { upsert(accountId, it) }
        // A delayed page may contain useful rules, but it does not own the current pass.
        // Empty GETs have no response cursor. Only the matching request can end pagination.
        if (exclusions && page.cursor == null && page.requestedAfter != null &&
            page.requestedAfter != PortableDataCursor(state.cursorTime, state.cursorId)) return@withWriteTransaction
        // Compare instants (offsets may differ), then the server's canonical UUID tie-breaker.
        if (exclusions && page.cursor != null) {
            val comparison = Instant.parse(page.cursor.time).compareTo(Instant.parse(state.cursorTime))
            if (comparison < 0 || comparison == 0 && page.cursor.id <= state.cursorId) {
                return@withWriteTransaction
            }
        }
        dao.putCursor(state.copy(cursorTime = page.cursor?.time ?: state.cursorTime, cursorId = page.cursor?.id ?: state.cursorId, complete = page.next == null))
        if (source == "history" && page.next == null) markHistoryAvailable(accountId, profileId)
    }

    private suspend fun markHistoryAvailable(accountId: String, profileId: String) {
        dao.putCursor(PortableAccountCursorEntity(accountId, profileId, "history-snapshot", complete = true))
    }

    /** Public import seam; ownership comes from authenticated transport, never the record document. */
    suspend fun mergeRecords(accountId: String, records: List<PortableDataRecord>): Unit = database.withWriteTransaction {
        PortableAccountDataCodec.uuid(accountId); require(records.size <= 32)
        records.forEach { upsert(accountId, PortableAccountDataCodec.decode(it.wire())) }
    }

    suspend fun captureLegacyArtistPreferences(accountId: String): Boolean = database.withWriteTransaction {
        val state = cursor(accountId, STANDALONE_PROFILE, ARTIST_BACKFILL)
        if (state.complete) return@withWriteTransaction true
        val page = database.collectionPreferences().legacyArtistPage(accountId, state.uploadedRevision, PortableAccountDataCodec.PAGE_SIZE)
        page.forEach { event ->
            // Older rows have sequence numbers local to the phone and no timestamps.
            // Keep each phone's latest state. An existing unlike takes precedence over a legacy like.
            if (event.target.isNotBlank()) {
                val record = runCatching { artistPreferenceRecord(accountId, event, if (event.liked) 0 else 1) }.getOrNull()
                if (record != null) upsert(accountId, record)
            }
        }
        val complete = page.size < PortableAccountDataCodec.PAGE_SIZE
        dao.putCursor(state.copy(uploadedRevision = page.lastOrNull()?.sequence ?: state.uploadedRevision, complete = complete))
        complete
    }

    suspend fun legacyArtistPreferencesCaptured(accountId: String): Boolean =
        cursor(accountId, STANDALONE_PROFILE, ARTIST_BACKFILL).complete

    /** Upgrade existing MusicBrainz preferences where this phone already cached the resolved profile identity. */
    suspend fun captureArtistAliases(accountId: String, profileId: String): Boolean = database.withWriteTransaction {
        val page = dao.artistAliasCandidates(accountId, profileId, PortableAccountDataCodec.PAGE_SIZE)
        for ((recordId, candidates) in page.groupBy { it.recordId }) {
            val record = dao.record(accountId, recordId)?.let(::decode) ?: continue
            val aliases = candidates.mapNotNull { PortableAccountDataCodec.artistAlias(profileId, it.artistId) }
            upsert(accountId, PortableAccountDataCodec.withArtistAliases(record,
                PortableAccountDataCodec.artistAliases(record.document) + aliases))
        }
        page.size < PortableAccountDataCodec.PAGE_SIZE
    }

    suspend fun setArtistPreference(accountId: String, event: CollectionPreferenceEvent, nowMs: Long,
        aliases: List<String> = emptyList()): Unit = database.withWriteTransaction {
        val record = artistPreferenceRecord(accountId, event, nowMs)
        val previousMs = dao.record(accountId, record.recordId)?.let(::decode)
            ?.document?.getValue("updated_at_ms")?.jsonPrimitive?.long ?: 1L
        val updated = if (nowMs > previousMs) record else artistPreferenceRecord(accountId, event, previousMs + 1)
        upsert(accountId, PortableAccountDataCodec.withArtistAliases(updated, aliases))
    }

    private fun artistPreferenceRecord(accountId: String, event: CollectionPreferenceEvent, timestamp: Long): PortableDataRecord {
        require(event.owner == accountId && event.kind == "artist")
        val id = stableId(accountId, "artist-preference:v1:" + event.target)
        return PortableAccountDataCodec.checked(id, PortableAccountDataCodec.ARTIST_PREFERENCE, buildJsonObject {
            put("version", 1)
            put("updated_at_ms", timestamp)
            put("artist_key", event.target)
            putNullable("name", PortableAccountDataCodec.safeDescription(event.label, 2000))
            put("liked", event.liked)
        })
    }

    internal suspend fun upsert(accountId: String, record: PortableDataRecord) {
        val incoming = PortableAccountDataCodec.decode(record.wire())
        if (incoming.kind == PortableAccountDataCodec.ARTIST_EXCLUSION) {
            val artist = incoming.document.getValue("artist_id").jsonPrimitive.content
            require(incoming.recordId == exclusionId(accountId, artist)) { "ACCOUNT_RECORD_IDENTITY_CONFLICT" }
        }
        val matches = if (incoming.kind == "LISTENING") dao.listeningMatches(accountId, incoming.document["event_ids"]!!.jsonArray.map { it.jsonPrimitive.content }) else emptyList()
        val exact = dao.record(accountId, incoming.recordId)
        val copies = (matches + listOfNotNull(exact)).distinctBy { it.recordId }.sortedBy { it.recordId }
        var merged = incoming
        copies.forEach { merged = PortableAccountDataCodec.merge(decode(it), merged) }
        val hash = PortableAccountDataCodec.hash(merged.document)
        val previous = dao.record(accountId, merged.recordId)
        if (previous?.contentHash == hash && previous.kind == merged.kind && copies.size <= 1) return
        val revision = Math.addExact(dao.latestRevision(accountId), 1)
        val waveStart = if ("wave_activity" in merged.document) merged.document.getValue("started_at_ms").jsonPrimitive.long else null
        dao.putRecord(PortableAccountRecordEntity(accountId, merged.recordId, merged.kind,
            PortableAccountDataCodec.canonical(merged.document), hash, revision, waveStart))
        if (merged.kind == "LISTENING") {
            dao.removeMergedCopies(accountId, copies.map { it.recordId }.filter { it != merged.recordId })
            dao.putAliases(merged.document["event_ids"]!!.jsonArray.map { PortableListeningAliasEntity(accountId, it.jsonPrimitive.content, merged.recordId) })
        }
    }

    companion object {
        const val STANDALONE_PROFILE: String = "legacy-unscoped"
        internal const val PASS: String = "pass"
        internal const val UPLOAD: String = "upload"
        private const val WAVE_RETRY: String = "wave-activity-retry"
        private const val LIKE_DATE_RETRY = "like-date-retry"
        private const val LIKE_DATE_END = "like-date-end"
        private const val ARTIST_UPLOAD: String = "artist-upload"
        private const val EXCLUSION_UPLOAD = "exclusion-upload"
        private const val ARTIST_BACKFILL: String = "artist-preference-backfill"
        val localKinds: List<String> = listOf("LISTENING", "PREFERENCE", "PLAYLIST", "PLAYLIST_ENTRY", "TASTE")
        fun decode(row: PortableAccountRecordEntity): PortableDataRecord = PortableAccountDataCodec.checked(row.recordId, row.kind, Json.parseToJsonElement(row.documentJson).jsonObject)

        /** RFC4122 UUIDv5, using the same account namespace as server legacy exports. */
        fun stableId(accountId: String, name: String) = portableUuidV5(accountId, "autplay:portable-" + name)

        internal fun exclusionId(accountId: String, artist: String) = portableUuidV5(accountId, "artist-exclusion:" + artist)
    }
}
