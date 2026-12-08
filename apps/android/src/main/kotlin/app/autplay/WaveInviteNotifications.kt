package app.autplay

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.LocalActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import app.autplay.application.social.RoomInvitationStatus
import app.autplay.application.social.RoomInvitationSummary
import java.time.Instant
import org.unifiedpush.android.connector.UnifiedPush

internal const val ACTION_OPEN_WAVE_INVITATIONS = "app.autplay.action.OPEN_WAVE_INVITATIONS"
private const val CHANNEL_ID = "wave_invitations"
private const val NOTIFICATION_ID = 4201

internal fun publishWaveInvitationNotification(
    context: Context,
    profile: String,
    invitations: List<RoomInvitationSummary>,
) {
    val now = Instant.now()
    val pending = invitations.mapNotNull { invitation ->
        if (invitation.status != RoomInvitationStatus.PENDING) return@mapNotNull null
        val expiry = runCatching { Instant.parse(invitation.expiresAt) }.getOrNull() ?: return@mapNotNull null
        if (!expiry.isAfter(now)) return@mapNotNull null
        invitation.invitationId to expiry
    }.toMap()
    if (pending.isEmpty()) {
        clearWaveInvitationNotification(context)
        return
    }
    postWaveInvitationNotification(context, profile, pending)
}

@android.annotation.SuppressLint("MissingPermission")
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Synchronized
internal fun postWaveInvitationNotification(context: Context, profile: String, pending: Map<String, Instant>) {
    val remaining = pending.values.max().toEpochMilli() - System.currentTimeMillis()
    if (remaining <= 0) return
    val manager = context.getSystemService(NotificationManager::class.java)
    if (!manager.areNotificationsEnabled() || !canPostNotifications(context)) return
    manager.createNotificationChannel(NotificationChannel(CHANNEL_ID,
        context.getString(R.string.wave_invite_notification_channel), NotificationManager.IMPORTANCE_DEFAULT))
    if (manager.getNotificationChannel(CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE) return

    val prefs = context.getSharedPreferences("wave-invitation-notifications", Context.MODE_PRIVATE)
    val seen = prefs.getStringSet(profile, emptySet()).orEmpty()
    if (pending.keys.all { it in seen }) return
    val open = PendingIntent.getActivity(context, NOTIFICATION_ID,
        Intent(context, MainActivity::class.java).setAction(ACTION_OPEN_WAVE_INVITATIONS)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    val notification = NotificationCompat.Builder(context, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_autplay_listening_room)
        .setContentTitle(context.getString(R.string.wave_invite_notification_channel))
        .setContentText(context.getString(R.string.wave_invite_notification_body))
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setAutoCancel(true)
        .setTimeoutAfter(remaining)
        .setContentIntent(open)
        .build()
    try {
        manager.notify(NOTIFICATION_ID, notification)
        prefs.edit { putStringSet(profile, (seen + pending.keys).toList().takeLast(128).toSet()) }
    } catch (_: SecurityException) {
        // Android can revoke this permission between checking and publishing.
    }
}

internal fun clearWaveInvitationNotification(context: Context) {
    context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
}

internal fun canPostNotifications(context: Context): Boolean = Build.VERSION.SDK_INT < 33 ||
    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

@Composable
internal fun WaveInviteNotificationControl(profile: String?, pushOrigin: String?) {
    val context = LocalContext.current
    var granted by remember(context) { mutableStateOf(canPostNotifications(context)) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    if (Build.VERSION.SDK_INT >= 33 && !granted) {
        TextButton(onClick = { request.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
            Text(stringResource(R.string.wave_invite_enable_notifications))
        }
        return
    }
    if (profile == null) return
    val activity = LocalActivity.current ?: return
    val registration = remember(context, profile) { WavePushRegistration(context, profile) }
    var enabled by remember(registration) { mutableStateOf(registration.enabled) }
    var status by remember(registration) { mutableStateOf(registration.status) }
    var missingDistributor by remember(registration) { mutableStateOf(false) }
    DisposableEffect(registration) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            enabled = registration.enabled
            status = registration.status
        }
        registration.preferences.registerOnSharedPreferenceChangeListener(listener)
        onDispose { registration.preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    if (!enabled || status == "failed") {
        TextButton(onClick = {
            UnifiedPush.tryUseCurrentOrDefaultDistributor(activity) { selected ->
                missingDistributor = !selected
                if (selected) registration.start()
            }
        }) { Text(stringResource(R.string.wave_push_enable)) }
    }
    if (missingDistributor) Text(stringResource(R.string.wave_push_distributor))
    if (enabled) {
        Text(stringResource(when (status) {
            "registered" -> R.string.wave_push_enabled
            "failed" -> R.string.wave_push_failed
            else -> R.string.wave_push_pending
        }))
        val distributor = remember(registration, status) { UnifiedPush.getAckDistributor(context) }
        if (status == "failed" && distributor == "io.heckel.ntfy") {
            pushOrigin?.let { Text(stringResource(R.string.wave_push_server_hint, it)) }
            TextButton(onClick = {
                context.packageManager.getLaunchIntentForPackage(distributor)?.let(context::startActivity)
            }) { Text(stringResource(R.string.wave_push_open_distributor)) }
        }
        TextButton(onClick = { registration.stop() }) { Text(stringResource(R.string.wave_push_disable)) }
    }
}
