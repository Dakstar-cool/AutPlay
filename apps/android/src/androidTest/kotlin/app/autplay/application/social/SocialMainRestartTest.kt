package app.autplay.application.social

import android.content.Context
import android.os.Build
import android.os.Process
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.AutPlayRuntime
import app.autplay.MainActivity
import app.autplay.R
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.sync.SyncBindingInitializer
import app.autplay.data.security.AndroidKeystoreCredentialStore
import app.autplay.data.security.SessionCredentialEnvelope
import app.autplay.data.security.SessionCredentialEnvelopeCodec
import app.autplay.data.settings.CURRENT_ONBOARDING_REVISION
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.DeviceId
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import app.autplay.localizedAppContext
import app.autplay.ui.AppLanguage
import java.time.Duration
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Alternating fresh processes on two disposable QA emulators, without clearing either profile. */
@UnstableApi
class SocialMainRestartTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val strings by lazy { localizedAppContext(context, AppLanguage.English) }
    private val client = OkHttpClient.Builder().followRedirects(false).callTimeout(Duration.ofSeconds(10)).build()

    @Test fun bothProfilesStayUnfriendedAfterColdLaunch() {
        val argument = InstrumentationRegistry.getArguments().getString("socialMainStep")
        assumeTrue(context.packageName == "app.autplay.qa.musicshare" && argument != null)
        require(Build.VERSION.SDK_INT >= 29 && Build.HARDWARE in setOf("ranchu", "goldfish"))
        val step = requireNotNull(argument).toInt()
        require(step in 1..5)
        val actor = if (step % 2 == 1) "alice" else "bob"
        val peer = if (actor == "alice") "Bob" else "Alice"
        val initial = fixture(actor)
        assertEquals(step - 1, initial.number("stage"))
        assertEquals(initial.text(actor), initial.text("account_id"))
        assertEquals(initial.text(peer.lowercase()), initial.text("peer_id"))
        assertEquals(if (step <= 3) 1 else 0, initial.number("friends"))
        val processStart = Process.getStartElapsedRealtime()
        val previous = context.getSharedPreferences("social-main-restart", Context.MODE_PRIVATE)
        if (step <= 2) {
            check(!previous.contains("step"))
            installFixture(actor, initial)
        } else {
            assertEquals(step - 2, previous.getInt("step", 0))
            check(processStart > previous.getLong("started", Long.MAX_VALUE)) { "Expected a new application process" }
        }
        // Do not repair a lost login or replace credentials on the next launch.
        val settings = runBlocking { applicationNonSecretSettingsStore(context).settings.first() }
        assertEquals(ORIGIN, settings.serverBaseUrl)
        assertEquals(initial.text("account_id"), settings.activeUserId?.value)
        assertEquals(initial.text("device_id"), settings.deviceId?.value)
        assertEquals(initial.text("public_id"), settings.pendingPublicId)
        val profile = requireNotNull(settings.activeServerProfileId).value
        if (step > 2) assertEquals(previous.getString("profile", null), profile)

        ActivityScenario.launch(MainActivity::class.java).use {
            awaitNode(hasTestTag("open-profile-settings")).performClick()
            awaitNode(hasTestTag("settings-row-profile")).performScrollTo().performClick()
            awaitNode(hasText(strings.getString(R.string.profile_friends)))
                .performScrollTo().assertIsDisplayed().assertHasNoClickAction()
            awaitNode(hasText("@" + initial.text("public_id"))).performScrollTo().assertIsDisplayed()

            val remove = strings.getString(R.string.ui_friends_refresh_remove_title).removeSuffix("?")
            val confirmed = hasAnyAncestor(hasTestTag("friends-confirmed"))
            if (step <= 3) {
                awaitNode(confirmed and hasText(peer)).performScrollTo().assertIsDisplayed()
                val action = awaitNode(confirmed and hasText(remove) and isEnabled()).performScrollTo().assertIsDisplayed()
                if (step == 3) {
                    action.performClick()
                    val dialog = hasAnyAncestor(isDialog())
                    awaitNode(dialog and hasText(peer)).assertIsDisplayed()
                    awaitNode(dialog and hasText(strings.getString(R.string.social_remove)) and isEnabled()).performClick()
                }
            }
            if (step >= 3) {
                // An unloaded or failed snapshot displays a different message, even when the count is zero.
                awaitNode(confirmed and hasText(strings.getString(R.string.social_no_friends)))
                    .performScrollTo().assertIsDisplayed()
                compose.onNodeWithText(strings.getString(R.string.ui_friends_refresh_confirmed, 0)).assertExists()
                compose.onNodeWithText(peer).assertDoesNotExist()
                compose.onNodeWithText(remove).assertDoesNotExist()
            }
            compose.onNodeWithText(strings.getString(R.string.ui_friends_refresh_no_incoming)).assertExists()
            compose.onNodeWithText(strings.getString(R.string.ui_friends_refresh_no_outgoing)).assertExists()
            val observed = fixture(actor)
            assertTrue("No fresh server snapshot", observed.number("snapshots") > initial.number("snapshots"))
            assertEquals(if (step < 3) 1 else 0, observed.number("friends"))
        }
        check(previous.edit().putInt("step", step).putLong("started", processStart).putString("profile", profile).commit())
        assertEquals(step, fixture(actor, step).number("stage"))
    }

    private fun installFixture(actor: String, data: JsonObject): Unit = runBlocking {
        val settings = applicationNonSecretSettingsStore(context)
        val existing = settings.settings.first()
        check(existing.activeServerProfileId == null && existing.activeUserId == null &&
            existing.portableAccountId == null && existing.serverBaseUrl == null) { "A fresh QA install is required" }
        val binding = ClientEventBinding(UserId(data.text("account_id")), DeviceId(data.text("device_id")),
            ServerProfileId(LocalId.random().value))
        SyncBindingInitializer(AutPlayRuntime.database(context)).ensure(binding)
        AndroidKeystoreCredentialStore(context).write(binding.serverProfileId,
            SessionCredentialEnvelopeCodec.encode(SessionCredentialEnvelope("qa-$actor", null, 0)))
        settings.update(NonSecretSettings(activeServerProfileId = binding.serverProfileId, activeUserId = binding.userId,
            deviceId = binding.deviceId, serverBaseUrl = ORIGIN, streamBaseUrl = ORIGIN,
            appLanguage = AppLanguage.English.storedValue, onboardingRevision = CURRENT_ONBOARDING_REVISION,
            pendingPublicId = data.text("public_id")))
    }

    private fun awaitNode(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        compose.waitUntil(20_000) {
            try {
                compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
            } catch (error: IllegalStateException) {
                if (error.message?.startsWith("No compose hierarchies found") != true) throw error
                false
            }
        }
        return compose.onNode(matcher)
    }

    private fun fixture(actor: String, step: Int? = null): JsonObject {
        val path = if (step == null) "fixture" else "stage/$step"
        val request = Request.Builder().url("$ORIGIN/$path").header("Authorization", "Bearer qa-$actor")
        if (step != null) request.post("{}".toRequestBody("application/json".toMediaType()))
        return client.newCall(request.build()).execute().use {
            check(it.code == 200) { "Fixture $path returned ${it.code}" }
            Json.parseToJsonElement(it.body.string()).jsonObject
        }
    }

    private fun JsonObject.text(name: String): String = getValue(name).jsonPrimitive.content
    private fun JsonObject.number(name: String): Int = getValue(name).jsonPrimitive.int

    private companion object { const val ORIGIN = "http://127.0.0.1:18540" }
}
