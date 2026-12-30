package app.autplay.ui

import android.app.Activity
import android.content.Intent
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.ActivityOptionsCompat
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.EnrollmentQrScannerActivity
import app.autplay.R
import app.autplay.application.portableaccount.PendingAccountConnection
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class WelcomeOnboardingScreenTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val phrase = "first-users-test-phrase"

    @Test
    fun createsAccountOnceAndOpensHomeWithoutIntermediateSteps() {
        val finish = CompletableDeferred<Unit>()
        var creates = 0
        var completed: Pair<UiDestination, String>? = null
        var material: CharArray? = null
        composeRule.setContent {
            AutPlayTheme {
                WelcomeOnboardingScreen(
                    createAccount = { id, secret ->
                        creates++
                        assertEquals("local_listener", id)
                        assertEquals(phrase, secret.concatToString())
                        material = secret
                        finish.await()
                        true
                    },
                    onComplete = { destination, id -> completed = destination to id; true },
                )
            }
        }
        fillValidForm()
        submit().performScrollTo().performClick()
        submit().assertIsNotEnabled().performClick()
        composeRule.runOnIdle { assertEquals(1, creates); finish.complete(Unit) }
        composeRule.waitUntil(5_000) { completed != null }
        composeRule.runOnIdle {
            assertEquals(UiDestination.Home to "local_listener", completed)
            assertTrue(requireNotNull(material).all { it == '\u0000' })
        }
    }

    @Test
    fun invalidPasswordAndMismatchExplainWhySubmissionIsBlocked() {
        composeRule.setContent {
            AutPlayTheme {
                WelcomeOnboardingScreen(createAccount = { _, _ -> true }, onComplete = { _, _ -> true })
            }
        }
        field(R.string.ui_friends_refresh_public_id_label).performTextInput("local_listener")
        field(R.string.portable_account_password).performScrollTo().performTextInput("short")
        field(R.string.portable_account_password_repeat).performScrollTo().performTextInput("different")
        composeRule.onNodeWithText(context.getString(R.string.onboarding_password_invalid))
            .performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.onboarding_password_mismatch))
            .performScrollTo().assertIsDisplayed()
        submit().assertIsNotEnabled()
        field(R.string.portable_account_password).performScrollTo().performTextReplacement(phrase)
        field(R.string.portable_account_password_repeat).performScrollTo().performTextReplacement(phrase)
        submit().assertIsEnabled()
    }

    @Test
    fun failedCreationKeepsTheFormAndAllowsRetry() {
        var creates = 0
        var completions = 0
        composeRule.setContent {
            AutPlayTheme {
                WelcomeOnboardingScreen(
                    createAccount = { _, _ -> ++creates > 1 },
                    onComplete = { _, _ -> completions++; true },
                )
            }
        }
        fillValidForm()
        submit().performScrollTo().performClick()
        composeRule.onNodeWithText(context.getString(R.string.onboarding_save_failed))
            .performScrollTo().assertIsDisplayed()
        field(R.string.ui_friends_refresh_public_id_label).assertTextContains("@Local_Listener")
        submit().performScrollTo().assertIsEnabled().performClick()
        composeRule.waitUntil(5_000) { completions == 1 }
        composeRule.runOnIdle { assertEquals(2, creates) }
    }

    @Test
    fun existingAccountUsesItsIdWithoutCreatingAnotherAccount() {
        var chosenId: String? = null
        composeRule.setContent {
            AutPlayTheme {
                WelcomeOnboardingScreen(
                    createAccount = { _, _ -> error("Must not create an existing account") },
                    existingAccount = { _, id, _ -> chosenId = id; true },
                    onComplete = { _, _ -> error("Existing-account route owns navigation") },
                )
            }
        }
        field(R.string.onboarding_listen_offline).assertIsDisplayed()
        field(R.string.onboarding_connect_sona).assertIsEnabled().performScrollTo().performClick()
        field(R.string.profile_server_origin).performTextInput("https://music.example")
        field(R.string.ui_friends_refresh_public_id_label).performTextInput("@Local_Listener")
        field(R.string.portable_account_password).performScrollTo().performTextInput(phrase)
        composeRule.onNodeWithText(context.getString(R.string.portable_account_sign_in)).performScrollTo().performClick()
        composeRule.waitUntil(5_000) { chosenId != null }
        composeRule.runOnIdle { assertEquals("local_listener", chosenId) }
    }

    @Test
    fun signInShowsTheDeviceLimitWhenTheServerRejectsEnrollment() {
        composeRule.setContent {
            AutPlayTheme {
                WelcomeOnboardingScreen(
                    startWithSignIn = true,
                    initialPublicId = "existing_user",
                    initialServer = "https://music.example",
                    existingAccount = { _, _, _ -> false },
                    serverSignInError = { "ACCOUNT_DEVICE_LIMIT_REACHED" },
                    onComplete = { _, _ -> error("Sign-in must not create an account") },
                )
            }
        }

        field(R.string.portable_account_password).performScrollTo().performTextInput(phrase)
        field(R.string.portable_account_sign_in).performScrollTo().performClick()
        field(R.string.self_pairing_limit).performScrollTo().assertIsDisplayed()
    }

    private fun serverQr(qrAddress: String) =
        object : ActivityResultRegistry(), ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry get() = this
            override fun <I, O> onLaunch(
                requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?,
            ) {
                dispatchResult(requestCode, Activity.RESULT_OK,
                    Intent().putExtra(EnrollmentQrScannerActivity.EXTRA_PAYLOAD, qrAddress))
            }
        }

    @Test
    fun firstRunCreatesAccountOnScannedServerAndKeepsAddressWhenSwitchingModes() {
        val origin = "https://from-qr.example"
        val registry = serverQr(origin)
        var submitted: Pair<String, String>? = null
        var material: CharArray? = null
        composeRule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                AutPlayTheme {
                    WelcomeOnboardingScreen(
                        createAccount = { _, _ -> error("Local creation cannot enroll a device") },
                        existingAccount = { _, _, _ -> error("Registration must not attempt sign-in") },
                        newServerAccount = { server, id, password ->
                            assertEquals(phrase, password.concatToString())
                            material = password
                            submitted = server to id
                            true
                        },
                        onComplete = { _, _ -> error("Wait for a confirmed binding") },
                    )
                }
            }
        }
        field(R.string.onboarding_connect_sona).performScrollTo().performClick()
        field(R.string.profile_scan_server_qr).performScrollTo().performClick()
        field(R.string.portable_account_create).performScrollTo().performClick()
        field(R.string.profile_server_origin).assertTextContains(origin)
        field(R.string.ui_friends_refresh_public_id_label).performScrollTo().performTextInput("@Local_Listener")
        field(R.string.portable_account_password).performScrollTo().performTextInput(phrase)
        field(R.string.portable_account_password_repeat).performScrollTo().performTextInput("wrong")
        field(R.string.onboarding_create_on_server).assertIsNotEnabled()
        field(R.string.onboarding_sign_in_mode).performScrollTo().performClick()
        field(R.string.portable_account_password_repeat).assertDoesNotExist()
        field(R.string.portable_account_sign_in).assertIsNotEnabled()
        field(R.string.portable_account_create).performScrollTo().performClick()
        field(R.string.ui_friends_refresh_public_id_label).assertTextContains("@Local_Listener")
        field(R.string.portable_account_password).performScrollTo().performTextReplacement(phrase)
        field(R.string.portable_account_password_repeat).performScrollTo().performTextReplacement(phrase)
        field(R.string.onboarding_create_on_server).performScrollTo().assertIsEnabled().performClick()
        composeRule.waitUntil(5_000) { submitted != null }
        composeRule.runOnIdle {
            assertEquals(origin to "local_listener", submitted)
            assertTrue(requireNotNull(material).all { it == '\u0000' })
        }
    }

    @Test
    fun pendingConnectionReplacesTheFormAndRetriesWithoutAPassword() {
        val target = PendingAccountConnection("https://original.example", "original_user", "fixture-commit")
        val checking = mutableStateOf(true)
        val retried = mutableListOf<PendingAccountConnection>()
        val finish = CompletableDeferred<Unit>()
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent {
            AutPlayTheme {
                WelcomeOnboardingScreen(
                    initialServer = "https://other.example",
                    initialPublicId = "other_user",
                    pendingEnrollment = true,
                    pendingConnection = target,
                    checkingConnection = checking.value,
                    resumeConnection = { retried += it; finish.await(); false },
                    existingAccount = { _, _, _ -> error("Must not start a sign-in") },
                    newServerAccount = { _, _, _ -> error("Must not register again") },
                    onComplete = { _, _ -> error("Unconfirmed connection") },
                )
            }
        }
        restoration.emulateSavedInstanceStateRestore()
        composeRule.onNodeWithText(target.apiOrigin).assertIsDisplayed()
        composeRule.onNodeWithText("@${target.publicId}").assertIsDisplayed()
        field(R.string.profile_server_origin).assertDoesNotExist()
        field(R.string.profile_scan_server_qr).assertDoesNotExist()
        field(R.string.ui_friends_refresh_public_id_label).assertDoesNotExist()
        field(R.string.portable_account_password).assertDoesNotExist()
        field(R.string.onboarding_listen_offline).assertDoesNotExist()
        field(R.string.portable_account_create).assertDoesNotExist()
        field(R.string.onboarding_check_connection).assertIsNotEnabled()
        composeRule.runOnIdle { checking.value = false }
        field(R.string.onboarding_check_connection).performScrollTo().assertIsEnabled().performClick()
        field(R.string.onboarding_check_connection).assertIsNotEnabled().performClick()
        composeRule.runOnIdle {
            assertEquals(listOf(target), retried)
            finish.complete(Unit)
        }
        field(R.string.portable_account_pending).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun interruptedLocalSetupOnlyOffersOfflineUnlock() {
        var completed: String? = null
        composeRule.setContent {
            AutPlayTheme {
                WelcomeOnboardingScreen(
                    savedPublicId = "local_listener",
                    openSavedAccount = { id, material -> id == "local_listener" && material.concatToString() == phrase },
                    existingAccount = { _, _, _ -> error("Local setup must stay offline") },
                    newServerAccount = { _, _, _ -> error("Local setup must never register on Sona") },
                    onComplete = { _, id -> completed = id; true },
                )
            }
        }
        composeRule.onNodeWithText("@local_listener").assertIsDisplayed()
        field(R.string.profile_server_origin).assertDoesNotExist()
        field(R.string.profile_scan_server_qr).assertDoesNotExist()
        field(R.string.onboarding_continue_connection).assertDoesNotExist()
        field(R.string.account_sign_in).assertIsNotEnabled()
        field(R.string.portable_account_password).performScrollTo().performTextInput(phrase)
        field(R.string.account_sign_in).performScrollTo().performClick()
        composeRule.runOnIdle { assertEquals("local_listener", completed) }
    }

    @Test
    fun retainedRegistrationRestoresOriginalServerWithoutAPendingScreen() {
        val origin = "https://original.example"
        val restored = mutableStateOf(false)
        composeRule.setContent {
            AutPlayTheme {
                WelcomeOnboardingScreen(
                    initialServer = if (restored.value) origin else "https://stale.example",
                    savedPublicId = if (restored.value) "original_user" else null,
                    continueServerAccount = { _, _, _ -> error("Restoring the address must not connect") },
                    existingAccount = { _, _, _ -> error("No sign-in on restore") },
                    onComplete = { _, _ -> error("Wait for explicit confirmation") },
                )
            }
        }
        composeRule.runOnIdle { restored.value = true }
        field(R.string.profile_server_origin).assertTextContains(origin)
        field(R.string.onboarding_continue_connection).assertIsNotEnabled()
        field(R.string.onboarding_check_connection).assertDoesNotExist()
    }

    @Test
    fun expiredRegistrationKeepsTheOriginalIdAndAllowsVerifiedOfflineAccess() {
        val target = PendingAccountConnection("https://original.example", "original_user", "fixture-commit")
        val pending = mutableStateOf(true)
        var errorCode = "ACCOUNT_CHALLENGE_EXPIRED"
        var completed: String? = null
        composeRule.setContent {
            AutPlayTheme {
                WelcomeOnboardingScreen(
                    initialPublicId = "other_user",
                    pendingEnrollment = pending.value,
                    pendingConnection = target.takeIf { pending.value },
                    resumeConnection = { pending.value = false; false },
                    savedPublicId = target.publicId.takeUnless { pending.value },
                    continueServerAccount = saved@{ server, id, material ->
                        assertEquals(target.apiOrigin, server)
                        assertEquals(target.publicId, id)
                        if (material.concatToString() == "wrong") {
                            errorCode = "ACCOUNT_SAVED_PASSWORD_INVALID"
                            return@saved false
                        }
                        assertEquals(phrase, material.concatToString())
                        errorCode = "ACCOUNT_LIMIT_REACHED"
                        false
                    },
                    serverSignInError = { errorCode },
                    openSavedAccount = { id, material -> id == target.publicId && material.concatToString() == phrase },
                    existingAccount = { _, _, _ -> error("Use the saved account") },
                    newServerAccount = { _, _, _ -> error("Never replace the saved account") },
                    onComplete = { _, id -> completed = id; true },
                )
            }
        }
        field(R.string.onboarding_check_connection).performScrollTo().performClick()
        composeRule.onNodeWithText(context.getString(R.string.onboarding_saved_profile, target.publicId)).assertIsDisplayed()
        field(R.string.profile_server_origin).assertTextContains(target.apiOrigin)
        field(R.string.ui_friends_refresh_public_id_label).assertDoesNotExist()
        field(R.string.portable_account_password_repeat).assertDoesNotExist()
        field(R.string.portable_account_create).assertDoesNotExist()
        field(R.string.onboarding_continue_connection).assertIsNotEnabled()
        field(R.string.account_sign_in_offline).assertIsNotEnabled()
        field(R.string.portable_account_password).performScrollTo().performTextInput("wrong")
        field(R.string.onboarding_continue_connection).performScrollTo().performClick()
        field(R.string.account_offline_password_invalid).performScrollTo().assertIsDisplayed()
        field(R.string.portable_account_password).performScrollTo().performTextReplacement(phrase)
        field(R.string.onboarding_continue_connection).performScrollTo().performClick()
        field(R.string.onboarding_saved_limit).performScrollTo().assertIsDisplayed()
        field(R.string.profile_server_origin).performScrollTo().performTextReplacement("")
        field(R.string.onboarding_continue_connection).assertIsNotEnabled()
        field(R.string.account_sign_in_offline).performScrollTo().assertIsEnabled().performClick()
        composeRule.runOnIdle { assertEquals(target.publicId, completed) }
    }

    @Test
    fun signedOutScreenShowsServerQrPasswordToggleAndEditableLogin() {
        var submitted: Pair<String, String>? = null
        val qrAddress = "https://from-qr.example"
        val registry = serverQr(qrAddress)
        composeRule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                AutPlayTheme {
                    WelcomeOnboardingScreen(
                    startWithSignIn = true,
                    initialPublicId = "previous_user",
                    newServerAccount = { _, _, _ -> error("Cannot replace a signed-out account") },
                    initialServer = "https://music.example",
                    onOfflineSignIn = {},
                    existingAccount = { origin, id, _ -> submitted = origin to id; true },
                        onComplete = { _, _ -> error("Sign-in must not create an account") },
                    )
                }
            }
        }
        field(R.string.profile_scan_server_qr).performScrollTo().assertIsDisplayed().performClick()
        field(R.string.profile_server_origin).assertTextContains(qrAddress)
        field(R.string.portable_account_create).assertDoesNotExist()
        field(R.string.account_sign_in_offline).performScrollTo().assertIsDisplayed()
        field(R.string.ui_friends_refresh_public_id_label).performScrollTo().performTextReplacement("remote_user")
        field(R.string.portable_account_password).performScrollTo().performTextInput(phrase)
        composeRule.onNodeWithContentDescription(context.getString(R.string.account_show_password))
            .performScrollTo().performClick()
        composeRule.onNodeWithContentDescription(context.getString(R.string.account_hide_password)).assertIsDisplayed().performClick()
        field(R.string.portable_account_sign_in).performScrollTo().performClick()
        composeRule.waitUntil(5_000) { submitted != null }
        composeRule.runOnIdle { assertEquals(qrAddress to "remote_user", submitted) }
    }

    private fun fillValidForm() {
        field(R.string.ui_friends_refresh_public_id_label).performTextInput("@Local_Listener")
        field(R.string.portable_account_password).performScrollTo().performTextInput(phrase)
        field(R.string.portable_account_password_repeat).performScrollTo().performTextInput(phrase)
    }

    private fun field(label: Int) = composeRule.onNodeWithText(context.getString(label))
    private fun submit() = field(R.string.onboarding_continue_local)
}
