package app.autplay.ui.profilepairing

import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.activity.ComponentActivity
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.application.profilepairing.CapabilityState
import app.autplay.application.profilepairing.PairingFlowSnapshot
import app.autplay.application.profilepairing.PairingState
import app.autplay.application.profilepairing.TrustedServerIdentity
import app.autplay.application.profilepairing.AdmissionAccount
import app.autplay.application.profilepairing.AdmissionState
import app.autplay.domain.DeviceId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class ProfilePairingScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun localModeKeepsMusicAvailableAndOffersTrustedCheck() {
        render(ProfilePairingUiState(PairingState.NotConnected))

        compose.onNodeWithText(context.getString(R.string.profile_connection_local)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.profile_check_server)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.profile_local_body)).assertIsDisplayed()
    }

    @Test
    fun approvedAdmissionRequiresExplicitAccountConfirmation() {
        val confirmations = AtomicInteger(0)
        render(
            ProfilePairingUiState(
                pairing = connectedState(),
                admission = AdmissionUiState(
                    AdmissionState.Approved(
                        approvedCheckpoint(),
                        AdmissionAccount(UserId("66666666-6666-4666-8666-666666666666"), "Owner"),
                    ),
                ),
            ),
            ProfilePairingActions(admission = AdmissionActions(confirmAccount = confirmations::incrementAndGet)),
        )
        compose.onNodeWithText("Approved for Owner (66666666-6666-4666-8666-666666666666). Confirm this account before connecting.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Confirm account").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, confirmations.get()) }
    }

    @Test
    fun pendingAdmissionShowsAdminApprovalWithoutCodes() {
        val polls = AtomicInteger(0)
        render(
            ProfilePairingUiState(
                pairing = connectedState(),
                admission = AdmissionUiState(AdmissionState.Pending(approvedCheckpoint())),
            ),
            ProfilePairingActions(admission = AdmissionActions(poll = polls::incrementAndGet)),
        )
        compose.onNodeWithText(context.getString(R.string.admission_waiting_for_admin))
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Copy review locator")
            .assertDoesNotExist()
        compose.onNodeWithText("Copy comparison code")
            .assertDoesNotExist()
        compose.waitUntil(5_000L) { polls.get() > 0 }
    }

    @Test
    fun trustStepShowsNormalizedOriginAndFullIdentityFingerprint() {
        val snapshot = connectedState().snapshot
        val formattedFingerprint = snapshot.expectedIdentityThumbprintSha256
            .chunked(4)
            .joinToString(" ")
        render(
            ProfilePairingUiState(
                pairing = PairingState.AwaitingTrust(snapshot),
                serverLabel = "Personal server",
            ),
        )

        compose.onNodeWithText(
            context.getString(R.string.profile_confirmed_origin, snapshot.apiOrigin),
        ).assertIsDisplayed()
        compose.onNodeWithText(
            context.getString(R.string.profile_identity_fingerprint, formattedFingerprint),
        ).assertIsDisplayed()
    }

    @Test
    fun enrollmentConfirmationShowsAccountDeviceAndLocalChoiceBeforeExchange() {
        val chosen = AtomicReference<ExistingLocalDataChoice?>(null)
        val snapshot = connectedState().snapshot.copy(expectedDeviceId = null)
        render(
            ProfilePairingUiState(
                pairing = PairingState.AwaitingConfirmation(snapshot),
                serverLabel = "Personal server",
                accountLabel = "Owner",
                deviceLabel = "This phone",
                localDataChoiceRequired = true,
            ),
            ProfilePairingActions(chooseLocalData = chosen::set),
        )

        compose.onNodeWithText(context.getString(R.string.profile_account_named, "Owner")).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.profile_device_named, "This phone")).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.profile_local_data_choice_title)).assertIsDisplayed()
        assertSecure(false)
        compose.onNodeWithText(context.getString(R.string.profile_keep_on_phone)).performClick()
        compose.runOnIdle { assertEquals(ExistingLocalDataChoice.KEEP_ON_PHONE, chosen.get()) }
    }

    @Test
    fun fourAuthorizationsKeepIdenticalNamesSeparateAndShowLastActivity() {
        val rows = (1..4).map { i ->
            app.autplay.application.profilepairing.DeviceSummary(
                DeviceId("01000000-0000-4000-8000-00000000000$i"), "Galaxy", i == 1, "2026-11-21",
                lastSeenAtMs = if (i == 1) 1000L else null, authorizationCount = 1,
            )
        }
        render(ProfilePairingUiState(pairing = connectedState(), devices = rows))
        fun counted(name: String, n: Int) = context.getString(R.string.device_session_count, name, n)
        val explanation = context.getString(R.string.profile_authorizations_explained)
        compose.onNodeWithText(explanation).assertDoesNotExist()
        val total = counted(context.getString(R.string.profile_connected_sessions), 4)
        compose.onNodeWithText(total).performScrollTo().performClick()
        compose.onNodeWithText(explanation).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(counted(context.getString(R.string.device_this_phone, "Galaxy"), 1))
            .performScrollTo().assertIsDisplayed()
        val date = java.text.DateFormat.getDateTimeInstance().format(java.util.Date(1000L))
        compose.onNodeWithText(context.getString(R.string.device_last_seen, date)).performScrollTo().assertIsDisplayed()
        for (i in 2..4) {
            compose.onNodeWithText(counted("Galaxy · 2026-11-21 · 00000$i", 1)).performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithText(counted("Galaxy", 4)).assertDoesNotExist()
        compose.onNodeWithText(total).performScrollTo().performClick()
        compose.onNodeWithText(explanation).assertDoesNotExist()
    }

    @Test
    fun signedInAccountShowsSignOutAndDistinguishesReinstallFromCurrentPhone() {
        val current = app.autplay.application.profilepairing.DeviceSummary(
            app.autplay.domain.DeviceId("01000000-0000-4000-8000-000000000001"), "My phone", true)
        val previous = app.autplay.application.profilepairing.DeviceSummary(
            app.autplay.domain.DeviceId("01000000-0000-4000-8000-000000000002"), "My phone", false, "2026-11-21")
        render(ProfilePairingUiState(pairing = connectedState(), devices = listOf(current, previous),
            portableAccount = PortableAccountUiState(app.autplay.application.portableaccount.PortableAccountStatus(
                publicId = "listener"), true, true, null)))
        compose.onNodeWithText(context.getString(R.string.portable_account_create)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.account_sign_out)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.device_this_phone, "My phone")).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.device_disconnect)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.device_other_installations, 1)).performScrollTo().performClick()
        compose.onNodeWithText("My phone · 2026-11-21 · 000002").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.device_disconnect)).assertExists()
    }

    @Test
    fun legacyLogoutNeedsConfirmationWithoutInventingALocalPassword() {
        val calls = AtomicInteger(0)
        render(
            ProfilePairingUiState(pairing = connectedState(), portableAccount = PortableAccountUiState(
                app.autplay.application.portableaccount.PortableAccountStatus(error = "ACCOUNT_EXIT_UNAVAILABLE"),
                true, false, null)),
            ProfilePairingActions(confirmRemoteAction = { action, login, password ->
                assertEquals(ProfileRemoteAction.LOGOUT_CURRENT, action)
                assertEquals("", login)
                assertTrue(password.isEmpty())
                calls.incrementAndGet()
                true
            }),
        )
        compose.onNodeWithText(context.getString(R.string.profile_logout)).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.profile_confirm)).assertIsEnabled()
        assertSecure(false)
        compose.runOnIdle { assertEquals(0, calls.get()) }
        compose.onNodeWithText(context.getString(R.string.profile_confirm)).performClick()
        compose.runOnIdle { assertEquals(1, calls.get()) }
    }

    @Test
    fun connectedLogoutAllRequiresConfirmationAndSuppressesDuplicateAction() {
        val calls = AtomicInteger(0)
        val capturedPassword = AtomicReference<CharArray?>(null)
        val confirmation = CompletableDeferred<Boolean>()
        val login = "fixture_user"
        val password = "fixture-password"
        render(
            state = ProfilePairingUiState(
                pairing = connectedState(),
                accountLabel = "Music account",
                deviceLabel = "Phone",
                pendingSyncCount = 2,
            ),
            actions = ProfilePairingActions(
                performRemoteAction = { error("Logout must use protected confirmation") },
                confirmRemoteAction = { action, suppliedLogin, suppliedPassword ->
                    assertEquals(ProfileRemoteAction.LOGOUT_ALL, action)
                    assertEquals(login, suppliedLogin)
                    assertArrayEquals(password.toCharArray(), suppliedPassword)
                    capturedPassword.set(suppliedPassword)
                    calls.incrementAndGet()
                    confirmation.await()
                },
            ),
        )

        compose.onNodeWithText(context.getString(R.string.profile_connection_sync_pending)).assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, calls.get()) }
        compose.onNodeWithText(context.getString(R.string.profile_logout_all)).performClick()
        val title = context.getString(R.string.profile_confirm_logout_all_title)
        val confirm = compose.onNodeWithText(context.getString(R.string.profile_confirm))
        val loginField = compose.onNodeWithText(context.getString(R.string.portable_account_login))
        val passwordField = compose.onNodeWithText(context.getString(R.string.portable_account_password))
        compose.onNodeWithText(title).assertIsDisplayed()
        assertSecure(true)
        confirm.assertIsNotEnabled()
        compose.runOnIdle { assertEquals(0, calls.get()) }
        loginField.performTextInput(login)
        confirm.assertIsNotEnabled()
        passwordField.performTextInput(password)
        compose.runOnIdle { assertEquals(0, calls.get()) }
        try {
            confirm.assertIsEnabled().performClick()
            compose.waitUntil(5_000L) { calls.get() == 1 }
            confirm.assertIsDisplayed().assertIsNotEnabled().performTouchInput { click() }
            compose.onNodeWithText(context.getString(R.string.profile_cancel)).assertIsNotEnabled()
            loginField.assertIsNotEnabled()
            passwordField.assertIsNotEnabled()
            compose.runOnIdle {
                assertEquals(1, calls.get())
                confirmation.complete(true)
            }
            compose.waitUntil(5_000L) {
                compose.onAllNodesWithText(title).fetchSemanticsNodes().isEmpty()
            }
            compose.onNodeWithText(title).assertDoesNotExist()
            assertSecure(false)
            compose.runOnIdle {
                assertEquals(1, calls.get())
                val material = capturedPassword.get()
                assertNotNull(material)
                assertTrue("Confirmation must wipe the supplied password", material!!.all { it == '\u0000' })
            }
        } finally {
            confirmation.complete(false)
        }
    }

    @Test
    fun pendingLifecycleActionDisablesAllDestructiveControls() {
        render(ProfilePairingUiState(connectedState(), pendingRemoteAction = ProfileRemoteAction.LOGOUT_ALL))

        compose.onNodeWithText(context.getString(R.string.profile_logout)).assertIsNotEnabled()
        compose.onNodeWithText(context.getString(R.string.profile_logout_all)).assertIsNotEnabled()
        compose.onNodeWithText(context.getString(R.string.profile_revoke_device)).assertIsNotEnabled()
    }

    @Test
    fun cancellingLocalDataReviewDoesNotApplyAnyEvent() {
        val applied = AtomicReference<List<String>?>(null)
        val cancelled = AtomicInteger(0)
        render(
            ProfilePairingUiState(connectedState(), localDataReview = reviewState()),
            ProfilePairingActions(
                cancelLocalDataReview = { cancelled.incrementAndGet() },
                applyLocalDataSelection = applied::set,
            ),
        )

        compose.onNodeWithText(context.getString(R.string.profile_cancel)).performClick()
        compose.runOnIdle {
            assert(cancelled.get() == 1)
            assert(applied.get() == null)
        }
    }

    @Test
    fun localDataNeedsExplicitSelectionThenSecondApplyConfirmation() {
        val applied = AtomicReference<List<String>?>(null)
        render(
            ProfilePairingUiState(connectedState(), localDataReview = reviewState()),
            ProfilePairingActions(applyLocalDataSelection = applied::set),
        )

        compose.onNodeWithTag("profile-local-change-change-1").performClick()
        compose.onNodeWithText(context.getString(R.string.profile_apply_selected_changes)).performClick()
        compose.runOnIdle { assert(applied.get() == null) }
        compose.onNodeWithText(context.getString(R.string.profile_apply)).performClick()
        compose.runOnIdle { assert(applied.get() == listOf("change-1")) }
    }

    @Test
    fun localDataApplyIsSuppressedAfterFirstConfirmationWhilePending() {
        val calls = AtomicInteger(0)
        render(
            ProfilePairingUiState(connectedState(), localDataReview = reviewState()),
            ProfilePairingActions(applyLocalDataSelection = { calls.incrementAndGet() }),
        )

        compose.onNodeWithTag("profile-local-change-change-1").performClick()
        compose.onNodeWithText(context.getString(R.string.profile_apply_selected_changes)).performClick()
        compose.onNodeWithText(context.getString(R.string.profile_apply)).performClick()
        compose.runOnIdle { assert(calls.get() == 1) }
        compose.onNodeWithText(context.getString(R.string.profile_apply_selected_changes)).assertIsNotEnabled()
    }

    @Test
    fun invitationCardKeepsTheSectionSpacingWhenPersonalServerIsCollapsed() {
        compose.setContent {
            MaterialTheme {
                ProfilePairingScreen(
                    ProfilePairingUiState(
                        pairing = connectedState(),
                        invitationManagement = InvitationManagementUiState(true, 1, 30),
                    ),
                    ProfilePairingActions(),
                    showHero = false,
                )
            }
        }
        val serverHeader = compose.onNodeWithText(context.getString(R.string.profile_personal_server))
        serverHeader.performClick()
        val headerBounds = serverHeader.getUnclippedBoundsInRoot()
        val invitationBounds = compose.onNodeWithTag("profile-invitation-management").getUnclippedBoundsInRoot()
        assertTrue(invitationBounds.top - headerBounds.bottom >= 15.dp)
    }

    @Test
    fun authenticatedInvitationManagementUsesBoundedExpiryAndClearsOnCancel() {
        val createdExpiry = AtomicReference<Int?>(null)
        val cancelled = AtomicInteger(0)
        val state = mutableStateOf(
            ProfilePairingUiState(
                pairing = connectedState(),
                invitationManagement = InvitationManagementUiState(
                    canCreate = true,
                    minExpiryMinutes = 10,
                    maxExpiryMinutes = 60,
                ),
            ),
        )
        render(
            state = { state.value },
            actions = ProfilePairingActions(
                createInvitation = { expiry ->
                    createdExpiry.set(expiry)
                    state.value = state.value.copy(
                        invitationManagement = requireNotNull(state.value.invitationManagement).copy(createdSecret = "shown-once-secret"),
                    )
                },
                cancelCreatedInvitation = {
                    cancelled.incrementAndGet()
                    state.value = state.value.copy(
                        invitationManagement = requireNotNull(state.value.invitationManagement).copy(createdSecret = null),
                    )
                },
            ),
        )

        compose.onNodeWithText(context.getString(R.string.profile_create_invitation))
            .performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(10, createdExpiry.get()) }
        compose.onNodeWithContentDescription(context.getString(R.string.profile_invitation_qr_description)).assertIsDisplayed()
        assertSecure(true)
        compose.onNodeWithContentDescription(context.getString(R.string.profile_invitation_secret_description)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.profile_show_manual_invitation))
            .assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription(context.getString(R.string.profile_invitation_secret_description)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.profile_cancel_invitation))
            .assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, cancelled.get()) }
        compose.onNodeWithContentDescription(context.getString(R.string.profile_invitation_secret_description)).assertDoesNotExist()
        assertSecure(false)
    }

    @Test
    fun invitationQrHasOnlyGenericAccessibilitySemantics() {
        val secret = "shown-once-secret"
        render(
            ProfilePairingUiState(
                pairing = connectedState(),
                invitationManagement = InvitationManagementUiState(
                    canCreate = true,
                    minExpiryMinutes = 10,
                    maxExpiryMinutes = 60,
                    createdSecret = secret,
                ),
            ),
        )

        val qr = compose.onNodeWithContentDescription(context.getString(R.string.profile_invitation_qr_description)).fetchSemanticsNode()
        assertEquals(listOf(context.getString(R.string.profile_invitation_qr_description)), qr.config[SemanticsProperties.ContentDescription])
    }

    @Test fun idleSettingsAllowCaptureAndAPasswordStaysProtectedAfterLosingFocus() {
        render(ProfilePairingUiState(PairingState.NotConnected, portableAccount = PortableAccountUiState(
            app.autplay.application.portableaccount.PortableAccountStatus(), false, false, null)))
        val login = compose.onNodeWithText(context.getString(R.string.portable_account_login))
        val password = compose.onNodeWithText(context.getString(R.string.portable_account_password))
        assertSecure(false)
        password.performScrollTo().performClick()
        assertSecure(true)
        password.performTextInput("fixture-password")
        login.performScrollTo().performClick()
        assertSecure(true)
        password.performScrollTo().performTextClearance()
        login.performScrollTo().performClick()
        assertSecure(false)
    }

    @Test fun recoveryCodeIsProtectedUntilDismissed() {
        val account = app.autplay.application.portableaccount.PortableAccountStatus(
            publicId = "fixture_user", recoveryUnsaved = true)
        render(ProfilePairingUiState(connectedState(), portableAccount = PortableAccountUiState(
            account, true, true, null)), ProfilePairingActions(portableAccount = PortableAccountActions(
            recoveryCode = { "fixture-recovery-code".toCharArray() })))
        assertSecure(false)
        compose.onNodeWithText(context.getString(R.string.portable_account_show_code)).performScrollTo().performClick()
        compose.onNodeWithText("fixture-recovery-code").performScrollTo().assertIsDisplayed()
        assertSecure(true)
        compose.onNodeWithText(context.getString(R.string.portable_account_code_saved)).performScrollTo().performClick()
        compose.onNodeWithText("fixture-recovery-code").assertDoesNotExist()
        assertSecure(false)
    }

    private fun assertSecure(expected: Boolean) {
        compose.runOnIdle { assertEquals(expected, compose.activity.window.attributes.flags and FLAG_SECURE != 0) }
    }

    private fun render(state: ProfilePairingUiState, actions: ProfilePairingActions = ProfilePairingActions()) =
        render(state = { state }, actions = actions)

    private fun render(state: () -> ProfilePairingUiState, actions: ProfilePairingActions) {
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ProfilePairingScreen(state(), actions)
                }
            }
        }
        // v2 uses StandardTestDispatcher; advance the initial composition before querying nodes.
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
    }

    private fun connectedState(): PairingState.Connected {
        val profile = ServerProfileId("11111111-1111-4111-8111-111111111111")
        val user = UserId("22222222-2222-4222-8222-222222222222")
        val device = DeviceId("33333333-3333-4333-8333-333333333333")
        val identity = TrustedServerIdentity("44444444-4444-4444-8444-444444444444", 1, "a".repeat(64))
        return PairingState.Connected(
            PairingFlowSnapshot(
                generationId = "55555555-5555-4555-8555-555555555555",
                apiOrigin = "https://example.test",
                streamOrigin = "https://stream.example.test",
                serverProfileId = profile,
                expectedServerInstanceId = identity.serverInstanceId,
                expectedIdentityEpoch = identity.identityEpoch,
                expectedIdentityThumbprintSha256 = identity.identityThumbprintSha256,
                expectedUserId = user,
                expectedDeviceId = device,
                deviceKeyThumbprintSha256 = null,
                operationId = null,
                bindingCommitId = null,
            ),
            CapabilityState(identity, user, device, 1, 1, Long.MAX_VALUE, setOf("logout_all")),
        )
    }

    private fun reviewState() = LocalDataReviewUiState(
        items = listOf(PendingLocalDataUiSummary("change-1", "PLAY", 10L)),
    )

    private fun approvedCheckpoint() = app.autplay.application.profilepairing.AdmissionCheckpoint(
        requestId = "77777777-7777-4777-8777-777777777777",
        requestSha256 = "b".repeat(64),
        serverProfileId = ServerProfileId("11111111-1111-4111-8111-111111111111"),
        serverInstanceId = "44444444-4444-4444-8444-444444444444",
        identityEpoch = 1,
        identityThumbprintSha256 = "a".repeat(64),
        deviceKeyThumbprintSha256 = "c".repeat(64),
        generationId = "88888888-8888-4888-8888-888888888888",
        apiOrigin = "https://example.test",
        streamOrigin = "https://stream.example.test",
    )

}
