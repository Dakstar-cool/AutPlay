package app.autplay.application.profilepairing

import app.autplay.data.security.SessionRotationUnavailable
import app.autplay.domain.DeviceId
import app.autplay.domain.ServerProfileId
import java.time.Instant

/** Network boundary for M5. UI calls this port through a coordinator, never OkHttp directly. */
interface ProfilePairingPort {
    /** Seeds previously verified identity evidence after process recovery; implementations revalidate it. */
    fun seedTrustedIdentity(identity: TrustedServerIdentity, publicKeySpki: ByteArray) {}
    suspend fun discovery(apiOrigin: String): PairingNetworkResult<DiscoveryDocument>
    suspend fun capabilities(profileId: ServerProfileId, snapshot: PairingFlowSnapshot): PairingNetworkResult<CapabilityDocument>
    suspend fun exchange(request: EnrollmentExchangeCommand): PairingNetworkResult<EnrollmentSession>
    suspend fun createInvitation(profileId: ServerProfileId, operationId: String, expiresInSeconds: Int): PairingNetworkResult<ManagedInvitation>
    suspend fun cancelInvitation(profileId: ServerProfileId, invitationId: String, operationId: String): PairingNetworkResult<Unit>
    suspend fun rotate(request: SessionRotationCommand): PairingNetworkResult<EnrollmentSession>
    suspend fun devices(profileId: ServerProfileId): PairingNetworkResult<List<DeviceSummary>>
    suspend fun sessions(profileId: ServerProfileId): PairingNetworkResult<List<SessionSummary>>
    suspend fun lifecycle(profileId: ServerProfileId, command: LifecycleCommand): PairingNetworkResult<Unit>
}

sealed interface PairingNetworkResult<out T> {
    data class Success<T>(val value: T) : PairingNetworkResult<T>
    data class Failure(val code: String, val retryAfterMs: Long? = null,
        val connectionIssue: PairingConnectionIssue? = null) : PairingNetworkResult<Nothing>
}

enum class PairingConnectionFailure { DNS, TLS, TIMEOUT, TRANSPORT, HTTP, RESPONSE }

internal fun Int.isUnavailableStatus() = this == 408 || this in 502..504

/** Rotation has no pairing X-Request-ID. Preserve its actual failure without fabricating a diagnostic ID. */
internal fun java.io.IOException.rotationIssue(): PairingConnectionIssue {
    val failure = when (this) {
        is SessionRotationUnavailable -> PairingConnectionFailure.HTTP
        is javax.net.ssl.SSLException -> PairingConnectionFailure.TLS
        is java.net.UnknownHostException -> PairingConnectionFailure.DNS
        is java.io.InterruptedIOException -> PairingConnectionFailure.TIMEOUT
        else -> PairingConnectionFailure.TRANSPORT
    }
    return PairingConnectionIssue(failure, requestId = "", status = (this as? SessionRotationUnavailable)?.status)
}

/** Re-probing a session is less privileged than bypassing an unreachable server during logout. */
internal fun PairingConnectionIssue.canRecheckBinding() = when {
    failure == PairingConnectionFailure.TLS || failure == PairingConnectionFailure.RESPONSE -> false
    status != null && status !in 200..299 -> status == 408 || status == 429 || status in 500..599
    else -> failure == PairingConnectionFailure.DNS || failure == PairingConnectionFailure.TIMEOUT ||
        failure == PairingConnectionFailure.TRANSPORT
}

internal fun java.io.IOException.isServerUnreachable() = when (this) {
    is SessionRotationUnavailable -> status.isUnavailableStatus()
    is java.net.UnknownHostException, is java.net.SocketException,
    is java.io.InterruptedIOException, is java.io.EOFException -> true
    // OkHttp can wrap EOF when the peer disconnects before sending response headers.
    else -> javaClass == java.io.IOException::class.java && cause is java.io.EOFException
}

/** Never infer an outage solely from a rejected credential or an invalid server response. */
internal fun PairingNetworkResult.Failure.isServerUnavailable(): Boolean {
    val issue = connectionIssue ?: return false
    if (issue.status != null && issue.status !in 200..299) return issue.status.isUnavailableStatus()
    // A 2xx header can arrive before a timeout while reading the logout receipt.
    return issue.failure == PairingConnectionFailure.DNS || issue.failure == PairingConnectionFailure.TIMEOUT ||
        issue.failure == PairingConnectionFailure.TRANSPORT
}

data class PairingConnectionIssue(
    val failure: PairingConnectionFailure,
    val requestId: String,
    val status: Int? = null,
)
data class DiscoveryDocument(val identity: TrustedServerIdentity, val labelHint: String, val apiOrigin: String, val streamOrigin: String, val supportedApiMajors: Set<Int>, val expiresAt: Instant, val identityPublicKeySpki: ByteArray)
data class CapabilityDocument(val state: CapabilityState, val signedPayload: ByteArray, val payloadSha256: String)
data class EnrollmentExchangeCommand(val snapshot: PairingFlowSnapshot, val invitationId: String, val invitationSecret: ByteArray, val deviceName: String, val nextRefreshToken: ByteArray, val nextRefreshTokenSha256: String, val clientNonceB64Url: String)
data class SessionRotationCommand(val snapshot: PairingFlowSnapshot, val parentSessionId: String, val parentGeneration: Long, val nextRefreshToken: ByteArray, val nextRefreshTokenSha256: String, val deviceKeyAlias: String? = null)
data class EnrollmentSession(val deviceId: DeviceId, val sessionId: String, val sessionFamilyId: String, val sessionGeneration: Long, val accessToken: ByteArray, val refreshToken: ByteArray)
/** Secret-bearing invitation returned only for volatile display. Callers must wipe [secret] after use. */
data class ManagedInvitation(val invitationId: String, val expiresAt: String, val secret: ByteArray, val envelopeJson: String) {
    init { requireCanonicalUuid(invitationId); require(secret.size == 32) }
}
data class DeviceSummary(
    val deviceId: DeviceId,
    val label: String,
    val current: Boolean,
    val registered: String? = null,
    val lastSeenAtMs: Long? = null,
    /** Null when the session list is unavailable. Zero means no active sessions were returned. */
    val authorizationCount: Int? = null,
)
data class SessionSummary(val sessionId: String, val deviceId: DeviceId, val generation: Long, val current: Boolean)
data class LifecycleCommand(val action: LifecycleAction, val operationId: String, val targetDeviceId: DeviceId? = null, val reasonCode: String? = null, val portableAuthorization: String? = null) {
    init { requireCanonicalUuid(operationId); if (action == LifecycleAction.REVOKE_DEVICE) requireNotNull(targetDeviceId) else require(targetDeviceId == null); reasonCode?.let { require(Regex("^[a-z][a-z0-9_]{0,63}$").matches(it)) } }
}
enum class LifecycleAction { LOGOUT_CURRENT, LOGOUT_ALL, REVOKE_DEVICE }
