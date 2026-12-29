package app.autplay.application.portableaccount

import app.autplay.application.profilepairing.OriginNormalizer
import app.autplay.application.profilepairing.requireCanonicalUuid
import app.autplay.application.selfpairing.SelfPairingJson
import app.autplay.data.network.readCancellable
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** The signed command is the only authority sent to the old origin. Never consult the active profile. */
internal class DeferredLogoutTransport(private val allowUnsafeDevelopmentHttp: Boolean = false) {
    suspend fun deliver(origin: String, payload: JsonObject): Boolean = try {
        currentCoroutineContext().ensureActive()
        val server = OriginNormalizer.normalize(origin, allowUnsafeDevelopmentHttp)
        require(payload.keys == setOf("request", "proof", "device_signature_b64url"))
        val command = requireNotNull(payload["request"] as? JsonObject)
        require(command.string("action") == "LOGOUT_DEFERRED")
        val operation = command.string("operation_id").also(::requireCanonicalUuid)
        val body = payload.toString().toByteArray(Charsets.UTF_8)
        require(body.size <= 2048)
        val request = Request.Builder()
            .url("$server/api/v1/account/sessions/deferred-logout")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .header("Pragma", "no-cache")
            .post(body.toRequestBody(JSON))
            .build()
        client.newCall(request).readCancellable { response ->
            if (!response.isSuccessful) return@readCancellable false
            val source = response.body.source()
            if (source.request(LIMIT + 1L)) return@readCancellable false
            val receipt = SelfPairingJson.parse(source.readByteArray(), LIMIT)
            require(receipt.keys == setOf("contract_version", "schema_version", "operation_id", "outcome", "terminal_at"))
            require(receipt["contract_version"] == JsonPrimitive("v1") && receipt["schema_version"] == JsonPrimitive(1))
            require(receipt.string("operation_id") == operation)
            Instant.parse(receipt.string("terminal_at"))
            receipt.string("outcome") in setOf("APPLIED", "ALREADY_TERMINAL")
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private companion object {
        const val LIMIT = 4096
        val JSON = "application/json".toMediaType()

        // Separate pool and dispatcher. In particular, do not inherit Sona's session interceptors.
        val client = OkHttpClient.Builder()
            .cookieJar(CookieJar.NO_COOKIES)
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(Duration.ofSeconds(20))
            .build()
    }
}
