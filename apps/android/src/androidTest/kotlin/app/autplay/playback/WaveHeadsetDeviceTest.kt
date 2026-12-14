package app.autplay.playback

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.PlaybackState
import androidx.core.content.FileProvider
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.recommendation.PersonalWaveSession
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

// One softly tapered note per second, peak below -33 dBFS. Never change device volume.
internal fun writeSoftWaveClip(file: File, hz: Int, seconds: Int) {
    require(seconds in 10..160 && hz in 180..750)
    val second = ByteBuffer.allocate(16_000).order(ByteOrder.LITTLE_ENDIAN)
    repeat(3_200) { n ->
        val envelope = sin(PI * n / 3_200)
        second.putShort((640 * envelope * envelope * sin(2 * PI * hz * n / 8_000)).toInt().toShort())
    }
    val size = seconds * second.capacity()
    val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
    header.put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray()).putInt(16)
        .putShort(1).putShort(1).putInt(8_000).putInt(16_000).putShort(2).putShort(16)
        .put("data".toByteArray()).putInt(size)
    file.outputStream().buffered().use { out ->
        out.write(header.array())
        repeat(seconds) { out.write(second.array()) }
    }
}

/** The sole Next must come from the listener. No simulated keys or transport calls. */
@UnstableApi
@SdkSuppress(minSdkVersion = 33)
@RunWith(AndroidJUnit4::class)
class WaveHeadsetDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val marker get() = File(context.cacheDir, "wave-headset.json")

    private fun save(result: JSONObject) {
        val temp = File(context.cacheDir, "wave-headset.tmp")
        temp.writeText(result.toString())
        check(temp.renameTo(marker))
    }

    private fun route(): String? {
        val media = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
        return context.getSystemService(AudioManager::class.java).getAudioDevicesForAttributes(media)
            .firstNotNullOfOrNull {
                when (it.type) {
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET -> "bluetooth"
                    AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired"
                    AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "usb"
                    else -> null
                }
            }
    }


    @Test fun physicalNextEndsOnlyTheFirstWaveListen(): Unit = runBlocking {
        assumeTrue(context.packageName == "app.autplay.qa.musicshare" &&
            InstrumentationRegistry.getArguments().getString("waveHeadset") == "true")
        val fixture = PlaybackServiceLifecycleTest.Fixture(3)
        val db = fixture.database
        check(!marker.exists() && db.queueDao().activeSnapshotOnce() == null)
        val wave = PersonalWaveSession.start("GENERAL", genre = "calm")
        // The QA app's private FileProvider exposes this cache subdirectory without MediaStore.
        val folder = File(context.cacheDir, "autoplay-update").apply { mkdirs() }
        val clips = fixture.audioIds.map { File(folder, "$it.wav") }
        val firstEntry = fixture.entries[0].value
        val secondEntry = fixture.entries[1].value
        try {
            clips.forEachIndexed { index, file -> writeSoftWaveClip(file, 220 + 110 * index, 160) }
            fixture.start(List(3) { "readable" }, sourceContextId = wave.queueContext(null), sourceOrigin = "WAVE") {
                val audio = db.localAudioDao()
                clips.forEachIndexed { index, file ->
                    val uri = FileProvider.getUriForFile(context, context.packageName + ".updates", file)
                    val state = audio.statesForPlayback(fixture.tracks[index], 1).single()
                    audio.upsertState(state.copy(contentUri = uri.toString(), durationMs = 160_000, byteSize = file.length()))
                    val ref = requireNotNull(db.libraryDao().trackRef(fixture.tracks[index]))
                    db.libraryDao().upsertTrackRef(ref.copy(rawTitle = "Headset " + (index + 1), rawDurationMs = 160_000))
                }
            }
            val system = fixture.platformController()
            val player = requireNotNull(fixture.controller)
            suspend fun playing(entry: String, atLeast: Long): Boolean {
                val model = PlaybackRuntimeState.state.value
                return model.isPlaying && model.queueEntryId == entry && fixture.main {
                    player.isPlaying && player.currentMediaItem?.mediaId == entry &&
                        player.currentPosition >= atLeast && player.duration >= 140_000
                }
            }
            fixture.await("first wave entry advancing in Media3 and service") {
                playing(firstEntry, 500) && fixture.main { player.hasNextMediaItem() }
            }
            fixture.await("first listening session") {
                db.queueDao().activeSnapshotOnce()?.let {
                    it.currentEntryId == firstEntry && it.activeListeningEventId != null
                } == true
            }
            fixture.await("active Android media session") {
                system.playbackState?.state == PlaybackState.STATE_PLAYING
            }
            // The platform action bit describes the session UI. Observe the actual hardware
            // transition independently, including on controllers that omit the optional ID.
            fun matches(entry: String, title: String): Boolean {
                val metadata = system.metadata ?: return false
                val id = metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)
                return if (!id.isNullOrBlank()) id == entry
                    else metadata.getString(MediaMetadata.METADATA_KEY_TITLE) == title
            }
            fixture.await("first system track") { matches(firstEntry, "Headset 1") }
            val actions = requireNotNull(system.playbackState).actions
            val current = requireNotNull(db.queueDao().activeSnapshotOnce())
            val first = requireNotNull(current.activeListeningEventId)
            val snapshot = current.queueSnapshotId
            check(current.currentEntryId == firstEntry && db.historyDao().event(first) == null)
            val output = checkNotNull(route()) { "No headset media route" }
            val result = JSONObject().put("stage", "ready").put("ready", true).put("done", false)
                .put("route", output).put("snapshot", snapshot).put("firstEntry", firstEntry)
                .put("nativeNext", actions and PlaybackState.ACTION_SKIP_TO_NEXT != 0L)
                .put("systemId", system.metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID) == firstEntry)
                .put("first", first).put("position", fixture.main { player.currentPosition }).put("timeoutSeconds", 110)
            save(result)
            fixture.await("physical headset Next", 110_000) { playing(secondEntry, 500) }
            fixture.await("second listening session") {
                val row = db.queueDao().activeSnapshotOnce()
                row?.currentEntryId == secondEntry && row.activeListeningEventId != null &&
                    row.activeListeningEventId != first && db.historyDao().event(first) != null &&
                    matches(secondEntry, "Headset 2")
            }
            val next = requireNotNull(db.queueDao().activeSnapshotOnce())
            val second = requireNotNull(next.activeListeningEventId)
            val event = requireNotNull(db.historyDao().event(first))
            check(event.waveEndReason == "MANUAL_NEXT" && event.waveSessionId == snapshot &&
                event.waveActivityId == "calm" && event.localUserTrackRefId == fixture.tracks[0])
            check(next.queueSnapshotId == snapshot && next.currentEntryId == secondEntry && second != first)
            val start = fixture.main { player.currentPosition }
            fixture.await("continued playback after Next") { playing(secondEntry, start + 1_000) }
            check(route() == output && db.historyDao().event(second) == null)
            val position = fixture.main { player.currentPosition }
            fixture.owner.dispatch(PlaybackCommand.Stop)
            fixture.await("second listen finalized") { db.historyDao().event(second) != null }
            val finished = requireNotNull(db.historyDao().event(second))
            check(finished.localUserTrackRefId == fixture.tracks[1] && finished.waveEndReason == "EXIT")
            val rows = db.historyDao().activityListens("legacy-unscoped", 0L, System.currentTimeMillis(), "calm")
                .filter { it.sessionId == snapshot }
            check(rows.size == 2 && rows.associate { it.eventId to it.reason } ==
                mapOf(first to "MANUAL_NEXT", second to "EXIT"))
            save(result.put("stage", "done").put("done", true).put("secondEntry", secondEntry)
                .put("second", second).put("nextPosition", position).put("reason", event.waveEndReason)
                .put("manualNext", rows.count { it.reason == "MANUAL_NEXT" }).put("rows", rows.size)
                .put("final", finished.waveEndReason))
        } finally {
            try { fixture.close() } finally { clips.forEach { it.delete() } }
        }
    }
}
