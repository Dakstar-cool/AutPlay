package app.autplay.application.recommendation

import androidx.room3.withWriteTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.library.decoded
import app.autplay.application.library.projectMetadata
import app.autplay.application.playback.OrdinaryQueueReplacementGuard
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.LibraryEntryEntity
import app.autplay.data.local.entity.LocalAudioStateEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.domain.LocalId
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic queue and listening intervals only. Neither observation is added to sync. */
@RunWith(AndroidJUnit4::class)
class WaveMoodEvidenceTest {
    private val profile = "legacy-unscoped"
    private fun id(n: Int) = UUID(0, n.toLong()).toString()

    private suspend fun seed(db: AutPlayDatabase, n: Int) {
        db.libraryDao().upsertTrackRef(UserTrackRefEntity(
            id(n), id(100 + n), null, id(200 + n), "RESOLVED", "Song $n", "Artist $n", null,
            180_000, 1.0, "CLEAN", 1, 0, 1, 1, null, profile,
        ))
        db.libraryDao().upsertEntry(LibraryEntryEntity(id(300 + n), null, id(n),
            1, "LOCAL", "LOCAL", "CLEAN", null, 0, null, 1))
        db.localAudioDao().upsertState(LocalAudioStateEntity(
            id(400 + n), id(n), null, null, "content://media/audio/$n", true, null,
            null, null, null, null, null, null, null, null, 180_000, "AVAILABLE", "USER_IMPORT",
            null, null, null, 1, 1,
        ))
    }

    private suspend fun observe(db: AutPlayDatabase, ref: String, activity: String): JsonObject {
        val metadata = requireNotNull(db.trackMetadataDao().get(profile, ref)).decoded()
        val proof = metadata.provenance["moods"] as? JsonObject
        val source = when {
            metadata.moods().none { HomeWheelTags.mood(it) == activity } -> "absent"
            proof?.get("locked") == JsonPrimitive(true) || proof?.get("source") == JsonPrimitive("USER") -> "explicit"
            proof?.get("source_id") == JsonPrimitive("local-file") -> "file"
            proof != null -> "explicit"
            metadata.payload["audio_moods_v1"] == metadata.fields["moods"] -> "inferred"
            else -> "unknown"
        }
        return buildJsonObject {
            put("revision", metadata.revision)
            put("source", source)
            put("version", metadata.payload["audio_mood_version"]?.takeIf { source == "inferred" } ?: JsonNull)
        }
    }

