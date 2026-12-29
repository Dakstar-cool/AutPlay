package app.autplay.application.library

import androidx.room3.withWriteTransaction
import app.autplay.application.playback.NewPlaybackQueueEntry
import app.autplay.application.playback.OrdinaryQueueReplacementGuard
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.application.playback.QueueEditFailure
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.MomentEntry
import app.autplay.data.local.MomentPlaylist
import app.autplay.data.local.MomentRow
import app.autplay.domain.LocalId
import app.autplay.playback.MomentClip
import app.autplay.playback.MomentMode
import app.autplay.playback.PlaybackCommand
import app.autplay.playback.PlaybackSessionOwner
import java.util.UUID

internal data class MomentSelection(val playlist: MomentPlaylist, val rows: List<MomentRow>)

internal class MomentRepository(private val db: AutPlayDatabase, val profile: String) {
    val dao = db.momentDao()
    val playlists = dao.lists(profile)
    val summaries = dao.summaries(profile)

    // Keep an occurrence stable through moves, without reusing IDs across playback queues.
    private fun queueEntryId(snapshot: String, moment: String) =
        LocalId(UUID.nameUUIDFromBytes("moment:$snapshot:$moment".encodeToByteArray()).toString())

    suspend fun playingEntry(playlist: String, snapshot: String, entry: String, rows: List<MomentRow>): String? {
        val queue = db.queueDao()
        val active = queue.activeSnapshotForEntry(entry) ?: return null
        if (active.queueSnapshotId != snapshot || active.sourceContextId != "moments:$playlist" ||
            (active.serverProfileId ?: "legacy-unscoped") != profile) return null
        val item = queue.entry(entry) ?: return null
        val clip = MomentClip.decode(item.moment) ?: return null
        // A different occurrence may have the exact same track and range.
        return rows.firstOrNull { row ->
            row.ref == item.localUserTrackRefId && row.entry.version == clip.version &&
                row.entry.startMs == clip.startMs && row.entry.endMs == clip.endMs &&
                queueEntryId(snapshot, row.entry.id).value == entry
        }?.entry?.id
    }

    private fun nextTime(previous: Long = 0) = maxOf(System.currentTimeMillis(), previous + 1)

    private suspend fun live(id: String) = checkNotNull(dao.playlist(profile, id)?.takeUnless { it.deleted })

    suspend fun configure(
        old: MomentPlaylist?, name: String, mode: MomentMode, seconds: Int, delete: Boolean = false,
    ): String = db.withWriteTransaction {
        require(name.trim().length in 1..120 && name.none { it.code < 32 } && seconds in 1..3600)
        if (old != null) check(live(old.id).copy(dirty = old.dirty) == old)
        val id = old?.id ?: LocalId.random().value
        val updated = nextTime(old?.updatedAt ?: 0)
        dao.put(MomentPlaylist(profile, id, name.trim(), mode.name, seconds, updated, delete, createdAt = old?.createdAt ?: updated))
        id
    }

    suspend fun createWithMoment(name: String, mode: MomentMode, seconds: Int, ref: String, clip: MomentClip): String =
        createWithEntry(name, mode, seconds, ref, clip).playlistId

    suspend fun createWithEntry(
        name: String, mode: MomentMode, seconds: Int, ref: String, clip: MomentClip, title: String? = null,
    ): MomentEntry =
        db.withWriteTransaction {
            val id = configure(null, name, mode, seconds)
            save(id, ref, clip, title = title)
        }

    suspend fun save(
        playlist: String, ref: String, clip: MomentClip, old: MomentEntry? = null, title: String? = old?.title,
    ): MomentEntry =
        db.withWriteTransaction {
            // Older clients copied the source title here. Range-only edits must preserve even long legacy titles.
            val label = if (old != null && old.title == title) old.title else title?.trim()?.takeIf { it.isNotEmpty() }?.also {
                require(it.length <= 120 && it.none(Char::isISOControl))
            }
            live(playlist)
            val track = checkNotNull(db.libraryDao().trackRef(ref))
            check(track.serverProfileId == profile && track.deletedAtMs == null)
            val key = track.serverRecordingId ?: track.serverUserTrackRefId ?: track.localRecordingId ?: ref
            if (old != null) checkCurrent(old, playlist)
            val position = old?.position ?: ((dao.snapshot(profile, playlist).lastOrNull()?.entry?.position ?: 0) + 1)
            val updated = nextTime(old?.updatedAt ?: 0)
            val saved = MomentEntry(profile, old?.id ?: LocalId.random().value, playlist, key, label,
                clip.version, clip.startMs, clip.endMs, position, updated, createdAt = old?.createdAt ?: updated)
            dao.put(saved)
            saved
        }

