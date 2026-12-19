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
    ): Long {
        val source = upstreamFactory.createDataSource().also { created ->
            transferListeners.forEach(created::addTransferListener)
            delegate = created
        }
        return try {
            if (playbackContext != null && original.httpMethod == DataSpec.HTTP_METHOD_GET) {
                admission = if (downloadIntentId == null) {
                    VaultPlaybackAdmission.open(playbackContext, stable.profileId.value, stable.audioVariantId, authorization)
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
            val request = original.buildUpon()
                .setUri(authorization.streamUri)
                .setHttpRequestHeaders(original.httpRequestHeaders + admission?.headers.orEmpty() +
                    mapOf("Authorization" to "Bearer ${authorization.accessToken}"))
                .build()
            // CacheDataSource persists getUri() as redirect metadata. Keep the authenticated
            // origin runtime-only, and expose the same stable identity on cache hits and misses.
            source.open(request).also { length ->
                openedSpec = original
                remaining = promisedBytes(original, source, length)
            }
        } catch (error: IOException) {
            close()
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
            tryOpen(original, refreshed, allowRefresh = false, stable = stable)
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
