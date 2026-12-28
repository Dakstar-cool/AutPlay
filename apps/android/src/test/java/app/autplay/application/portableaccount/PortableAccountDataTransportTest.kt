package app.autplay.application.portableaccount

import app.autplay.data.local.PortableLocalListeningRow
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

class PortableAccountDataTransportTest {
    @Test fun dedicatedRecordKindsCannotCrossSourcesEvenWhenBothFeaturesAreAdvertised(): Unit = runBlocking {
        val account = id(1)
        val profile = ServerProfileId(id(2))
        val rule = ArtistExclusionRule("mb:" + id(7), 1, true)
        val exclusion = PortableAccountDataCodec.checked(rule.recordId(account), "ARTIST_EXCLUSION", rule.document())
        val moment = app.autplay.data.local.MomentPlaylist(profile.value, id(8), "List", "SETS", 45, 99).portable()
        val cursor = PortableDataCursor("1970-01-01T00:00:00Z", id(0))
        fun page(record: PortableDataRecord) = MockResponse()
            .setHeader("X-AutPlay-Moments", "1")
            .setHeader("X-AutPlay-Artist-Exclusions", "1")
            .setBody(buildJsonObject {
                put("account_id", account)
                put("records", JsonArray(listOf(record.wire())))
                put("cursor", buildJsonObject {
                    put("time", "2026-01-01T00:00:00Z")
                    put("id", record.recordId)
                })
                put("next", JsonNull)
            }.toString())
        MockWebServer().use { server ->
            server.start()
            val transport = OkHttpPortableAccountDataTransport(server.url("/api/v1").toString(), profile, credentials(profile))
            for ((source, record) in listOf("records" to exclusion, "records" to moment,
                "moments_v1" to exclusion, "artist_exclusions" to moment)) {
                server.enqueue(page(record))
                val error = runCatching { transport.download(account, source, cursor) }.exceptionOrNull()
                assertEquals("ACCOUNT_DATA_RESPONSE_INVALID", error?.message)
            }
            for ((source, record) in listOf("moments_v1" to moment, "artist_exclusions" to exclusion)) {
                server.enqueue(page(record))
                assertEquals(record, transport.download(account, source, cursor).records.single())
            }
            assertTrue(runCatching { transport.upload(account, listOf(exclusion, moment)) }.isFailure)
            assertEquals(6, server.requestCount)
        }
    }

