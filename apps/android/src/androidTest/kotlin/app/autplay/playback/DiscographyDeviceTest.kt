package app.autplay.playback

import androidx.core.content.FileProvider
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.room3.withWriteTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.importing.ContentUriInspector
import app.autplay.application.importing.ContentUriStatus
import app.autplay.application.library.LibraryVerticalSliceRepository
import app.autplay.application.playback.OrdinaryQueueReplacementGuard
import app.autplay.application.recommendation.PersonalWaveQueue
import app.autplay.application.recommendation.PersonalWaveSession
import app.autplay.data.local.entity.LibraryEntryEntity
import app.autplay.data.local.entity.ListeningEventEntity
import app.autplay.data.local.entity.QueueEntryEntity
import app.autplay.data.local.entity.UserTrackPreferenceEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.LocalId
import java.io.File
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Fresh offline QA install. Replay identical inputs, including the same local track and history IDs. */
@UnstableApi
@SdkSuppress(minSdkVersion = 29)
@RunWith(AndroidJUnit4::class)
class DiscographyDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val fixture by lazy { PlaybackServiceLifecycleTest.Fixture(TOTAL) }
    private val db get() = fixture.database
    private val library get() = db.libraryDao()
    private val tracks get() = fixture.tracks
    private val clips by lazy {
        val dir = File(context.cacheDir, "autoplay-update").apply { mkdirs() }
        fixture.audioIds.map { File(dir, "$it.wav") }
    }
    private val reportFile get() = File(context.cacheDir, "discography.json")
    private val runs = JSONArray()
    private val report = JSONObject().put("runs", runs)
    private val anchor = System.currentTimeMillis()
    private val listens = List(10) { LocalId.random() }
    private val likes = (10..14).toList()
    private val names = listOf("Amber Peak", "Birch Bay", "Copper Hill", "Delta Lake", "Elm Field",
        "Forest Road", "Granite Gate", "Hazel Sky", "Ivory Coastline", "Juniper Valley")
    private fun artist(i: Int) = if (i < BASE) i % names.size else 0
    private fun hz(i: Int) = if (artist(i) == 0) 180 + i % 40 else 390 + 5 * i
    private var service: Player? = null // Player looper only.
    private val observer = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) { service = player }
    }

    private fun save(phase: String) {
        val tmp = File(context.cacheDir, "discography.tmp")
        tmp.writeText(report.put("phase", phase).toString())
        check(tmp.renameTo(reportFile))
    }

    private data class Inputs(
        val refs: Set<UserTrackRefEntity>,
        val entries: Set<LibraryEntryEntity>,
        val preferences: Set<UserTrackPreferenceEntity>,
        val history: List<ListeningEventEntity>,
    )
    private var reference: Inputs? = null

    private suspend fun seed(size: Int) {
        val repository = LibraryVerticalSliceRepository(db)
        val inspector = ContentUriInspector(context.contentResolver)
        suspend fun batch(indices: IntRange) = db.withWriteTransaction {
            for (i in indices) {
                val uri = FileProvider.getUriForFile(context, context.packageName + ".updates", clips[i])
                val inspection = inspector.inspect(uri.toString())
                check(inspection.status == ContentUriStatus.AVAILABLE)
                val added = if (i < BASE) anchor - 2 * DAY + i else anchor - 60_000L
                // The app owns these files and its provider. No external storage grant is requested.
                repository.importUri(null, LocalId(tracks[i]), fixture.entries[i], LocalId(fixture.audioIds[i]),
                    LocalId.random(), "Signal $i", names[artist(i)], inspection, persistedPermission = true, now = added)
            }
        }
        batch(0 until BASE)
        for (i in likes) repository.setPreference(null, LocalId(tracks[i]), LocalId.random(),
            "LIKED", false, null, anchor - DAY - 60_000L)
        for (i in listens.indices) {
            val start = anchor - DAY + i * DURATION
            repository.recordListening(null, listens[i], LocalId(tracks[i]), DURATION, DURATION, false,
                "ORGANIC", now = start + DURATION, startedAtMs = start)
        }
        if (size > BASE) batch(BASE until size)
    }

    private suspend fun verifyInputs(size: Int) {
        val base = tracks.take(BASE)
        val entries = library.activeEntriesForProfile(PROFILE, TOTAL + 1).first()
        check(entries.size == size && entries.map { it.localUserTrackRefId }.toSet() == tracks.take(size).toSet())
        val inputs = Inputs(library.trackRefs(base, BASE).toSet(),
            entries.filter { it.localUserTrackRefId in base }.toSet(),
            library.preferencesForProfile(PROFILE, TOTAL + 1).first().toSet(),
            db.historyDao().recentForProfile(PROFILE, TOTAL + 1).first().reversed())
        check(inputs.refs.size == BASE && inputs.entries.size == BASE)
        check(inputs.preferences.all { it.preference == "LIKED" && !it.excludedFromTaste })
        check(inputs.preferences.map { tracks.indexOf(it.localUserTrackRefId) }.sorted() == likes)
        check(inputs.history.map { it.localUserTrackRefId } == tracks.take(listens.size))
        check(inputs.history.all { it.eventOrigin == "ORGANIC" && it.playedMs == DURATION })
        if (reference == null) reference = inputs
        check(reference == inputs) { "Base tracks, memberships, likes or history changed" }
    }

    private fun share(indices: List<Int>): JSONObject {
        check(indices.isNotEmpty() && indices.all { it in tracks.indices })
        val count = indices.count { artist(it) == 0 }
        return JSONObject().put("total", indices.size).put("focus", count)
            .put("percent", count * 100.0 / indices.size).put("indices", JSONArray(indices))
    }

    private suspend fun observe(entry: QueueEntryEntity, sample: JSONObject): String {
        val player = requireNotNull(fixture.controller)
        val index = tracks.indexOf(entry.localUserTrackRefId)
        val id = entry.queueEntryId
        suspend fun position() = fixture.main {
            val actual = service
            val runtime = PlaybackRuntimeState.state.value
            if (actual != null && actual.isPlaying && actual.currentMediaItem?.mediaId == id &&
                player.isPlaying && player.currentMediaItem?.mediaId == id && runtime.isPlaying &&
                runtime.queueEntryId == id && runtime.localUserTrackRefId == entry.localUserTrackRefId) {
                actual.currentPosition
            } else -1L
        }
        var start = -1L
        fixture.await("playing track $index") { start = position(); start >= 0 }
        val frame = withTimeout(4_000) {
            HomePlaybackRhythm.liveFrames.first {
                it.level > .005f && (if (artist(index) == 0) it.bass > 3 * it.mid else it.mid > 3 * it.bass)
            }
        }
        var event: String? = null
        fixture.await("advancing PCM and active listen for $index") {
            val active = db.queueDao().activeSnapshotOnce()
            event = active?.takeIf { it.currentEntryId == id && it.queueSnapshotId == entry.queueSnapshotId }
                ?.activeListeningEventId
            event != null && position() >= start + 350
        }
        val end = position()
        check(end >= start + 350)
        sample.put("index", index).put("startMs", start).put("endMs", end).put("hz", hz(index))
            .put("level", frame.level.toDouble()).put("bass", frame.bass.toDouble()).put("mid", frame.mid.toDouble())
        return requireNotNull(event)
    }

    private suspend fun play(size: Int, run: JSONObject): Int {
        seed(size)
        verifyInputs(size)
        run.put("inputsMatch", true).put("library", share((0 until size).toList()))
        // The offline fallback in PersonalWaveQueue uses this deterministic DAO query before repeat filtering.
        val sampled = library.playbackCandidates(PROFILE, vaultAvailable = false, limit = TOTAL,
            randomOrder = false, balanceArtists = true, requireWaveAudio = true)
        check(sampled.size == size && sampled.toSet() == tracks.take(size).toSet())
        run.put("roomCandidates", share(sampled.map(tracks::indexOf)))
        val snapshot = requireNotNull(PersonalWaveQueue(db).start(null,
            OrdinaryQueueReplacementGuard(null, null, null), online = false, stillActive = { true }) { _, _ ->
            error("Offline wave must not fetch")
        })
        fixture.rememberSnapshot(snapshot)
        val active = requireNotNull(db.queueDao().activeSnapshotOnce())
        check(active.queueSnapshotId == snapshot.value && PersonalWaveSession.restore(active.sourceContextId, null)?.isGeneral == true)
        val queue = db.queueDao().entries(snapshot.value, TOTAL + 1)
        check(queue.all { it.sourceOrigin == "WAVE" })
        val selected = queue.map { tracks.indexOf(it.localUserTrackRefId) }
        check(selected.size == size - listens.size && selected.toSet() == (listens.size until size).toSet())
        val samples = JSONArray()
        run.put("selected", share(selected)).put("first20", share(selected.take(LENGTH))).put("samples", samples)
        save("queue")
        fixture.main { service = null; AutPlayPlaybackService.qaPlayerObserver = observer }
        fixture.owner.dispatch(PlaybackCommand.StartQueue(snapshot))
        fixture.connect()
        val events = mutableListOf<String>()
        for ((i, entry) in queue.take(LENGTH).withIndex()) {
            val sample = JSONObject()
            samples.put(sample)
            events += observe(entry, sample)
            save("playing")
            if (i + 1 < LENGTH) fixture.main {
                val controller = requireNotNull(fixture.controller)
                check(controller.currentMediaItem?.mediaId == entry.queueEntryId && controller.hasNextMediaItem())
                controller.seekToNextMediaItem()
            }
        }
        fixture.owner.dispatch(PlaybackCommand.Stop)
        fixture.await("last event finalized") { db.historyDao().event(events.last()) != null }
        val actual = events.mapIndexed { i, id ->
            val event = requireNotNull(db.historyDao().event(id))
            samples.getJSONObject(i).put("playedMs", event.playedMs)
            check(event.eventOrigin == "WAVE" && event.playedMs > 0L)
            tracks.indexOf(event.localUserTrackRefId)
        }
        run.put("started", share(actual))
        check(events.distinct().size == LENGTH && actual == selected.take(LENGTH))
        check(db.historyDao().recentForProfile(PROFILE, TOTAL).first().size == listens.size + LENGTH)
        save("measured")
        return actual.count { artist(it) == 0 }
    }

    @Test fun comparePairedOfflineWaves(): Unit = runBlocking {
        assumeTrue(context.packageName == "app.autplay.qa.musicshare" &&
            InstrumentationRegistry.getArguments().getString("discography") == "true")
        check(applicationNonSecretSettingsStore(context).settings.first().activeServerProfileId == null)
        check(!reportFile.exists() && db.queueDao().activeSnapshotOnce() == null)
        report.put("likes", JSONArray(likes)).put("history", JSONArray(listens.indices.toList()))
            .put("artistByIndex", JSONArray(tracks.indices.map(::artist))).put("clipMs", DURATION)
        val meter = launch(start = CoroutineStart.UNDISPATCHED) { HomePlaybackRhythm.liveFrames.collect {} }
        try {
            save("preparing")
            clips.forEachIndexed { i, file -> writeSoftWaveClip(file, hz(i), (DURATION / 1000).toInt()) }
            repeat(3) { pair ->
                val counts = mutableListOf<Int>()
                for (size in listOf(BASE, TOTAL)) {
                    check(db.queueDao().activeSnapshotOnce() == null)
                    check(library.activeEntriesForProfile(PROFILE, 1).first().isEmpty())
                    check(db.historyDao().recentForProfile(PROFILE, 1).first().isEmpty())
                    check(library.preferencesForProfile(PROFILE, 1).first().isEmpty())
                    val run = JSONObject().put("pair", pair + 1).put("size", size)
                    runs.put(run)
                    save("seeding")
                    try {
                        counts += play(size, run)
                    } finally {
                        fixture.main { AutPlayPlaybackService.qaPlayerObserver = null; service = null }
                        fixture.close()
                    }
                }
                check(counts[0] > 0 && counts[1] <= counts[0] && counts[1] * 2 < LENGTH) {
                    "Unexpected focus artist exposure among $LENGTH started tracks: $counts"
                }
            }
            save("done")
        } catch (failure: Throwable) {
            save("failed")
            throw failure
        } finally {
            meter.cancel()
            clips.forEach { it.delete() }
        }
    }

    private companion object {
        const val BASE = 50
        const val TOTAL = 200
        const val LENGTH = 20
        const val DURATION = 10_000L
        const val DAY = 86_400_000L
        const val PROFILE = "legacy-unscoped"
    }
}
