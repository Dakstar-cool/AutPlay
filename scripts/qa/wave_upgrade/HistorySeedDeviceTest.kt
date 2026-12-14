package app.autplay

import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import androidx.room3.useWriterConnection
import androidx.room3.withWriteTransaction
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.importing.ContentUriInspector
import app.autplay.application.library.LibraryVerticalSliceRepository
import app.autplay.application.playback.NewPlaybackQueueEntry
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.application.portableaccount.PortableAccountDataRepository
import app.autplay.application.portableaccount.PortableAccountDataSyncOutcome
import app.autplay.application.recommendation.HomeWheelRanking
import app.autplay.application.recommendation.PersonalWaveSession
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.PortableAccountCursorEntity
import app.autplay.data.local.entity.JournalLineageEntity
import app.autplay.data.local.entity.ListeningEventEntity
import app.autplay.data.local.entity.SyncCursorEntity
import app.autplay.data.local.entity.TrackMetadataEntity
import app.autplay.data.settings.CURRENT_ONBOARDING_REVISION
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.DeviceId
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import app.autplay.ui.AppLanguage
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Run once on a clean 1.1.6 QA install. The next step updates this package in place. */
class HistorySeedDeviceTest {
    @Test
    fun seed(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("historyUpgrade") == "seed")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "app.autplay.qa.musicshare")
        check(instrumentation.context.packageName == context.packageName + ".test")
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val versionCode = PackageInfoCompat.getLongVersionCode(info)
        check(versionCode == 55L && info.versionName == "1.1.6")
        val marker = File(context.filesDir, "history-seed.json")
        check(!marker.exists())
        val input = readInput(File(context.cacheDir, "history-input.json"))
        val settings = applicationNonSecretSettingsStore(context)
        val initial = settings.settings.first()
        check(initial.activeServerProfileId == null && initial.activeUserId == null)
        val db = AutPlayRuntime.database(context)
        val schema = db.useWriterConnection { connection ->
            connection.usePrepared("SELECT count(*) FROM user_track_ref") {
                check(it.step() && it.getLong(0) == 0L)
            }
            connection.usePrepared("PRAGMA user_version") {
                check(it.step())
                it.getLong(0)
            }
        }
        check(schema == 24L)
        check(db.queueDao().activeSnapshotOnce() == null)
        check(db.journalDao().eventCount() == 0 && db.syncDao().cursor(PROFILE) == null)

        val wave = File(context.cacheDir, "autoplay-update/history-seed/tone.wav")
        writePrivateTone(wave)
        val source = FileProvider.getUriForFile(context, context.packageName + ".updates", wave)
        val inspector = ContentUriInspector(context.contentResolver)
        val epoch = LocalId.random().value
        val lineage = LocalId.random().value
        val binding = ClientEventBinding(UserId(USER), input.device, ServerProfileId(PROFILE), LocalId(epoch))
        val createdAt = input.anchor - DAY_MS
        db.withWriteTransaction {
            db.journalDao().insertLineage(JournalLineageEntity(lineage, USER, input.device.value, epoch, 1, createdAt))
            db.syncDao().upsertCursor(SyncCursorEntity(
                PROFILE, lineage, input.device.value, epoch, null, 0, 0, null, "NOT_STARTED", null, createdAt,
            ))
        }
        val portable = PortableAccountDataRepository(db)
        // The v24 trigger only preserves an evicted event for a scope already owned at insertion.
        portable.persistOwnership(USER, PROFILE, 0)
        val ordinals = (input.ordinals + setOf(1, 2, 3, 102, 103)).sorted()
        val repository = LibraryVerticalSliceRepository(db)
        val library = db.libraryDao()
        val audio = db.localAudioDao()
        for ((index, i) in ordinals.withIndex()) {
            val ref = id(1, i)
            val uri = source.buildUpon().appendQueryParameter("clip", i.toString()).build()
            val result = repository.importUri(
                binding, LocalId(ref), LocalId(id(5, i)), LocalId(id(6, i)), LocalId(id(8, i)),
                "Probe $i", "Other $i", inspector.inspect(uri.toString()), true, createdAt + index,
            )
            check(result.journaled && result.deviceSequence == index + 1L)
            db.withWriteTransaction {
                val track = checkNotNull(library.trackRef(ref))
                library.upsertTrackRef(track.copy(
                    serverRecordingId = id(3, i), resolutionStatus = "RESOLVED", rawDurationMs = DURATION,
                ))
                val state = audio.statesForPlayback(ref, 1).single()
                check(state.status == "AVAILABLE" && state.byteSize == wave.length())
                audio.upsertState(state.copy(
                    durationMs = DURATION, codec = "pcm_s16le", container = "wav",
                    bitrateBps = 128_000L, sampleRateHz = 8_000L, channels = 1,
                ))
                // Queue, continuation and negative control are synthetic, independent of old listens.
                val mood = when (i) {
                    1, 2, 3, 102 -> "running"
                    103 -> "calm"
                    else -> null
                }
                if (mood != null) {
                    val payload = """{"revision":1,"state":"LOCAL","fields":{"moods":["$mood"]}}"""
                    check(HomeWheelRanking.mixTags(payload) == setOf(mood))
                    db.trackMetadataDao().upsert(TrackMetadataEntity(PROFILE, ref, 1, payload, null, createdAt))
                }
            }
        }
        check(library.waveRecordings(PROFILE, ordinals.map { id(1, it) }).size == ordinals.size)
        val retained = storeHistory(db, input.events)
        val portableEvents = captureAndVerify(portable, input.events)
        setCursors(db, input.anchor)
        val session = saveQueue(db, binding, input.anchor)
        val journalEvents = db.journalDao().eventCountForLineage(lineage)
        val cursor = checkNotNull(db.syncDao().cursor(PROFILE))
        check(cursor.journalEpoch == epoch && cursor.journalLineageId == lineage)
        check(journalEvents == ordinals.size)
        settings.update(NonSecretSettings(
            activeServerProfileId = binding.serverProfileId, activeUserId = binding.userId,
            deviceId = binding.deviceId, serverBaseUrl = "http://127.0.0.1:18761",
            appLanguage = AppLanguage.English.storedValue, onboardingRevision = CURRENT_ONBOARDING_REVISION,
            pendingPublicId = "qa_history",
        ))
        check(settings.settings.first().activeServerProfileId == binding.serverProfileId)
        marker.writeText(JSONObject()
            .put("versionCode", versionCode).put("schema", schema)
            .put("journalEpoch", epoch).put("lineage", lineage).put("journalEvents", journalEvents)
            .put("deviceId", input.device.value).put("anchorMs", input.anchor)
            .put("events", input.events.size).put("retained", retained)
            .put("tracks", ordinals.size).put("portableEvents", portableEvents)
            .put("queueId", session.id.value).put("genre", session.genre).put("positionMs", POSITION)
            .put("date", session.date.toString()).put("hour", session.hour).toString())
    }

    private data class Input(
        val anchor: Long, val device: DeviceId, val ordinals: Set<Int>, val events: List<ListeningEventEntity>,
    )

    // This file contains only de-identified, non-excluded rows. Never echo input data on failure.
    private fun readInput(file: File): Input {
        check(file.isFile && file.length() in 1..65_536L)
        return try {
            val input = JSONObject(file.readText())
            check(input.keys().asSequence().all { it in setOf("rows", "anchorMs", "deviceId") })
            val anchor = if (input.has("anchorMs")) input.getLong("anchorMs") else System.currentTimeMillis()
            check(anchor in (40 * DAY_MS)..8_640_000_000_000_000L)
            val device = DeviceId(if (input.has("deviceId")) input.getString("deviceId") else DEVICE)
            val rows = input.getJSONArray("rows")
            check(rows.length() in 1..101)
            val ordinals = mutableSetOf<Int>()
            var previous = 0L
            val events = List(rows.length()) { index ->
                val row = rows.getJSONArray(index)
                check(row.length() == 7)
                val ordinal = row.integer(0).also { check(it in 1..101L) }.toInt()
                ordinals.add(ordinal)
                val age = row.integer(1).also { check(it in 0..anchor) }
                val start = anchor - age
                check(start >= previous)
                previous = start
                val played = row.integer(2).also { check(it in 0..604_800_000L) }
                val duration = if (row.isNull(3)) null else row.integer(3).also { check(it in 1..604_800_000L) }
                val ratio = if (row.isNull(4)) null else (row.get(4) as Number).toDouble().also {
                    check(it.isFinite() && it in 0.0..1.0)
                }
                val origin = (row.get(5) as String).also { check(it.matches(Regex("[A-Z][A-Z0-9_]{0,99}"))) }
                val context = (row.get(6) as String).also { check(it.matches(Regex("[A-Z][A-Z0-9_]{0,49}"))) }
                ListeningEventEntity(
                    listeningEventId = id(2, index + 1), localUserTrackRefId = id(1, ordinal),
                    serverRecordingId = id(3, ordinal), startedAtMs = start, playedMs = played,
                    trackDurationMs = duration, completionRatio = ratio, eventOrigin = origin, context = context,
                    recommendationRequestId = null, explicitFeedback = "NONE", excludedFromTaste = false,
                    syncState = "CLEAN", createdAtMs = start, serverProfileId = PROFILE,
                )
            }
            Input(anchor, device, ordinals, events)
        } catch (_: Exception) {
            error("Invalid de-identified history fixture")
        }
    }

    private fun JSONArray.integer(index: Int): Long = when (val value = get(index)) {
        is Long -> value
        is Int -> value.toLong()
        else -> error("Expected integer")
    }

    // Store imported history as already observed. The command writer would recompute the ratio
    // and would need attribution that is absent from de-identified RECOMMENDED rows.
    private suspend fun storeHistory(db: AutPlayDatabase, events: List<ListeningEventEntity>): Int {
        val history = db.historyDao()
        db.withWriteTransaction {
            for (event in events) {
                history.insert(event)
                check(history.event(PROFILE, event.listeningEventId) == event)
            }
        }
        val recent = history.recentForProfile(PROFILE, 102).first()
        check(recent.size == minOf(100, events.size))
        check(recent.toSet() == events.takeLast(100).toSet())
        return recent.size
    }

    private suspend fun captureAndVerify(
        portable: PortableAccountDataRepository, events: List<ListeningEventEntity>,
    ): Int {
        check(portable.captureLocal(USER, maxPages = 32, deadlineMs = 60_000L) == PortableAccountDataSyncOutcome.COMPLETE)
        var count = 0
        var after = ""
        while (true) {
            val page = portable.listeningPage(USER, after)
            if (page.isEmpty()) break
            for (record in page) {
                val expected = events[count++]
                check(record.recordId == expected.listeningEventId)
                val document = record.document
                check(document["version"] == JsonPrimitive(1))
                check(document["track_key"] == JsonPrimitive(expected.serverRecordingId))
                check(document["started_at_ms"] == JsonPrimitive(expected.startedAtMs))
                check(document["played_ms"] == JsonPrimitive(expected.playedMs))
                check(document["duration_ms"] == JsonPrimitive(expected.trackDurationMs))
                check(document["event_origin"] == JsonPrimitive(expected.eventOrigin))
                check(document["context"] == JsonPrimitive(expected.context))
                check("wave_activity" !in document)
            }
            after = page.last().recordId
        }
        check(count == events.size)
        return count
    }

    private suspend fun setCursors(db: AutPlayDatabase, anchor: Long) {
        val portable = db.portableAccountDao()
        // 27 -> 28 must rewind the recent cursor only.
        for ((source, days) in listOf("remote:history" to 1, "remote:records" to 40)) {
            val cursor = PortableAccountCursorEntity(
                USER, PROFILE, source, Instant.ofEpochMilli(anchor - days * DAY_MS).toString(),
                id(7, if (days == 1) 1 else 2), complete = true,
            )
            portable.putCursor(cursor)
            check(portable.cursor(USER, PROFILE, source) == cursor)
        }
    }

    private suspend fun saveQueue(
        db: AutPlayDatabase, binding: ClientEventBinding, anchor: Long,
    ): PersonalWaveSession {
        val local = Instant.ofEpochMilli(anchor).atZone(ZoneId.systemDefault()).toLocalDateTime()
        val session = PersonalWaveSession.start("GENERAL", local, genre = "running")
        val entries = (1..3).map {
            NewPlaybackQueueEntry(LocalId(id(4, it)), LocalId(id(1, it)), "WAVE", "LOCAL_THEN_VAULT")
        }
        val player = PlaybackPersistenceRepository(db)
        player.activateQueue(
            session.id, entries, "USER", session.queueContext(binding), PROFILE, session.mode, anchor,
            startPositionMs = POSITION,
        )
        val restored = checkNotNull(player.restoreActive())
        check(restored.snapshot.queueSnapshotId == session.id.value && restored.snapshot.currentPositionMs == POSITION)
        check(restored.snapshot.currentEntryId == entries.first().queueEntryId.value)
        check(restored.entries.map { it.queueEntryId } == entries.map { it.queueEntryId.value })
        check(restored.entries.map { it.localUserTrackRefId } == entries.map { it.trackRefId.value })
        check(PersonalWaveSession.restore(restored.snapshot.sourceContextId, binding) == session)
        check(player.prepareWaveContinuation(restored, binding)?.session == session)
        return session
    }

    private fun id(digit: Int, i: Int): String =
        UUID.fromString("$digit".repeat(8) + "-0000-4000-8000-" + i.toString().padStart(12, '0')).toString()

    // One quiet WAV with a separate content URI per recording. No MediaStore or shared storage.
    private fun writePrivateTone(file: File) {
        check(!file.exists())
        checkNotNull(file.parentFile).mkdirs()
        val size = 16_000 * (DURATION / 1_000L).toInt()
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(8_000).putInt(16_000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(size)
        val second = ByteBuffer.allocate(16_000).order(ByteOrder.LITTLE_ENDIAN)
        repeat(3_200) { n ->
            val envelope = sin(PI * n / 3_200)
            second.putShort((640 * envelope * envelope * sin(2 * PI * 330 * n / 8_000)).toInt().toShort())
        }
        file.outputStream().buffered().use { out ->
            out.write(header.array())
            repeat(size / second.capacity()) { out.write(second.array()) }
        }
        check(file.length() == 44L + size)
    }

    private companion object {
        const val PROFILE = "11111111-1111-4111-8111-111111111111"
        const val USER = "22222222-2222-4222-8222-222222222222"
        const val DEVICE = "33333333-3333-4333-8333-333333333333"
        const val POSITION = 5_432L
        const val DAY_MS = 86_400_000L
        const val DURATION = 180_000L
    }
}