    @Test fun exclusionPostKeepsTheGenerationObservedBeforeSending(): Unit = runBlocking {
        val account = id(1)
        val profile = ServerProfileId(id(2))
        val rule = ArtistExclusionRule("mb:" + id(7), 1, true)
        val key = rule.recordId(account)
        val sent = PortableAccountDataCodec.checked(key, "ARTIST_EXCLUSION", rule.document())
        val header = "X-AutPlay-Artist-Exclusions-Reset"
        val cursor = PortableDataCursor("1970-01-01T00:00:00Z", id(0))
        fun page(generation: String) = MockResponse()
            .setHeader("X-AutPlay-Artist-Exclusions", "1")
            .setHeader(header, generation)
            .setBody("""{"account_id":"$account","records":[],"cursor":null,"next":null}""")
        MockWebServer().use { server ->
            server.start()
            val transport = OkHttpPortableAccountDataTransport(server.url("/api/v1").toString(), profile, credentials(profile))
            server.enqueue(page(id(12)))
            server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":{"code":"account_music_reset_required"}}"""))
            server.enqueue(page(id(13)))
            transport.download(account, "records", cursor)
            val rejected = runCatching { transport.uploadExclusions(account, listOf(sent)) }.exceptionOrNull()
            assertEquals("account_music_reset_required", (rejected as PortableAccountDataException).code)
            assertNull(server.takeRequest().getHeader(header))
            assertEquals(id(12), server.takeRequest().getHeader(header))
            val switched = runCatching { transport.download(account, "artist_exclusions", cursor) }.exceptionOrNull()
            assertEquals("account_music_reset_required", (switched as PortableAccountDataException).code)
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun artistExclusionsRequireCapabilityAndTheirOwnCompleteWinnerAck(): Unit = runBlocking {
        val account = id(1)
        val profile = ServerProfileId(id(2))
        val artist = "mb:" + id(7)
        val key = PortableAccountDataRepository.exclusionId(account, artist)
        fun rule(excluded: Boolean) = PortableAccountDataCodec.checked(key, "ARTIST_EXCLUSION", buildJsonObject {
            put("version", 1)
            put("artist_id", artist)
            put("counter", 2)
            put("excluded", excluded)
        })
        MockWebServer().use { server ->
            server.start()
            val transport = OkHttpPortableAccountDataTransport(server.url("/api/v1").toString(), profile, credentials(profile))
            val after = PortableDataCursor("2026-10-07T12:00:00Z", id(0))
            val empty = """{"account_id":"$account","records":[],"cursor":null,"next":null}"""
            server.enqueue(MockResponse().setBody(empty))
            transport.download(account, "records", after)
            assertEquals(false, transport.artistExclusionsSupported)
            assertTrue(runCatching { transport.upload(account, listOf(rule(true))) }.isFailure)
            server.enqueue(MockResponse().setHeader("X-AutPlay-Artist-Exclusions", "1").setBody(empty))
            transport.download(account, "artist_exclusions", after)
            assertEquals(true, transport.artistExclusionsSupported)
            server.takeRequest()
            assertEquals("artist_exclusions", server.takeRequest().requestUrl!!.queryParameter("source"))
            fun ack(winner: PortableDataRecord) = buildJsonObject {
                put("account_id", account)
                put("accepted", JsonArray(listOf(JsonPrimitive(key))))
                put("artist_exclusions", JsonArray(listOf(winner.wire())))
            }.toString()
            server.enqueue(MockResponse().setBody(ack(rule(true))))
            assertEquals(listOf(rule(true)), transport.uploadExclusions(account, listOf(rule(false))))
            val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
            assertEquals(rule(false).wire(), body.getValue("records").jsonArray.single())
            server.enqueue(MockResponse().setBody(ack(rule(false))))
            assertTrue(runCatching { transport.uploadExclusions(account, listOf(rule(true))) }.isFailure)
        }
    }

