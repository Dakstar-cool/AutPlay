package app.autplay.ui

import android.graphics.Bitmap
import android.os.Build
import android.view.View
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.R
import app.autplay.application.accountrecovery.AccountDeletionSourceState
import app.autplay.application.accountrecovery.AccountDeletionStatus
import app.autplay.application.playback.ActiveQueueContext
import app.autplay.application.profilepairing.PairingState
import app.autplay.application.selfpairing.SelfPairingSourceState
import app.autplay.application.selfpairing.SelfPairingStatus
import app.autplay.data.settings.NonSecretSettings
import app.autplay.playback.presentation.PlaybackControlGate
import app.autplay.playback.presentation.PlaybackPresentationState
import app.autplay.playback.presentation.PlaybackStatus
import app.autplay.ui.player.NowPlayingScreen
import app.autplay.ui.profilepairing.AccountDeletionActions
import app.autplay.ui.profilepairing.AccountDeletionCard
import app.autplay.ui.profilepairing.AccountDeletionUiState
import app.autplay.ui.profilepairing.AccountRecoveryActions
import app.autplay.ui.profilepairing.AccountRecoveryCard
import app.autplay.ui.profilepairing.AccountRecoveryUiState
import app.autplay.ui.profilepairing.AccountSignInScreen
import app.autplay.ui.profilepairing.ProfilePairingActions
import app.autplay.ui.profilepairing.ProfilePairingScreen
import app.autplay.ui.profilepairing.ProfilePairingUiState
import app.autplay.ui.profilepairing.SelfPairingActions
import app.autplay.ui.profilepairing.SelfPairingUiState
import app.autplay.ui.settings.SettingsProductScreen
import java.io.File
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Separate QA package only. No account runtime, media service or system screenshot. */
@SdkSuppress(minSdkVersion = 29)
class SecureReturnDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private enum class Page { Password, Qr, Recovery, Deletion, Settings, Library, Player }

    private val page = mutableStateOf(Page.Settings)
    private val fixtureId = "11111111-1111-4111-8111-111111111111"
    private val track = CoreTrackUiItem("qa-entry", "Quiet Signals", "Test Ensemble")

    @Test
    fun ordinaryScreensAfterSensitiveFlowsInOneWindow() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("secureReturn") == "true")
        assumeTrue(Build.VERSION.SDK_INT >= 29 && compose.activity.packageName == "app.autplay.qa.musicshare")
        val owner = compose.activity
        compose.setContent {
            AutPlayTheme(artworkSettings = NonSecretSettings(), interfaceAnimationsEnabled = false) {
                val current = page.value
                key(current) {
                    val tag = when (current) {
                        Page.Settings, Page.Library, Page.Player -> "ordinary-$current"
                        else -> "private-form"
                    }
                    Surface(Modifier.fillMaxSize().testTag(tag)) { TestPage(current) }
                }
            }
        }
        checkFlag(owner, false)

        show(Page.Password)
        compose.onNode(hasSetTextAction()).assertIsDisplayed()
        checkFlag(owner, true)
        click(owner, R.string.account_sign_in_server)
        captureOrdinaryScreens(owner, "password")

        show(Page.Qr)
        compose.onNodeWithContentDescription(owner.getString(R.string.profile_invitation_qr_description))
            .performScrollTo().assertIsDisplayed()
        checkFlag(owner, true)
        click(owner, R.string.self_pairing_cancel)
        captureOrdinaryScreens(owner, "qr")

        show(Page.Recovery)
        checkFlag(owner, false)
        click(owner, R.string.recovery_manual)
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(3)
        checkFlag(owner, true)
        click(owner, R.string.recovery_manual)
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        checkFlag(owner, false)
        show(Page.Settings)
        captureOrdinaryScreens(owner, "recovery")

        show(Page.Deletion)
        checkFlag(owner, false)
        click(owner, R.string.deletion_request)
        val inDialog = hasAnyAncestor(isDialog())
        compose.onNode(inDialog and hasClickAction() and hasText(owner.getString(R.string.deletion_request)))
            .assertIsNotEnabled()
        checkFlag(owner, true)
        compose.waitUntil(5_000) {
            compose.runOnUiThread {
                otherWindows(owner).any {
                    it.hasWindowFocus() && (it.layoutParams as? WindowManager.LayoutParams)?.let { params ->
                        params.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
                    } == true
                }
            }
        }
        compose.onNode(inDialog and hasText(owner.getString(R.string.recovery_cancel))).performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        checkFlag(owner, false)
        show(Page.Settings)
        captureOrdinaryScreens(owner, "deletion")
    }

    private fun show(target: Page) {
        compose.runOnIdle { page.value = target }
        compose.waitForIdle()
    }

    private fun click(owner: ComponentActivity, resource: Int) {
        compose.onNodeWithText(owner.getString(resource)).performScrollTo().performClick()
    }

    private fun checkFlag(owner: ComponentActivity, expected: Boolean) {
        compose.runOnIdle {
            assertSame(owner, compose.activity)
            val actual = owner.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
            assertEquals("FLAG_SECURE on ${page.value}", expected, actual)
        }
    }

    private fun otherWindows(owner: ComponentActivity) = WindowInspector.getGlobalWindowViews().filter {
        it !== owner.window.decorView && it.isAttachedToWindow && it.visibility == View.VISIBLE
    }

    private fun captureOrdinaryScreens(owner: ComponentActivity, scenario: String) {
        // Require the real close action to have completed before selecting another page.
        compose.onNodeWithTag("ordinary-Settings").assertIsDisplayed()
        for ((target, marker) in listOf(
            Page.Settings to "settings-theme-toggle",
            Page.Library to "library-overview-list",
            Page.Player to "now-playing-panel",
        )) {
            show(target)
            compose.onNodeWithTag(marker).assertIsDisplayed()
            compose.onNodeWithTag("private-form").assertDoesNotExist()
            compose.onNode(isDialog()).assertDoesNotExist()
            compose.waitUntil(5_000) {
                compose.runOnUiThread { owner.hasWindowFocus() && otherWindows(owner).isEmpty() }
            }
            checkFlag(owner, false)
            val bitmap = compose.onNodeWithTag("ordinary-$target").assertIsDisplayed()
                .captureToImage().asAndroidBitmap()
            try {
                val first = bitmap.getPixel(0, 0)
                check((0 until bitmap.height step 12).any { y ->
                    (0 until bitmap.width step 12).any { x -> bitmap.getPixel(x, y) != first }
                }) { "Blank image for $scenario / $target" }
                val output = File(owner.cacheDir, "secure-return-$scenario-${target.name.lowercase()}.png")
                output.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally {
                bitmap.recycle()
            }
        }
    }

    @Composable
    private fun TestPage(current: Page) {
        when (current) {
            Page.Password -> AccountSignInScreen(
                publicId = "qa_listener",
                onBackToServer = { page.value = Page.Settings },
                signIn = { _, _ -> error("Unexpected sign-in") },
            )
            Page.Library -> LibraryOverview(
                LibraryOverviewUiState(1, listOf(track), emptyList(), track.id),
                PaddingValues(0.dp), {}, {}, {}, {}, {}, {}, false,
            )
            Page.Player -> NowPlayingScreen(
                PlaybackPresentationState(
                    mediaId = track.id, title = track.title, artist = track.artist,
                    positionMs = 42_000, bufferedPositionMs = 75_000, durationMs = 180_000,
                    isSeekable = true, context = ActiveQueueContext.Loaded("queue", track.id, "USER"),
                    controls = PlaybackControlGate.Allowed, seekEnabled = true, shuffleEnabled = true,
                    repeatEnabled = true, playbackStatus = PlaybackStatus.Ready,
                ),
                {}, {}, {}, {}, {}, {}, {}, {}, true, {},
            )
            else -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                when (current) {
                    Page.Qr -> PairingQr()
                    Page.Recovery -> AccountRecoveryCard(AccountRecoveryUiState(canRecover = true), AccountRecoveryActions())
                    Page.Deletion -> AccountDeletionCard(
                        AccountDeletionUiState(
                            AccountDeletionSourceState.Ready(AccountDeletionStatus(fixtureId, 1, 1, true, null)),
                            canManage = true,
                        ),
                        AccountDeletionActions(request = { _, _ -> error("Unexpected deletion") }),
                    )
                    Page.Settings -> SettingsProductScreen(
                        settings = NonSecretSettings(), onUpdate = {}, onAppLanguageChange = {},
                        onChooseLibraryRoot = {}, onRescanLibraryRoot = {}, onExportSettings = {},
                        onImportSettings = {}, onNavigate = {}, page = UiDestination.SettingsAppearance,
                    )
                }
            }
        }
    }

    @Composable
    private fun PairingQr() {
        val status = SelfPairingStatus(
            ceremonyId = fixtureId, state = "OPEN", revision = 1, expiresAt = Instant.parse("2099-01-01T12:15:00Z"),
            claimId = null, claimHash = null, deviceName = null, keyThumbprint = null, comparisonCode = null,
            accountId = null, accountLabel = null, approvalOperationId = null, deviceId = null,
        )
        ProfilePairingScreen(
            ProfilePairingUiState(
                pairing = PairingState.NotConnected,
                selfPairing = SelfPairingUiState(source = SelfPairingSourceState.Ready(status, "Sample QR, no account")),
            ),
            ProfilePairingActions(selfPairing = SelfPairingActions(decide = { action, _ ->
                check(action == "CANCEL")
                page.value = Page.Settings
            })),
            showHero = false,
        )
    }
}
