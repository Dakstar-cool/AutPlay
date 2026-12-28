package app.autplay.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.autplay.domain.ServerProfileId
import java.util.UUID
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@UnstableApi
@RunWith(AndroidJUnit4::class)
class VaultPlaybackDataSourceTest {
    @Test fun streamHttpReopensPartialReadAsAuthenticatedRange() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("0123456789ab"))
            server.enqueue(MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 8-11/12").setBody("89ab"))
            server.start()
            val provider = RecordingAuthorizationProvider(server.url("/").toString().trimEnd('/'))
            val source = VaultPlaybackDataSource(PlaybackMediaSourceFactory.streamHttp(), provider)
            val stable = Uri.parse("autplay-vault://${provider.profile.value}/audio-variants/${provider.variantId}")
            fun readFour(): ByteArray {
                val bytes = ByteArray(4)
                var used = 0
                while (used < bytes.size) {
                    val count = source.read(bytes, used, bytes.size - used)
                    assertTrue(count > 0)
                    used += count
                }
                return bytes
            }
            try {
                assertEquals(12L, source.open(DataSpec(stable)))
                assertArrayEquals("0123".toByteArray(), readFour())
                assertEquals(stable, source.uri)
                source.close()
                assertNull(source.uri)
                assertEquals(4L, source.open(DataSpec.Builder().setUri(stable).setPosition(8L).build()))
                assertEquals(stable, source.uri)
                assertArrayEquals("89ab".toByteArray(), readFour())
                assertEquals(C.RESULT_END_OF_INPUT, source.read(ByteArray(1), 0, 1))
            } finally {
                source.close()
            }
            assertNull(source.uri)
            assertTrue(source.responseHeaders.isEmpty())
            for (range in listOf(null, "bytes=8-")) {
                val request = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS))
                assertEquals("GET", request.method)
                assertEquals("/api/v1/stream/audio-variants/${provider.variantId}", request.path)
                assertEquals("Bearer stale-secret", request.getHeader("Authorization"))
                assertEquals(range, request.getHeader("Range"))
            }
            assertEquals(2, server.requestCount)
            assertEquals(listOf<Long?>(null, null), provider.rejectedGenerations)
        }
    }

    @Test fun streamHttpRejectsRedirectWithoutForwardingCredentials() {
        MockWebServer().use { origin ->
            MockWebServer().use { target ->
                target.enqueue(MockResponse().setBody("unexpected"))
                target.start()
                origin.enqueue(MockResponse().setResponseCode(302).setHeader("Location", target.url("/redirect")))
                origin.start()
                val provider = RecordingAuthorizationProvider(origin.url("/").toString().trimEnd('/'))
                val source = VaultPlaybackDataSource(PlaybackMediaSourceFactory.streamHttp(), provider)
                val stable = Uri.parse("autplay-vault://${provider.profile.value}/audio-variants/${provider.variantId}")
                try {
                    val error = runCatching { source.open(DataSpec(stable)) }.exceptionOrNull()
                    assertTrue(error is HttpDataSource.InvalidResponseCodeException)
                    assertEquals(302, (error as HttpDataSource.InvalidResponseCodeException).responseCode)
                    assertNull(source.uri)
                    assertTrue(source.responseHeaders.isEmpty())
                } finally {
                    source.close()
                }
                val request = requireNotNull(origin.takeRequest(2, TimeUnit.SECONDS))
                assertEquals("/api/v1/stream/audio-variants/${provider.variantId}", request.path)
                assertEquals("Bearer stale-secret", request.getHeader("Authorization"))
                assertEquals(1, origin.requestCount)
                assertEquals(0, target.requestCount)
                assertEquals(listOf<Long?>(null), provider.rejectedGenerations)
            }
        }
    }

    @Test fun rejectedGenerationRefreshesOnceAndNeverPlacesTokenInUri() {
        val provider = RecordingAuthorizationProvider()
        val factory = SequencedHttpFactory()
        val source = VaultPlaybackDataSource(factory, provider)
        val stableUri = Uri.parse("autplay-vault://${provider.profile.value}/audio-variants/${provider.variantId}")

        assertEquals(4L, source.open(DataSpec(stableUri)))
        val bytes = ByteArray(4)
        assertEquals(4, source.read(bytes, 0, bytes.size))

        assertEquals(listOf<Long?>(null, 1), provider.rejectedGenerations)
        assertEquals(2, factory.sources.size)
        assertEquals("Bearer fresh-secret", factory.sources.last().requestHeaders["Authorization"])
        assertEquals(stableUri, source.uri)
        assertEquals("https://vault.test/api/v1/stream/audio-variants/${provider.variantId}",
            factory.sources.last().uri.toString())
        assertFalse(source.uri.toString().contains("secret"))
        source.close()
    }

    @Test fun prematureEofOnKnownLengthIsRetryableBeforeTheCacheSeesAnEnd() {
        val reply = Reply(200, 640_044L, ByteArray(64_044), mapOf("Content-Length" to listOf("640044")))
        verifyRead(reply, truncated = true)
    }

    @Test fun shortRangeUsesTheServerSpanAndRejectsAnIncompleteTail() {
        // A bounded Media3 open returns the requested length, even when the file ends earlier.
        val range = Reply(206, 32L, ByteArray(4), mapOf("content-range" to listOf("bytes 8-11/12")))
        verifyRead(range, position = 8, length = 32)
        verifyRead(range.copy(body = ByteArray(3)), position = 8, length = 32, truncated = true)
    }

    @Test fun ignoredRangeSubtractsThePositionAlreadySkippedByTheHttpSource() {
        val reply = Reply(200, 32L, ByteArray(4), mapOf("Content-Length" to listOf("12")))
        verifyRead(reply, position = 8, length = 32)
        verifyRead(reply.copy(length = 2L, body = ByteArray(2)), position = 8, length = 2)
    }

    @Test fun headUnknownLengthAndUnsatisfiedEndProbeAllowNormalEof() {
        val headers = mapOf("Content-Length" to listOf("12"))
        verifyRead(Reply(200, 12L, ByteArray(0), headers), method = DataSpec.HTTP_METHOD_HEAD)
        verifyRead(Reply(200, C.LENGTH_UNSET.toLong(), ByteArray(4)))
        verifyRead(Reply(200, 32L, ByteArray(4)), length = 32)
        verifyRead(Reply(416, 32L, ByteArray(0), mapOf("Content-Range" to listOf("bytes */12"))),
            position = 12, length = 32)
    }

    private data class Reply(
        val status: Int = 206,
        val length: Long = 4L,
        val body: ByteArray = byteArrayOf(1, 2, 3, 4),
        val headers: Map<String, List<String>> = emptyMap(),
    )

    private fun verifyRead(
        reply: Reply,
        method: Int = DataSpec.HTTP_METHOD_GET,
        position: Long = 0,
        length: Long = C.LENGTH_UNSET.toLong(),
        truncated: Boolean = false,
    ) {
        val provider = RecordingAuthorizationProvider()
        val source = VaultPlaybackDataSource(SequencedHttpFactory(reply), provider)
        val spec = DataSpec.Builder()
            .setUri("autplay-vault://${provider.profile.value}/audio-variants/${provider.variantId}")
            .setHttpMethod(method).setPosition(position).setLength(length).build()
        try {
            assertEquals(reply.length, source.open(spec))
            val block = ByteArray(8192)
            var received = 0
            while (received < reply.body.size) {
                val count = source.read(block, 0, block.size)
                assertTrue("lost an available prefix", count > 0)
                received += count
            }
            assertEquals(reply.body.size, received)
            if (!truncated) {
                assertEquals(C.RESULT_END_OF_INPUT, source.read(block, 0, block.size))
                return
            }
            val failure = runCatching { source.read(block, 0, block.size) }.exceptionOrNull()
            assertTrue("short Vault body reached the cache as EOF", failure is HttpDataSource.HttpDataSourceException)
            val error = failure as HttpDataSource.HttpDataSourceException
            assertEquals(HttpDataSource.HttpDataSourceException.TYPE_READ, error.type)
            assertEquals(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, error.reason)
            assertTrue(isTransientPlaybackFailure(error))
            assertEquals(spec.uri, error.dataSpec.uri)
            assertFalse(error.dataSpec.httpRequestHeaders.containsKey("Authorization"))
        } finally {
            source.close()
        }
    }

    private class RecordingAuthorizationProvider(
        private val baseUrl: String = "https://vault.test",
    ) : VaultAuthorizationProvider {
        val profile = ServerProfileId(UUID(0, 8).toString())
        val variantId = UUID(0, 9).toString()
        val rejectedGenerations = mutableListOf<Long?>()

        override fun authorize(
            profileId: ServerProfileId,
            audioVariantId: String,
            rejectedGeneration: Long?,
        ): VaultAuthorization {
            assertEquals(profile, profileId)
            assertEquals(variantId, audioVariantId)
            rejectedGenerations += rejectedGeneration
            return VaultAuthorization(
                Uri.parse("$baseUrl/api/v1/stream/audio-variants/$audioVariantId"),
                if (rejectedGeneration == null) "stale-secret" else "fresh-secret",
                if (rejectedGeneration == null) 1 else 2,
            )
        }
    }

    private class SequencedHttpFactory(private val reply: Reply = Reply()) : HttpDataSource.Factory {
        val sources = mutableListOf<FakeHttpDataSource>()
        override fun createDataSource(): HttpDataSource = FakeHttpDataSource(sources.isEmpty(), reply).also(sources::add)
        override fun setDefaultRequestProperties(defaultRequestProperties: Map<String, String>): HttpDataSource.Factory = this
    }

    private class FakeHttpDataSource(private val reject: Boolean, private val reply: Reply) : HttpDataSource {
        val requestHeaders = linkedMapOf<String, String>()
        private var openedUri: Uri? = null
        private var offset = 0

        override fun open(dataSpec: DataSpec): Long {
            openedUri = dataSpec.uri
            requestHeaders += dataSpec.httpRequestHeaders
            if (reject) throw HttpDataSource.InvalidResponseCodeException(
                401,
                "Unauthorized",
                null,
                emptyMap(),
                dataSpec,
                ByteArray(0),
            )
            return reply.length
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (this.offset == reply.body.size) return C.RESULT_END_OF_INPUT
            val count = minOf(length, reply.body.size - this.offset)
            reply.body.copyInto(buffer, offset, this.offset, this.offset + count)
            this.offset += count
            return count
        }

        override fun getUri(): Uri? = openedUri
        override fun getResponseCode(): Int = if (reject) 401 else reply.status
        override fun getResponseHeaders(): Map<String, List<String>> = reply.headers
        override fun close() { openedUri = null }
        override fun addTransferListener(transferListener: TransferListener) = Unit
        override fun setRequestProperty(name: String, value: String) { requestHeaders[name] = value }
        override fun clearRequestProperty(name: String) { requestHeaders.remove(name) }
        override fun clearAllRequestProperties() { requestHeaders.clear() }
    }
}
