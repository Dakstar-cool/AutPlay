package app.autplay.application.portableaccount

import app.autplay.data.network.readCancellable
import app.autplay.application.profilepairing.isUnavailableStatus
import app.autplay.data.network.withAutPlayRedirectPolicy
import app.autplay.data.security.CredentialStore
import app.autplay.data.security.M5SessionRotationClient
import app.autplay.data.security.RefreshingSessionCredentials
import app.autplay.domain.ServerProfileId
import java.nio.ByteBuffer
import java.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.erdtman.jcs.JsonCanonicalizer

class PortableAccountServerException(val status: Int, val code: String) : IllegalArgumentException(code)

/** Bounded transport. Trust and account correspondence are checked by the caller before signing. */
class PortableAccountPort(
    private val apiBaseUrl: String,
    credentials: CredentialStore,
    rotation: M5SessionRotationClient? = null,
    client: OkHttpClient = OkHttpClient(),
) {
    private val client = client.newBuilder().cache(null).callTimeout(Duration.ofSeconds(30)).build().withAutPlayRedirectPolicy()
    private val sessions = RefreshingSessionCredentials(apiBaseUrl, credentials, this.client, m5Rotation = rotation)

    suspend fun request(path: String, body: JsonObject?, profile: ServerProfileId? = null,
        checkBinding: suspend () -> Unit = {}): JsonObject = withContext(Dispatchers.IO) {
        require(path.startsWith("/portable-accounts/") && path.length < 150)
        if (profile == null) return@withContext fetch(path, body, null).let { (code, result) -> checked(code, result) }
        var access = sessions.access(profile)
        try {
            checkBinding()
            var response = fetch(path, body, access.token)
            if (response.first == 401) {
                checkBinding()
                val generation = access.generation
                access.close()
                access = sessions.refreshAfterRejection(profile, generation)
                checkBinding()
                response = fetch(path, body, access.token)
            }
            checked(response.first, response.second)
        } finally { access.close() }
    }

    private fun checked(code: Int, result: JsonObject): JsonObject {
        if (code !in 200..299) {
            val error = result["error"] as? JsonObject
            val value = (error?.get("code") as? JsonPrimitive)?.content ?: "account_server_unavailable"
            throw PortableAccountServerException(code,
                value.takeIf { Regex("[a-z][a-z0-9_]{1,80}").matches(it) } ?: "account_server_unavailable")
        }
        return result
    }

    private suspend fun fetch(path: String, body: JsonObject?, token: ByteArray?): Pair<Int, JsonObject> {
        val request = Request.Builder().url(apiBaseUrl.trimEnd('/') + path)
            .header("Accept", "application/json").header("Cache-Control", "no-store").header("Pragma", "no-cache")
        token?.let { request.header("Authorization", "Bearer " + it.toString(Charsets.UTF_8)) }
        if (body == null) request.get() else {
            val bytes = canonicalAccountRequest(body)
            require(bytes.size <= 16_384)
            request.post(bytes.toRequestBody("application/json".toMediaType()))
        }
        return client.newCall(request.build()).readCancellable { response ->
            // Current-profile reads only need the status on failure. Empty gateway replies must
            // preserve the HTTP classification and the normal 401 session refresh.
            if (path == "/portable-accounts/current" && !response.isSuccessful) {
                return@readCancellable response.code to JsonObject(emptyMap())
            }
            // A gateway can return HTML or an empty body when the old server is down.
            if (path in setOf("/portable-accounts/reauth-challenge", "/portable-accounts/register-challenge",
                    "/portable-accounts/login-challenge", "/portable-accounts/complete") && response.code.isUnavailableStatus()) {
                throw PortableAccountServerException(response.code, "server_unavailable")
            }
            val bytes = try {
                val source = response.body.source()
                require(!source.request(16_385)) { "ACCOUNT_RESPONSE_INVALID" }
                source.readByteArray()
            } catch (failure: java.io.IOException) {
                // A timeout reading a rejection must not turn it into permission to defer logout.
                if (path == "/portable-accounts/reauth-challenge" && !response.isSuccessful) {
                    throw PortableAccountServerException(response.code, "account_response_invalid")
                }
                throw failure
            }
            try {
                require(bytes.size in 2..16_384)
                val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
                JsonCanonicalizer(text)
                response.code to Json.parseToJsonElement(text).jsonObject
            } finally { bytes.fill(0) }
        }
    }
}

internal fun canonicalAccountRequest(body: JsonObject): ByteArray = JsonCanonicalizer(body.toString()).encodedString.toByteArray(Charsets.UTF_8)
