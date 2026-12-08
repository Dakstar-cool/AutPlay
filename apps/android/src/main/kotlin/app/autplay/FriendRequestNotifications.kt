package app.autplay

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import app.autplay.application.social.FriendSummary
import app.autplay.application.social.FriendshipStatus
import java.time.Instant

internal const val ACTION_OPEN_FRIEND_REQUESTS = "app.autplay.action.OPEN_FRIEND_REQUESTS"
private const val CHANNEL_ID = "friend_requests"
private const val NOTIFICATION_ID = 4202

@SuppressLint("MissingPermission")
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Synchronized
internal fun publishFriendRequestNotifications(context: Context, profile: String, friends: List<FriendSummary>) {
    val now = Instant.now()
    val pending = friends.mapNotNull { friend ->
        if (friend.status != FriendshipStatus.PENDING_INBOUND) return@mapNotNull null
        val id = friend.requestId ?: return@mapNotNull null
        val expiry = friend.requestExpiresAt?.let { runCatching { Instant.parse(it) }.getOrNull() }
            ?: return@mapNotNull null
        (id to expiry).takeIf { expiry.isAfter(now) }
    }.toMap()
    val manager = context.getSystemService(NotificationManager::class.java)
    val prefix = "friend-request:$profile:"
    for (notification in manager.activeNotifications) {
        val tag = notification.tag ?: continue
        if (notification.id == NOTIFICATION_ID && tag.startsWith(prefix) && tag.removePrefix(prefix) !in pending) {
            manager.cancel(tag, NOTIFICATION_ID)
        }
    }

    val prefs = context.getSharedPreferences("friend-request-notifications", Context.MODE_PRIVATE)
    val expired = prefs.all.filterValues { it is Long && it <= now.toEpochMilli() }
    if (expired.isNotEmpty()) prefs.edit { expired.keys.forEach { remove(it) } }
    if (pending.isEmpty() || !manager.areNotificationsEnabled() || !canPostNotifications(context)) return
    manager.createNotificationChannel(NotificationChannel(
        CHANNEL_ID, context.getString(R.string.friend_request_notification_channel), NotificationManager.IMPORTANCE_DEFAULT,
    ))
    if (manager.getNotificationChannel(CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE) return
    val intent = PendingIntent.getActivity(
        context, NOTIFICATION_ID,
        Intent(context, MainActivity::class.java).setAction(ACTION_OPEN_FRIEND_REQUESTS)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    for ((id, expiry) in pending) {
        val tag = prefix + id
        if (prefs.contains(tag)) continue
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_autplay_listening_room)
            .setContentTitle(context.getString(R.string.friend_request_notification_channel))
            .setContentText(context.getString(R.string.friend_request_notification_body))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .setTimeoutAfter(expiry.toEpochMilli() - now.toEpochMilli())
            .setContentIntent(intent)
            .build()
        try {
            manager.notify(tag, NOTIFICATION_ID, notification)
            prefs.edit { putLong(tag, expiry.toEpochMilli()) }
        } catch (_: SecurityException) {
            // Android can revoke permission between checking and publishing.
            return
        }
    }
}
