package app.autplay.application.sync

import app.autplay.data.security.CredentialStore
import app.autplay.data.security.RefreshingSessionCredentials
import app.autplay.data.security.M5SessionRotationClient
import app.autplay.data.security.SessionAccess
import app.autplay.domain.ServerProfileId
import app.autplay.data.network.withAutPlayRedirectPolicy
import app.autplay.data.network.readCancellable
import app.autplay.data.security.SessionRequiredException
import java.nio.charset.StandardCharsets
import java.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.HttpUrl.Companion.toHttpUrl

/** Small typed P09 transport; it bounds page sizes and never logs bearer material or response payloads. */
class OkHttpSyncTransport(
    private val baseUrl: String,
    private val credentials: CredentialStore,
    client: OkHttpClient = OkHttpClient.Builder().callTimeout(java.time.Duration.ofSeconds(30)).build(),
    private val m5Rotation: M5SessionRotationClient? = null,
    private val beforeRequest: suspend () -> Unit = {},
    bootstrapTimeout: Duration = Duration.ofMinutes(3),
) : SyncTransport {
    private val client = client.withAutPlayRedirectPolicy()
    private val bootstrapClient = this.client.newBuilder()
        .readTimeout(bootstrapTimeout)
        .callTimeout(bootstrapTimeout)
        .build()
    private val sessionCredentials = RefreshingSessionCredentials(baseUrl, credentials, client, m5Rotation = m5Rotation, beforeRequest = beforeRequest)

    override suspend fun checkCurrentBinding() = beforeRequest()

    internal suspend fun musicResetStatus(binding: ClientEventBinding): MusicResetStatus =
        musicResetStatus(execute(binding.serverProfileId, "/account/music-reset", null).jsonObject)

    internal suspend fun startMusicReset(binding: ClientEventBinding, operation: String, expected: String?): MusicResetStatus {
        val body = buildJsonObject {
            put("operation_id", operation)
            if (expected == null) put("expected_reset_id", JsonNull) else put("expected_reset_id", expected)
        }
        return musicResetStatus(execute(binding.serverProfileId, "/account/music-reset", body.toString()).jsonObject)
    }

    internal suspend fun acknowledgeMusicReset(binding: ClientEventBinding, reset: String, epoch: String) {
        val body = buildJsonObject {
            put("reset_id", reset)
            put("journal_epoch", epoch)
        }
        val completed = musicResetStatus(execute(binding.serverProfileId, "/account/music-reset", body.toString(), put = true).jsonObject)
        check(!completed.pending && completed.id == reset) { "ACCOUNT_MUSIC_RESET_ACK_INVALID" }
    }

    private fun musicResetStatus(root: JsonObject): MusicResetStatus {
        val id = root.getValue("reset_id").jsonPrimitive.contentOrNull
        require(id == null || java.util.UUID.fromString(id).toString() == id)
        val pending = root.getValue("pending").jsonPrimitive.boolean
        require(!pending || id != null)
        return MusicResetStatus(id, pending)
    }

    override suspend fun bind(binding: ClientEventBinding) {
        val epoch = binding.journalEpoch?.value ?: error("JOURNAL_EPOCH_REQUIRED")
        val values = mapOf(
            "user_id" to binding.userId.value,
            "device_id" to binding.deviceId.value,
            "server_profile_id" to binding.serverProfileId.value,
            "journal_epoch" to epoch,
            "device_name" to (android.os.Build.MODEL ?: "Android device"),
            "platform" to "ANDROID",
            "app_version" to app.autplay.BuildConfig.VERSION_NAME,
        )
        val body = JsonObject(values.mapValues { kotlinx.serialization.json.JsonPrimitive(it.value) } +
            ("protocol_version" to kotlinx.serialization.json.JsonPrimitive(1)))
        val response = execute(binding.serverProfileId, "/devices/bind", body.toString()).jsonObject
        check(response["protocol_version"]?.jsonPrimitive?.int == 1) { "SYNC_BINDING_MISMATCH" }
        for (key in listOf("user_id", "device_id", "server_profile_id", "journal_epoch")) {
            check(response[key]?.jsonPrimitive?.content == values[key]) { "SYNC_BINDING_MISMATCH" }
        }
    }

    override suspend fun push(binding: ClientEventBinding, events: List<app.autplay.data.local.entity.OfflineJournalEventEntity>): List<SyncAck> {
        require(events.size in 1..100)
        val body = buildString {
            append("{\"protocol_version\":1,\"device_id\":\"").append(binding.deviceId.value).append("\",\"server_profile_id\":\"").append(binding.serverProfileId.value).append("\",\"journal_epoch\":\"").append(binding.journalEpoch?.value ?: error("JOURNAL_EPOCH_REQUIRED")).append("\",\"events\":[")
            events.forEachIndexed { index, event -> if (index > 0) append(','); append(eventJson(event)) }; append("]}")
        }
        val root = execute(binding.serverProfileId, "/sync/push", body).jsonObject
        return root["acks"]!!.jsonArray.map { item -> item.jsonObject.let { value ->
            val error = value["error"]?.jsonObject
            val conflict = value["conflict"] as? JsonObject
            SyncAck(value["event_id"]!!.jsonPrimitive.content, value["outcome"]!!.jsonPrimitive.content,
                error?.get("code")?.jsonPrimitive?.content, error?.get("retry_after_ms")?.jsonPrimitive?.longOrNull,
                error?.get("retryable")?.jsonPrimitive?.boolean ?: false, value["original_outcome"]?.jsonPrimitive?.contentOrNull,
                value["aggregate_type"]?.jsonPrimitive?.contentOrNull, value["aggregate_local_id"]?.jsonPrimitive?.contentOrNull,
                value["aggregate_server_id"]?.jsonPrimitive?.contentOrNull, value["server_row_version"]?.jsonPrimitive?.longOrNull,
                value["redirect"]?.jsonObject?.get("alias_server_id")?.jsonPrimitive?.contentOrNull,
                value["redirect"]?.jsonObject?.get("canonical_server_id")?.jsonPrimitive?.contentOrNull,
                (conflict?.get("server_snapshot") as? JsonObject)?.toString(),
            )
        } }
    }

    override suspend fun pull(binding: ClientEventBinding, cursor: String?): PullPage {
        val url = baseUrl.trimEnd('/').plus("/sync/pull").toHttpUrl().newBuilder()
            .addQueryParameter("protocol_version", "1").addQueryParameter("device_id", binding.deviceId.value)
            .addQueryParameter("server_profile_id", binding.serverProfileId.value).addQueryParameter("journal_epoch", binding.journalEpoch?.value ?: error("JOURNAL_EPOCH_REQUIRED"))
            .addQueryParameter("limit", PULL_BATCH_LIMIT.toString())
            .addQueryParameter("catalog_projection_version", "1")
            .addQueryParameter("capabilities", "$CATALOG_ARTIST_ID_CAPABILITY,CATALOG_EDITION_V1,PERSONAL_LIBRARY_V1,PERSONAL_LIBRARY_V2")
            .apply { cursor?.let { addQueryParameter("cursor", it) } }.build()
        val root = execute(binding.serverProfileId, url.toString(), null).jsonObject
        return PullPage(root["next_cursor"]!!.jsonPrimitive.content, root["has_more"]!!.jsonPrimitive.boolean, events(root["events"]!!.jsonArray), root["personal_library_version"]?.jsonPrimitive?.int ?: 0)
    }

    override suspend fun bootstrap(binding: ClientEventBinding, snapshotId: String?, pageToken: String?, pendingCount: Int): BootstrapPage {
        require(pendingCount in 0..100_000)
        val payload = "{\"protocol_version\":1,\"device_id\":\"${binding.deviceId.value}\",\"server_profile_id\":\"${binding.serverProfileId.value}\",\"journal_epoch\":\"${binding.journalEpoch?.value ?: error("JOURNAL_EPOCH_REQUIRED")}\",\"reason\":\"FIRST_SYNC\",\"snapshot_id\":${snapshotId?.let { "\"$it\"" } ?: "null"},\"page_token\":${pageToken?.let { "\"$it\"" } ?: "null"},\"pending_local_event_count\":$pendingCount,\"catalog_projection_version\":1,\"capabilities\":[\"$CATALOG_ARTIST_ID_CAPABILITY\",\"CATALOG_EDITION_V1\",\"PERSONAL_LIBRARY_V1\",\"PERSONAL_LIBRARY_V2\"]}"
        val root = execute(
            binding.serverProfileId,
            "/sync/bootstrap",
            payload,
            requestClient = bootstrapClient,
        ).jsonObject
        val snapshot = root["snapshot_id"]!!.jsonPrimitive.content
        val aggregates = root["aggregates"]?.jsonArray.orEmpty().map { item -> item.jsonObject.let { value ->
            val type = value["aggregate_type"]!!.jsonPrimitive.content
            RemoteEvent(value["aggregate_server_id"]!!.jsonPrimitive.content, 0, eventTypeFor(type), 1, value["payload"]!!.toString(), type, value["aggregate_server_id"]!!.jsonPrimitive.content, value["server_row_version"]!!.jsonPrimitive.long, "UPSERT")
        } }
        val tombstones = root["tombstones"]?.jsonArray.orEmpty().map { item -> item.jsonObject.let { value ->
            val type = value["aggregate_type"]!!.jsonPrimitive.content; val id = value["aggregate_server_id"]!!.jsonPrimitive.content
            RemoteEvent(value["tombstone_id"]!!.jsonPrimitive.content, 0, "AGGREGATE_DELETED", 1, "{}", type, id, null, "DELETE", value["tombstone_id"]!!.jsonPrimitive.content, instantMs(value["retain_until"]!!.jsonPrimitive.content))
        } }
        val redirects = root["redirects"]?.jsonArray.orEmpty().map { item -> item.jsonObject.let { value ->
            val type = value["aggregate_type"]!!.jsonPrimitive.content; val alias = value["alias_server_id"]!!.jsonPrimitive.content
            RemoteEvent(alias, 0, "AGGREGATE_REDIRECT", 1, "{}", type, alias, null, "REDIRECT", null, null, value["canonical_server_id"]!!.jsonPrimitive.content)
        } }
        val items = aggregates + tombstones + redirects
        return BootstrapPage(snapshot, root["next_page_token"]?.jsonPrimitive?.contentOrNull, root["snapshot_cursor"]?.jsonPrimitive?.contentOrNull, root["has_more"]!!.jsonPrimitive.boolean, items, root["personal_library_version"]?.jsonPrimitive?.int ?: 0)
    }

    private suspend fun execute(
        profileId: ServerProfileId,
        path: String,
        body: String?,
        requestClient: OkHttpClient = client,
        put: Boolean = false,
    ) = withContext(Dispatchers.IO) {
        val url = if (path.startsWith("http")) path else baseUrl.trimEnd('/') + path
        beforeRequest()
        var access = sessionCredentials.access(profileId)
        try {
            var result = executeOnce(requestClient, url, body, access, put)
            if (result.first == 401) {
                val rejectedGeneration = access.generation
                access.close()
                beforeRequest()
                access = sessionCredentials.refreshAfterRejection(profileId, rejectedGeneration)
                result = executeOnce(requestClient, url, body, access, put)
            }
            val (status, text) = result
            checkCurrentBinding()
            if (status == 401) throw SessionRequiredException()
            val errorCode = if (status in 400..499) runCatching {
                val root = Json.parseToJsonElement(text).jsonObject
                (root["error"]?.jsonObject ?: root)["code"]?.jsonPrimitive?.content
            }.getOrNull() else null
            if (status == 409 && errorCode == "account_music_reset_required") throw MusicResetRequiredException()
            // A device epoch conflict cannot be fixed by retrying the same bind or
            // throwing away a pull cursor. Keep this distinct from cursor expiry.
            if (status == 409 && errorCode == "DEVICE_RESET_REQUIRED") error("DEVICE_RESET_REQUIRED")
            if (status == 410 || (status == 409 && errorCode == "CURSOR_INVALID")) throw InvalidCursorException()
            if (status == 422 && path == "/sync/bootstrap" && errorCode == "bootstrap_snapshot_invalid") {
                throw InvalidBootstrapSnapshotException()
            }
            if (status !in 200..299) throw IllegalStateException("SYNC_HTTP_$status")
            Json.parseToJsonElement(text)
        } finally {
            access.close()
        }
    }

    private suspend fun executeOnce(
        requestClient: OkHttpClient,
        url: String,
        body: String?,
        access: SessionAccess,
        put: Boolean,
    ): Pair<Int, String> {
        beforeRequest()
        val builder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${access.token.toString(StandardCharsets.UTF_8)}")
        if (body == null) builder.get()
        else builder.method(if (put) "PUT" else "POST", body.toRequestBody("application/json".toMediaType()))
        return requestClient.newCall(builder.build()).readCancellable { response ->
            val source = response.body.source()
            check(!source.request(MAX_RESPONSE_BYTES + 1)) { "SYNC_RESPONSE_TOO_LARGE" }
            response.code to source.readUtf8()
        }
    }

    private fun events(items: JsonArray) = items.map { item -> item.jsonObject.let { value -> RemoteEvent(value["event_id"]!!.jsonPrimitive.content, value["server_sequence"]!!.jsonPrimitive.long, value["event_type"]!!.jsonPrimitive.content, value["schema_version"]!!.jsonPrimitive.int, value["payload"]!!.toString(), value["aggregate_type"]!!.jsonPrimitive.content, value["aggregate_server_id"]?.jsonPrimitive?.contentOrNull, value["server_row_version"]?.jsonPrimitive?.longOrNull, value["operation"]!!.jsonPrimitive.content, value["tombstone"]?.jsonObject?.get("tombstone_id")?.jsonPrimitive?.content, value["tombstone"]?.jsonObject?.get("retain_until")?.jsonPrimitive?.contentOrNull?.let(::instantMs), value["redirect"]?.jsonObject?.get("canonical_server_id")?.jsonPrimitive?.content, value["created_at"]?.jsonPrimitive?.contentOrNull?.let(::instantMs)) } }
    private fun eventTypeFor(type: String) = when (type) {
        "USER_TRACK_PREFERENCE" -> "USER_TRACK_PREFERENCE_SET"
        "USER_TRACK_REF" -> "USER_TRACK_REF_CREATED"
        "LIBRARY_ENTRY" -> "LIBRARY_ENTRY_UPSERTED"
        "PLAYLIST" -> "PLAYLIST_CREATED"
        "PLAYLIST_ENTRY" -> "PLAYLIST_ENTRY_UPSERTED"
        "EDITION_TRACK" -> "CATALOG_EDITION_TRACK_UPSERTED"
        "ARTIST" -> "CATALOG_ARTIST_UPSERTED"
        "ARTIST_CREDIT" -> "CATALOG_ARTIST_CREDIT_UPSERTED"
        "RECORDING_ARTIST_CREDIT" -> "CATALOG_RECORDING_CREDIT_LINK_UPSERTED"
        "RELEASE_ARTIST_CREDIT" -> "CATALOG_RELEASE_CREDIT_LINK_UPSERTED"
        else -> "BOOTSTRAP_UNKNOWN"
    }
    private fun instantMs(value: String): Long = java.time.Instant.parse(value).toEpochMilli()
    private fun eventJson(e: app.autplay.data.local.entity.OfflineJournalEventEntity) = "{\"event_id\":\"${e.eventId}\",\"idempotency_key\":\"${e.idempotencyKey}\",\"user_id\":\"${e.userId}\",\"device_id\":\"${e.deviceId}\",\"server_profile_id\":\"${e.serverProfileId}\",\"device_sequence\":${e.deviceSequence},\"event_type\":\"${e.eventType}\",\"schema_version\":${e.schemaVersion},\"aggregate_type\":\"${e.aggregateType}\",\"aggregate_local_id\":\"${e.aggregateLocalId}\",\"aggregate_server_id\":${e.aggregateServerId?.let { "\"$it\"" } ?: "null"},\"base_server_row_version\":${e.baseServerRowVersion ?: "null"},\"occurred_at\":\"${java.time.Instant.ofEpochMilli(e.occurredAtMs)}\",\"payload\":${e.payloadJson},\"request_hash\":\"${e.requestHash.joinToString("") { "%02x".format(it) }}\"}"

    private companion object {
        const val MAX_RESPONSE_BYTES = 2L * 1024 * 1024
        const val CATALOG_ARTIST_ID_CAPABILITY = "CATALOG_ARTIST_ID_V1"
    }
}
