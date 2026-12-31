package app.autplay.application.portableaccount

import app.autplay.application.social.normalizeSocialPublicId
import app.autplay.data.security.SessionRequiredException
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.currentProfileLogin
import app.autplay.data.settings.profileBindingKey
import java.io.IOException
import javax.net.ssl.SSLException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

enum class ProfileLoadFailure { TEMPORARY, SESSION_REQUIRED, DENIED, OWNER_MISMATCH, INVALID_RESPONSE, TRUST }

internal fun Exception.profileLoadFailure(): ProfileLoadFailure = when {
    this is SessionRequiredException -> ProfileLoadFailure.SESSION_REQUIRED
    this is PortableAccountServerException -> when (status) {
        401 -> ProfileLoadFailure.SESSION_REQUIRED
        403 -> ProfileLoadFailure.DENIED
        408, 429, in 500..599 -> ProfileLoadFailure.TEMPORARY
        else -> ProfileLoadFailure.INVALID_RESPONSE
    }
    this is SSLException -> ProfileLoadFailure.TRUST
    this is IOException -> ProfileLoadFailure.TEMPORARY
    message == "ACCOUNT_IDENTITY_CONFLICT" -> ProfileLoadFailure.OWNER_MISMATCH
    else -> ProfileLoadFailure.INVALID_RESPONSE
}

internal fun NonSecretSettings.profileContextKey(): String? = when {
    accountSignedOut -> portableAccountId?.let { "signed-out:$it:$portableAccountKeyThumbprint" }
    activeServerProfileId != null -> profileBindingKey()
    else -> portableAccountId?.let { "local:$it:$portableAccountKeyThumbprint" }
}

/** Settings and the account runtime are separate flows. Never render a previous flow's identity. */
internal fun PortableAccountStatus.forSettings(settings: NonSecretSettings): PortableAccountStatus {
    val key = settings.profileContextKey()
    val hint = settings.currentProfileLogin()?.publicId
    if (profileContext == key && key != null) return copy(verifiedLogin = hint)
    val mismatch = !settings.accountSignedOut && settings.m5Binding != null &&
        settings.portableAccountId != null && settings.activeUserId?.value != settings.portableAccountId
    return copy(profileContext = key, verifiedLogin = hint, publicId = null, serverPublicId = null,
        // A confirmed QR binding supersedes the earlier registration form's login collision.
        error = error.takeUnless { it == "PUBLIC_ID_UNAVAILABLE" && settings.activeServerProfileId != null && key != null },
        serverCopyReady = false, profileFailure = ProfileLoadFailure.OWNER_MISMATCH.takeIf { mismatch },
        recoveryUnsaved = false, offlineRecoveryAllowed = false)
}

internal data class CurrentProfile(val publicId: String, val passport: PortableAccountDocument?)

internal fun JsonObject.currentProfile(owner: String, localLogin: String?): CurrentProfile {
    val passport = when (val value = this["account"]) {
        is JsonObject -> PortableAccountDocument.parse(canonicalAccountRequest(value))
        JsonNull -> null
        else -> error("ACCOUNT_RESPONSE_INVALID")
    }
    val login = when (val value = this["public_id"]) {
        null, JsonNull -> requireNotNull(passport?.publicId)
        is JsonPrimitive -> value.content.also { require(value.isString && normalizeSocialPublicId(it) == it) }
        else -> error("ACCOUNT_RESPONSE_INVALID")
    }
    require((passport == null || passport.accountId == owner && passport.publicId == login) &&
        (localLogin == null || localLogin == login)) { "ACCOUNT_IDENTITY_CONFLICT" }
    return CurrentProfile(login, passport)
}
