package app.autplay.application.portableaccount

import app.autplay.data.network.readCancellable
import app.autplay.data.network.withAutPlayRedirectPolicy
import app.autplay.data.security.CredentialStore
import app.autplay.data.security.M5SessionRotationClient
import app.autplay.data.security.RefreshingSessionCredentials
import app.autplay.domain.ServerProfileId
import java.io.IOException
import java.nio.ByteBuffer
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.erdtman.jcs.JsonCanonicalizer

data class PortableDataCursor(val time: String, val id: String)
data class PortableDataPage(
    val accountId: String,
    val records: List<PortableDataRecord>,
    val cursor: PortableDataCursor?,
    val next: PortableDataCursor?,
    val requestedAfter: PortableDataCursor? = null,
)

interface PortableAccountDataTransport {
    val artistExclusionsSupported: Boolean? get() = false
    // Older transports may only replay the original sources.
    suspend fun uploadExclusions(accountId: String, records: List<PortableDataRecord>): List<PortableDataRecord> =
        throw PortableAccountDataException("account_request_invalid")
    val waveActivitySupported: Boolean? get() = null
    val momentsSupported: Boolean? get() = false
    val likeDatesOmitted: Boolean get() = false
    suspend fun upload(accountId: String, records: List<PortableDataRecord>)
    suspend fun retryLikeDates(accountId: String, records: List<PortableDataRecord>): Boolean {
        upload(accountId, records)
        return !likeDatesOmitted
    }
    suspend fun download(accountId: String, source: String, after: PortableDataCursor): PortableDataPage
}

/** Error contains a stable code only; HTTP bodies and account metadata are never diagnostic text. */
class PortableAccountDataException(val code: String, val transient: Boolean = false) : IOException(code)

