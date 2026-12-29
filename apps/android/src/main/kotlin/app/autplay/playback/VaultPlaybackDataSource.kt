package app.autplay.playback

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.HttpUtil
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import app.autplay.data.security.AndroidKeystoreCredentialStore
import app.autplay.data.security.AndroidM5DeviceKeyStore
import app.autplay.data.security.CredentialStore
import app.autplay.data.security.RefreshingSessionCredentials
import app.autplay.data.security.M5SessionRotationClient
import app.autplay.data.security.M5RotationContext
import app.autplay.data.security.M5RotationContextResolver
import app.autplay.data.security.SessionCredentialEnvelope
import app.autplay.data.settings.NonSecretSettingsStore
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.ServerProfileId
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONException
import org.json.JSONObject

data class VaultAuthorization(
    val streamUri: Uri,
    val accessToken: String,
    val generation: Long,
    val apiBaseUrl: String? = null,
    val accountBinding: String? = null,
)

interface VaultAuthorizationProvider {
    /** A rejected generation triggers at most one single-flight refresh before returning. */
    fun authorize(profileId: ServerProfileId, audioVariantId: String, rejectedGeneration: Long? = null): VaultAuthorization?
}

/** Reads encrypted credentials and rotates refresh tokens without exposing them to logs or Room. */
class RefreshingVaultAuthorizationProvider(
    private val settings: NonSecretSettingsStore,
    private val credentials: CredentialStore,
    private val m5Rotation: M5SessionRotationClient? = null,
) : VaultAuthorizationProvider {
    override fun authorize(
        profileId: ServerProfileId,
        audioVariantId: String,
        rejectedGeneration: Long?,
    ): VaultAuthorization? = runBlocking(Dispatchers.IO) {
        val configured = settings.settings.first()
        if (configured.activeServerProfileId != profileId) return@runBlocking null
        val apiBaseUrl = configured.serverBaseUrl ?: return@runBlocking null
        val streamBaseUrl = configured.streamBaseUrl ?: return@runBlocking null
        val session = RefreshingSessionCredentials(apiBaseUrl.trimEnd('/') + "/api/v1", credentials, m5Rotation = m5Rotation)
        val access = try {
            if (rejectedGeneration == null) session.access(profileId)
            else session.refreshAfterRejection(profileId, rejectedGeneration)
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: IOException) {
            // M5 can safely retry its idempotent pending rotation after transport failure.
            // Legacy uncertain rotation remains SessionRequiredException and fails closed.
            throw VaultAuthorizationTransportException(error)
        } catch (_: Exception) {
            return@runBlocking null
        }
        VaultAuthorization(
            streamUri = (streamBaseUrl.trimEnd('/') + "/api/v1/stream/audio-variants/" + audioVariantId).toUri(),
            accessToken = access.token.toString(StandardCharsets.UTF_8),
            generation = access.generation,
            apiBaseUrl = apiBaseUrl,
            accountBinding = configured.deviceId?.let { device ->
                configured.activeUserId?.let { user ->
                    listOf(user.value, device.value, configured.m5Binding?.bindingCommitId.orEmpty()).joinToString("/")
                }
            },
        ).also {
            access.close()
        }
    }
}