    @Test fun queueSelectionAndStartHaveSeparateEvidence(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "wave-origin-${System.nanoTime()}.db"
        val db = AutPlayDatabase.open(context, name)
        try {
            val playback = PlaybackPersistenceRepository(db)
            val events = mutableListOf<JsonObject>()
            var time = 1_700_000_000_000L // Outside the seven-day cooldown, independent of the test clock.
            suspend fun change(n: Int, revision: Int, version: Int? = 6, manual: Boolean = false,
                               labels: List<String> = listOf("calm", "energy")) {
                val local = revision == 0
                val tags = JsonArray(labels.map(::JsonPrimitive))
                val view = buildJsonObject {
                    put("revision", revision)
                    put("state", if (local) "LOCAL" else "READY")
                    putJsonObject("fields") { if (labels.isNotEmpty()) put("moods", tags) }
                    if (manual || local) {
                        putJsonObject("provenance") {
                            if (labels.isNotEmpty()) putJsonObject("moods") {
                                put("source", if (local) "EMBEDDED" else "USER")
                                if (local) put("source_id", "local-file") else put("locked", true)
                            }
                        }
                    } else if (labels.isNotEmpty()) {
                        put("audio_moods_v1", tags)
                        version?.let { put("audio_mood_version", it) }
                    }
                }
                db.withWriteTransaction { assertTrue(db.projectMetadata(profile, id(n), view)) }
            }
            for (n in 1..4) {
                seed(db, n)
                change(n, 41, version = if (n == 3) null else 6)
            }
            assertTrue(HomeWheelRanking.suggestions(db, profile, null).mixes.isEmpty())
            val sessions = mutableSetOf<String>()
            suspend fun play(
                n: Int, ms: Long, reason: String = "MANUAL_NEXT", activity: String = "calm",
                privatePlay: Boolean = false, before: suspend () -> Unit = {}, after: suspend () -> Unit = {},
            ) {
                val ref = id(n)
                val old = db.queueDao().activeSnapshotOnce()
                val guard = OrdinaryQueueReplacementGuard(old?.queueSnapshotId, old?.queueType, null)
                // Exercise direct queue selection with short clips, independent of catalogue visibility.
                val mix = HomeWheelMix(activity, null, (1..4).map(::id).toSet())
                // No other writers. Read the actual committed queue before any test mutations.
                val wave = requireNotNull(PersonalWaveQueue(db).start(null, guard, false, { true }, mix) { _, _ ->
                    error("Offline library wave must not make a request")
                })
                assertTrue(sessions.add(wave.value))
                val entry = db.queueDao().entries(wave.value, 10).single { it.localUserTrackRefId == ref }
                val selection = observe(db, ref, activity)
                assertNotEquals("absent", selection.getValue("source").jsonPrimitive.content)
                before()
                val start = observe(db, ref, activity)
                val checkpoint = playback.startSession(LocalId(entry.queueEntryId), 0, time, null)
                val current = if (privatePlay) playback.setCurrentListenTasteExcluded(checkpoint, true, time + 1)
                    else checkpoint
                after()
                repeat(2) { playback.finalizeSession(current, ms, 180_000, ms, time + ms, reason) }
                time += 200_000
                val eventId = current.listeningEventId.value
                val event = requireNotNull(db.historyDao().event(eventId))
                assertEquals(ref, event.localUserTrackRefId)
                assertEquals(wave.value, event.waveSessionId)
                assertEquals(activity, event.waveActivityId)
                assertEquals(reason, event.waveEndReason)
                assertEquals(start.getValue("revision").jsonPrimitive.long, event.waveMetadataRevision)
                assertEquals(ms, event.playedMs)
                assertEquals(privatePlay, event.excludedFromTaste)
                val payload = Json.parseToJsonElement(requireNotNull(db.journalDao().outbox(eventId)).payloadJson).jsonObject
                if (privatePlay) {
                    assertFalse(payload.containsKey("wave_activity"))
                    return
                }
                val signal = requireNotNull(WaveActivitySignal.read(payload))
                assertEquals(event.waveMetadataRevision, signal.metadataRevision)
                assertEquals(signal.wire(), payload["wave_activity"])
                events += buildJsonObject {
                    put("event_id", eventId)
                    put("track_id", ref)
                    put("session_id", signal.sessionId)
                    put("activity", signal.id)
                    put("reason", signal.endReason)
                    put("played_ms", event.playedMs)
                    put("duration_ms", requireNotNull(event.trackDurationMs))
                    put("excluded", event.excludedFromTaste)
                    put("selection", selection)
                    put("start", start)
                }
            }

            play(1, 0)
            play(1, 4_000)
            play(1, 20_000)
            play(1, 2_000, "SLEEP_TIMER")
            play(1, 175_000, "AUTO", "energy")
            play(1, 3_000, privatePlay = true)
            play(2, 179_000)
            play(2, 126_000)
            play(2, 170_000, "AUTO", "energy")
            play(3, 5_000) // Older Sona, no model version.
            play(3, 6_000, before = { change(3, 42, labels = listOf("energy")) })
            play(4, 7_000, before = { change(4, 0) }) // Same values and revision, different source.
            play(4, 8_000, before = { change(4, 0, labels = emptyList()) })
            play(4, 9_000, before = { change(4, 42) }) // Same version, different revision.
            play(4, 10_000, after = { change(4, 43, manual = true) })
            play(4, 11_000)
            val visible = db.historyDao().activityListens(profile, 0, time, null)
            assertEquals(15, visible.size)
            assertEquals(visible.map { it.eventId }.toSet(), events.map { it.getValue("event_id").jsonPrimitive.content }.toSet())
            assertTrue(db.historyDao().activityListens("other", 0, time, null).isEmpty())
            assertEquals(0, db.journalDao().eventCount())
            assertEquals("file", events[10].getValue("start").jsonObject.getValue("source").jsonPrimitive.content)
            assertEquals("inferred", events[11].getValue("start").jsonObject.getValue("source").jsonPrimitive.content)
            assertEquals("explicit", events.last().getValue("selection").jsonObject.getValue("source").jsonPrimitive.content)
            if (context.packageName == "app.autplay.qa.musicshare" &&
                InstrumentationRegistry.getArguments().getString("waveMoodEvidence") == "true") {
                File(context.cacheDir, "wave-mood-evidence.json").writeText(
                    buildJsonObject { put("events", JsonArray(events)) }.toString()
                )
            }
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