    private suspend fun checkCurrent(row: MomentEntry, playlist: String) {
        check(row.playlistId == playlist && !row.deleted && dao.entry(profile, row.id)?.copy(dirty = row.dirty) == row)
    }

    suspend fun remove(row: MomentEntry) = db.withWriteTransaction {
        live(row.playlistId)
        checkCurrent(row, row.playlistId)
        dao.put(row.copy(deleted = true, dirty = true, updatedAt = nextTime(row.updatedAt)))
    }

    suspend fun move(row: MomentEntry, target: MomentEntry, after: Boolean) = db.withWriteTransaction {
        require(row.id != target.id)
        live(row.playlistId)
        checkCurrent(row, row.playlistId)
        checkCurrent(target, row.playlistId)
        val rows = dao.snapshot(profile, row.playlistId).map { it.entry }.toMutableList()
        val from = rows.indexOfFirst { it.id == row.id }
        val to = rows.indexOfFirst { it.id == target.id }
        check(from >= 0 && to >= 0)
        val before = to + if (after) 1 else 0
        if (before == from || before == from + 1) return@withWriteTransaction
        rows.add(if (before > from) before - 1 else before, rows.removeAt(from))
        // A drop is one transaction, including reconciliation of ties from concurrent inserts.
        rows.forEachIndexed { i, entry ->
            val rank = i + 1L
            if (entry.position != rank) dao.put(entry.copy(position = rank, dirty = true, updatedAt = nextTime(entry.updatedAt)))
        }
    }

    suspend fun play(selected: MomentRow, owner: PlaybackSessionOwner) {
        val snapshot = LocalId.random()
        activate(snapshot, selected)
        owner.dispatch(PlaybackCommand.StartQueue(snapshot))
    }

    /** A delayed selection must still describe the same list, occurrences, ranges and resolved tracks. */
    suspend fun activate(
        snapshot: LocalId,
        selected: MomentRow,
        expected: MomentSelection? = null,
        replacement: OrdinaryQueueReplacementGuard? = null,
    ): LocalId = db.withWriteTransaction {
        val playlist = selected.entry.playlistId
        val list = dao.playlist(profile, playlist)?.takeUnless { it.deleted }
            ?: throw QueueEditFailure("QUEUE_SNAPSHOT_STALE")
        val rows = dao.snapshot(profile, playlist).filter { it.ref != null }
        if (expected != null) {
            require(replacement?.editGuard != null)
            if (list.copy(dirty = expected.playlist.dirty) != expected.playlist ||
                rows.size != expected.rows.size || rows.indices.any { i ->
                    val old = expected.rows[i]
                    val fresh = rows[i]
                    fresh.ref != old.ref || fresh.entry.copy(dirty = old.entry.dirty) != old.entry
                }) throw QueueEditFailure("QUEUE_SNAPSHOT_STALE")
        }
        checkCurrent(selected.entry, playlist)
        val entries = rows.map { (row, ref) ->
            NewPlaybackQueueEntry(queueEntryId(snapshot.value, row.id), LocalId(checkNotNull(ref)), "PLAYLIST", "LOCAL_THEN_VAULT",
                moment = MomentClip(row.version, row.startMs, row.endMs).encode())
        }
        val index = rows.indexOfFirst { it.entry.id == selected.entry.id }
        check(index >= 0)
        PlaybackPersistenceRepository(db).activateQueue(snapshot, entries, "PLAYLIST", "moments:$playlist",
            profile.takeUnless { it == "legacy-unscoped" }, "MOMENT", nextTime(), entries[index].queueEntryId,
            ordinaryReplacementGuard = replacement)
        entries[index].queueEntryId
    }
}
