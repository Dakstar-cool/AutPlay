package app.autplay.ui

import android.app.Activity
import android.content.Intent
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.core.app.ActivityOptionsCompat
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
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

    @Test
    fun signedOutScreenShowsServerQrPasswordToggleAndEditableLogin() {
        var submitted: Pair<String, String>? = null
        val qrAddress = "https://from-qr.example"
        val registry = object : ActivityResultRegistry(), ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry get() = this
            override fun <I, O> onLaunch(
                requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?,
            ) {
                dispatchResult(requestCode, Activity.RESULT_OK,
                    Intent().putExtra(EnrollmentQrScannerActivity.EXTRA_PAYLOAD, qrAddress))
            }
        }
        composeRule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                AutPlayTheme {
                    WelcomeOnboardingScreen(
                    startWithSignIn = true,
                    initialPublicId = "previous_user",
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
