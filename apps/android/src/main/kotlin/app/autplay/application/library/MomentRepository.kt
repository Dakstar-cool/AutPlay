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

internal data class MomentSelection(val playlist: MomentPlaylist, val rows: List<MomentRow>)

internal class MomentRepository(private val db: AutPlayDatabase, val profile: String) {
    val dao = db.momentDao()
    val playlists = dao.lists(profile)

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
        db.withWriteTransaction {
            val id = configure(null, name, mode, seconds)
            save(id, ref, clip)
            id
        }

    suspend fun save(playlist: String, ref: String, clip: MomentClip, old: MomentEntry? = null) =
        db.withWriteTransaction {
            live(playlist)
            val track = checkNotNull(db.libraryDao().trackRef(ref))
            check(track.serverProfileId == profile && track.deletedAtMs == null)
            val key = track.serverRecordingId ?: track.serverUserTrackRefId ?: track.localRecordingId ?: ref
            if (old != null) checkCurrent(old, playlist)
            val position = old?.position ?: ((dao.snapshot(profile, playlist).lastOrNull()?.entry?.position ?: 0) + 1)
            val updated = nextTime(old?.updatedAt ?: 0)
            dao.put(MomentEntry(profile, old?.id ?: LocalId.random().value, playlist, key, track.rawTitle,
                clip.version, clip.startMs, clip.endMs, position, updated, createdAt = old?.createdAt ?: updated))
        }

    private suspend fun checkCurrent(row: MomentEntry, playlist: String) {
        check(row.playlistId == playlist && !row.deleted && dao.entry(profile, row.id)?.copy(dirty = row.dirty) == row)
    }

    suspend fun remove(row: MomentEntry) = db.withWriteTransaction {
        live(row.playlistId)
        checkCurrent(row, row.playlistId)
        dao.put(row.copy(deleted = true, dirty = true, updatedAt = nextTime(row.updatedAt)))
    }

    suspend fun move(row: MomentEntry, step: Int) = db.withWriteTransaction {
        require(step == 1 || step == -1)
        checkCurrent(row, row.playlistId)
        val rows = dao.snapshot(profile, row.playlistId).map { it.entry }.toMutableList()
        val index = rows.indexOfFirst { it.id == row.id }
        check(index >= 0 && index + step in rows.indices)
        rows.add(index + step, rows.removeAt(index))
        // Reconcile equal ranks after concurrent inserts as well as a simple adjacent swap.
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
            NewPlaybackQueueEntry(LocalId.random(), LocalId(checkNotNull(ref)), "PLAYLIST", "LOCAL_THEN_VAULT",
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
