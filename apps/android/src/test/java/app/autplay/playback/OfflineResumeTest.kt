package app.autplay.playback

import app.autplay.data.local.entity.DownloadIntentEntity
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

/** Host model of the two MediaSource branches with a complete original in the durable cache. */
class OfflineResumeTest {
    @Test fun onlyTheCompletedOriginalOfThisTrackAndProfileIsEligible() {
        val intent = DownloadIntentEntity("id", "track", "variant", "id", "USER_DOWNLOAD",
            "DIRECT_ORIGINAL", "VAULT_ONLY", "COMPLETED", null, 1, 2, 2, "profile")
        fun DownloadIntentEntity.eligible() = matchesOriginal("track", "profile", "variant")
        assertTrue(intent.eligible())
        assertFalse(intent.copy(state = "DOWNLOADING").eligible())
        assertFalse(intent.copy(localUserTrackRefId = "other").eligible())
        assertFalse(intent.copy(serverProfileId = "other").eligible())
        assertFalse(intent.copy(serverAudioVariantId = "other").eligible())
        assertFalse(intent.copy(qualityPolicy = "OTHER").eligible())
    }

    @Test fun pausedOpusReopenUsesTheSameBytesAsFreshSelection() = compareReopen("opus-128")
    @Test fun originalReopenAlreadyHasCachedBytes() = compareReopen(null)

    @Test fun switchingToEconomyAfterADownloadCannotTurnTheOriginalBackIntoAStream() {
        val source = SelectedAudioSource.VAULT_STREAM.name
        val refresh = refreshDownloadedAudio(null, source, paused = true, ordinary = true)
        val current = if (refresh) SelectedAudioSource.MEDIA3_DOWNLOAD.name else source
        assertFalse(useEconomyStream(current, "opus-128"))
    }

    @Test fun existingLocalActiveAndSharedSourcesAreLeftAlone() {
        for (source in listOf(SelectedAudioSource.LOCAL_URI, SelectedAudioSource.MEDIA3_DOWNLOAD)) {
            assertFalse(refreshDownloadedAudio(null, source.name, paused = true, ordinary = true))
        }
        val network = SelectedAudioSource.VAULT_STREAM.name
        assertFalse(refreshDownloadedAudio(null, network, paused = false, ordinary = true))
        assertFalse(refreshDownloadedAudio(null, network, paused = true, ordinary = false))
        assertTrue(refreshDownloadedAudio(PlaybackUnavailableReason.NO_AUDIO_SOURCE.name, null, true, true))
    }

    private fun compareReopen(audio: String?) {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            server.enqueue(MockResponse().setBody("metadata"))
            server.enqueue(MockResponse().setBody("network"))
            val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
            fun get(path: String) = client.newCall(Request.Builder().url("http://127.0.0.1:${server.port}$path").build())
                .execute().use { it.body.string() }
            val stream = "/api/v1/stream/audio-variants/variant"
            val cache = mapOf(stream to "original")
            fun reopen(source: SelectedAudioSource): String =
                if (useEconomyStream(source.name, audio)) get(stream) else cache[stream] ?: get(stream)

            get("/metadata")
            val original = SelectedAudioSource.VAULT_STREAM
            val downloaded = SelectedAudioSource.MEDIA3_DOWNLOAD
            val refresh = refreshDownloadedAudio(null, original.name, paused = true, ordinary = true)
            val resumed = reopen(if (refresh) downloaded else original)
            val fresh = reopen(downloaded)
            val paths = List(server.requestCount) { server.takeRequest(1, TimeUnit.SECONDS)!!.path }
            assertEquals("audio requests among $paths", 0, paths.count { it == stream })
            assertEquals(fresh, resumed)
        }
    }
}
