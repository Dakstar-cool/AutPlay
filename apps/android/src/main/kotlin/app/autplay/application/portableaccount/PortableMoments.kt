package app.autplay.application.portableaccount

import androidx.room3.withReadTransaction
import androidx.room3.withWriteTransaction
import app.autplay.application.portableaccount.PortableAccountDataCodec.MOMENTS_SOURCE
import app.autplay.application.portableaccount.PortableAccountDataCodec.MOMENT_ENTRY
import app.autplay.application.portableaccount.PortableAccountDataCodec.MOMENT_LIST
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.MomentEntry
import app.autplay.data.local.MomentPlaylist
import app.autplay.data.local.PortableAccountScopeEntity
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import kotlin.coroutines.coroutineContext

internal fun MomentPlaylist.portable() = PortableAccountDataCodec.checked(id, MOMENT_LIST, buildJsonObject {
    put("version", 1)
    put("updated_at_ms", updatedAt)
    put("name", name)
    put("mode", mode)
    put("rest_seconds", restSeconds)
    put("deleted", deleted)
})

internal fun MomentEntry.portable() = PortableAccountDataCodec.checked(id, MOMENT_ENTRY, buildJsonObject {
    put("version", 1)
    put("updated_at_ms", updatedAt)
    put("playlist_id", playlistId)
    put("track_key", trackKey)
    putNullable("title", PortableAccountDataCodec.safeDescription(title, 2000))
    put("audio_version", version)
    put("start_ms", startMs)
    put("end_ms", endMs)
    put("position", position)
    put("deleted", deleted)
})

/**
 * Dirty rows feed the durable account log. Its separate per-server cursor, never the dirty bit,
 * acknowledges delivery. A crash or a legacy Sona cannot lose a captured edit.
 */
internal class PortableMoments(private val db: AutPlayDatabase, private val repository: PortableAccountDataRepository) {
    private val moments = db.momentDao()
    private val account = db.portableAccountDao()
    private val upload = "upload:$MOMENTS_SOURCE"

    private suspend fun requireOwner(accountId: String, profile: String) {
        check(account.scope(profile)?.accountId == accountId) { "ACCOUNT_SCOPE_IDENTITY_CONFLICT" }
    }

    /** Other profiles are input only when their original ownership was explicitly captured. */
    suspend fun capture(accountId: String, scope: PortableAccountScopeEntity): Boolean = db.withWriteTransaction {
        check(account.scope(scope.profileId) == scope && scope.accountId == accountId) { "ACCOUNT_SCOPE_IDENTITY_CONFLICT" }
        val lists = moments.pendingLists(scope.profileId, scope.ownerSinceMs)
        if (lists.isNotEmpty()) {
            for (list in lists) {
                repository.upsert(accountId, list.portable())
                moments.put(list.copy(dirty = false))
            }
            return@withWriteTransaction true
        }
        val entries = moments.pendingEntries(scope.profileId, scope.ownerSinceMs)
        for (entry in entries) {
            repository.upsert(accountId, entry.portable())
            moments.put(entry.copy(dirty = false))
        }
        entries.isNotEmpty()
    }

    /** Materialize the winner, including deletes, even if a recording or its playlist arrives later. */
    private suspend fun project(profile: String, record: PortableDataRecord) {
        val d = record.document
        fun field(key: String) = d.getValue(key).jsonPrimitive
        val updated = field("updated_at_ms").long
        val deleted = field("deleted").boolean
        val id = record.recordId
        when (record.kind) {
            MOMENT_LIST -> {
                val old = moments.playlist(profile, id)
                if (old != null && PortableAccountDataCodec.merge(old.portable(), record) != record) return
                val row = MomentPlaylist(profile, id, field("name").content, field("mode").content,
                    field("rest_seconds").int, updated, deleted, dirty = false, createdAt = old?.createdAt ?: updated)
                if (old != row) moments.put(row)
            }
            MOMENT_ENTRY -> {
                val old = moments.entry(profile, id)
                if (old != null && PortableAccountDataCodec.merge(old.portable(), record) != record) return
                val row = MomentEntry(profile, id, field("playlist_id").content, field("track_key").content,
                    field("title").contentOrNull, field("audio_version").content, field("start_ms").long,
                    field("end_ms").long, field("position").long, updated, deleted, dirty = false,
                    createdAt = old?.createdAt ?: updated)
                if (old != row) moments.put(row)
            }
            else -> error("ACCOUNT_DATA_INVALID")
        }
    }

    private suspend fun apply(accountId: String, profile: String, page: PortableDataPage) = db.withWriteTransaction {
        requireOwner(accountId, profile)
        check(page.accountId == accountId) { "ACCOUNT_IDENTITY_CONFLICT" }
        require(page.records.size <= 32 && page.records.all { PortableAccountDataCodec.isMoment(it.kind) })
        for (record in page.records) {
            repository.upsert(accountId, record)
            project(profile, PortableAccountDataRepository.decode(checkNotNull(account.record(accountId, record.recordId))))
        }
        val state = repository.cursor(accountId, profile, "remote:$MOMENTS_SOURCE")
        account.putCursor(state.copy(cursorTime = page.cursor?.time ?: state.cursorTime,
            cursorId = page.cursor?.id ?: state.cursorId, complete = page.next == null))
    }

    private suspend fun pending(accountId: String, profile: String): PortableUploadPage? = db.withReadTransaction {
        requireOwner(accountId, profile)
        val state = repository.cursor(accountId, profile, upload)
        val rows = moments.uploadPage(accountId, state.uploadedRevision)
        if (rows.isEmpty()) return@withReadTransaction null
        PortableUploadPage(rows.map { PortableAccountDataRepository.decode(it) }, rows.last().revision)
    }

    private suspend fun acknowledge(accountId: String, profile: String, page: PortableUploadPage) = db.withWriteTransaction {
        requireOwner(accountId, profile)
        // The user may have edited the exact entry while this POST was in flight.
        for (record in page.records) project(profile, record)
        val state = repository.cursor(accountId, profile, upload)
        account.putCursor(state.copy(uploadedRevision = maxOf(state.uploadedRevision, page.throughRevision)))
    }

    suspend fun transfer(
        accountId: String, profile: String, scopes: List<PortableAccountScopeEntity>,
        transport: PortableAccountDataTransport, exhausted: () -> Boolean, consumePage: () -> Unit,
    ): Boolean {
        if (transport.momentsSupported == false) return true
        while (true) {
            coroutineContext.ensureActive()
            val cursor = repository.cursor(accountId, profile, "remote:$MOMENTS_SOURCE")
            if (cursor.complete && transport.momentsSupported == true) break
            if (exhausted()) return false
            // A continuation may have a new HTTP transport. Recheck support before any POST.
            val page = try {
                transport.download(accountId, MOMENTS_SOURCE, PortableDataCursor(cursor.cursorTime, cursor.cursorId))
            } catch (error: PortableAccountDataException) {
                if (error.code == "account_request_invalid" && !error.transient) return true
                throw error
            }
            if (transport.momentsSupported != true) return true
            apply(accountId, profile, page)
            if (!cursor.complete || page.records.isNotEmpty()) consumePage()
        }
        for (scope in scopes) {
            while (true) {
                if (exhausted()) return false
                if (!capture(accountId, scope)) break
                consumePage()
            }
        }
        while (true) {
            coroutineContext.ensureActive()
            val page = pending(accountId, profile) ?: return true
            if (exhausted()) return false
            transport.upload(accountId, page.records)
            acknowledge(accountId, profile, page)
            consumePage()
        }
    }
}
