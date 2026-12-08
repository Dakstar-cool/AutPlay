package app.autplay

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import app.autplay.application.social.SocialResult
import app.autplay.data.settings.applicationNonSecretSettingsStore
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.first
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage

private const val INVITATION_MESSAGE = "autplay.wave.invitation.v1"
private const val FRIEND_REQUEST_MESSAGE = "autplay.social.friend_request.v1"
private const val PROFILE = "profile"
private const val SUBSCRIPTION = "subscription"
private const val INVITATION = "invitation"
private const val EXPIRY = "expiry"

class WavePushService : PushService() {
    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) {
        val keys = endpoint.pubKeySet ?: return
        val state = WavePushRegistration(this, instance)
        if (!state.enabled || endpoint.temporary) return
        state.endpointChanged(endpoint.url, keys.pubKey, keys.auth)
    }

    override fun onMessage(message: PushMessage, instance: String) {
        if (!message.decrypted || message.content.size > 100 || !WavePushRegistration(this, instance).enabled) return
        val payload = message.content.decodeToString()
        if (payload == FRIEND_REQUEST_MESSAGE) {
            queueWavePushWork(this, instance, subscription = false)
            return
        }
        val fields = payload.split(' ')
        if (fields.size != 3 || fields[0] != INVITATION_MESSAGE) return
        val invitation = runCatching { UUID.fromString(fields[1]) }.getOrNull() ?: return
        val expiry = fields[2].toLongOrNull() ?: return
        if (invitation.toString() != fields[1] || !validExpiry(expiry)) return
        queueWavePushWork(this, instance, subscription = false, invitation = fields[1], expiry = expiry)
    }

    override fun onRegistrationFailed(reason: FailedReason, instance: String) {
        WavePushRegistration(this, instance).failed()
    }

    override fun onUnregistered(instance: String) {
        WavePushRegistration(this, instance).endpointChanged(null, null, null)
    }
}

internal class WavePushRegistration(private val context: Context, private val profile: String) {
    val preferences: SharedPreferences = context.getSharedPreferences("wave-push", Context.MODE_PRIVATE)
    val enabled: Boolean get() = preferences.getBoolean("$profile.enabled", false)
    val status: String get() = preferences.getString("$profile.status", null) ?: "pending"
    fun subscription(): WavePushSubscription? {
        val values = preferences.all
        if (values["$profile.enabled"] != true) return null
        return WavePushSubscription(
            values["$profile.endpoint"] as? String ?: return null,
            values["$profile.public-key"] as? String ?: return null,
            values["$profile.auth"] as? String ?: return null,
        )
    }

    fun start() {
        preferences.edit {
            putBoolean("$profile.enabled", true)
            putString("$profile.status", "pending")
        }
        UnifiedPush.register(context, instance = profile)
    }

    fun stop() {
        preferences.edit { remove("$profile.enabled") }
        UnifiedPush.unregister(context, instance = profile)
        endpointChanged(null, null, null)
    }

    fun endpointChanged(endpoint: String?, publicKey: String?, auth: String?) {
        preferences.edit {
            putString("$profile.endpoint", endpoint)
            putString("$profile.public-key", publicKey)
            putString("$profile.auth", auth)
            putString("$profile.status", if (endpoint == null) "failed" else "pending")
        }
        queueWavePushWork(context, profile, subscription = true)
    }

    fun registered() {
        preferences.edit { putString("$profile.status", "registered") }
    }

    fun failed() {
        preferences.edit { putString("$profile.status", "failed") }
    }
}

internal data class WavePushSubscription(val endpoint: String, val publicKey: String, val auth: String)

private fun validExpiry(epochSeconds: Long): Boolean {
    val now = Instant.now().epochSecond
    return epochSeconds in (now + 1)..(now + 900)
}

private fun queueWavePushWork(
    context: Context, profile: String, subscription: Boolean, invitation: String? = null, expiry: Long = 0,
) {
    val work = OneTimeWorkRequestBuilder<WavePushWorker>()
        .setInputData(workDataOf(PROFILE to profile, SUBSCRIPTION to subscription, INVITATION to invitation, EXPIRY to expiry))
    if (subscription) {
        work.setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
    } else if (Build.VERSION.SDK_INT >= 31) {
        work.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
    }
    WorkManager.getInstance(context).enqueueUniqueWork(
        "wave-push-$profile-$subscription", ExistingWorkPolicy.APPEND_OR_REPLACE, work.build(),
    )
}

class WavePushWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val settingsStore = applicationNonSecretSettingsStore(applicationContext)
        val settings = settingsStore.settings.first()
        if (settings.accountSignedOut) return Result.success()
        val profile = settings.activeServerProfileId ?: return Result.success()
        if (profile.value != inputData.getString(PROFILE)) return Result.success()
        val registration = WavePushRegistration(applicationContext, profile.value)
        if (inputData.getBoolean(SUBSCRIPTION, false)) {
            val origin = settings.serverBaseUrl ?: return Result.success()
            val port = AutPlayRuntime.socialPort(applicationContext, origin)
            val current = registration.subscription()
            return when (val result = port.updateWavePush(profile, current?.endpoint, current?.publicKey, current?.auth)) {
                is SocialResult.Success -> {
                    if (current != null && registration.subscription() == current) registration.registered()
                    Result.success()
                }
                is SocialResult.Failure -> {
                    if (result.code == "server_unavailable" && runAttemptCount < 3) return Result.retry()
                    if (registration.subscription() == current) registration.failed()
                    Result.success()
                }
            }
        }
        if (!registration.enabled) return Result.success()
        if (inputData.getString(INVITATION) != null && !validExpiry(inputData.getLong(EXPIRY, 0))) {
            return Result.success()
        }
        val origin = settings.serverBaseUrl ?: return Result.success()
        val port = AutPlayRuntime.socialPort(applicationContext, origin)
        return when (val result = port.snapshot(profile)) {
            is SocialResult.Success -> {
                val latest = settingsStore.settings.first()
                if (latest.accountSignedOut || latest.activeServerProfileId != profile ||
                    latest.activeUserId != settings.activeUserId || latest.deviceId != settings.deviceId ||
                    latest.serverBaseUrl != origin || !registration.enabled) return Result.success()
                publishWaveInvitationNotification(applicationContext, profile.value, result.value.receivedInvitations)
                publishFriendRequestNotifications(applicationContext, profile.value, result.value.friends)
                Result.success()
            }
            is SocialResult.Failure -> {
                if (result.code == "server_unavailable" && runAttemptCount < 3) Result.retry() else Result.success()
            }
        }
    }
}
