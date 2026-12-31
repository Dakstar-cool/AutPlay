package app.autplay.ui.profilepairing

import android.content.res.Configuration
import android.graphics.Bitmap
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.autplay.application.profilepairing.PairingState
import app.autplay.application.selfpairing.SelfPairingIdentity
import app.autplay.application.selfpairing.SelfPairingQr
import app.autplay.application.selfpairing.SelfPairingRecipientState
import app.autplay.application.selfpairing.SelfPairingSourceState
import app.autplay.application.selfpairing.SelfPairingStatus
import java.io.File
import java.time.Instant
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic fixtures only. Capture the card directly; production Profile stays FLAG_SECURE. */
@RunWith(AndroidJUnit4::class)
class SelfPairingCardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val qrDescription: String
        get() = app.autplay.localizedAppContext(compose.activity, app.autplay.ui.AppLanguage.Russian)
            .getString(app.autplay.R.string.profile_invitation_qr_description)

    @Test
    fun darkRussianQrFitsCompactScreenAndKeepsSecretOutOfSemantics() {
        val secret = "A".repeat(43).toByteArray()
        val identity = SelfPairingIdentity(ID, 1, "a".repeat(64), "https://example.test", "https://example.test")
        val qr = SelfPairingQr(ID, identity, Instant.parse("2099-01-01T12:15:00Z"), secret)
        val payload = qr.encode().toString(Charsets.UTF_8)
        try {
            render(SelfPairingUiState(source = SelfPairingSourceState.Ready(status("OPEN"), payload)))
            val node = compose.onNodeWithContentDescription(qrDescription)
            node.performScrollTo().assertIsDisplayed()
            val semantics = node.fetchSemanticsNode()
            assertEquals(listOf(qrDescription), semantics.config[SemanticsProperties.ContentDescription])
            assertTrue(semantics.boundsInRoot.left >= 0f)
            assertTrue(semantics.boundsInRoot.right <= compose.onRoot().fetchSemanticsNode().boundsInRoot.right)
            compose.onNodeWithText(payload).assertDoesNotExist()
            capture("self-pairing-qr-ru-dark.png")
        } finally { qr.close() }
    }

    @Test
    fun sourceApprovalRequiresButtonAndDisplaysComparisonCode() {
        val decision = AtomicReference<Pair<String, String?>?>(null)
        render(SelfPairingUiState(source = SelfPairingSourceState.Ready(status("CLAIMED"), null)),
            SelfPairingActions(decide = { action, code -> decision.set(action to code) }))
        compose.onNodeWithText("1234 5678 9012").assertIsDisplayed()
        compose.runOnIdle { assertNull(decision.get()) }
        capture("self-pairing-approval-ru-dark.png")
        compose.onNodeWithText("Коды совпадают — разрешить подключение").performScrollTo().performClick()
        compose.runOnIdle { assertEquals("APPROVE" to "123456789012", decision.get()) }
    }

    @Test
    fun recipientConfirmationNamesAccountAndNeverSubmitsOnRender() {
        val account = AtomicReference<String?>(null)
        val approved = status("APPROVED").copy(accountLabel = "@listener")
        render(SelfPairingUiState(recipient = SelfPairingRecipientState.AwaitingAccountConfirmation(approved, ORIGIN)),
            SelfPairingActions(confirmAccount = account::set))
        compose.onNodeWithText("Сервер аккаунта · $ORIGIN").assertIsDisplayed()
        compose.onNodeWithText("1234 5678 9012").assertDoesNotExist()
        compose.onNodeWithText("Убедитесь, что на обоих телефонах одинаковый код:").assertDoesNotExist()
        compose.runOnIdle { assertNull(account.get()) }
        capture("self-pairing-account-ru-dark.png")
        compose.onNodeWithText("Войти как @listener").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(ID, account.get()) }
    }

    @Test
    fun legacyDisplayNameIsNotPresentedAsARegisteredLogin() {
        val approved = SelfPairingRecipientState.AwaitingAccountConfirmation(status("APPROVED"), ORIGIN)
        render(SelfPairingUiState(recipient = approved), localeTag = { "en" })
        compose.onNodeWithText("Sign in as Моя музыка").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("1234 5678 9012").assertDoesNotExist()
    }

    @Test
    fun quotaRefusalIsLocalizedPendingAndRetryable() {
        var retries = 0
        val state = SelfPairingUiState(
            recipient = SelfPairingRecipientState.Blocked(
                "account_device_limit_reached",
                pending = true,
            ),
        )
        val actions = SelfPairingActions(retryRecipient = { retries += 1 })
        val locale = mutableStateOf("ru")

        render(state, actions, localeTag = { locale.value })
        compose.onNodeWithText("Достигнут лимит устройств для аккаунта.").assertIsDisplayed()
        compose.onNodeWithText("Закрыть").assertDoesNotExist()
        capture("self-pairing-quota-ru-dark.png")
        compose.onNodeWithText("Проверить и продолжить").performClick()
        compose.runOnIdle { assertEquals(1, retries) }

        compose.runOnIdle { locale.value = "en" }
        settle()
        compose.onNodeWithText("Your account has reached its device limit.").assertIsDisplayed()
        compose.onNodeWithText("Close").assertDoesNotExist()
        capture("self-pairing-quota-en-dark.png", title = "Connect your phones")
    }

    @Test
    fun pendingRecipientProtectsWindowAndHidesCompetingFirstBind() {
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ProfilePairingScreen(ProfilePairingUiState(
                        pairing = PairingState.NotConnected,
                        selfPairing = SelfPairingUiState(recipient = SelfPairingRecipientState.WaitingForApproval(status("CLAIMED"))),
                    ), ProfilePairingActions())
                }
            }
        }
        settle()
        compose.onNodeWithText("1234 5678 9012").performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            assertTrue(compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        }
        compose.onNodeWithText(compose.activity.getString(app.autplay.R.string.profile_check_server)).assertDoesNotExist()
    }

    @Test
    fun completedRecipientCanCloseBeforeScanningAnotherPhone() {
        var dismissed = false
        render(SelfPairingUiState(recipient = SelfPairingRecipientState.Connected, canScan = true),
            SelfPairingActions(dismissRecipient = { dismissed = true }))
        compose.onNodeWithText("Закрыть").performClick()
        compose.runOnIdle { assertTrue(dismissed) }
    }

    private fun render(
        state: SelfPairingUiState,
        actions: SelfPairingActions = SelfPairingActions(),
        localeTag: () -> String = { "ru" },
    ) {
        compose.setContent {
            val config = Configuration(compose.activity.resources.configuration).apply {
                setLocale(Locale.forLanguageTag(localeTag()))
            }
            val localized = compose.activity.createConfigurationContext(config)
            CompositionLocalProvider(LocalContext provides localized, LocalConfiguration provides config, LocalResources provides localized.resources) {
                app.autplay.ui.AutPlayTheme {
                    Surface(Modifier.fillMaxSize()) {
                        Column(Modifier.verticalScroll(rememberScrollState())) { SelfPairingCard(state, actions) }
                    }
                }
            }
        }
        settle()
    }

    private fun settle() {
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
    }

    private fun capture(name: String, title: String = "Подключение телефонов") {
        compose.onNodeWithText(title).performScrollTo()
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        File(compose.activity.getExternalFilesDir(null), name).outputStream().use {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    private fun status(state: String) = SelfPairingStatus(
        ceremonyId = ID, state = state, revision = 2, expiresAt = Instant.parse("2099-01-01T12:15:00Z"),
        claimId = ID, claimHash = "b".repeat(64), deviceName = "Новый телефон", keyThumbprint = "c".repeat(64),
        comparisonCode = "123456789012", accountId = ID, accountLabel = "Моя музыка", approvalOperationId = ID, deviceId = null,
    )

    companion object {
        private const val ID = "11111111-1111-4111-8111-111111111111"
        private const val ORIGIN = "https://sona.example"
    }
}
