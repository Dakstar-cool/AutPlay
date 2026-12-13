package app.autplay

import androidx.core.content.pm.PackageInfoCompat
import androidx.room3.useWriterConnection
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.application.portableaccount.PortableAccountDataCodec
import app.autplay.application.portableaccount.PortableAccountDataRepository
import app.autplay.application.portableaccount.PortableDataRecord
import app.autplay.application.recommendation.ActivityListening
import app.autplay.application.recommendation.PersonalWaveSession
import app.autplay.application.recommendation.rankActivityTracks
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.entity.ListeningEventEntity
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.DeviceId
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Offline QA upgrade. Only the aggregate checks leave the private app directory. */
@RunWith(AndroidJUnit4::class)
class HistoryUpgradeDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val db by lazy { AutPlayRuntime.database(context) }
    private val profile = ServerProfileId("11111111-1111-4111-8111-111111111111")
    private val user = UserId("22222222-2222-4222-8222-222222222222")
    private val seed by lazy { JSONObject(File(context.filesDir, "history-seed.json").readText()) }
    private val anchor get() = seed.getLong("anchorMs")
    private val report = JSONObject()

    private fun save(phase: String) {
        File(context.cacheDir, "history-verify.json").writeText(report.put("phase", phase).toString())
    }

    private fun id(digit: Int, i: Int) = UUID.fromString(
        digit.toString().repeat(8) + "-0000-4000-8000-" + i.toString().padStart(12, '0')).toString()

    private fun expected(): List<ListeningEventEntity> {
        val rows = JSONObject(File(context.cacheDir, "history-input.json").readText()).getJSONArray("rows")
        check(rows.length() in 1..101 && rows.length() == seed.getInt("events"))
        val events = List(rows.length()) { index ->
            val row = rows.getJSONArray(index)
            val track = row.getInt(0)
            check(row.length() == 7 && track in 1..101 && row.getLong(1) in 0..anchor)
            val start = anchor - row.getLong(1)
            ListeningEventEntity(id(2, index + 1), id(1, track), id(3, track), start, row.getLong(2),
                if (row.isNull(3)) null else row.getLong(3), if (row.isNull(4)) null else row.getDouble(4),
                row.getString(5), row.getString(6), null, "NONE", false, "CLEAN", start,
                serverProfileId = profile.value)
        }
        check(events.zipWithNext().all { (a, b) -> a.startedAtMs <= b.startedAtMs })
        return events
    }

    private suspend fun migration(events: List<ListeningEventEntity>): ClientEventBinding {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        check(PackageInfoCompat.getLongVersionCode(info) == 56L && info.versionName == "1.1.7")
        check(seed.getInt("versionCode") == 55 && seed.getInt("schema") == 24)
        val device = DeviceId(seed.getString("deviceId"))
        val settings = applicationNonSecretSettingsStore(context).settings.first()
        check(settings.activeServerProfileId == profile && settings.activeUserId == user &&
            settings.deviceId == device && settings.serverBaseUrl == "http://127.0.0.1:18761")
        val version = db.useWriterConnection { connection ->
            connection.usePrepared("PRAGMA user_version") { check(it.step()); it.getLong(0) }
        }
        check(version == 28L)
        val cursor = requireNotNull(db.syncDao().cursor(profile.value))
        check(cursor.deviceId == device.value && cursor.journalEpoch == seed.getString("journalEpoch") &&
            cursor.journalLineageId == seed.getString("lineage"))
        val ids = events.map { it.localUserTrackRefId }.toSet() + listOf(1, 2, 3, 102, 103).map { id(1, it) }
        val count = db.journalDao().eventCountForLineage(cursor.journalLineageId)
        check(count == seed.getInt("journalEvents") && count == ids.size && count == seed.getInt("tracks"))
        val refs = db.libraryDao().trackRefs(ids.toList(), ids.size)
        check(refs.size == ids.size && refs.all {
            it.serverProfileId == profile.value && it.serverRecordingId == id(3, it.localUserTrackRefId.takeLast(12).toInt())
        })
        report.put("from", 24).put("schema", version).put("journal", count).put("lineagePreserved", true)
        return ClientEventBinding(user, device, profile, LocalId(cursor.journalEpoch))
    }

    private suspend fun cursors() {
        val account = db.portableAccountDao()
        check(account.scope(profile.value)?.accountId == user.value)
        val recent = requireNotNull(account.cursor(user.value, profile.value, "remote:history"))
        val older = requireNotNull(account.cursor(user.value, profile.value, "remote:records"))
        val age = System.currentTimeMillis() - Instant.parse(recent.cursorTime).toEpochMilli()
        check(age in 31 * DAY..32 * DAY && !recent.complete && recent.cursorId == PortableAccountDataCodec.ZERO_ID)
        check(older.complete && older.cursorId == id(7, 2) &&
            Instant.parse(older.cursorTime).toEpochMilli() == anchor - 40 * DAY)
        report.put("recentCursorRewound", true).put("olderCursorPreserved", true)
    }

    private suspend fun retained(events: List<ListeningEventEntity>) {
        val expected = events.takeLast(100)
        val rows = db.historyDao().recentForProfile(profile.value, 102).first()
        check(rows.size == seed.getInt("retained") && rows.size == expected.size)
        // Equality includes nullable duration and ratio as well as all four new, initially null wave fields.
        check(rows.sortedBy { it.listeningEventId } == expected) { "Retained event fields changed" }
        val evicted = events.dropLast(expected.size).filter { it.playedMs > 0L }
        val compacted = db.useWriterConnection { connection ->
            connection.usePrepared("""
                SELECT coalesce(sum(play_session_count),0), coalesce(sum(listened_ms),0)
                FROM listening_track_totals WHERE server_profile_id=?
            """.trimIndent()) {
                it.bindText(1, profile.value)
                check(it.step())
                it.getLong(0) to it.getLong(1)
            }
        }
        check(compacted.first == evicted.size.toLong() && compacted.second == evicted.sumOf { it.playedMs })
        check(rows.sumOf { it.playedMs } + compacted.second == events.sumOf { it.playedMs })
        val visible = db.historyDao().accountPresentationPage(user.value, profile.value, null, null, 102)
        check(visible.map { it.listeningEventId } == expected.asReversed().map { it.listeningEventId })
        check(visible.zip(expected.asReversed()).all { (row, event) ->
            row.localUserTrackRefId == event.localUserTrackRefId && row.startedAtMs == event.startedAtMs &&
                row.playedMs == event.playedMs && row.trackDurationMs == event.trackDurationMs && !row.excludedFromTaste
        })
        report.put("retained", rows.size).put("visible", visible.size).put("compactedPlays", compacted.first)
            .put("retainedFieldsMatch", true).put("durationSumPreserved", true)
    }

    private suspend fun portable(events: List<ListeningEventEntity>) {
        val repository = PortableAccountDataRepository(db)
        val records = buildList<PortableDataRecord> {
            var after = ""
            do {
                val page = repository.listeningPage(user.value, after)
                addAll(page)
                check(size <= events.size)
                after = page.lastOrNull()?.recordId ?: break
            } while (page.size == 32)
        }
        check(records.size == events.size && records.size == seed.getInt("portableEvents"))
        for ((record, expected) in records.zip(events)) {
            val doc = JSONObject(record.document.toString())
            val aliases = doc.getJSONArray("event_ids")
            check(record.recordId == expected.listeningEventId && aliases.length() == 1 &&
                aliases.getString(0) == expected.listeningEventId && doc.getString("track_key") == expected.serverRecordingId)
            val duration = if (doc.isNull("duration_ms")) null else doc.getLong("duration_ms")
            check(doc.getLong("started_at_ms") == expected.startedAtMs && doc.getLong("played_ms") == expected.playedMs &&
                duration == expected.trackDurationMs && doc.getString("event_origin") == expected.eventOrigin &&
                doc.getString("context") == expected.context && !doc.getBoolean("excluded_from_taste") &&
                !doc.has("wave_activity"))
        }
        val matches = db.portableAccountDao().listeningMatches(user.value, events.map { it.listeningEventId })
        check(matches.size == events.size && matches.all { it.waveStartedAtMs == null })
        report.put("portable", records.size).put("portableFieldsMatch", true).put("aliasesPreserved", true)
    }

    private suspend fun noPenalties(events: List<ListeningEventEntity>) {
        val now = System.currentTimeMillis()
        val activity = db.historyDao().activityListens(profile.value, 0L, now, null)
        check(activity.isEmpty() && ActivityListening.preferences(activity, now).isEmpty())
        val refs = events.map { it.localUserTrackRefId }.distinct()
        for (genre in listOf("running", "sleep", "calm")) {
            check(ActivityListening.penalties(activity, genre, now).isEmpty())
            check(db.rankActivityTracks(profile.value, genre, refs, now) == refs)
        }
        report.put("inferredActivityEvents", activity.size).put("noFalsePenalties", true)
    }

    private suspend fun savedWave(binding: ClientEventBinding) {
        val repository = PlaybackPersistenceRepository(db)
        val queue = requireNotNull(repository.restoreActive())
        val snapshot = queue.snapshot
        check(snapshot.queueSnapshotId == seed.getString("queueId") && snapshot.queueType == "USER" &&
            snapshot.serverProfileId == profile.value && snapshot.listeningContext == "GENERAL" &&
            snapshot.activeWaveMetadataRevision == null && snapshot.currentEntryId == id(4, 1))
        check(queue.media.currentIndex == 0 && queue.media.currentPositionMs == 5432L &&
            snapshot.currentPositionMs == seed.getLong("positionMs"))
        check(queue.entries.map { it.queueEntryId } == (1..3).map { id(4, it) })
        check(queue.entries.all { it.sourceOrigin == "WAVE" && it.sourceAudioPolicy == "LOCAL_THEN_VAULT" })
        check(queue.media.items.map { it.mediaId } == (1..3).map { id(4, it) })
        check(queue.media.items.map { it.trackRefId.value } == (1..3).map { id(1, it) })
        val wave = requireNotNull(PersonalWaveSession.restore(snapshot.sourceContextId, binding))
        check(wave.id.value == snapshot.queueSnapshotId && wave.genre == "running" &&
            wave.genre == seed.getString("genre") && wave.mode == "GENERAL" && wave.album == null &&
            wave.date.toString() == seed.getString("date") && wave.hour == seed.getInt("hour"))
        val request = requireNotNull(repository.prepareWaveContinuation(queue, binding))
        check(request.session == wave && request.excludedRecordingIds == (1..3).map { id(3, it) })
        val possible = db.libraryDao().playbackCandidates(profile.value, vaultAvailable = false, limit = 200,
            randomOrder = false, excludeSnapshot = snapshot.queueSnapshotId, balanceArtists = true, requireWaveAudio = true)
        check(id(1, 102) in possible && id(1, 103) in possible)
        report.put("queueRestored", true).put("positionMs", queue.media.currentPositionMs)
            .put("genre", wave.genre).put("excludedRecordings", request.excludedRecordingIds.size)
        save("continuation")
        val additions = repository.extendWave(snapshot.queueSnapshotId, queue.entries.last().queueEntryId,
            queue.entries.size, binding, online = false)
        check(additions.single().localUserTrackRefId == id(1, 102) && additions.single().sourceOrigin == "WAVE")
        val extended = requireNotNull(repository.restoreActive())
        check(extended.entries == queue.entries + additions && extended.snapshot == snapshot)
        check(extended.media.currentPositionMs == queue.media.currentPositionMs && extended.media.currentIndex == 0)
        report.put("continuedOffline", true).put("queueSize", extended.entries.size).put("otherMoodExcluded", true)
    }

    @Test fun verify(): Unit = runBlocking {
        assumeTrue(context.packageName == "app.autplay.qa.musicshare" &&
            InstrumentationRegistry.getArguments().getString("historyUpgrade") == "verify")
        save("input")
        val events = try { expected() } catch (_: Exception) { error("Invalid history fixture") }
        save("migration")
        val binding = migration(events)
        save("cursors")
        cursors()
        save("retained")
        retained(events)
        save("portable")
        portable(events)
        save("penalties")
        noPenalties(events)
        save("restore")
        savedWave(binding)
        save("done")
    }

    private companion object {
        const val DAY = 86_400_000L
    }
}
