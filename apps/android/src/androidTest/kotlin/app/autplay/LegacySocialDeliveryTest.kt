package app.autplay

import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.edit
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.domain.ServerProfileId
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacySocialDeliveryTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    @Suppress("DEPRECATION")
    fun installedAppHasNoPushIngressAndRetainsMediaServices() {
        val flags = PackageManager.GET_SERVICES or PackageManager.GET_RECEIVERS or
            PackageManager.GET_ACTIVITIES or PackageManager.MATCH_DISABLED_COMPONENTS
        val app = context.packageManager.getPackageInfo(context.packageName, flags)
        val services = app.services.orEmpty().map { it.name }
        val components = services + app.receivers.orEmpty().map { it.name } + app.activities.orEmpty().map { it.name }
        assertFalse(components.any { it.startsWith("org.unifiedpush.") || it.endsWith(".WavePushService") })
        assertTrue("app.autplay.playback.AutPlayPlaybackService" in services)
        assertTrue("app.autplay.download.AutPlayDownloadService" in services)
    }

    @Test
    fun upgradeRemovesOldEndpointsEvenOfflineAndRetriesOnlyForTheActiveProfile() = runBlocking {
        val name = "test-social-cleanup-" + UUID.randomUUID()
        val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val first = ServerProfileId(UUID.randomUUID().toString())
        val second = ServerProfileId(UUID.randomUUID().toString())
        val local = mutableListOf<String>()
        val remote = mutableListOf<ServerProfileId>()
        var online = false
        suspend fun runCleanup(profile: ServerProfileId?) {
            retireLegacyRegistrations(prefs, profile, { local.add(it) }) {
                remote.add(it)
                online
            }
        }
        try {
            runCleanup(first)
            assertTrue(local.isEmpty() && remote.isEmpty())
            prefs.edit {
                for (id in listOf(first.value, second.value)) {
                    putBoolean("$id.enabled", true)
                    putString("$id.endpoint", "https://example.invalid/topic")
                    putString("$id.public-key", "old-key")
                    putString("$id.auth", "old-auth")
                    putString("$id.status", "registered")
                }
            }
            runCleanup(null)
            assertEquals(setOf(first.value, second.value), local.toSet())
            assertTrue(remote.isEmpty())
            assertEquals(setOf("$first.remove-remote", "$second.remove-remote"), prefs.all.keys)
            runCleanup(first)
            online = true
            runCleanup(first)
            runCleanup(first)
            assertEquals(listOf(first, first), remote)
            assertEquals(setOf("$second.remove-remote"), prefs.all.keys)
            runCleanup(second)
            assertEquals(listOf(first, first, second), remote)
            assertEquals(2, local.size)
            assertTrue(prefs.all.isEmpty())
        } finally {
            context.deleteSharedPreferences(name)
        }
    }
}
