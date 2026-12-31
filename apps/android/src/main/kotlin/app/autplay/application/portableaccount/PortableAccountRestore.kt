package app.autplay.application.portableaccount

import app.autplay.application.profilepairing.PairingFlowSnapshot
import app.autplay.data.settings.NonSecretSettings
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** Safe to display. The operation ID identifies the exact signed request, including both proofs. */
data class PendingAccountRotation(
    val apiOrigin: String,
    val publicId: String,
    val operationId: String,
    val propagation: Boolean,
)

internal fun JsonObject.isRotation() = this["kind"] == JsonPrimitive("rotation")

internal fun JsonObject.rotationTarget(): PendingAccountRotation {
    val signed = getValue("request").jsonObject
    val request = signed.getValue("request").jsonObject
    val challenge = request.getValue("challenge").jsonObject
    require(isRotation() && challenge.string("purpose") == "ROTATE" && "binding_commit_id" !in request &&
        "replacement_proof" in signed && "replacement_account" in request) { "ACCOUNT_RESPONSE_INVALID" }
    val document = PortableAccountDocument.parse(canonicalAccountRequest(request.getValue("account").jsonObject))
    val bytes = canonicalAccountRequest(signed)
    val digest = try { hash(bytes) } finally { bytes.fill(0) }
    return PendingAccountRotation(challenge.string("api_origin"), document.publicId, digest, "recovery" !in this)
}

/** The form selects exactly one destination. A failed discovery never selects Local. */
internal sealed interface RestoreDestination {
    data object Local : RestoreDestination
    data class Server(val snapshot: PairingFlowSnapshot) : RestoreDestination
    data class Bound(val origin: String, val commit: String) : RestoreDestination
}

internal fun NonSecretSettings.requireRestoreOwner(document: PortableAccountDocument, local: PortableAccountDocument?) {
    require((pendingPublicId == null || pendingPublicId == document.publicId) &&
        (activeUserId == null || activeUserId.value == document.accountId) &&
        (portableAccountId == null || portableAccountId == document.accountId) &&
        (portableAccountKeyThumbprint == null || portableAccountKeyThumbprint == document.keyThumbprint) &&
        (local == null || local.fields == document.fields)) { "ACCOUNT_IDENTITY_CONFLICT" }
    // A missing encrypted authority on a configured installation is not an empty installation.
    require(local != null || portableAccountId == null && portableAccountKeyThumbprint == null &&
        (m5Binding != null || pendingPublicId == null && activeUserId == null && deviceId == null &&
            activeServerProfileId == null && signedInDeviceKeys.isEmpty())) { "ACCOUNT_SECRET_UNAVAILABLE" }
}

internal fun NonSecretSettings.matchesRotationServer(challenge: JsonObject): Boolean {
    val binding = m5Binding ?: return false
    return serverBaseUrl == challenge.string("api_origin") && streamBaseUrl == challenge.string("stream_origin") &&
        binding.serverInstanceId == challenge.string("server_instance_id") && binding.identityEpoch == challenge.number("identity_epoch") &&
        binding.identityThumbprintSha256 == challenge.string("identity_thumbprint_sha256")
}

internal fun PairingFlowSnapshot.matchesRotationServer(challenge: JsonObject): Boolean =
    apiOrigin == challenge.string("api_origin") && streamOrigin == challenge.string("stream_origin") &&
        expectedServerInstanceId == challenge.string("server_instance_id") && expectedIdentityEpoch == challenge.number("identity_epoch") &&
        expectedIdentityThumbprintSha256 == challenge.string("identity_thumbprint_sha256")

internal fun parseRestoreFile(bytes: ByteArray): PortableRecoveryFile = try {
    PortableRecoveryFile.parse(bytes)
} catch (_: Exception) {
    throw IllegalArgumentException("ACCOUNT_RECOVERY_FILE_INVALID")
}

internal fun decodeRestoreCode(code: CharArray): ByteArray = try {
    PortableRecoveryFile.decodeCode(code)
} catch (_: Exception) {
    throw IllegalArgumentException("ACCOUNT_RECOVERY_CODE_INVALID")
}
