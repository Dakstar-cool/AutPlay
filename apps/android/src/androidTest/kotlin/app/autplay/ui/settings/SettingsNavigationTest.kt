package app.autplay.ui.settings

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.autplay.CheckForAndroidUpdate
import app.autplay.LocalCheckForAndroidUpdate
import app.autplay.R
import app.autplay.application.storage.StorageResult
import app.autplay.application.storage.StorageUsage
import app.autplay.data.settings.NonSecretSettings
import app.autplay.ui.AutPlayTheme
import app.autplay.ui.AutPlayNavigationState
import app.autplay.ui.UiDestination
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SettingsNavigationTest {
    @get:Rule val compose = createComposeRule()

    @Test fun pressedSwitchKeepsRoundedCornersAndCancelDoesNotToggle() {
        var changes = 0
        compose.setContent {
            AutPlayTheme(interfaceAnimationsEnabled = false) {
                SettingsSwitchRow("Mobile data", false, Modifier.testTag("metered")) { changes++ }
            }
        }
        val row = compose.onNodeWithTag("metered")
        val idle = row.captureToImage().toPixelMap()
        row.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(250)
        val pressed = row.captureToImage().toPixelMap()
        row.performTouchInput { cancel() }
        assertEquals(idle[0, 0], pressed[0, 0])
        org.junit.Assert.assertNotEquals(idle[idle.width / 2, 5], pressed[pressed.width / 2, 5])
        assertEquals(0, changes)
        row.performClick()
        compose.runOnIdle { assertEquals(1, changes) }
    }

    @Test fun elevenTapsOpenOneRiddleAndAnswerOrGithubDismissesIt() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val prefsName = "riddle-test-${java.util.UUID.randomUUID()}"
        val settingsContext = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences(if (name == "about_riddles") prefsName else name, mode)
        }
        val questions = context.resources.getStringArray(R.array.about_riddles)
        val solutions = context.resources.getStringArray(R.array.about_riddle_answers)
        var link: String? = null
        val uri = object : UriHandler {
            override fun openUri(uri: String) { link = uri }
        }
        try {
            compose.setContent {
                AutPlayTheme {
                    CompositionLocalProvider(LocalContext provides settingsContext, LocalUriHandler provides uri) {
                        SettingsProductScreen(NonSecretSettings(), {}, {}, {}, {}, {}, {},
                            onNavigate = {}, page = UiDestination.SettingsAbout)
                    }
                }
            }
            val version = compose.onNodeWithTag("settings-about-version")
            val answer = compose.onNodeWithTag("settings-about-riddle-answer")
            val check = compose.onNodeWithText(context.getString(R.string.about_riddle_check))
            repeat(10) { version.performClick() }
            answer.assertDoesNotExist()
            version.performClick()
            compose.onNodeWithText(questions[0]).assertIsDisplayed()
            answer.performTextInput("123")
            check.performClick()
            compose.onNodeWithText(context.getString(R.string.about_riddle_retry)).assertIsDisplayed()
            answer.performTextReplacement(solutions[0].substringBefore('|'))
            check.performClick()
            answer.assertDoesNotExist()
            repeat(11) { version.performClick() }
            compose.onNodeWithText(questions[1]).assertIsDisplayed()
            compose.onNodeWithText(context.getString(R.string.about_open_github)).performClick()
            answer.assertDoesNotExist()
            compose.runOnIdle { assertEquals("https://github.com/Dakstar-cool/AutPlay", link) }
            assertEquals(UiDestination.Home, AutPlayNavigationState.Saver.restore(
                listOf("previous-process", UiDestination.Settings.route, UiDestination.SettingsAbout.route),
            )?.current)
        } finally {
            context.deleteSharedPreferences(prefsName)
        }
    }

    @Test fun aboutChecksForUpdatesAndReportsTheResult() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val firstResult = CompletableDeferred<Result<Boolean>>()
        var attempts = 0
        val check: CheckForAndroidUpdate = {
            when (++attempts) {
                1 -> firstResult.await()
                2 -> Result.failure(IOException("offline"))
                else -> Result.success(true)
            }
        }
        compose.setContent {
            AutPlayTheme {
                CompositionLocalProvider(LocalCheckForAndroidUpdate provides check) {
                    SettingsProductScreen(NonSecretSettings(), {}, {}, {}, {}, {}, {},
                        onNavigate = {}, page = UiDestination.SettingsAbout)
                }
            }
        }

        fun label(res: Int) = compose.onNodeWithText(context.getString(res))
        val button = label(R.string.android_update_check)
        button.performClick()
        button.assertIsNotEnabled()
        label(R.string.android_update_checking).assertIsDisplayed()
        compose.runOnIdle { firstResult.complete(Result.success(false)) }
        label(R.string.android_update_current).assertIsDisplayed()

        button.performClick()
        label(R.string.android_update_check_failed).assertIsDisplayed()
        label(R.string.android_update_current).assertDoesNotExist()

        button.performClick()
        label(R.string.android_update_check_failed).assertDoesNotExist()
        compose.runOnIdle { assertEquals(3, attempts) }
    }

    @Test fun diagnosticsChecksAccountAccessAndOffersAccountSetupInLocalMode() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val bound = mutableStateOf(false)
        val settings = NonSecretSettings(
            serverBaseUrl = "https://api.example.test",
            streamBaseUrl = "https://stream.example.test",
            m5TrustEvidence = app.autplay.data.settings.M5TrustEvidence("a".repeat(32), "Test server"),
        )
        var page: UiDestination? = null
        var probes = 0
        compose.setContent {
            AutPlayTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SettingsProductScreen(settings, {}, {}, {}, {}, {}, {},
                        onNavigate = { page = it }, page = UiDestination.SettingsDiagnostics,
                        lastSyncAtMs = 1_000L,
                        checkConnection = if (bound.value) ({
                            probes++
                            if (probes == 2) throw java.io.IOException("offline")
                            if (probes == 3) throw app.autplay.application.server.ServerFeatureHttpException.from(503, null)
                            if (probes == 4) throw app.autplay.application.server.ServerFeatureHttpException.from(401, null)
                            if (probes == 5) throw app.autplay.application.server.ServerFeatureHttpException.from(403, null)
                            if (probes == 6) throw javax.net.ssl.SSLHandshakeException("fixture")
                        }) else null)
                }
            }
        }
        fun label(res: Int) = compose.onNodeWithText(context.getString(res))
        val server = compose.onNodeWithText(context.getString(app.autplay.R.string.profile_server_named, "Test server"))
        val stream = compose.onNodeWithText(context.getString(app.autplay.R.string.server_change_stream, settings.streamBaseUrl))
        val details = label(app.autplay.R.string.account_sync_details)
        label(app.autplay.R.string.settings_account_devices).performClick()
        server.assertDoesNotExist()
        stream.assertDoesNotExist()
        details.assertDoesNotExist()
        label(app.autplay.R.string.settings_developer_refresh).assertDoesNotExist()
        compose.runOnIdle { assertEquals(UiDestination.SettingsAccount, page); bound.value = true }
        server.performScrollTo().assertIsDisplayed()
        stream.performScrollTo().assertIsDisplayed()
        val completed = compose.onNodeWithText(context.getString(
            app.autplay.R.string.sync_last_success,
            java.text.DateFormat.getDateTimeInstance().format(java.util.Date(1_000L)),
        ))
        completed.performScrollTo().assertIsDisplayed()
        label(app.autplay.R.string.server_check_connection).performClick()
        label(app.autplay.R.string.settings_account_reachable).assertIsDisplayed()
        label(app.autplay.R.string.server_check_connection).performClick()
        label(app.autplay.R.string.settings_account_check_network).assertIsDisplayed()
        label(app.autplay.R.string.server_check_connection).performClick()
        label(app.autplay.R.string.settings_account_service_unavailable).assertIsDisplayed()
        label(app.autplay.R.string.server_check_connection).performClick()
        label(app.autplay.R.string.settings_account_sign_in_again).assertIsDisplayed()
        label(app.autplay.R.string.server_check_connection).performClick()
        label(app.autplay.R.string.account_sync_denied).assertIsDisplayed()
        label(app.autplay.R.string.server_check_connection).performClick()
        label(app.autplay.R.string.account_sync_trust_error).assertIsDisplayed()
        label(app.autplay.R.string.nav_server_features).assertDoesNotExist()
        completed.performScrollTo().assertIsDisplayed()
        details.performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(6, probes)
            assertEquals(UiDestination.SyncStatus, page)
        }
    }

    @Test fun recommendationsOpenTheirOwnPageAndBackReturnsToSettings() {
        var edits = 0
        val navigation = AutPlayNavigationState(UiDestination.Settings, emptyList())
        val signedOut = mutableStateOf(false)
        compose.setContent {
            AutPlayTheme(interfaceAnimationsEnabled = false) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SettingsProductScreen(
                        NonSecretSettings(accountSignedOut = signedOut.value), {}, {}, {}, {}, {}, {},
                        onNavigate = navigation::navigate, page = navigation.current,
                        editArtistChoices = if (signedOut.value) null else ({ edits++ }),
                    )
                }
            }
        }
        val artists = compose.onNodeWithTag("settings-edit-artists")
        val exclusions = compose.onNodeWithTag("settings-row-settings-exclusions")
        val section = compose.onNodeWithTag("settings-row-settings-recommendations")
        artists.assertDoesNotExist()
        exclusions.assertDoesNotExist()
        section.performScrollTo().performClick()
        section.assertDoesNotExist()
        compose.onNodeWithTag("settings-row-settings-playback").assertDoesNotExist()
        compose.runOnIdle { assertEquals(UiDestination.SettingsRecommendations, navigation.current) }
        artists.performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        compose.runOnIdle { assertEquals(1, edits) }
        exclusions.performScrollTo().assertHasClickAction()
        compose.runOnIdle { check(navigation.navigateBack()) }
        section.performScrollTo().assertIsDisplayed()
        exclusions.assertDoesNotExist()
        compose.runOnIdle { signedOut.value = true }
        section.assertDoesNotExist()
        compose.onNodeWithTag("settings-row-settings-playback").assertExists()
    }

    @Test fun largeTextKeepsProfileActionsSeparateAndTransferInPrivacy() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val page = mutableStateOf<UiDestination>(UiDestination.Settings)
        var exports = 0
        var imports = 0
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                AutPlayTheme {
                    Column(Modifier.width(288.dp).verticalScroll(rememberScrollState())) {
                        SettingsProductScreen(
                            NonSecretSettings(), {}, {}, {}, {}, { exports++ }, { imports++ },
                            onNavigate = { page.value = it }, page = page.value,
                            profileName = "A long listener name",
                        )
                    }
                }
            }
        }
        val avatar = compose.onNodeWithTag("settings-avatar-actions")
        val profile = compose.onNodeWithTag("settings-row-profile")
        avatar.assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        check(avatar.getUnclippedBoundsInRoot().right <= profile.getUnclippedBoundsInRoot().left)
        compose.onNodeWithTag("settings-row-privacy-data").performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.settings_export)).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.settings_import)).performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(1, exports)
            assertEquals(1, imports)
            page.value = UiDestination.SettingsAbout
        }
        compose.onNodeWithText(context.getString(R.string.settings_transfer)).assertDoesNotExist()
        compose.onNodeWithTag("settings-row-settings-diagnostics").performScrollTo().assertIsDisplayed()
    }

    @Test fun storageKeepsButtonsInPlaceAndRetainsSizesOnlyWhileValid() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val usage = StorageUsage(4000, 100, 200, 300, 0, 1000, 0, 200, 10, 0)
        val first = CompletableDeferred<StorageResult>()
        val refresh = CompletableDeferred<StorageResult>()
        var measurements = 0
        compose.setContent {
            AutPlayTheme(interfaceAnimationsEnabled = false) {
                Column(Modifier.width(288.dp).verticalScroll(rememberScrollState())) {
                    StoragePage { clear ->
                        if (clear) throw IOException("inventory after clearing failed")
                        if (++measurements == 1) first.await() else refresh.await()
                    }
                }
            }
        }
        val update = compose.onNodeWithTag("storage-refresh")
        val clear = compose.onNodeWithTag("storage-clear")
        val total = compose.onNodeWithText(android.text.format.Formatter.formatShortFileSize(context, usage.total))
        val initialBounds = update.assertIsNotEnabled().getUnclippedBoundsInRoot()
        clear.assertIsNotEnabled()
        compose.onNodeWithText(context.getString(R.string.storage_temporary)).assertExists()
        compose.onNodeWithText(context.getString(R.string.storage_kept)).assertExists()
        compose.mainClock.advanceTimeBy(500)
        update.assertTextEquals(context.getString(R.string.storage_measuring))
        assertEquals(initialBounds, update.getUnclippedBoundsInRoot())
        compose.runOnIdle { first.complete(StorageResult(usage)) }
        assertEquals(initialBounds, update.assertIsEnabled().getUnclippedBoundsInRoot())
        total.assertExists()
        update.performScrollTo().performClick()
        clear.assertIsNotEnabled()
        total.assertExists()
        compose.runOnIdle { refresh.complete(StorageResult(usage)) }
        clear.performScrollTo().assertIsEnabled().performClick()
        compose.onNodeWithTag("storage-confirm").performClick()
        total.assertDoesNotExist()
        clear.assertIsNotEnabled()
        update.assertIsEnabled()
        compose.onNodeWithTag("storage-status").assertTextEquals(context.getString(R.string.storage_error))
    }

    @Test fun storageConfirmsOnceReportsActualResultAndSupportsLargeText() {
        val before = StorageUsage(4000, 100, 200, 300, 0, 1000, 0, 200, 10, 0)
        val finished = CompletableDeferred<StorageResult>()
        var clears = 0
        compose.setContent {
            AutPlayTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                    Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) {
                        StoragePage { clear ->
                            if (!clear) StorageResult(before) else {
                                clears++
                                finished.await()
                            }
                        }
                    }
                }
            }
        }
        val clear = compose.onNodeWithTag("storage-clear")
        clear.performScrollTo().assertIsEnabled().performClick()
        compose.onNodeWithTag("storage-cancel").performClick()
        compose.runOnIdle { assertEquals(0, clears) }
        clear.performClick()
        compose.onNodeWithTag("storage-confirm").performClick()
        clear.assertIsNotEnabled()
        compose.onNodeWithTag("storage-refresh").assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(1, clears)
            finished.complete(StorageResult(before.copy(streams = 0, covers = 0), freed = 210L))
        }
        compose.onNodeWithTag("storage-status").performScrollTo().assertIsDisplayed()
        clear.assertIsNotEnabled()
        compose.onNodeWithTag("storage-refresh").assertIsEnabled()
    }

    @Test fun profileAndEightSectionsNavigateAndLocalAudioActionIsDirect() {
        val page = mutableStateOf<UiDestination>(UiDestination.Settings)
        var audioRequests = 0
        compose.setContent {
            AutPlayTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SettingsProductScreen(NonSecretSettings(), {}, {}, {}, {}, {}, {},
                        onNavigate = { page.value = it }, page = page.value, onChooseAudio = { audioRequests++ })
                }
            }
        }
        compose.onNodeWithTag("settings-row-settings-downloads").assertDoesNotExist()
        compose.onNodeWithTag("settings-row-profile").performClick()
        compose.runOnIdle { assertEquals(UiDestination.Profile, page.value) }
        assertEquals(8, UiDestination.settingsNavigation.size)
        assertEquals(UiDestination.SettingsStorage, UiDestination.fromRoute("settings-storage"))
        UiDestination.settingsNavigation.forEach { destination ->
            compose.runOnIdle { page.value = UiDestination.Settings }
            compose.onNodeWithTag("settings-row-${destination.route}").performScrollTo().performClick()
            compose.runOnIdle { assertEquals(destination, page.value) }
        }
        compose.runOnIdle { page.value = UiDestination.SettingsMusic }
        compose.onNodeWithTag("settings-add-audio").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, audioRequests) }
        compose.runOnIdle { page.value = UiDestination.SettingsAbout }
        compose.onNodeWithTag("settings-row-settings-diagnostics").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(UiDestination.SettingsDiagnostics, page.value) }
    }
}