class OkHttpPortableAccountDataTransport(
    apiBaseUrl: String,
    private val profileId: ServerProfileId,
    credentials: CredentialStore,
    rotation: M5SessionRotationClient? = null,
    client: OkHttpClient = OkHttpClient(),
    private val beforeRequest: suspend () -> Unit = {},
) : PortableAccountDataTransport {
    private val client = client.newBuilder().cache(null).callTimeout(Duration.ofSeconds(20)).build().withAutPlayRedirectPolicy()
    private val sessions = RefreshingSessionCredentials(apiBaseUrl, credentials, this.client, m5Rotation = rotation)
    private val endpoint = (apiBaseUrl.trimEnd('/') + "/portable-accounts/records").toHttpUrl()

    @Volatile override var likeDatesOmitted = false
        private set
    @Volatile override var momentsSupported: Boolean? = null
        private set
    @Volatile override var artistExclusionsSupported: Boolean? = null
        private set
    @Volatile private var exclusionResetId: String? = null
    @Volatile override var waveActivitySupported: Boolean? = null
        private set

    override suspend fun upload(accountId: String, records: List<PortableDataRecord>) {
        require(records.none { it.kind == PortableAccountDataCodec.ARTIST_EXCLUSION })
        uploadRecords(accountId, records, retryDates = false)
    }

    override suspend fun uploadExclusions(
        accountId: String, records: List<PortableDataRecord>,
    ): List<PortableDataRecord> {
        check(artistExclusionsSupported == true) { "ACCOUNT_DATA_CAPABILITY_REQUIRED" }
        require(records.size in 1..PortableAccountDataCodec.PAGE_SIZE)
        PortableAccountDataCodec.uuid(accountId)
        val sent = records.associateBy { it.recordId }
        require(sent.size == records.size)
        val builder = Request.Builder().url(endpoint)
        exclusionResetId?.let { builder.header(EXCLUSION_RESET_HEADER, it) }
        val result = request(builder, buildJsonObject {
            put("account_id", accountId)
            put("records", JsonArray(records.map {
                require(it.kind == PortableAccountDataCodec.ARTIST_EXCLUSION)
                PortableAccountDataCodec.decode(it.wire()).wire()
            }))
        })
        val key = PortableAccountDataCodec.EXCLUSIONS_SOURCE
        require(result.keys == setOf("account_id", "accepted", key) &&
            result["account_id"] == JsonPrimitive(accountId)) { "ACCOUNT_DATA_RESPONSE_INVALID" }
        val accepted = result.getValue("accepted").jsonArray.map { it.jsonPrimitive.content }
        val winners = result.getValue(key).jsonArray.map { PortableAccountDataCodec.decode(it.jsonObject) }
        require(accepted.size == sent.size && accepted.toSet() == sent.keys &&
            winners.size == sent.size && winners.map { it.recordId }.toSet() == sent.keys &&
            winners.all { PortableAccountDataCodec.merge(sent.getValue(it.recordId), it) == it }
        ) { "ACCOUNT_DATA_RESPONSE_INVALID" }
        return winners
    }

    override suspend fun retryLikeDates(accountId: String, records: List<PortableDataRecord>): Boolean {
        require(records.all { it.kind == "PREFERENCE" && "liked_at_ms" in it.document })
        if (likeDatesOmitted) return false
        return try {
            // The old server already accepted the undated preferences. A second stripped
            // POST cannot help and must never count as a successful date replay.
            uploadRecords(accountId, records, retryDates = true)
            true
        } catch (error: PortableAccountDataException) {
            if (error.transient || error.code != "account_request_invalid") throw error
            false
        }
    }

    private suspend fun uploadRecords(accountId: String, records: List<PortableDataRecord>, retryDates: Boolean) {
        PortableAccountDataCodec.uuid(accountId); require(records.size in 1..32)
        val checked = records.map { PortableAccountDataCodec.decode(it.wire()) }
        val moments = checked.any { PortableAccountDataCodec.isMoment(it.kind) }
        if (moments) require(momentsSupported == true && checked.all { PortableAccountDataCodec.isMoment(it.kind) })
        suspend fun post(): JsonObject {
            val body = buildJsonObject {
                put("account_id", accountId)
                put("records", JsonArray(checked.map { record ->
                    val omitted = when {
                        waveActivitySupported == false && record.kind == "LISTENING" -> "wave_activity"
                        !retryDates && likeDatesOmitted && record.kind == "PREFERENCE" -> "liked_at_ms"
                        else -> null
                    }
                    if (omitted == null) record.wire() else record.copy(document = JsonObject(record.document - omitted)).wire()
                }))
            }
            return request(Request.Builder().url(endpoint), body)
        }
        // A rejected request commits nothing. Drop at most one optional field per retry,
        // keeping like dates when a server understands them but predates wave activity.
        suspend fun postCompatible(): JsonObject {
            for (attempt in 0..2) {
                try {
                    return post()
                } catch (error: PortableAccountDataException) {
                    if (error.transient || error.code != "account_request_invalid" || attempt == 2) throw error
                    when {
                        waveActivitySupported == null && checked.any { "wave_activity" in it.document } -> waveActivitySupported = false
                        !likeDatesOmitted && checked.any { "liked_at_ms" in it.document } -> likeDatesOmitted = true
                        else -> throw error
                    }
                }
            }
            error("ACCOUNT_DATA_RESPONSE_INVALID")
        }
        val result = if (retryDates) post() else postCompatible()
        require(result.keys == setOf("account_id", "accepted") && result["account_id"]?.jsonPrimitive?.content == accountId) { "ACCOUNT_DATA_RESPONSE_INVALID" }
        val accepted = result["accepted"] as? JsonArray ?: error("ACCOUNT_DATA_RESPONSE_INVALID")
        require(accepted.size == records.size) { "ACCOUNT_DATA_RESPONSE_INVALID" }
        // The server may acknowledge a preexisting logical ID when an alias joins two copies.
        accepted.forEach { PortableAccountDataCodec.uuid(it.jsonPrimitive.content) }
        if (moments) require(accepted.map { it.jsonPrimitive.content }.sorted() == checked.map { it.recordId }.sorted()) {
            "ACCOUNT_DATA_RESPONSE_INVALID"
        }
    }

    override suspend fun download(accountId: String, source: String, after: PortableDataCursor): PortableDataPage {
        PortableAccountDataCodec.uuid(accountId)
        val moments = source == PortableAccountDataCodec.MOMENTS_SOURCE
        val exclusions = source == PortableAccountDataCodec.EXCLUSIONS_SOURCE
        require(source in PortableAccountDataCodec.sources || source == PortableAccountDataCodec.ARTIST_PREFERENCES_SOURCE ||
            moments || exclusions)
        validateCursor(after)
        val url = endpoint.newBuilder().addQueryParameter("source", source).addQueryParameter("after_time", after.time).addQueryParameter("after_id", after.id).build()
        val result = request(Request.Builder().url(url).header("X-AutPlay-Liked-At-Ms", "1")
            .header("X-AutPlay-Wave-Activity", "1").header("X-AutPlay-Wave-Mixes", "1")
            .header("X-AutPlay-Wave-Contexts", "1"), null)
        if ((moments && momentsSupported != true) || (exclusions && artistExclusionsSupported != true))
            throw PortableAccountDataException("account_request_invalid")
        return decodePage(accountId, result, after).also { page ->
            require(page.records.all { PortableAccountDataCodec.accepts(source, it.kind) }) {
                "ACCOUNT_DATA_RESPONSE_INVALID"
            }
        }
    }

    private suspend fun request(builder: Request.Builder, body: JsonObject?): JsonObject = withContext(Dispatchers.IO) {
        beforeRequest()
        var access = sessions.access(profileId)
        try {
            var response = fetch(builder, body, access.token)
            if (response.first == 401) {
                val generation = access.generation; access.close()
                beforeRequest(); access = sessions.refreshAfterRejection(profileId, generation)
                response = fetch(builder, body, access.token)
            }
            beforeRequest()
            val (status, result) = response
            if (status !in 200..299) {
                val raw = ((result["error"] as? JsonObject)?.get("code") as? JsonPrimitive)?.content
                val code = raw?.takeIf { Regex("[a-z][a-z0-9_]{1,80}").matches(it) } ?: "account_data_server_unavailable"
                throw PortableAccountDataException(code, status == 429 || status >= 500)
            }
            result
        } finally { access.close() }
    }

    private suspend fun fetch(builder: Request.Builder, body: JsonObject?, token: ByteArray): Pair<Int, JsonObject> {
        beforeRequest()
        builder.header("Accept", "application/json").header("Cache-Control", "no-store").header("Pragma", "no-cache")
            .header("Authorization", "Bearer " + token.toString(Charsets.UTF_8))
        if (body == null) builder.get() else {
            val bytes = canonicalAccountRequest(body)
            require(bytes.size <= PortableAccountDataCodec.MAX_PAYLOAD_BYTES) { "ACCOUNT_DATA_LIMIT_REACHED" }
            builder.post(bytes.toRequestBody("application/json".toMediaType()))
        }
        return client.newCall(builder.build()).readCancellable { response ->
            if (body == null && response.isSuccessful) {
                momentsSupported = response.header("X-AutPlay-Moments") == "1"
                val supported = response.header("X-AutPlay-Artist-Exclusions") == "1"
                val reset = response.header(EXCLUSION_RESET_HEADER)?.let { PortableAccountDataCodec.uuid(it) }
                // Do not re-stamp pending edits with a new generation during an in-flight pass.
                if (artistExclusionsSupported == true && supported && reset != exclusionResetId) {
                    throw PortableAccountDataException("account_music_reset_required")
                }
                exclusionResetId = reset
                artistExclusionsSupported = supported
                val waves = response.header("X-AutPlay-Wave-Activity") == "1"
                // The first Sona with wave activity also accepts dates. Probe again after
                // an upgrade, but only acknowledge the retry after its unstripped POST.
                if (waves && waveActivitySupported != true) likeDatesOmitted = false
                waveActivitySupported = waves
            }
            val source = response.body.source()
            require(!source.request(PortableAccountDataCodec.MAX_PAYLOAD_BYTES.toLong() + 1)) { "ACCOUNT_DATA_RESPONSE_INVALID" }
            val bytes = source.readByteArray()
            try {
                require(bytes.size in 2..PortableAccountDataCodec.MAX_PAYLOAD_BYTES) { "ACCOUNT_DATA_RESPONSE_INVALID" }
                val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
                JsonCanonicalizer(text)
                response.code to Json.parseToJsonElement(text).jsonObject
            } finally { bytes.fill(0) }
        }
    }

    companion object {
        private const val EXCLUSION_RESET_HEADER = "X-AutPlay-Artist-Exclusions-Reset"

        fun decodePage(accountId: String, result: JsonObject, after: PortableDataCursor): PortableDataPage {
            require(result.keys == setOf("account_id", "records", "cursor", "next") && result["account_id"]?.jsonPrimitive?.content == accountId) { "ACCOUNT_DATA_RESPONSE_INVALID" }
            val records = (result["records"] as? JsonArray)?.map { PortableAccountDataCodec.decode(it.jsonObject) } ?: error("ACCOUNT_DATA_RESPONSE_INVALID")
            // Legacy history can contain both raw aliases of a single portable logical record.
            // Keep its raw-source cursor and merge the repeated logical IDs transactionally.
            require(records.size <= 32) { "ACCOUNT_DATA_RESPONSE_INVALID" }
            fun cursor(key: String): PortableDataCursor? {
                if (result[key] == JsonNull) return null
                val c = result[key] as? JsonObject ?: error("ACCOUNT_DATA_RESPONSE_INVALID")
                require(c.keys == setOf("time", "id")) { "ACCOUNT_DATA_RESPONSE_INVALID" }
                return PortableDataCursor(c["time"]!!.jsonPrimitive.content, c["id"]!!.jsonPrimitive.content).also(::validateCursor)
            }
            val cursor = cursor("cursor"); val next = cursor("next")
            require((records.isEmpty()) == (cursor == null) && (next == null || records.size == 32 && next == cursor)) { "ACCOUNT_DATA_RESPONSE_INVALID" }
            cursor?.let {
                val comparison = Instant.parse(it.time).compareTo(Instant.parse(after.time))
                require(comparison > 0 || comparison == 0 && it.id > after.id) { "ACCOUNT_DATA_CURSOR_INVALID" }
            }
            return PortableDataPage(accountId, records, cursor, next, after)
        }

        private fun validateCursor(cursor: PortableDataCursor) {
            require(cursor.time.length in 20..40) { "ACCOUNT_DATA_CURSOR_INVALID" }
            Instant.parse(cursor.time); PortableAccountDataCodec.uuid(cursor.id)
        }
    }
}
