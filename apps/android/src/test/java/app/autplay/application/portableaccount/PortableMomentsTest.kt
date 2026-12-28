package app.autplay.application.portableaccount

import app.autplay.data.local.MomentEntry
import app.autplay.data.local.MomentPlaylist
import app.autplay.data.security.CredentialStore
import app.autplay.data.security.SessionCredentialEnvelope
import app.autplay.data.security.SessionCredentialEnvelopeCodec
import app.autplay.domain.ServerProfileId
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class PortableMomentsTest {
    private fun id(n: Int) = "00000000-0000-4000-8000-" + n.toString().padStart(12, '0')
    private val account = id(1)
    private val profile = id(2)
    private val playlist = MomentPlaylist(profile, id(3), "Для подхода", "SETS", 45, 99)
    private val entry = MomentEntry(profile, id(4), playlist.id, id(5), "Track", "vault:" + id(6),
        70_000, 105_000, 1, 100)

    @Test fun exactRangesAndSettingsRoundTripWithoutLocalState() {
        for (row in listOf(playlist.portable(), entry.portable(),
            entry.copy(version = "sha256:" + "f".repeat(64), title = null, deleted = true).portable())) {
            assertEquals(row, PortableAccountDataCodec.decode(row.wire()))
            assertFalse(row.document.keys.any { it in setOf("profile", "dirty", "deadline", "createdAt") })
        }
        assertEquals(70_000L, entry.portable().document.getValue("start_ms").jsonPrimitive.long)
        val a = entry.portable()
        val b = entry.copy(endMs = 104_000).portable()
        assertEquals(PortableAccountDataCodec.merge(a, b), PortableAccountDataCodec.merge(b, a))
        val deleted = entry.copy(updatedAt = 101, deleted = true).portable()
        assertEquals(deleted, PortableAccountDataCodec.merge(deleted, a))
    }

    @Test fun malformedRangesAndStateNeverBecomeWholeSongs() {
        val clip = entry.portable()
        fun invalid(record: PortableDataRecord, key: String, value: JsonPrimitive) {
            assertTrue(runCatching {
                PortableAccountDataCodec.checked(record.recordId, record.kind, JsonObject(record.document + (key to value)))
            }.isFailure)
        }
        invalid(clip, "audio_version", JsonPrimitive("sha256:short"))
        invalid(clip, "audio_version", JsonPrimitive("content://private/file"))
        invalid(clip, "start_ms", JsonPrimitive(-1))
        invalid(clip, "end_ms", JsonPrimitive(entry.startMs))
        invalid(clip, "end_ms", JsonPrimitive(3_600_001))
        invalid(clip, "position", JsonPrimitive(0))
        invalid(clip, "position", JsonPrimitive("1"))
        invalid(clip, "deleted", JsonPrimitive("true"))
        invalid(playlist.portable(), "rest_seconds", JsonPrimitive(0))
        invalid(playlist.portable(), "mode", JsonPrimitive("WORKOUT"))
        invalid(playlist.portable(), "deadline", JsonPrimitive(200))
        assertTrue(runCatching { PortableAccountDataCodec.checked(clip.recordId, "PLAYLIST_ENTRY", clip.document) }.isFailure)
        assertTrue(runCatching {
            PortableAccountDataCodec.checked(clip.recordId, clip.kind, JsonObject(clip.document - "end_ms"))
        }.isFailure)
    }

    @Test fun transportRequiresSupportDedicatedSourceAndExactAcknowledgement(): Unit = runBlocking {
        val serverProfile = ServerProfileId(profile)
        val credentials = object : CredentialStore {
            override suspend fun read(profileId: ServerProfileId): ByteArray? {
                if (profileId != serverProfile) return null
                return SessionCredentialEnvelopeCodec.encode(SessionCredentialEnvelope("synthetic-test-access", null, 0))
            }
            override suspend fun write(profileId: ServerProfileId, material: ByteArray) { error("Unexpected rotation") }
            override suspend fun clear(profileId: ServerProfileId) { error("Unexpected clear") }
        }
        val record = entry.portable()
        val empty = """{"account_id":"$account","records":[],"cursor":null,"next":null}"""
        val page = """{"account_id":"$account","records":[${record.wire()}],"cursor":{"time":"2026-01-01T00:00:00Z","id":"${entry.id}"},"next":null}"""
        val cursor = PortableDataCursor("1970-01-01T00:00:00Z", id(0))
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody(empty))
            repeat(2) { server.enqueue(MockResponse().setHeader("X-AutPlay-Moments", "1").setBody(page)) }
            for (ack in listOf(id(9), entry.id)) {
                server.enqueue(MockResponse().setBody("""{"account_id":"$account","accepted":["$ack"]}"""))
            }
            val transport = OkHttpPortableAccountDataTransport(server.url("/api/v1").toString(), serverProfile, credentials)
            transport.download(account, "records", cursor)
            assertFalse(transport.momentsSupported!!)
            assertTrue(runCatching { transport.upload(account, listOf(record)) }.isFailure)
            assertEquals(1, server.requestCount)
            assertTrue(runCatching { transport.download(account, "records", cursor) }.isFailure)
            assertEquals(record, transport.download(account, "moments_v1", cursor).records.single())
            assertTrue(runCatching { transport.upload(account, listOf(record)) }.isFailure)
            transport.upload(account, listOf(record))
            repeat(2) { server.takeRequest() }
            assertEquals("moments_v1", server.takeRequest().requestUrl!!.queryParameter("source"))
            repeat(2) {
                val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
                assertEquals(record.wire(), body.getValue("records").jsonArray.single())
            }
        }
    }
}
