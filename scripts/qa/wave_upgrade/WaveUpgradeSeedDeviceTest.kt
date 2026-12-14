package app.autplay

import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import androidx.room3.useWriterConnection
import androidx.room3.withWriteTransaction
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.importing.ContentUriInspector
import app.autplay.application.library.LibraryVerticalSliceRepository
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.entity.JournalLineageEntity
import app.autplay.data.local.entity.SyncCursorEntity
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
import java.util.UUID
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Run once on a clean 1.1.6 QA install. The next step updates this package in place. */
class WaveUpgradeSeedDeviceTest {
    @Test
    fun seed() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("waveUpgrade") == "seed")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "app.autplay.qa.musicshare")
        check(instrumentation.context.packageName == context.packageName + ".test")
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val versionCode = PackageInfoCompat.getLongVersionCode(info)
        check(versionCode == 55L && info.versionName == "1.1.6")
        val marker = File(context.filesDir, "wave-seed.json")
        check(!marker.exists())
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

        val wave = File(context.cacheDir, "autoplay-update/wave-seed/tone.wav")
        writePrivateTone(wave)
        val source = FileProvider.getUriForFile(context, context.packageName + ".updates", wave)
        val inspector = ContentUriInspector(context.contentResolver)
        val epoch = LocalId.random().value
        val lineage = LocalId.random().value
        val binding = ClientEventBinding(UserId(USER), DeviceId(DEVICE), ServerProfileId(PROFILE), LocalId(epoch))
        val createdAt = System.currentTimeMillis() - 1_000_000L
        db.withWriteTransaction {
            db.journalDao().insertLineage(JournalLineageEntity(lineage, USER, DEVICE, epoch, 1, createdAt))
            db.syncDao().upsertCursor(SyncCursorEntity(
                PROFILE, lineage, DEVICE, epoch, null, 0, 0, null, "NOT_STARTED", null, createdAt,
            ))
        }
        // No scheduler, credentials, network or Activity. All mutations use 1.1.6's journal writer.
        val repository = LibraryVerticalSliceRepository(db)
        val library = db.libraryDao()
        val audio = db.localAudioDao()
        for (i in 0..100) {
            val ref = id(1, i)
            val uri = source.buildUpon().appendQueryParameter("clip", i.toString()).build()
            val artist = if (i < 32) listOf("Joji", "JOJI", "joji")[i % 3] else "Other $i"
            val result = repository.importUri(
                binding, LocalId(ref), LocalId(id(3, i)), LocalId(id(5, i)), LocalId(id(6, i)),
                "Probe $i", artist, inspector.inspect(uri.toString()), true, createdAt + i,
            )
            check(result.journaled && result.deviceSequence == i + 1L)
            db.withWriteTransaction {
                val track = checkNotNull(library.trackRef(ref))
                library.upsertTrackRef(track.copy(
                    serverRecordingId = id(2, i), resolutionStatus = "RESOLVED", rawDurationMs = DURATION,
                ))
                val state = audio.statesForPlayback(ref, 1).single()
                check(state.status == "AVAILABLE" && state.byteSize == wave.length())
                audio.upsertState(state.copy(
                    durationMs = DURATION, codec = "pcm_s16le", container = "wav",
                    bitrateBps = 128_000L, sampleRateHz = 8_000L, channels = 1,
                ))
            }
        }
        val now = System.currentTimeMillis()
        repository.setPreference(binding, LocalId(id(1, 98)), LocalId(id(7, 98)), "LIKED", false, null, now - 170_000L)
        val playedAt = now - 60_000L
        for (i in 99..100) {
            val start = playedAt - (100 - i) * 65_000L
            repository.recordListening(
                binding, LocalId(id(4, i)), LocalId(id(1, i)), playedMs = 60_000L, durationMs = DURATION,
                excluded = false, origin = "ORGANIC", now = start + 60_000L, startedAtMs = start,
                sessionStartPositionMs = 0L, sessionEndPositionMs = 60_000L,
            )
        }
        val tracks = library.waveRecordings(PROFILE, (0..100).map { id(1, it) })
        val recent = repository.history(PROFILE).first()
        val journalEvents = db.journalDao().eventCountForLineage(lineage)
        val cursor = checkNotNull(db.syncDao().cursor(PROFILE))
        check(cursor.journalEpoch == epoch && cursor.journalLineageId == lineage)
        check(tracks.size == 101 && journalEvents == 104)
        check(library.preference(id(1, 98))?.preference == "LIKED")
        check(recent.map { it.listeningEventId } == listOf(id(4, 100), id(4, 99)))
        check(recent.all { it.playedMs == 60_000L } && recent.first().startedAtMs == playedAt)
        settings.update(NonSecretSettings(
            activeServerProfileId = binding.serverProfileId, activeUserId = binding.userId,
            deviceId = binding.deviceId, serverBaseUrl = "http://127.0.0.1:18761",
            appLanguage = AppLanguage.English.storedValue, onboardingRevision = CURRENT_ONBOARDING_REVISION,
            pendingPublicId = "qa_upgrade",
        ))
        check(settings.settings.first().activeServerProfileId == binding.serverProfileId)
        marker.writeText(JSONObject()
            .put("versionCode", versionCode).put("schema", schema)
            .put("journalEpoch", epoch).put("lineage", lineage).put("journalEvents", journalEvents)
            .put("playedAt", playedAt).put("events", recent.size).put("tracks", tracks.size)
            .put("liked", 98).put("recent", JSONArray(listOf(100, 99))).toString())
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
        const val DURATION = 180_000L
    }
}
