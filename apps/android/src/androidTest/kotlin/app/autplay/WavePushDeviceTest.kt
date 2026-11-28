package app.autplay

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.DeviceId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.unifiedpush.android.connector.UnifiedPush

class WavePushDeviceTest {
    @Test fun receiveAfterClosingThroughTheInstalledDistributor() = runBlocking<Unit> {
        val phase = InstrumentationRegistry.getArguments().getString("wavePushPhase")
        val context = ApplicationProvider.getApplicationContext<Context>()
        assumeTrue(context.packageName == "app.autplay.qa" && phase in listOf("subscribe", "verify", "clean"))
        val store = applicationNonSecretSettingsStore(context)
        val profile = ServerProfileId(UUID(0, 2215).toString())
        val registration = WavePushRegistration(context, profile.value)
        val proof = context.noBackupFilesDir.resolve("wave-push-qa-subscription.json")
        when (phase) {
            "subscribe" -> {
                assertNull(store.settings.first().activeServerProfileId)
                assertTrue("ntfy is installed", "io.heckel.ntfy" in UnifiedPush.getDistributors(context))
                store.mutate {
                    it.copy(
                        activeServerProfileId = profile,
                        activeUserId = UserId(UUID(0, 2216).toString()),
                        deviceId = DeviceId(UUID(0, 2217).toString()),
                    )
                }
                UnifiedPush.saveDistributor(context, "io.heckel.ntfy")
                registration.start()
                val subscription = withTimeout(25_000) {
                    while (registration.subscription() == null) delay(100)
                    requireNotNull(registration.subscription())
                }
                proof.writeText(buildJsonObject {
                    put("endpoint", subscription.endpoint)
                    put("key", subscription.publicKey)
                    put("auth", subscription.auth)
                }.toString())
            }
            "verify" -> {
                val notifications = context.getSystemService(NotificationManager::class.java)
                val invitation = notifications.activeNotifications.single { it.notification.channelId == "wave_invitations" }
                assertEquals(context.getString(R.string.wave_invite_notification_body),
                    invitation.notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString())
            }
            "clean" -> {
                if (store.settings.first().activeServerProfileId == profile) {
                    registration.stop()
                    clearWaveInvitationNotification(context)
                    store.mutate { it.copy(activeServerProfileId = null, activeUserId = null, deviceId = null) }
                    proof.delete()
                }
            }
            else -> Unit
        }
    }
}
