package app.autplay.ui

import android.app.Activity
import android.content.Intent
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.core.app.ActivityOptionsCompat
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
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
import app.autplay.FirstRunPhone
import app.autplay.MainSelfPairingUi
import app.autplay.R
import app.autplay.application.portableaccount.PendingAccountConnection
import app.autplay.application.selfpairing.SelfPairingRecipientState
import app.autplay.rememberPhoneQrScanner
import app.autplay.ui.profilepairing.AccountSignInScreen
import app.autplay.ui.profilepairing.SelfPairingActions
import app.autplay.ui.profilepairing.SelfPairingUiState
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class WelcomeOnboardingScreenTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val phrase = "abcdefgh"

    @Test
    fun firstScreenOffersRegistrationDirectlyAndExplainsServerQr() {
        composeRule.setContent {
            AutPlayTheme {
                WelcomeOnboardingScreen(
                    onComplete = { _, _ -> true },
                    existingAccount = { _, _, _ -> true },
                    newServerAccount = { _, _, _ -> true },
                )
            }
        }
        field(R.string.account_register_direct).performScrollTo().performClick()
        field(R.string.onboarding_register_mode).assertIsSelected()
        field(R.string.account_server_address_help).performScrollTo().assertIsDisplayed()
        field(R.string.account_register_help).performScrollTo().assertIsDisplayed()
        field(R.string.portable_account_password_repeat).performScrollTo().assertIsDisplayed()
        field(R.string.onboarding_sign_in_mode).performScrollTo().performClick()
        field(R.string.portable_account_password_repeat).assertDoesNotExist()
        field(R.string.account_login_help).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun largeTextKeepsBothModesReachableAndPasswordsSeparate() {
        composeRule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                AutPlayTheme {
                    WelcomeOnboardingScreen(
                        onComplete = { _, _ -> true },
                        existingAccount = { _, _, _ -> true },
                        newServerAccount = { _, _, _ -> true },
                    )
                }
            }
        }
        field(R.string.onboarding_connect_sona).performScrollTo().performClick()
        field(R.string.onboarding_sign_in_mode).assertIsSelected()
        field(R.string.onboarding_register_mode).assertIsNotSelected().performScrollTo().assertIsDisplayed().performClick()
        field(R.string.onboarding_register_mode).assertIsSelected()
        field(R.string.account_start_id_rules).assertDoesNotExist()
        field(R.string.portable_account_password_rules).assertDoesNotExist()
        field(R.string.profile_server_origin).performScrollTo().performTextInput("https://sona.example")
        field(R.string.portable_account_login).performScrollTo().performTextInput("listener")
        field(R.string.portable_account_password).performScrollTo().performTextInput(phrase)
        field(R.string.account_start_id_rules).assertDoesNotExist()
        field(R.string.portable_account_password_rules).assertDoesNotExist()
        field(R.string.portable_account_password_repeat).performScrollTo().performTextInput(phrase)
        field(R.string.onboarding_create_on_server).performScrollTo().assertIsDisplayed().assertIsEnabled()
        field(R.string.onboarding_sign_in_mode).performScrollTo().performClick()
        field(R.string.onboarding_sign_in_mode).assertIsSelected()
        field(R.string.profile_server_origin).assertTextContains("https://sona.example")
        field(R.string.portable_account_login).assertTextContains("listener")
        field(R.string.portable_account_password_repeat).assertDoesNotExist()
        field(R.string.onboarding_login_submit).performScrollTo().assertIsNotEnabled()
    }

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
        field(R.string.portable_account_login).performTextInput("local_listener")
        field(R.string.portable_account_password).performScrollTo().performTextInput("abcdef!")
        field(R.string.portable_account_password_repeat).performScrollTo().performTextInput("different")
        composeRule.onNodeWithText(context.getString(R.string.portable_account_password_rules))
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
        field(R.string.portable_account_login).assertTextContains("@Local_Listener")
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
        field(R.string.portable_account_login).performTextInput("@Local_Listener")
        field(R.string.portable_account_password).performScrollTo().performTextInput(phrase)
        composeRule.onNodeWithText(context.getString(R.string.onboarding_login_submit)).performScrollTo().performClick()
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
        field(R.string.account_start_sign_in_sona).performScrollTo().performClick()
        field(R.string.self_pairing_limit).performScrollTo().assertIsDisplayed()
        field(R.string.account_start_quota_help).performScrollTo().assertIsDisplayed()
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
        field(R.string.onboarding_register_mode).performScrollTo().performClick()
        field(R.string.profile_server_origin).assertTextContains(origin)
        field(R.string.portable_account_login).performScrollTo().performTextInput("@Local_Listener")
        field(R.string.portable_account_password).performScrollTo().performTextInput(phrase)
        field(R.string.portable_account_password_repeat).performScrollTo().performTextInput("wrong")
        field(R.string.onboarding_create_on_server).assertIsNotEnabled()
        field(R.string.onboarding_sign_in_mode).performScrollTo().performClick()
        field(R.string.portable_account_password_repeat).assertDoesNotExist()
        field(R.string.onboarding_login_submit).assertIsNotEnabled()
        field(R.string.onboarding_register_mode).performScrollTo().performClick()
        field(R.string.portable_account_login).assertTextContains("@Local_Listener")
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
                    onConnectPhone = { error("A pending request cannot be replaced by a phone") },
                    onRecoverAccount = { _, _, _ -> error("Recovery must wait for the pending request") },
                    phoneContent = { error("Enrollment takes precedence over pairing") },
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
        field(R.string.portable_account_login).assertDoesNotExist()
        field(R.string.portable_account_password).assertDoesNotExist()
        field(R.string.onboarding_listen_offline).assertDoesNotExist()
        field(R.string.account_start_recover).assertDoesNotExist()
        field(R.string.account_start_forgot).assertDoesNotExist()
        field(R.string.account_start_second_phone).assertDoesNotExist()
        field(R.string.onboarding_register_mode).assertDoesNotExist()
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
    fun retainedRegistrationRestoresEditedAddressButNeverItsPassword() {
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent {
            AutPlayTheme {
                WelcomeOnboardingScreen(
                    initialServer = "https://first.example",
                    savedPublicId = "saved_user",
                    continueServerAccount = { _, _, _ -> error("Wait for explicit submission") },
                    openSavedAccount = { _, _ -> error("Wait for offline unlock") },
                    onComplete = { _, _ -> error("Unconfirmed connection") },
                )
            }
        }
        field(R.string.profile_server_origin).performScrollTo().performTextReplacement("second.example:8443")
        field(R.string.portable_account_password).performScrollTo().performTextInput(phrase)
        field(R.string.onboarding_continue_connection).assertIsEnabled()
        restoration.emulateSavedInstanceStateRestore()
        field(R.string.profile_server_origin).assertTextContains("second.example:8443")
        field(R.string.onboarding_continue_connection).assertIsNotEnabled()
        field(R.string.account_sign_in_offline).assertIsNotEnabled()
        field(R.string.profile_server_origin).performScrollTo().performTextReplacement("https://name:secret@music.example")
        restoration.emulateSavedInstanceStateRestore()
        composeRule.onNodeWithText("https://name:secret@music.example").assertDoesNotExist()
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
        field(R.string.portable_account_login).assertDoesNotExist()
        field(R.string.portable_account_password_repeat).assertDoesNotExist()
        field(R.string.onboarding_register_mode).assertDoesNotExist()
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
        field(R.string.account_sign_in_offline).assertIsNotEnabled()
        field(R.string.portable_account_password).performScrollTo().performTextInput(phrase)
        field(R.string.account_sign_in_offline).performScrollTo().assertIsEnabled().performClick()
        composeRule.runOnIdle { assertEquals(target.publicId, completed) }
    }

    @Test
    fun signedOutScreenPreservesTheOwnerAndAllowsServerChangeAndPasswordToggle() {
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
        field(R.string.onboarding_register_mode).assertDoesNotExist()
        field(R.string.account_sign_in_offline).performScrollTo().assertIsDisplayed()
        field(R.string.portable_account_login).assertDoesNotExist()
        composeRule.onNodeWithText(context.getString(R.string.account_start_saved, "previous_user"))
            .performScrollTo().assertIsDisplayed()
        field(R.string.account_start_forgot).assertDoesNotExist()
        field(R.string.portable_account_password).performScrollTo().performTextInput(phrase)
        composeRule.onNodeWithContentDescription(context.getString(R.string.account_show_password))
            .performScrollTo().performClick()
        composeRule.onNodeWithContentDescription(context.getString(R.string.account_hide_password)).assertIsDisplayed().performClick()
        field(R.string.account_start_sign_in_sona).performScrollTo().performClick()
        composeRule.waitUntil(5_000) { submitted != null }
        composeRule.runOnIdle { assertEquals(qrAddress to "previous_user", submitted) }
    }

    @Test
    fun recoveryReceivesOnlyNormalizedAddressAndIdAndClearsPasswordsBeforeReturning() {
        val requests = mutableListOf<Pair<String?, String?>>()
        composeRule.setContent {
            AutPlayTheme(interfaceAnimationsEnabled = false) {
                WelcomeOnboardingScreen(
                    existingAccount = { _, _, _ -> error("Unexpected sign-in") },
                    newServerAccount = { _, _, _ -> error("Unexpected registration") },
                    onRecoverAccount = { server, id, fromSignIn ->
                        assertEquals(requests.isNotEmpty(), fromSignIn)
                        requests += server to id
                    },
                    onComplete = { _, _ -> error("Unexpected completion") },
                )
            }
        }
        field(R.string.account_start_recover).performScrollTo().performClick()
        field(R.string.onboarding_connect_sona).performScrollTo().performClick()
        field(R.string.profile_server_origin).performTextInput("Music.Example:8443")
        field(R.string.onboarding_register_mode).performScrollTo().performClick()
        fillValidForm()
        field(R.string.account_start_forgot).assertDoesNotExist()
        field(R.string.onboarding_sign_in_mode).performScrollTo().performClick()
        field(R.string.portable_account_password).performScrollTo().performTextInput(phrase)
        field(R.string.account_start_forgot).performScrollTo().performClick()
        field(R.string.onboarding_login_submit).assertIsNotEnabled()
        field(R.string.profile_server_origin).performScrollTo().performTextReplacement("https://name:secret@music.example")
        field(R.string.account_start_forgot).performScrollTo().performClick()
        composeRule.runOnIdle {
            assertEquals(listOf(null to null, "https://music.example:8443" to "local_listener", null to "local_listener"), requests)
        }
    }

    @Test
    fun offlineForgotPasswordClearsMaterialAndDoesNotSignIn() {
        var forgotten = 0
        composeRule.setContent {
            AutPlayTheme {
                AccountSignInScreen("saved_user", onForgotPassword = { forgotten++ }) { _, _ ->
                    error("Recovery cannot submit the offline password")
                }
            }
        }
        field(R.string.portable_account_password).performScrollTo().performTextInput(phrase)
        field(R.string.account_sign_in).assertIsEnabled()
        field(R.string.account_start_forgot).performScrollTo().performClick()
        field(R.string.account_sign_in).assertIsNotEnabled()
        composeRule.runOnIdle { assertEquals(1, forgotten) }
    }

    @Test
    fun invalidQrBlocksStaleServerAndAddressChangeClearsBothRegistrationFields() {
        val registry = serverQr("invalid-secret-fixture")
        var submitted: String? = null
        composeRule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                AutPlayTheme {
                    WelcomeOnboardingScreen(
                        initialServer = "https://before.test",
                        existingAccount = { _, _, _ -> error("Unexpected sign-in") },
                        newServerAccount = { address, _, _ -> submitted = address; true },
                        onComplete = { _, _ -> error("Unexpected completion") },
                    )
                }
            }
        }
        field(R.string.onboarding_connect_sona).performClick()
        field(R.string.onboarding_register_mode).performScrollTo().performClick()
        fillValidForm()
        field(R.string.onboarding_create_on_server).assertIsEnabled()
        field(R.string.profile_scan_server_qr).performScrollTo().performClick()
        field(R.string.account_qr_invalid).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("invalid-secret-fixture").assertDoesNotExist()
        field(R.string.onboarding_create_on_server).assertIsNotEnabled()
        field(R.string.account_start_keep_address).performScrollTo().performClick()
        field(R.string.onboarding_create_on_server).assertIsEnabled()
        field(R.string.profile_server_origin).performScrollTo().performTextReplacement("https://after.test")
        field(R.string.onboarding_create_on_server).assertIsNotEnabled()
        field(R.string.portable_account_password).performScrollTo().performTextInput(phrase)
        field(R.string.onboarding_create_on_server).assertIsNotEnabled()
        field(R.string.portable_account_password_repeat).performScrollTo().performTextInput(phrase)
        field(R.string.onboarding_create_on_server).performScrollTo().performClick()
        composeRule.runOnIdle { assertEquals("https://after.test", submitted) }
    }

    @Test
    fun cameraCancellationAndRecreationReturnToThePhoneFlowWithoutCreatingAProfile() {
        var launched = 0
        var request = 0
        val registry = object : ActivityResultRegistry(), ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry get() = this
            override fun <I, O> onLaunch(
                requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?,
            ) {
                launched++
                request = requestCode
            }
        }
        val recipient = mutableStateOf<SelfPairingRecipientState>(SelfPairingRecipientState.Idle)
        var consumed: ByteArray? = null
        var inspected = 0
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                AutPlayTheme(interfaceAnimationsEnabled = false) {
                    val scan = rememberPhoneQrScanner(recipient.value == SelfPairingRecipientState.Idle) { raw ->
                        assertEquals("test-phone-qr", raw.toString(Charsets.UTF_8))
                        consumed = raw
                        inspected++
                        recipient.value = SelfPairingRecipientState.Blocked("SELF_PAIRING_QR_EXPIRED", false)
                    }
                    val ui = MainSelfPairingUi(
                        SelfPairingUiState(recipient = recipient.value),
                        SelfPairingActions(dismissRecipient = { recipient.value = SelfPairingRecipientState.Idle }),
                    )
                    WelcomeOnboardingScreen(
                        createAccount = { _, _ -> error("No intermediate profile") },
                        existingAccount = { _, _, _ -> error("Only an explicit password submission may sign in") },
                        onConnectPhone = scan,
                        onRecoverAccount = { _, _, _ -> error("Unexpected recovery") },
                        phoneContent = if (recipient.value == SelfPairingRecipientState.Idle) null else {
                            { usePassword -> FirstRunPhone(ui, usePassword) }
                        },
                        onComplete = { _, _ -> error("No verified binding") },
                    )
                }
            }
        }
        field(R.string.onboarding_connect_sona).assertIsDisplayed()
        field(R.string.onboarding_listen_offline).assertIsDisplayed()
        field(R.string.account_start_recover).performScrollTo().assertIsDisplayed()
        field(R.string.account_start_second_phone).performScrollTo().performClick()
        composeRule.runOnIdle { registry.dispatchResult(request, Activity.RESULT_CANCELED, null) }
        field(R.string.account_start_second_phone).performScrollTo().performClick()
        restoration.emulateSavedInstanceStateRestore()
        composeRule.runOnIdle {
            assertEquals(2, launched)
            assertEquals(0, inspected)
            registry.dispatchResult(request, Activity.RESULT_OK,
                Intent().putExtra(EnrollmentQrScannerActivity.EXTRA_PAYLOAD, "test-phone-qr"))
        }
        field(R.string.self_pairing_expired).performScrollTo().assertIsDisplayed()
        field(R.string.account_start_recover).assertDoesNotExist()
        field(R.string.profile_server_origin).assertDoesNotExist()
        composeRule.runOnIdle {
            assertEquals(1, inspected)
            assertTrue(requireNotNull(consumed).all { it == 0.toByte() })
        }
        field(R.string.account_start_use_password).performScrollTo().performClick()
        field(R.string.profile_server_origin).performScrollTo().assertIsDisplayed()
        field(R.string.portable_account_password_repeat).assertDoesNotExist()
        field(R.string.onboarding_login_submit).assertIsNotEnabled()
    }

    @Test
    fun resumedExchangeHasNoCompetingStartupActions() {
        var retried = 0
        val ui = MainSelfPairingUi(
            SelfPairingUiState(recipient = SelfPairingRecipientState.Blocked("account_device_limit_reached", true)),
            SelfPairingActions(retryRecipient = { retried++ }),
        )
        composeRule.setContent {
            AutPlayTheme {
                WelcomeOnboardingScreen(
                    onComplete = { _, _ -> error("Unconfirmed binding") },
                    existingAccount = { _, _, _ -> error("Unexpected sign-in") },
                    onConnectPhone = { error("Unexpected second scan") },
                    onRecoverAccount = { _, _, _ -> error("Recovery would bypass the journal") },
                    phoneContent = { usePassword -> FirstRunPhone(ui, usePassword) },
                )
            }
        }
        field(R.string.account_start_recover).assertDoesNotExist()
        field(R.string.account_start_use_password).assertDoesNotExist()
        field(R.string.account_start_second_phone).assertDoesNotExist()
        field(R.string.onboarding_listen_offline).assertDoesNotExist()
        field(R.string.self_pairing_done).assertDoesNotExist()
        field(R.string.account_start_quota_help).performScrollTo().assertIsDisplayed()
        field(R.string.self_pairing_retry).performScrollTo().performClick()
        composeRule.runOnIdle { assertEquals(1, retried) }
    }

    private fun fillValidForm() {
        field(R.string.portable_account_login).performScrollTo().performTextInput("@Local_Listener")
        field(R.string.portable_account_password).performScrollTo().performTextInput(phrase)
        field(R.string.portable_account_password_repeat).performScrollTo().performTextInput(phrase)
    }

    private fun field(label: Int) = if (label == R.string.profile_scan_server_qr) {
        composeRule.onNodeWithContentDescription(context.getString(label))
    } else composeRule.onNodeWithText(context.getString(label))
    private fun submit() = field(R.string.onboarding_continue_local)
}
