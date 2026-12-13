package app.autplay

import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.work.WorkManager
import app.autplay.application.social.SocialResult
import app.autplay.data.settings.NonSecretSettings
import app.autplay.domain.ServerProfileId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.unifiedpush.android.connector.UnifiedPush

/** Retire 1.1.6 delivery even when the first startup after an upgrade is offline or signed out. */
@Composable
internal fun RetireLegacySocialDelivery(settings: NonSecretSettings) {
    val context = LocalContext.current.applicationContext
    val owner = LocalLifecycleOwner.current
    val profile = settings.activeServerProfileId?.takeIf {
        !settings.accountSignedOut && settings.activeUserId != null && settings.deviceId != null
    }
    val origin = settings.serverBaseUrl
    LaunchedEffect(owner, profile, origin, settings.activeUserId, settings.deviceId) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            withContext(Dispatchers.IO) {
                val prefs = context.getSharedPreferences("wave-push", Context.MODE_PRIVATE)
                if (!prefs.getBoolean("delivery-retired", false)) {
                    // Deleting just these channels also removes tagged alerts from switched profiles.
                    val manager = context.getSystemService(NotificationManager::class.java)
                    manager.deleteNotificationChannel("wave_invitations")
                    manager.deleteNotificationChannel("friend_requests")
                    WorkManager.getInstance(context).cancelAllWorkByTag("app.autplay.WavePushWorker")
                    context.deleteSharedPreferences("wave-invitation-notifications")
                    context.deleteSharedPreferences("friend-request-notifications")
                    prefs.edit { putBoolean("delivery-retired", true) }
                }
                retireLegacyRegistrations(prefs, profile, { UnifiedPush.unregister(context, instance = it) }) {
                    origin != null && AutPlayRuntime.socialPort(context, origin)
                        .unregisterLegacyWavePush(it) is SocialResult.Success
                }
            }
        }
    }
}

private val subscriptionFields = setOf("enabled", "endpoint", "public-key", "auth", "status")

/** Never reuse a previous profile's endpoint or credentials. Only retry cleanup in the foreground. */
internal suspend fun retireLegacyRegistrations(
    prefs: SharedPreferences,
    active: ServerProfileId?,
    unregister: (String) -> Unit,
    revoke: suspend (ServerProfileId) -> Boolean,
) {
    val profiles = prefs.all.keys.filter { it.substringAfterLast('.') in subscriptionFields }
        .mapTo(mutableSetOf()) { it.substringBeforeLast('.') }
    if (profiles.isNotEmpty()) {
        // Strip endpoint material before attempting any external calls. Keep only retry markers.
        prefs.edit {
            for (id in profiles) {
                for (field in subscriptionFields) remove("$id.$field")
                putBoolean("$id.remove-local", true)
                putBoolean("$id.remove-remote", true)
            }
        }
    }
    for (key in prefs.all.keys.filter { it.endsWith(".remove-local") }) {
        try {
            unregister(key.removeSuffix(".remove-local"))
            prefs.edit { remove(key) }
        } catch (_: RuntimeException) {
            // A missing distributor or inaccessible keystore must not prevent use of the app.
        }
    }
    if (active == null) return
    val marker = "${active.value}.remove-remote"
    if (!prefs.contains(marker)) return
    try {
        if (revoke(active)) prefs.edit { remove(marker) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // A subsequent foreground session of this profile can retry the idempotent DELETE.
    }
}
