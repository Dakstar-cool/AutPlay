package app.autplay.data.settings

import java.security.MessageDigest
import java.util.Base64

/** Display hint only. Registration input and the server's display label are never evidence. */
data class VerifiedProfileLogin(val publicId: String, val bindingKey: String)

/** Token rotation changes session ID and generation, but keeps this binding and session family. */
internal fun NonSecretSettings.profileBindingKey(): String? {
    val binding = m5Binding ?: return null
    val owner = activeUserId ?: return null
    if (accountSignedOut || portableAccountId != null && portableAccountId != owner.value) return null
    val scope = listOf(
        activeServerProfileId?.value ?: return null, binding.serverInstanceId, binding.identityEpoch, binding.identityThumbprintSha256,
        serverBaseUrl ?: return null, streamBaseUrl, binding.bindingCommitId, binding.sessionFamilyId,
        owner.value, deviceId?.value ?: return null, binding.deviceKeyAlias,
    ).joinToString("\u0000")
    return Base64.getUrlEncoder().withoutPadding().encodeToString(
        MessageDigest.getInstance("SHA-256").digest(scope.toByteArray()),
    )
}

internal fun NonSecretSettings.currentProfileLogin(): VerifiedProfileLogin? =
    verifiedProfileLogin?.takeIf { it.bindingKey == profileBindingKey() && Regex("[a-z0-9_]{3,24}").matches(it.publicId) }