/** Resolves the synthetic stable Vault URI at every open and retries one rejected generation. */
@UnstableApi
class VaultPlaybackDataSource(
    private val upstreamFactory: HttpDataSource.Factory,
    private val authorizationProvider: VaultAuthorizationProvider,
    private val playbackContext: Context? = null,
    private val downloadIntentId: String? = null,
) : DataSource {
    private var admission: VaultPlaybackAdmission.Lease? = null
    private val transferListeners = mutableListOf<TransferListener>()
    private var delegate: HttpDataSource? = null
    private var openedSpec: DataSpec? = null
    private var remaining = C.LENGTH_UNSET.toLong()
    private var partialRead = false

    override fun addTransferListener(transferListener: TransferListener) {
        transferListeners += transferListener
        delegate?.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val stable = parseStableUri(dataSpec.uri)
        val first = authorizationProvider.authorize(stable.profileId, stable.audioVariantId)
            ?: throw VaultAuthorizationUnavailableException()
        return tryOpen(dataSpec, first, allowRefresh = true, stable = stable)
    }

    private fun tryOpen(
        original: DataSpec,
        authorization: VaultAuthorization,
        allowRefresh: Boolean,
        stable: StableVaultReference,
        required: HttpDataSource.InvalidResponseCodeException? = null,
    ): Long {
        val early = upstreamFactory as? EarlyStreamHttp
        val prepared = if (playbackContext != null && downloadIntentId == null &&
            original.httpMethod == DataSpec.HTTP_METHOD_GET
        ) {
            // The one-shot cold start and ordinary playback share compatibility
            // evidence. Keep the all-opens experiment, prefixes and Opus separate.
            val reuse = required == null && (early == null || early.coldStart) &&
                original.httpBody == null && original.uri.query == null &&
                (original.position > 0L || original.length == C.LENGTH_UNSET.toLong()) &&
                original.httpRequestHeaders.keys.all { it.equals("Icy-MetaData", true) || it.equals("If-Range", true) }
            VaultPlaybackAdmission.prepareOpen(
                playbackContext, stable.profileId.value, stable.audioVariantId, authorization, reuseLegacy = reuse,
            )
        } else null

        fun headers() = admission?.headers.orEmpty() + ("Authorization" to "Bearer ${authorization.accessToken}")

        fun acquire() {
            if (playbackContext != null && original.httpMethod == DataSpec.HTTP_METHOD_GET) {
                admission = if (downloadIntentId == null) {
                    prepared?.invoke()
                } else {
                    VaultPlaybackAdmission.openTransfer(
                        playbackContext, stable.profileId.value,
                        authorization.apiBaseUrl ?: throw VaultAuthorizationUnavailableException(),
                        authorization.accountBinding ?: throw VaultAuthorizationUnavailableException(),
                        authorization.accessToken, VaultPlaybackAdmission.Purpose.DOWNLOAD_INTENT,
                        downloadIntentId, stable.audioVariantId,
                    )
                }
            }
        }

        fun openSource(factory: HttpDataSource.Factory, extra: Map<String, String>): Long {
            val source = factory.createDataSource()
            delegate = source
            transferListeners.forEach(source::addTransferListener)
            val request = original.buildUpon()
                .setUri(authorization.streamUri)
                .setHttpRequestHeaders(original.httpRequestHeaders + extra)
                .build()
            // CacheDataSource persists getUri() as redirect metadata. Keep the authenticated
            // origin runtime-only, and expose the same stable identity on cache hits and misses.
            return source.open(request).also { length ->
                openedSpec = original
                remaining = promisedBytes(original, source, length)
                prepared?.confirm(source.responseCode)
            }
        }

        fun validate() {
            // Re-read the active profile and credentials after both waits. The comparison
            // covers both origins, device/user binding, token and credential generation.
            if (authorizationProvider.authorize(stable.profileId, stable.audioVariantId) != authorization) {
                throw VaultAuthorizationUnavailableException()
            }
        }

        return try {
            if (required == null && early != null && early.claimOpen() && prepared != null &&
                early.eligible(original, authorization, stable.audioVariantId)
            ) {
                var resolved = false
                val connection = early.connect({
                    // A confirmed legacy window resolves immediately. Every outcome
                    // still passes through the same post-connect identity check.
                    admission = prepared()
                    resolved = true
                    headers()
                }, ::validate)
                try {
                    openSource(OkHttpDataSource.Factory(connection), emptyMap())
                } catch (error: IOException) {
                    // Preserve the exact admission error across Media3's exception wrapping.
                    connection.rejection?.let { throw it }
                    if (!resolved || !connection.failedBeforeSend || Thread.currentThread().isInterrupted) {
                        throw error
                    }
                    delegate?.close()
                    validate()
                    if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                    // This new handshake can take the full ordinary timeout. Recheck
                    // the identity at send time, not just before starting that wait.
                    // Reuse the grant exactly once, with no second speculative open.
                    val retry = early.connect(::headers, ::validate)
                    try {
                        openSource(OkHttpDataSource.Factory(retry), emptyMap())
                    } catch (failure: IOException) {
                        throw retry.rejection ?: failure
                    }
                }
            } else {
                acquire()
                if (required != null) {
                    if (admission == null) throw required
                    validate()
                    if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                }
                openSource(upstreamFactory, headers())
            }
        } catch (error: IOException) {
            prepared?.invalidate()
            close()
            // Stream can switch to enforcing admission during the short compatibility
            // window. Retry this exact range only after an explicit rejection and
            // successful acquisition. A second 404 must not cause another unleased GET.
            if (required == null && prepared?.reusedLegacy == true &&
                error is HttpDataSource.InvalidResponseCodeException && error.requiresAdmission() &&
                !Thread.currentThread().isInterrupted
            ) {
                validate()
                return tryOpen(original, authorization, allowRefresh, stable, required = error)
            }
            val status = when (error) {
                is HttpDataSource.InvalidResponseCodeException -> error.responseCode
                is VaultPlaybackAdmission.Rejected -> error.status
                else -> null
            }
            if (!allowRefresh || status != 401) {
                if (error is VaultPlaybackAdmission.Rejected && status in listOf(408, 429, 500, 502, 503, 504)) {
                    throw VaultAuthorizationTransportException(error)
                }
                throw error
            }
            val refreshed = authorizationProvider.authorize(
                stable.profileId,
                stable.audioVariantId,
                authorization.generation,
            ) ?: throw error
            tryOpen(original, refreshed, allowRefresh = false, stable = stable, required = required)
        } catch (error: Exception) {
            close()
            throw error
        }
    }

    private fun HttpDataSource.InvalidResponseCodeException.requiresAdmission(): Boolean {
        if (responseCode != 409 || responseBody.size !in 1..16_384) return false
        return try {
            JSONObject(responseBody.toString(StandardCharsets.UTF_8)).optJSONObject("error")
                ?.optString("code") == "resource_admission_required"
        } catch (_: JSONException) {
            false
        }
    }

    private fun promisedBytes(spec: DataSpec, source: HttpDataSource, openedLength: Long): Long {
        val unknown = C.LENGTH_UNSET.toLong()
        if (spec.httpMethod != DataSpec.HTTP_METHOD_GET) return unknown
        val status = source.responseCode
        if (status != 200 && status != 206) return unknown
        val headers = source.responseHeaders
        fun header(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
        if (header("Content-Encoding")?.trim()?.equals("identity", ignoreCase = true) == false) return unknown
        if (spec.length == unknown) return openedLength
        // A bounded open returns the requested length even if the range extends past EOF.
        val size = HttpUtil.getContentLength(header("Content-Length"), header("Content-Range"))
        if (size < 0) return unknown
        // A server ignoring Range sends the full file. Media3 already skipped the prefix.
        val available = if (status == 200) (size - spec.position).coerceAtLeast(0) else size
        return minOf(spec.length, available)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val hadPrefix = partialRead
        partialRead = false
        val count = try {
            requireNotNull(delegate) { "Vault data source is not open." }.read(buffer, offset, length)
        } catch (error: HttpDataSource.HttpDataSourceException) {
            // Media3 interrupts a loader blocked on the next HTTP/2 frame during a seek.
            // Preserve only an existing prefix. Close still requires a matching seek
            // to extend the idle window, and the loader must see the original error.
            val cause = error.cause
            partialRead = hadPrefix && remaining > 0 && downloadIntentId == null &&
                Thread.currentThread().isInterrupted && error.type == HttpDataSource.HttpDataSourceException.TYPE_READ &&
                error.reason == PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK &&
                cause is InterruptedIOException && cause !is SocketTimeoutException
            throw error
        }
        if (remaining > 0) {
            // CacheDataSource would otherwise persist the truncated prefix as the complete file.
            if (count == C.RESULT_END_OF_INPUT) {
                throw HttpDataSource.HttpDataSourceException(
                    "VAULT_TRUNCATED_BODY", requireNotNull(openedSpec),
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                    HttpDataSource.HttpDataSourceException.TYPE_READ,
                )
            }
            remaining -= count
            partialRead = remaining > 0 && (count > 0 || (count == 0 && length == 0 && hadPrefix))
        }
        return count
    }

    override fun getUri(): Uri? = openedSpec?.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        delegate?.responseHeaders ?: emptyMap()

    override fun close() {
        val interruptedRange = openedSpec?.uri?.takeIf { partialRead && downloadIntentId == null }
        try {
            delegate?.close()
        } finally {
            delegate = null
            openedSpec = null
            partialRead = false
            remaining = C.LENGTH_UNSET.toLong()
            val lease = admission
            admission = null
            if (interruptedRange != null) lease?.closeAfterPartialRead(interruptedRange) else lease?.close()
        }
    }

    private fun parseStableUri(uri: Uri): StableVaultReference {
        require(uri.scheme == AndroidPlaybackSourceResolver.VAULT_SCHEME) { "VAULT_URI_REQUIRED" }
        val profile = ServerProfileId(requireNotNull(uri.authority) { "VAULT_PROFILE_REQUIRED" })
        require(uri.pathSegments.size == 2 && uri.pathSegments[0] == "audio-variants") {
            "VAULT_VARIANT_REQUIRED"
        }
        return StableVaultReference(profile, uri.pathSegments[1])
    }

    private data class StableVaultReference(
        val profileId: ServerProfileId,
        val audioVariantId: String,
    )

    class Factory(
        upstreamFactory: HttpDataSource.Factory,
        authorizationProvider: VaultAuthorizationProvider,
        private val playbackContext: Context? = null,
        private val downloadIntentId: String? = null,
    ) : DataSource.Factory {
        private val upstream = upstreamFactory
        private val provider = authorizationProvider
        override fun createDataSource(): DataSource =
            VaultPlaybackDataSource(upstream, provider, playbackContext, downloadIntentId)
    }

    companion object {
        fun productionFactory(
            context: Context,
            upstreamFactory: HttpDataSource.Factory,
            playback: Boolean = false,
            downloadIntentId: String? = null,
        ): Factory {
            val settings = applicationNonSecretSettingsStore(context.applicationContext)
            return Factory(
                upstreamFactory,
                RefreshingVaultAuthorizationProvider(
                    settings,
                    AndroidKeystoreCredentialStore(context.applicationContext),
                    M5SessionRotationClient(object : M5RotationContextResolver {
                    override suspend fun resolve(profileId: ServerProfileId): M5RotationContext? {
                        val value = settings.settings.first(); val binding = value.m5Binding ?: return null
                        if (value.activeServerProfileId != profileId || value.deviceId == null || value.serverBaseUrl == null) return null
                        return M5RotationContext(value.serverBaseUrl, binding.serverInstanceId, binding.identityEpoch, value.deviceId, binding.deviceKeyAlias)
                    }
                    override suspend fun persistSuccessor(
                        profileId: ServerProfileId,
                        successor: SessionCredentialEnvelope,
                    ) {
                        settings.mutate { current ->
                            val binding = current.m5Binding
                            if (
                                current.activeServerProfileId == profileId &&
                                binding != null &&
                                binding.bindingCommitId == successor.bindingCommitId &&
                                binding.sessionFamilyId == successor.sessionFamilyId &&
                                successor.sessionId != null &&
                                successor.sessionGeneration != null
                            ) {
                                current.copy(
                                    m5Binding = binding.copy(
                                        sessionId = successor.sessionId,
                                        sessionFamilyId = requireNotNull(successor.sessionFamilyId),
                                        sessionGeneration = successor.sessionGeneration,
                                    ),
                                )
                            } else {
                                current
                            }
                        }
                    }
                    }, AndroidM5DeviceKeyStore()),
                ),
                playbackContext = if (playback || downloadIntentId != null) context.applicationContext else null,
                downloadIntentId = downloadIntentId,
            )
        }
    }
}
