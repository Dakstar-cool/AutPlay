package app.autplay

import android.Manifest
import android.app.NotificationManager
import android.os.SystemClock
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.social.FriendSummary
import app.autplay.application.social.FriendshipStatus
import java.time.Instant
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Test

class FriendRequestNotificationsTest {
    @Test
    @SdkSuppress(minSdkVersion = 33)
    fun sameRequestIsShownOnceAndHandledRequestIsRemoved() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        val profile = UUID.randomUUID().toString()
        val pending = FriendSummary(
            UUID.randomUUID().toString(), "Listener", FriendshipStatus.PENDING_INBOUND,
            requestId = UUID.randomUUID().toString(), requestExpiresAt = Instant.now().plusSeconds(120).toString(),
        )
        val manager = context.getSystemService(NotificationManager::class.java)
        val tag = "friend-request:$profile:${pending.requestId}"
        fun displayed() = manager.activeNotifications.count { it.tag == tag }
        fun awaitDisplayed(expected: Int) {
            val deadline = SystemClock.elapsedRealtime() + 3_000
            while (displayed() != expected && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(25)
            }
            assertEquals(expected, displayed())
        }
        try {
            publishFriendRequestNotifications(context, profile, listOf(pending))
            awaitDisplayed(1)
            publishFriendRequestNotifications(context, profile, listOf(pending))
            awaitDisplayed(1)
            publishFriendRequestNotifications(context, profile, emptyList())
            awaitDisplayed(0)
            publishFriendRequestNotifications(context, profile, listOf(pending))
            SystemClock.sleep(200)
            assertEquals(0, displayed())
        } finally {
            publishFriendRequestNotifications(context, profile, emptyList())
        }
    }
}