    @Test fun boundedLargePagesEncodedCursorAndOwnerValidationShareTheAuthenticatedTransport() = runBlocking {
        val account = id(1); val profile = ServerProfileId(id(2))
        val records = (10..41).map { number -> PortableAccountDataCodec.listening(
            PortableLocalListeningRow(id(number), null, id(3), "T".repeat(1900), "A".repeat(1900), null, 1, 30000, 60000, false, "ORGANIC", "GENERAL", 2)) }
        val cursor = buildJsonObject { put("time", "2026-10-08T12:00:00.123456+00:00"); put("id", id(100)) }
        val page = buildJsonObject { put("account_id", account); put("records", JsonArray(records.map { it.wire() })); put("cursor", cursor); put("next", cursor) }
        assertTrue(page.toString().toByteArray().size > 16_384)
        val credentials = credentials(profile)
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody(page.toString()))
            server.enqueue(MockResponse().setBody(buildJsonObject {
                put("account_id", account); put("accepted", JsonArray(records.map { JsonPrimitive(it.recordId) }))
            }.toString()))
            server.enqueue(MockResponse().setBody(JsonObject(page + ("account_id" to JsonPrimitive(id(9)))).toString()))
            server.enqueue(MockResponse().setBody(" ".repeat(PortableAccountDataCodec.MAX_PAYLOAD_BYTES + 1)))
            val transport = OkHttpPortableAccountDataTransport(server.url("/api/v1").toString(), profile, credentials)
            val after = PortableDataCursor("2026-10-07T12:00:00.123456+00:00", id(0))
            assertEquals(32, transport.download(account, "records", after).records.size)
            val get = server.takeRequest()
            assertEquals(after.time, get.requestUrl!!.queryParameter("after_time"))
            assertEquals("records", get.requestUrl!!.queryParameter("source"))
            assertEquals("no-store", get.getHeader("Cache-Control"))
            assertEquals("1", get.getHeader("X-AutPlay-Liked-At-Ms"))
            assertEquals("1", get.getHeader("X-AutPlay-Wave-Activity"))
            assertEquals("1", get.getHeader("X-AutPlay-Wave-Mixes"))
            assertEquals("Bearer synthetic-test-access", get.getHeader("Authorization"))
            assertFalse(get.path!!.contains("synthetic-test-access"))
            transport.upload(account, records)
            val post = server.takeRequest()
            assertEquals("POST", post.method)
            assertEquals("Bearer synthetic-test-access", post.getHeader("Authorization"))
            assertFalse(post.body.readUtf8().contains("synthetic-test-access"))
            assertTrue(runCatching { transport.download(account, "history", after) }.isFailure)
            assertTrue(runCatching { transport.download(account, "records", after) }.isFailure)
        }
        assertTrue(runCatching { OkHttpPortableAccountDataTransport.decodePage(account, page, PortableDataCursor(cursor["time"]!!.jsonPrimitive.content, id(101))) }.isFailure)
        val unsafe = records.first().copy(document = JsonObject(records.first().document + ("password" to JsonPrimitive("synthetic-forbidden-member"))))
        assertTrue(runCatching { PortableAccountDataCodec.decode(unsafe.wire()) }.isFailure)
    }

    @Test fun legacyServerGetsJustTheListenUntilItAdvertisesActivitySupport(): Unit = runBlocking {
        val account = id(1)
        val profile = ServerProfileId(id(2))
        val listen = PortableAccountDataCodec.listening(PortableLocalListeningRow(id(4), null, id(3), null,
            null, null, 1, 0, null, false, "WAVE", "GENERAL", 2, "sleep", id(5), null, "MANUAL_NEXT"))
        MockWebServer().use { server ->
            server.start()
            val ack = """{"account_id":"$account","accepted":["${listen.recordId}"]}"""
            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"code":"account_request_invalid"}}"""))
            server.enqueue(MockResponse().setBody(ack))
            server.enqueue(MockResponse().setHeader("X-AutPlay-Wave-Activity", "1")
                .setBody("""{"account_id":"$account","records":[],"cursor":null,"next":null}"""))
            server.enqueue(MockResponse().setBody(ack))
            val transport = OkHttpPortableAccountDataTransport(server.url("/api/v1").toString(), profile, credentials(profile))
            fun sent() = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
                .getValue("records").jsonArray.single().jsonObject.getValue("document").jsonObject
            transport.upload(account, listOf(listen))
            assertEquals(false, transport.waveActivitySupported)
            assertEquals(listen.document, sent())
            assertEquals(JsonObject(listen.document - "wave_activity"), sent())
            transport.download(account, "records", PortableDataCursor("1970-01-01T00:00:00Z", id(0)))
            assertEquals("1", server.takeRequest().getHeader("X-AutPlay-Wave-Activity"))
            assertEquals(true, transport.waveActivitySupported)
            transport.upload(account, listOf(listen))
            assertEquals(listen.document, sent())
        }
    }

    @Test fun oldServerCanAcceptTheSamePreferenceWithoutItsDate() = runBlocking {
        val account = id(1)
        val profile = ServerProfileId(id(2))
        val preference = PortableAccountDataCodec.checked(id(3), "PREFERENCE", buildJsonObject {
            put("version", 1); put("updated_at_ms", 900); put("track_key", id(4))
            put("title", "Song"); put("artist", JsonNull); put("rating", JsonNull)
            put("preference", "LIKED"); put("excluded_from_taste", true); put("liked_at_ms", 340)
        })
        MockWebServer().use { server ->
            server.start()
            val ack = """{"account_id":"$account","accepted":["${preference.recordId}"]}"""
            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"code":"account_request_invalid"}}"""))
            server.enqueue(MockResponse().setBody(ack))
            server.enqueue(MockResponse().setBody(ack))
            val transport = OkHttpPortableAccountDataTransport(server.url("/api/v1").toString(), profile, credentials(profile))
            transport.upload(account, listOf(preference))
            transport.upload(account, listOf(preference))
            fun sent() = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
                .getValue("records").jsonArray.single().jsonObject.getValue("document").jsonObject
            assertEquals(preference.document, sent())
            repeat(2) { assertEquals(JsonObject(preference.document - "liked_at_ms"), sent()) }
            assertTrue(transport.likeDatesOmitted)
            assertEquals(340L, preference.document.getValue("liked_at_ms").jsonPrimitive.long)
            // A new worker with no capability information probes once. The date-free
            // fallback was already acknowledged, so it must never be posted again.
            val fresh = OkHttpPortableAccountDataTransport(server.url("/api/v1").toString(), profile, credentials(profile))
            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"code":"account_request_invalid"}}"""))
            server.enqueue(MockResponse().setBody(ack))
            assertFalse(fresh.retryLikeDates(account, listOf(preference)))
            assertEquals(4, server.requestCount)
            assertEquals(preference.document, sent())
            assertTrue(fresh.retryLikeDates(account, listOf(preference)))
            assertEquals(preference.document, sent())
            server.enqueue(MockResponse().setHeader("X-AutPlay-Wave-Activity", "1")
                .setBody("""{"account_id":"$account","records":[],"cursor":null,"next":null}"""))
            server.enqueue(MockResponse().setBody(ack))
            transport.download(account, "records", PortableDataCursor("1970-01-01T00:00:00Z", id(0)))
            assertEquals("GET", server.takeRequest().method)
            assertFalse(transport.likeDatesOmitted)
            transport.upload(account, listOf(preference))
            assertEquals(preference.document, sent())
            assertFalse(transport.likeDatesOmitted)
        }
    }

    @Test fun droppingWaveActivityAloneDoesNotMarkLikeDatesForReplay(): Unit = runBlocking {
        val account = id(1)
        val profile = ServerProfileId(id(2))
        val preference = PortableAccountDataCodec.checked(id(3), "PREFERENCE", buildJsonObject {
            put("version", 1); put("updated_at_ms", 900); put("track_key", id(4))
            put("title", "Song"); put("artist", JsonNull); put("rating", JsonNull)
            put("preference", "LIKED"); put("excluded_from_taste", false); put("liked_at_ms", 340)
        })
        val listen = PortableAccountDataCodec.listening(PortableLocalListeningRow(id(6), null, id(4), null,
            null, null, 1, 0, null, false, "WAVE", "GENERAL", 2, "sleep", id(5), null, "MANUAL_NEXT"))
        MockWebServer().use { server ->
            server.start()
            val ack = """{"account_id":"$account","accepted":["${preference.recordId}","${listen.recordId}"]}"""
            val incompatible = """{"error":{"code":"account_request_invalid"}}"""
            server.enqueue(MockResponse().setResponseCode(400).setBody(incompatible))
            server.enqueue(MockResponse().setBody(ack))
            val transport = OkHttpPortableAccountDataTransport(server.url("/api/v1").toString(), profile, credentials(profile))
            transport.upload(account, listOf(preference, listen))
            assertEquals(false, transport.waveActivitySupported)
            assertFalse(transport.likeDatesOmitted)
            server.takeRequest()
            val retry = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject.getValue("records").jsonArray
            assertEquals(preference.wire(), retry[0])
            assertFalse("wave_activity" in retry[1].jsonObject.getValue("document").jsonObject)
        }
    }

    private fun credentials(profile: ServerProfileId) = object : CredentialStore {
        private val encoded = SessionCredentialEnvelopeCodec.encode(SessionCredentialEnvelope("synthetic-test-access", null, 0))
        override suspend fun read(profileId: ServerProfileId): ByteArray? =
            if (profileId == profile) encoded.copyOf() else null
        override suspend fun write(profileId: ServerProfileId, material: ByteArray) { error("Unexpected rotation") }
        override suspend fun clear(profileId: ServerProfileId) { error("Unexpected clear") }
    }

    private fun id(number: Int): String = "00000000-0000-0000-0000-%012d".format(number)
}
