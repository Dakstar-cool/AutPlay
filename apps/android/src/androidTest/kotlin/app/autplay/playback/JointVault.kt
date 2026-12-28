package app.autplay.playback

import androidx.media3.common.util.UnstableApi
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.playback.NewPlaybackQueueEntry
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.data.local.entity.LocalAudioStateEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.domain.LocalId
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assume.assumeTrue

/** Two distinct Vault variants with synthetic silence. No device library or external URL. */
@UnstableApi
internal suspend fun <T> withJointVault(
    onRead: (index: Int, offset: Long) -> Unit = { _, _ -> },
    block: suspend (PlaybackServiceLifecycleTest.Fixture) -> T,
): T {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    assumeTrue(instrumentation.targetContext.packageName == "app.autplay.qa.cold119")
    val f = PlaybackServiceLifecycleTest.Fixture(2)
    val profile = f.binding().serverProfileId.value
    val pcm = 60 * 96_000
    val wav = Buffer().apply {
        writeUtf8("RIFF").writeIntLe(pcm + 36).writeUtf8("WAVEfmt ").writeIntLe(16)
        writeShortLe(1).writeShortLe(1).writeIntLe(48_000).writeIntLe(96_000)
        writeShortLe(2).writeShortLe(16).writeUtf8("data").writeIntLe(pcm)
        write(ByteArray(pcm))
    }.readByteArray()
    try {
        f.vaultServer(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val index = f.audioIds.indexOf(request.requestUrl?.pathSegments?.lastOrNull())
                if (index < 0) return MockResponse().setResponseCode(404)
                if (request.method == "GET") {
                    val start = request.getHeader("Range")?.removePrefix("bytes=")?.substringBefore('-')?.toLong() ?: 0L
                    onRead(index, start)
                }
                return audioResponse(request, wav).throttleBody(49_152L, 160L, TimeUnit.MILLISECONDS)
            }
        })
        for ((i, ref) in f.tracks.withIndex()) {
            val id = f.audioIds[i]
            f.database.libraryDao().upsertTrackRef(UserTrackRefEntity(ref, null, null, null,
                "UNRESOLVED", "QA Vault $i", "Fixture", null, 60_000, null,
                "LOCAL_ONLY", null, 0, 1, 1, null, profile))
            f.database.localAudioDao().upsertState(LocalAudioStateEntity(id, ref, null, id,
                "content://${instrumentation.context.packageName}.missing/audio/$id", false, null, null, null, null,
                "pcm_s16le", "wav", 768_000, 48_000, 1, 60_000, "AVAILABLE", "USER_IMPORT",
                wav.size.toLong(), null, null, 1, 1))
        }
        val snapshot = LocalId.random()
        f.rememberSnapshot(snapshot)
        PlaybackPersistenceRepository(f.database).activateQueue(snapshot, f.tracks.mapIndexed { i, ref ->
            NewPlaybackQueueEntry(f.entries[i], LocalId(ref), "ORGANIC", "LOCAL_THEN_VAULT")
        }, "USER", null, profile, "GENERAL", System.currentTimeMillis())
        f.owner.dispatch(PlaybackCommand.StartQueue(snapshot))
        f.connect()
        f.await("First Vault entry advancing", 18_000) {
            f.main {
                checkNotNull(f.controller).run {
                    currentMediaItem?.mediaId == f.entries.first().value && isPlaying &&
                        duration == 60_000L && currentPosition > 0 && playerError == null
                }
            }
        }
        return block(f)
    } finally {
        f.close()
    }
}
