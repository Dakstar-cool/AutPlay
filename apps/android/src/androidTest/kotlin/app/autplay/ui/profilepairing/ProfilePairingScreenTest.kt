package app.autplay.ui.profilepairing

import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.activity.ComponentActivity
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.application.portableaccount.PendingAccountConnection
import app.autplay.application.portableaccount.PortableAccountStatus
import app.autplay.application.portableaccount.ProfileLoadFailure
import app.autplay.application.profilepairing.CapabilityState
import app.autplay.application.profilepairing.DeviceSummary
import app.autplay.application.profilepairing.PairingFailure
import app.autplay.application.profilepairing.PairingFlowSnapshot
import app.autplay.application.profilepairing.PairingState
import app.autplay.application.profilepairing.ServerChangeCandidate
import app.autplay.application.profilepairing.TrustedServerIdentity
import app.autplay.application.profilepairing.AdmissionAccount
import app.autplay.application.profilepairing.AdmissionState
import app.autplay.application.publicaccess.PublicAccountRegistrationState
import app.autplay.application.sync.SyncStatus
import app.autplay.application.sync.SyncWorkState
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
    private fun label(resource: Int) = compose.onNodeWithText(context.getString(resource))
    private fun assertPasswordErrorOnlyInDialog() {
        val message = context.getString(R.string.account_offline_password_invalid)
        compose.onAllNodesWithText(message).assertCountEquals(1)
        compose.onNode(hasText(message) and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
    }

    private fun sessions(count: Int) = context.resources.getQuantityString(R.plurals.device_active_sessions, count, count)
    private fun openDevices() {
        label(R.string.profile_connected_devices).performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        compose.onNodeWithTag("account-overview").assertDoesNotExist()
    }

    private fun backFromPage() {
        compose.onNodeWithTag("account-page-back").performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
    }

    private fun openServerChange() {
        compose.onNodeWithContentDescription(context.getString(R.string.account_server_actions))
            .performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        label(R.string.server_connection_section).performScrollTo().assertIsDisplayed()
        label(R.string.profile_connected_devices).assertDoesNotExist()
        label(R.string.server_change).performScrollTo().assertIsDisplayed().performClick()
    }

    @Test
    fun localModeKeepsMusicAvailableAndOffersTrustedCheck() {
        render(ProfilePairingUiState(PairingState.NotConnected))

        label(R.string.account_overview_local).assertIsDisplayed()
        label(R.string.account_overview_sync_requires_server).assertIsDisplayed()
        compose.onNodeWithTag("account-overview-sync").assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.profile_check_server)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.profile_local_body)).assertIsDisplayed()
    }

    @Test
    fun overviewShowsOneIdAndOriginAndOnlyOpensDetailsForReview() {
        val connected = connectedState()
        val account = PortableAccountUiState(PortableAccountStatus(publicId = "listener"), true, false, "suggestion")
        val state = mutableStateOf(ProfilePairingUiState(
            pairing = connected, accountLabel = "@listener", portableAccount = account,
            serverLabel = "Music", boundServerOrigin = "https://stale.example.test",
        ))
        val commands = mutableListOf<String>()
        render({ state.value }, ProfilePairingActions(
            syncNow = { commands += "sync" }, openSync = { commands += "details" },
        ), showHero = false)
        label(R.string.profile_connection_connected).assertIsDisplayed()
        compose.onAllNodesWithText("@listener", substring = true).assertCountEquals(1)
        compose.onNodeWithText("suggestion", substring = true).assertDoesNotExist()
        compose.onNodeWithText("stale.example.test", substring = true).assertDoesNotExist()
        label(R.string.sync_not_run_yet).assertIsDisplayed()
        label(R.string.sync_attempt_success).assertDoesNotExist()
        label(R.string.account_sync_review).assertDoesNotExist()
        label(R.string.portable_account_recovery_unsaved).assertDoesNotExist()
        label(R.string.profile_open_sync).assertHeightIsAtLeast(56.dp).performClick()
        label(R.string.server_connection_section).assertDoesNotExist()
        compose.onNodeWithTag("account-server-menu").assertIsDisplayed()
        compose.onAllNodesWithText(connected.snapshot.apiOrigin, substring = true).assertCountEquals(1)
        compose.onNodeWithText(connected.snapshot.streamOrigin, substring = true).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.profile_server_named, "Music")).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf("sync"), commands)
            state.value = state.value.copy(
                portableAccount = account.copy(status = account.status.copy(recoveryUnsaved = true)),
                syncStatus = SyncStatus(3, 0, 2, 1_000L, "READY"),
            )
        }
        compose.onAllNodesWithText("@listener", substring = true).assertCountEquals(1)
        label(R.string.profile_recovery_required).performScrollTo().assertIsDisplayed()
        label(R.string.account_overview_sync_unknown).assertDoesNotExist()
        compose.onAllNodesWithText(context.resources.getQuantityString(R.plurals.profile_sync_pending_count, 3, 3))
            .assertCountEquals(1)
        compose.onNodeWithText(context.getString(R.string.sync_attention_count, 2)).performScrollTo().assertIsDisplayed()
        openDevices()
        backFromPage()
        label(R.string.profile_open_sync).performScrollTo().performClick()
        label(R.string.account_sync_review).performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        compose.runOnIdle { assertEquals(listOf("sync", "sync", "details"), commands) }
    }

    @Test
    fun syncOutageAndRecoveryKeepOneRunningMessage() {
        val connected = connectedState().copy(verifiedAtMs = 2_000L)
        val outage = SyncStatus(0, 0, 0, 1_000L, "READY", "SYNC_HTTP_503", 3_000L, work = SyncWorkState.RETRY)
        val state = mutableStateOf(ProfilePairingUiState(connected, syncStatus = outage))
        render({ state.value }, ProfilePairingActions(), showHero = false)
        label(R.string.account_overview_offline).assertIsDisplayed()
        label(R.string.profile_connection_connected).assertDoesNotExist()
        label(R.string.account_sync_server_retry).assertIsEnabled().assertIsDisplayed()
        compose.runOnIdle {
            state.value = state.value.copy(syncStatus = outage.copy(
                work = SyncWorkState.RUNNING, accountWork = SyncWorkState.RUNNING,
            ))
        }
        label(R.string.account_sync_both).assertIsDisplayed()
        label(R.string.account_transfer_running).assertDoesNotExist()
        compose.runOnIdle {
            state.value = state.value.copy(syncStatus = SyncStatus(0, 0, 0, 5_000L, "READY", lastAttemptAtMs = 4_000L))
        }
        label(R.string.profile_connection_connected).assertIsDisplayed()
        label(R.string.account_sync_current).assertIsDisplayed()
    }

    @Test
    fun syncKeepsTheLastCompletionAcrossTimeoutNetworkLossAndSessionFailure() {
        val connected = connectedState().copy(verifiedAtMs = 2_000L)
        val success = SyncStatus(0, 0, 0, 1_000L, "READY", lastAttemptAtMs = 900L)
        val state = mutableStateOf(ProfilePairingUiState(connected, syncStatus = success))
        val commands = mutableListOf<String>()
        render({ state.value }, ProfilePairingActions(
            syncNow = { commands += "sync" }, retry = { commands += "session" },
        ), showHero = false)
        val date = java.text.DateFormat.getDateTimeInstance(
            java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT, context.resources.configuration.locales[0],
        ).format(java.util.Date(1_000L))
        val lastSuccess = compose.onNodeWithText(context.getString(R.string.sync_last_success, date))
        lastSuccess.assertIsDisplayed()
        label(R.string.account_sync_current).assertIsDisplayed()
        val failed = success.copy(lastErrorCode = "NETWORK_TIMEOUT", lastAttemptAtMs = 3_000L, work = SyncWorkState.RETRY)
        compose.runOnIdle { state.value = state.value.copy(syncStatus = failed) }
        lastSuccess.assertIsDisplayed()
        label(R.string.account_sync_current).assertDoesNotExist()
        label(R.string.profile_connection_connected).assertIsDisplayed()
        label(R.string.account_sync_retry).assertIsDisplayed().assertIsEnabled().performClick()
        label(R.string.account_overview_sign_in).assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(syncStatus = failed.copy(networkAvailable = false)) }
        lastSuccess.assertIsDisplayed()
        label(R.string.account_sync_waiting_network).assertIsDisplayed().assertIsNotEnabled()
        label(R.string.account_overview_offline).assertIsDisplayed()
        label(R.string.profile_connection_connected).assertDoesNotExist()
        compose.runOnIdle {
            state.value = state.value.copy(syncStatus = failed.copy(lastErrorCode = "SYNC_HTTP_401", work = SyncWorkState.FAILED))
        }
        label(R.string.account_overview_sign_in).assertIsDisplayed()
        label(R.string.profile_open_sync).assertIsNotEnabled()
        label(R.string.account_sync_verify_session).assertIsDisplayed().performClick()
        lastSuccess.assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(pairing = connected.copy(verifiedAtMs = 4_000L)) }
        label(R.string.profile_connection_connected).assertIsDisplayed()
        label(R.string.sync_failure_session).assertIsDisplayed().assertIsEnabled()
        lastSuccess.assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf("sync", "session"), commands) }
    }

    @Test
    fun accountHeaderAndSystemBackShareTheDevicePathAndLeavingSettingsClearsIt() {
        val host = AccountNavigationHost()
        val visible = mutableStateOf(true)
        val connected = connectedState()
        val state = ProfilePairingUiState(connected,
            devices = listOf(DeviceSummary(connected.capabilities.deviceId, "Galaxy", true, authorizationCount = 1)))
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalAccountNavigationHost provides host) {
                    if (visible.value) Column(Modifier.verticalScroll(rememberScrollState())) {
                        ProfilePairingScreen(state, ProfilePairingActions(), showHero = false)
                    }
                }
            }
        }
        compose.mainClock.advanceTimeByFrame()
        openDevices()
        compose.onNodeWithTag("account-page-back").assertDoesNotExist()
        compose.runOnIdle { assertEquals(context.getString(R.string.profile_connected_devices), host.title) }
        compose.onNodeWithText(sessions(1)).performScrollTo().performClick()
        label(R.string.profile_authorizations_explained).performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(context.getString(R.string.device_this_phone, "Galaxy"), host.title)
            compose.activity.onBackPressedDispatcher.onBackPressed()
        }
        label(R.string.profile_authorizations_explained).assertDoesNotExist()
        compose.onNodeWithText(sessions(1)).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { requireNotNull(host.onBack).invoke() }
        compose.onNodeWithTag("account-overview").assertExists()
        openDevices()
        compose.runOnIdle { visible.value = false }
        compose.runOnIdle {
            assertEquals(null, host.onBack)
            assertEquals(null, host.title)
            visible.value = true
        }
        compose.onNodeWithTag("account-overview").assertExists()
    }

    @Test
    fun backRestoresDeviceListScrollAndAnotherDeviceStartsAtTop() {
        val host = AccountNavigationHost()
        val rows = (1..8).map { DeviceSummary(DeviceId("01000000-0000-4000-8000-00000000000$it"), "Phone $it", false) }
        val state = ProfilePairingUiState(connectedState(), devices = rows)
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalAccountNavigationHost provides host) {
                    Column(Modifier.height(160.dp).verticalScroll(host.scroll)) {
                        ProfilePairingScreen(state, ProfilePairingActions(), showHero = false)
                    }
                }
            }
        }
        compose.mainClock.advanceTimeByFrame()
        openDevices()
        val last = compose.onNodeWithText("Phone 8").performScrollTo()
        val offset = compose.runOnIdle { host.scroll.value.also { assertTrue(it > 0) } }
        last.performClick()
        val firstDetail = compose.runOnIdle { host.scroll.also { assertEquals(0, it.value) } }
        compose.runOnIdle { requireNotNull(host.onBack).invoke() }
        compose.runOnIdle { assertEquals(offset, host.scroll.value) }
        compose.onNodeWithText("Phone 7").performScrollTo().performClick()
        compose.runOnIdle {
            assertTrue(firstDetail !== host.scroll)
            assertEquals(0, host.scroll.value)
        }
    }

    @Test
    fun invitationMethodsOpenOnTheirOwnPageAndDiscardTypedSecretsWhenGoingBack() {
        val trusted = ProfilePairingUiState(PairingState.AwaitingTrust(connectedState().snapshot),
            trustConfirmed = true, portableAccount = PortableAccountUiState(PortableAccountStatus(), false, true, null))
        render(trusted, showHero = false)
        label(R.string.portable_account_password).performScrollTo().performTextInput("fixture-password")
        assertSecure(true)
        label(R.string.account_show_alternatives).performScrollTo().performClick()
        label(R.string.portable_account_password).assertDoesNotExist()
        assertSecure(false)
        label(R.string.profile_enrollment_invitation).performScrollTo().performTextInput("fixture-invitation")
        assertSecure(true)
        backFromPage()
        assertSecure(false)
        label(R.string.portable_account_sign_in).performScrollTo().assertIsNotEnabled()
        label(R.string.account_show_alternatives).performScrollTo().performClick()
        label(R.string.profile_connect_device).performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun recoveryCodeUsesASecurePageAndClearsUnsubmittedInputOnBack() {
        val state = ProfilePairingUiState(PairingState.NotConnected,
            accountRecovery = AccountRecoveryUiState(canRecover = true))
        render(state, ProfilePairingActions(accountRecovery = AccountRecoveryActions(
            manual = { _, _, _ -> error("Back must not submit recovery") },
        )), showHero = false)
        label(R.string.recovery_manual).performScrollTo().performClick()
        compose.onNodeWithTag("account-overview").assertDoesNotExist()
        assertSecure(true)
        label(R.string.recovery_server).performScrollTo().performTextInput("https://server.example.test")
        label(R.string.recovery_account_id).performScrollTo().performTextInput("00000000-0000-4000-8000-000000000001")
        label(R.string.recovery_code).performScrollTo().performTextInput("test-only")
        label(R.string.recovery_inspect_server).performScrollTo().assertIsEnabled()
        backFromPage()
        assertSecure(false)
        label(R.string.recovery_code).assertDoesNotExist()
        label(R.string.recovery_manual).performScrollTo().performClick()
        label(R.string.recovery_inspect_server).performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun localSettingsStillOfferServerAddressAndScanner() {
        val scans = AtomicInteger()
        render(
            ProfilePairingUiState(PairingState.NotConnected),
            ProfilePairingActions(scanServerQr = { scans.incrementAndGet() }),
            showHero = false,
        )
        label(R.string.onboarding_connect_sona).performScrollTo().performClick()
        label(R.string.profile_server_origin).performScrollTo().assertIsDisplayed()
        label(R.string.profile_scan_server_qr).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, scans.get()) }
        compose.onNodeWithTag("account-server-menu").assertDoesNotExist()
        compose.onNodeWithTag("account-overview-sync").assertDoesNotExist()
    }

    @Test
    fun recheckingAnExistingSessionDoesNotOfferToCancelEnrollment() {
        val checking = PairingState.ExchangingInvitation(connectedState().snapshot, recheckingBinding = true)
        val state = mutableStateOf(ProfilePairingUiState(
            checking, portableAccount = PortableAccountUiState(PortableAccountStatus(verifiedLogin = "listener"), true, false, null),
        ))
        render({ state.value }, ProfilePairingActions(), showHero = false)
        label(R.string.profile_connection_checking).assertIsDisplayed()
        compose.onNodeWithText("@listener").assertIsDisplayed()
        label(R.string.profile_connection_exchanging).assertDoesNotExist()
        label(R.string.server_connection_section).assertDoesNotExist()
        label(R.string.profile_cancel).assertDoesNotExist()
        compose.runOnIdle {
            state.value = state.value.copy(pairing = checking.copy(recheckingBinding = false), portableAccount = null)
        }
        label(R.string.profile_connection_exchanging).performScrollTo().assertIsDisplayed()
        label(R.string.profile_cancel).performScrollTo().assertIsEnabled()
    }

    @Test
    fun displayOnlyLoginNeverAuthorizesAccountActionsAndTheRetryDisappearsAfterRefresh() {
        val account = PortableAccountUiState(PortableAccountStatus(), true, false, "unverified")
        val state = mutableStateOf(ProfilePairingUiState(connectedState(), accountLabel = "@other", portableAccount = account))
        val refreshes = AtomicInteger()
        render({ state.value }, ProfilePairingActions(
            portableAccount = PortableAccountActions(refreshProfile = { refreshes.incrementAndGet() }),
        ), showHero = false)
        label(R.string.account_profile_loading).assertIsDisplayed()
        compose.onNodeWithText("unverified", substring = true).assertDoesNotExist()
        compose.onNodeWithText("@other").assertDoesNotExist()
        val cached = account.status.copy(verifiedLogin = "listener", profileFailure = ProfileLoadFailure.TEMPORARY)
        compose.runOnIdle { state.value = state.value.copy(portableAccount = account.copy(status = cached)) }
        compose.onAllNodesWithText("@listener", substring = true).assertCountEquals(1)
        compose.onNodeWithTag("account-server-menu").assertDoesNotExist()
        label(R.string.account_setup_sign_in).assertDoesNotExist()
        label(R.string.portable_account_password).assertDoesNotExist()
        label(R.string.account_profile_refresh).performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        compose.runOnIdle {
            assertEquals(1, refreshes.get())
            state.value = state.value.copy(portableAccount = account.copy(status = PortableAccountStatus(
                publicId = "listener", serverCopyReady = true,
            )))
        }
        label(R.string.account_profile_refresh).assertDoesNotExist()
        label(R.string.account_profile_delayed).assertDoesNotExist()
        compose.onAllNodesWithText("@listener", substring = true).assertCountEquals(1)
        compose.onNodeWithTag("account-server-menu").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun syncShowsProgressWithoutResubmittingAndConfirmsTwoChecksWithinTheSameMinute() {
        val minute = System.currentTimeMillis() / 60_000L * 60_000L
        val completed = SyncStatus(0, 0, 0, minute + 1_000L, "READY")
        val state = mutableStateOf(ProfilePairingUiState(connectedState(), syncStatus = completed))
        val attempts = AtomicInteger()
        render({ state.value }, ProfilePairingActions(
            syncNow = {
                attempts.incrementAndGet()
                state.value = state.value.copy(syncStatus = completed.copy(work = SyncWorkState.QUEUED))
            },
            openSync = { error("The sync action must stay on the account page") },
        ), showHero = false)
        fun completionAt(time: Long) = compose.onNodeWithText(context.getString(
            R.string.account_sync_today,
            java.text.DateFormat.getTimeInstance(java.text.DateFormat.MEDIUM, context.resources.configuration.locales[0])
                .format(java.util.Date(time)),
        ))
        val sync = compose.onNodeWithTag("account-overview-sync")
        val first = completionAt(minute + 1_000L)
        first.assertIsDisplayed()
        label(R.string.account_sync_current).assertIsDisplayed()
        assertEquals(androidx.compose.ui.semantics.Role.Button, sync.fetchSemanticsNode().config[SemanticsProperties.Role])
        assertEquals(androidx.compose.ui.semantics.LiveRegionMode.Polite,
            sync.fetchSemanticsNode().config[SemanticsProperties.LiveRegion])
        sync.performClick()
        label(R.string.account_sync_queued).assertIsDisplayed()
        sync.assertIsNotEnabled().performTouchInput { click() }
        first.assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(syncStatus = completed.copy(work = SyncWorkState.RUNNING)) }
        label(R.string.account_sync_running).assertIsDisplayed()
        sync.assertIsNotEnabled().performTouchInput { click() }
        first.assertIsDisplayed()
        val second = completed.copy(lastSuccessAtMs = minute + 9_000L)
        compose.runOnIdle {
            assertEquals(1, attempts.get())
            state.value = state.value.copy(syncStatus = second.copy(accountWork = SyncWorkState.RUNNING))
        }
        first.assertDoesNotExist()
        label(R.string.account_transfer_running).assertIsDisplayed()
        label(R.string.account_sync_current).assertDoesNotExist()
        completionAt(minute + 9_000L).assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(syncStatus = second.copy(accountWork = SyncWorkState.FAILED)) }
        label(R.string.account_transfer_failed).assertIsDisplayed()
        label(R.string.account_sync_current).assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(syncStatus = second) }
        label(R.string.account_sync_current).assertIsDisplayed().assertIsEnabled()
        completionAt(minute + 9_000L).assertIsDisplayed()
    }

    @Test
    fun aSavedAddressShowsTheSelectedServerButCannotAuthorizeAnOfflineChangeOrDeferredExit() {
        val origin = "https://saved.example.test"
        val account = PortableAccountUiState(PortableAccountStatus(publicId = "listener"), true, false, null)
        val state = mutableStateOf(ProfilePairingUiState(
            pairing = PairingState.NotConnected, portableAccount = account, boundServerOrigin = origin,
        ))
        render({ state.value }, ProfilePairingActions(), showHero = false)
        label(R.string.account_overview_unverified).assertIsDisplayed()
        label(R.string.account_overview_local).assertDoesNotExist()
        compose.onNodeWithText(origin).assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(pairing = PairingState.Blocked(PairingFailure.SERVER_UNAVAILABLE)) }
        label(R.string.account_overview_offline).assertIsDisplayed()
        label(R.string.server_change).assertDoesNotExist()
        label(R.string.portable_account_title).performScrollTo().performClick()
        label(R.string.account_sign_out).performScrollTo().performClick()
        label(R.string.account_sign_out_local_warning).performScrollTo().assertIsDisplayed()
        label(R.string.account_sign_out_deferred_title).assertDoesNotExist()
        compose.onNode(hasText(context.getString(R.string.profile_cancel)) and hasAnyAncestor(isDialog())).performClick()
        backFromPage()
        compose.runOnIdle { state.value = state.value.copy(pairing = PairingState.Blocked(PairingFailure.AUTH_ATTENTION_REQUIRED)) }
        label(R.string.account_overview_sign_in).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(pairing = PairingState.Blocked(PairingFailure.SERVER_IDENTITY_CHANGED)) }
        label(R.string.account_sync_trust_error).performScrollTo().assertIsDisplayed()
        label(R.string.profile_identity_changed).performScrollTo().assertIsDisplayed()
        label(R.string.server_change).assertDoesNotExist()
    }

    @Test
    fun largeStaticLayoutKeepsSyncPhoneAndAccessActionsReachable() {
        val connected = connectedState()
        val state = ProfilePairingUiState(
            pairing = connected,
            portableAccount = PortableAccountUiState(PortableAccountStatus(publicId = "listener"), true, false, null),
            devices = listOf(DeviceSummary(connected.capabilities.deviceId, "Long phone name", true)),
            selfPairing = SelfPairingUiState(canAddPhone = true),
        )
        val calls = mutableListOf<String>()
        val actions = ProfilePairingActions(
            syncNow = { calls += "sync" },
            selfPairing = SelfPairingActions(start = { calls += "phone" }),
        )
        val appMotion = mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f),
                app.autplay.ui.LocalInterfaceAnimationsEnabled provides appMotion.value,
                app.autplay.ui.LocalSystemAnimationsEnabled provides !appMotion.value,
            ) {
                MaterialTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        ProfilePairingScreen(state, actions, showHero = false)
                    }
                }
            }
        }
        compose.mainClock.advanceTimeByFrame()
        label(R.string.profile_open_sync).performScrollTo().assertHeightIsAtLeast(56.dp).performClick()
        label(R.string.self_pairing_add).performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        label(R.string.profile_create_invitation).assertDoesNotExist()
        label(R.string.profile_invitation_management_title).assertDoesNotExist()
        openDevices()
        for (enabled in listOf(false, true)) {
            compose.runOnIdle { appMotion.value = enabled }
            compose.onNodeWithTag("profile-manage-access").performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
            label(R.string.profile_revoke_device).performScrollTo().assertIsDisplayed()
            label(R.string.profile_logout_all).performScrollTo().assertIsDisplayed()
            backFromPage()
            compose.onNodeWithTag("profile-access-page").assertDoesNotExist()
        }
        compose.runOnIdle { assertEquals(listOf("sync", "phone"), calls) }
    }

    @Test
    fun settingsKeepRemoteActionsBehindAccessManagementAndSecureConfirmation() {
        val phone = app.autplay.application.profilepairing.DeviceSummary(
            DeviceId("01000000-0000-4000-8000-000000000001"), "Galaxy", true, authorizationCount = 1,
        )
        val calls = AtomicInteger()
        render(
            ProfilePairingUiState(connectedState(), deviceLabel = phone.label, devices = listOf(phone)),
            ProfilePairingActions(confirmRemoteAction = { _, _, _ -> calls.incrementAndGet(); false }),
            showHero = false,
        )
        openDevices()
        compose.onNodeWithText(context.getString(R.string.device_this_phone, phone.label)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.profile_device_named, phone.label)).assertDoesNotExist()
        compose.onNodeWithText(sessions(1)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("profile-sessions").assertDoesNotExist()
        compose.onNodeWithTag("profile-other-devices").assertDoesNotExist()
        val manage = compose.onNodeWithTag("profile-manage-access")
        label(R.string.account_sign_out).performScrollTo().assertIsEnabled()
        val actions = listOf(R.string.profile_logout_all, R.string.profile_revoke_device)
        actions.forEach { label(it).assertDoesNotExist() }
        compose.onNodeWithTag("profile-access-page").assertDoesNotExist()
        manage.performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        compose.onNodeWithTag("profile-access-page").performScrollTo().assertIsDisplayed()
        label(R.string.device_access_everywhere).performScrollTo().assertIsDisplayed()
        actions.forEach { label(it).performScrollTo().assertIsEnabled().assertHeightIsAtLeast(48.dp) }
        label(R.string.profile_logout_all).performScrollTo().performClick()
        label(R.string.profile_confirm_logout_all_title).assertIsDisplayed()
        label(R.string.device_access_confirm_logout_all).assertIsNotEnabled()
        assertSecure(true)
        label(R.string.profile_cancel).performClick()
        label(R.string.profile_confirm_logout_all_title).assertDoesNotExist()
        assertSecure(false)
        backFromPage()
        compose.onNodeWithTag("profile-access-page").assertDoesNotExist()
        actions.forEach { label(it).assertDoesNotExist() }
        compose.runOnIdle { assertEquals(0, calls.get()) }
    }

    @Test
    fun accessPageExplainsEachScopeAndSendsOnlyTheConfirmedAction() {
        val commands = mutableListOf<ProfileRemoteAction>()
        render(
            ProfilePairingUiState(connectedState(), deviceLabel = "Pixel", portableAccount = PortableAccountUiState(
                PortableAccountStatus(publicId = "listener", serverCopyReady = true), true, false, null,
            )),
            ProfilePairingActions(confirmRemoteAction = { action, login, password ->
                assertEquals("listener", login)
                assertTrue(password.isNotEmpty())
                commands += action
                true
            }),
            showHero = false,
        )
        openDevices()
        compose.onNodeWithTag("profile-manage-access").performScrollTo().performClick()
        label(R.string.account_sign_out).assertDoesNotExist()
        val options = listOf(
            Triple(R.string.profile_revoke_device, R.string.device_access_revoke, ProfileRemoteAction.REVOKE_CURRENT_DEVICE),
            Triple(R.string.profile_logout_all, R.string.device_access_logout_all, ProfileRemoteAction.LOGOUT_ALL),
        )
        options.forEachIndexed { index, (title, hint, action) ->
            label(hint).performScrollTo().assertIsDisplayed()
            label(title).performScrollTo().performClick()
            label(action.confirmTitle).assertIsDisplayed()
            label(action.confirmBody).performScrollTo().assertIsDisplayed()
            label(action.confirmButton).assertIsNotEnabled()
            assertSecure(true)
            label(R.string.portable_account_login).performScrollTo().performTextInput("listener")
            label(R.string.portable_account_password).performScrollTo().performTextInput("fixture-password")
            compose.runOnIdle { assertEquals(index, commands.size) }
            label(action.confirmButton).assertIsEnabled().performClick()
            compose.waitForIdle()
            compose.runOnIdle { assertEquals(action, commands.singleOrNull { it == action }) }
            assertSecure(false)
        }
        compose.runOnIdle { assertEquals(options.map { it.third }, commands) }
    }

    @Test
    fun serverChangeKeepsCurrentConnectionOnFailure() {
        val addresses = mutableListOf<String>()
        val switches = AtomicInteger()
        val connected = connectedState()
        val phone = DeviceSummary(requireNotNull(connected.snapshot.expectedDeviceId), "Pixel", true, authorizationCount = 1)
        render(
            ProfilePairingUiState(
                connected, devices = listOf(phone), portableAccount = PortableAccountUiState(
                    PortableAccountStatus(publicId = "listener", serverCopyReady = true), true, false, null,
                ),
            ),
            ProfilePairingActions(
                portableAccount = PortableAccountActions(
                    prepareServerChange = { address -> addresses += address; null },
                    switchServer = { _, _, _ -> switches.incrementAndGet(); false },
                    signOut = { error("Checking an address must keep the account signed in") },
                ),
                confirmRemoteAction = { _, _, _ -> error("Checking an address must not end any session") },
            ),
            showHero = false,
        )
        label(R.string.server_change).assertDoesNotExist()
        openServerChange()
        val address = "https://unavailable.example.test"
        label(R.string.server_change_address).performScrollTo().performTextInput(address)
        val confirm = compose.onNodeWithTag("server-change-confirm")
        confirm.assertIsEnabled().performClick()
        label(R.string.server_change_unavailable).performScrollTo().assertIsDisplayed()
        label(R.string.server_change_without_logout).assertDoesNotExist()
        label(R.string.portable_account_password).assertDoesNotExist()
        label(R.string.profile_cancel).performClick()
        confirm.assertDoesNotExist()
        backFromPage()
        openDevices()
        compose.onNodeWithText(context.getString(R.string.device_this_phone, phone.label)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(sessions(1)).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf(address), addresses)
            assertEquals(0, switches.get())
        }
    }

    @Test
    fun serverChangeConfirmsVerifiedAddressWithSavedLogin() {
        val connected = connectedState()
        val entered = "https://alias.example.test"
        val candidate = ServerChangeCandidate("https://new.example.test", "https://stream.new.example.test", "New server")
        val result = CompletableDeferred<Boolean>()
        val switches = AtomicInteger()
        val captured = AtomicReference<CharArray>()
        render(
            ProfilePairingUiState(
                connected, portableAccount = PortableAccountUiState(
                    PortableAccountStatus(publicId = "listener", serverCopyReady = true), true, false, null,
                ),
            ),
            ProfilePairingActions(portableAccount = PortableAccountActions(
                prepareServerChange = { address ->
                    assertEquals(entered, address)
                    candidate
                },
                switchServer = { verified, login, password ->
                    assertTrue(candidate === verified)
                    assertEquals("listener", login)
                    assertArrayEquals("fixture-password".toCharArray(), password)
                    captured.set(password)
                    switches.incrementAndGet()
                    result.await()
                },
            )),
            showHero = false,
        )
        openServerChange()
        label(R.string.server_change_address).performScrollTo().performTextInput(entered)
        val confirm = compose.onNodeWithTag("server-change-confirm")
        confirm.assertIsEnabled().performClick()
        compose.onNodeWithText(context.getString(R.string.server_change_current, connected.snapshot.apiOrigin))
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(entered).assertDoesNotExist()
        label(R.string.server_change_verified).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(candidate.apiOrigin).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.server_change_stream, candidate.streamOrigin))
            .performScrollTo().assertIsDisplayed()
        label(R.string.server_change_explanation).performScrollTo().assertIsDisplayed()
        label(R.string.server_change_continue).assertIsDisplayed()
        label(R.string.portable_account_login).assertDoesNotExist()
        assertSecure(true)
        confirm.assertIsNotEnabled()
        label(R.string.portable_account_password).performScrollTo().performTextInput("fixture-password")
        compose.runOnIdle { assertEquals(0, switches.get()) }
        try {
            confirm.assertIsEnabled().performClick()
            compose.waitUntil(5_000) { switches.get() == 1 }
            label(R.string.server_change_ending_session).performScrollTo().assertIsDisplayed()
            confirm.assertIsNotEnabled().performTouchInput { click() }
            label(R.string.profile_cancel).assertIsNotEnabled()
            compose.runOnIdle { result.complete(true) }
            compose.waitUntil(5_000) { captured.get()?.all { it == '\u0000' } == true }
            confirm.assertDoesNotExist()
            assertSecure(false)
            assertEquals(1, switches.get())
        } finally {
            result.complete(false)
        }
    }

    @Test
    fun expiredServerPreviewRequiresAnotherExplicitCheckAndANewPassword() {
        val account = PortableAccountUiState(PortableAccountStatus(publicId = "listener"), true, false, null)
        val state = mutableStateOf(ProfilePairingUiState(connectedState(), portableAccount = account))
        val origin = "https://new.example.test"
        val checks = mutableListOf<ServerChangeCandidate>()
        val attempts = mutableListOf<CharArray>()
        render({ state.value }, ProfilePairingActions(portableAccount = PortableAccountActions(
            prepareServerChange = {
                assertEquals(origin, it)
                ServerChangeCandidate(it, it, "New server").also { candidate -> checks += candidate }
            },
            switchServer = { target, _, password ->
                assertTrue(checks.last() === target)
                attempts += password
                val done = attempts.size == 2
                state.value = state.value.copy(portableAccount = account.copy(status = account.status.copy(
                    error = if (done) null else "ACCOUNT_SERVER_PREVIEW_EXPIRED",
                )))
                done
            },
            switchServerWithoutLogout = { _, _, _ -> error("An expired preview is not an outage") },
        )), showHero = false)
        openServerChange()
        label(R.string.server_change_address).performScrollTo().performTextInput(origin)
        val confirm = compose.onNodeWithTag("server-change-confirm")
        val password = label(R.string.portable_account_password)
        confirm.performClick()
        password.performScrollTo().performTextInput("fixture-password")
        confirm.performClick()
        label(R.string.server_change_expired).performScrollTo().assertIsDisplayed()
        label(R.string.server_change_without_logout).assertDoesNotExist()
        password.assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, checks.size)
            assertTrue(attempts.single().all { it == '\u0000' })
        }
        confirm.performClick()
        confirm.assertIsNotEnabled()
        password.performScrollTo().performTextInput("fixture-password")
        confirm.performClick()
        confirm.assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(2, checks.size)
            assertEquals(2, attempts.size)
            assertTrue(attempts.all { secret -> secret.all { it == '\u0000' } })
        }
    }

    @Test
    fun serverChangeAllowsRetryAfterUnconfirmedLogout() {
        val candidate = ServerChangeCandidate("https://new.example.test", "https://new.example.test", "New server")
        val account = PortableAccountUiState(
            PortableAccountStatus(publicId = "listener", serverCopyReady = true), true, false, null,
        )
        val state = mutableStateOf(ProfilePairingUiState(connectedState(), portableAccount = account))
        val passwords = mutableListOf<CharArray>()
        render(
            state = { state.value },
            actions = ProfilePairingActions(portableAccount = PortableAccountActions(
                prepareServerChange = { candidate },
                switchServer = { verified, login, password ->
                    assertEquals(candidate, verified)
                    assertEquals("listener", login)
                    assertArrayEquals("fixture-password".toCharArray(), password)
                    passwords += password
                    val confirmed = passwords.size == 2
                    val error = if (confirmed) null else "ACCOUNT_SERVER_LOGOUT_UNCONFIRMED"
                    state.value = state.value.copy(portableAccount = account.copy(status = account.status.copy(error = error)))
                    confirmed
                },
            )),
            showHero = false,
        )
        openServerChange()
        label(R.string.server_change_address).performScrollTo().performTextInput(candidate.apiOrigin)
        val confirm = compose.onNodeWithTag("server-change-confirm")
        confirm.performClick()
        label(R.string.portable_account_password).performScrollTo().performTextInput("fixture-password")
        confirm.assertIsEnabled().performClick()
        label(R.string.server_change_logout_unconfirmed).performScrollTo().assertIsDisplayed()
        label(R.string.server_change_without_logout).assertDoesNotExist()
        label(R.string.server_change_failed).assertDoesNotExist()
        confirm.assertIsNotEnabled()
        assertSecure(true)
        compose.runOnIdle { assertTrue(passwords.single().all { it == '\u0000' }) }

        label(R.string.portable_account_password).performScrollTo().performTextInput("fixture-password")
        label(R.string.server_change_logout_unconfirmed).assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, passwords.size) }
        confirm.assertIsEnabled().performClick()
        confirm.assertDoesNotExist()
        assertSecure(false)
        compose.runOnIdle {
            assertEquals(2, passwords.size)
            assertTrue(passwords.last().all { it == '\u0000' })
        }
    }

    @Test
    fun serverChangeOffersExplicitFallbackOnlyWhenPreviousServerIsUnavailable() {
        val connected = connectedState()
        val candidate = ServerChangeCandidate("https://new.example.test", "https://new.example.test", "New server")
        val account = PortableAccountUiState(
            PortableAccountStatus(publicId = "listener", serverCopyReady = true), true, false, null,
        )
        val state = mutableStateOf(ProfilePairingUiState(connected, portableAccount = account))
        val attempts = AtomicInteger()
        val offlineCalls = AtomicInteger()
        val captured = AtomicReference<CharArray>()
        val result = CompletableDeferred<Boolean>()
        render(
            state = { state.value },
            actions = ProfilePairingActions(portableAccount = PortableAccountActions(
                prepareServerChange = { candidate },
                switchServer = { _, _, _ ->
                    val code = if (attempts.incrementAndGet() == 1) "ACCOUNT_AUTHENTICATION_FAILED" else "ACCOUNT_PREVIOUS_SERVER_UNAVAILABLE"
                    state.value = state.value.copy(portableAccount = account.copy(status = account.status.copy(error = code)))
                    false
                },
                switchServerWithoutLogout = { target, login, password ->
                    assertEquals(candidate, target)
                    assertEquals("listener", login)
                    assertArrayEquals("local-password".toCharArray(), password)
                    captured.set(password)
                    offlineCalls.incrementAndGet()
                    result.await()
                },
            )),
            showHero = false,
        )
        val confirm = compose.onNodeWithTag("server-change-confirm")
        val fallback = label(R.string.server_change_without_logout)
        val password = label(R.string.portable_account_password)
        fun checkAddress() {
            openServerChange()
            label(R.string.server_change_address).performScrollTo().performTextInput(candidate.apiOrigin)
            confirm.performClick()
            fallback.assertDoesNotExist()
            label(R.string.server_change_explanation).performScrollTo().assertIsDisplayed()
        }
        fun openWarning() {
            password.performScrollTo().performTextInput("fixture-password")
            confirm.performClick()
            label(R.string.server_change_previous_unavailable).performScrollTo().assertIsDisplayed()
            fallback.performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
            label(R.string.server_change_without_logout_title).assertIsDisplayed()
            compose.onNodeWithText(context.getString(R.string.server_change_current, connected.snapshot.apiOrigin))
                .performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(candidate.apiOrigin).performScrollTo().assertIsDisplayed()
            label(R.string.server_change_without_logout_warning).performScrollTo().assertIsDisplayed()
            label(R.string.server_change_explanation).assertDoesNotExist()
            confirm.assertIsNotEnabled()
            assertSecure(true)
            assertEquals(0, offlineCalls.get())
        }
        checkAddress()
        password.performScrollTo().performTextInput("wrong-password")
        confirm.performClick()
        assertPasswordErrorOnlyInDialog()
        fallback.assertDoesNotExist()
        openWarning()
        label(R.string.profile_cancel).performClick()
        assertSecure(false)
        confirm.assertDoesNotExist()
        assertEquals(0, offlineCalls.get())
        backFromPage()
        checkAddress()
        openWarning()
        password.performScrollTo().performTextInput("local-password")
        try {
            confirm.assertIsEnabled().performClick()
            compose.waitUntil(5_000) { offlineCalls.get() == 1 }
            label(R.string.server_change_switching).performScrollTo().assertIsDisplayed()
            label(R.string.server_change_ending_session).assertDoesNotExist()
            confirm.assertIsNotEnabled().performTouchInput { click() }
            label(R.string.profile_cancel).assertIsNotEnabled()
            compose.runOnIdle { result.complete(true) }
            compose.waitUntil(5_000) { captured.get()?.all { it == '\u0000' } == true }
            confirm.assertDoesNotExist()
            assertSecure(false)
            assertEquals(1, offlineCalls.get())
            assertEquals(3, attempts.get())
        } finally {
            result.complete(false)
        }
    }

    @Test
    fun serverChangeAtOfflineStartupRequiresLocalPasswordAtDoubleFontScale() {
        val previous = "https://old.example.test"
        val candidate = ServerChangeCandidate("https://new.example.test", "https://stream.new.example.test", "New server")
        val account = PortableAccountUiState(PortableAccountStatus(publicId = "listener"), true, false, null)
        val state = mutableStateOf(ProfilePairingUiState(
            pairing = PairingState.Blocked(PairingFailure.SERVER_UNAVAILABLE),
            portableAccount = account, unreachableServerOrigin = previous,
        ))
        val passwords = mutableListOf<CharArray>()
        val actions = ProfilePairingActions(portableAccount = PortableAccountActions(
            prepareServerChange = { address -> assertEquals(candidate.apiOrigin, address); candidate },
            switchServer = { _, _, _ -> error("The old server is already known to be unavailable") },
            switchServerWithoutLogout = { target, login, password ->
                assertEquals(candidate, target)
                assertEquals("listener", login)
                passwords += password
                val valid = password.contentEquals("correct-password".toCharArray())
                val code = if (valid) null else "ACCOUNT_AUTHENTICATION_FAILED"
                state.value = state.value.copy(portableAccount = account.copy(status = account.status.copy(error = code)))
                valid
            },
        ))
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                MaterialTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        ProfilePairingScreen(state.value, actions, showHero = false)
                    }
                }
            }
        }
        compose.mainClock.advanceTimeByFrame()
        label(R.string.server_change).performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        compose.onNodeWithText(context.getString(R.string.server_change_unreachable_origin, previous))
            .performScrollTo().assertIsDisplayed()
        label(R.string.server_change_address).performScrollTo().performTextInput(candidate.apiOrigin)
        val confirm = compose.onNodeWithTag("server-change-confirm")
        confirm.assertIsEnabled().performClick()
        label(R.string.server_change_without_logout_title).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.server_change_unreachable_origin, previous))
            .performScrollTo().assertIsDisplayed()
        label(R.string.server_change_verified).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(candidate.apiOrigin).performScrollTo().assertIsDisplayed()
        label(R.string.server_change_without_logout_warning).performScrollTo().assertIsDisplayed()
        assertSecure(true)
        confirm.assertHeightIsAtLeast(48.dp).assertIsNotEnabled()
        val password = label(R.string.portable_account_password)
        password.performScrollTo().assertIsDisplayed().performTextInput("wrong-password")
        confirm.performClick()
        assertPasswordErrorOnlyInDialog()
        confirm.assertIsNotEnabled()
        compose.runOnIdle { assertTrue(passwords.single().all { it == '\u0000' }) }
        password.performScrollTo().assertIsDisplayed().performTextInput("correct-password")
        confirm.assertIsEnabled().performClick()
        confirm.assertDoesNotExist()
        assertSecure(false)
        compose.runOnIdle {
            assertEquals(2, passwords.size)
            assertTrue(passwords.last().all { it == '\u0000' })
        }
    }

    @Test
    fun connectedSignOutUsesSavedIdAndEndsOnlyTheCurrentSession() {
        val confirmation = CompletableDeferred<Boolean>()
        val calls = AtomicInteger()
        val captured = AtomicReference<CharArray>()
        render(
            ProfilePairingUiState(connectedState(), portableAccount = PortableAccountUiState(
                PortableAccountStatus(publicId = "listener"), true, false, null,
            )),
            ProfilePairingActions(
                portableAccount = PortableAccountActions(signOut = { error("No second local command") }),
                confirmRemoteAction = { action, login, password ->
                    assertEquals(ProfileRemoteAction.LOGOUT_CURRENT, action)
                    assertEquals("listener", login)
                    assertArrayEquals("fixture-password".toCharArray(), password)
                    captured.set(password)
                    calls.incrementAndGet()
                    confirmation.await()
                },
            ),
            showHero = false,
        )
        label(R.string.portable_account_title).performScrollTo().performClick()
        compose.onAllNodesWithText(context.getString(R.string.account_sign_out)).assertCountEquals(1)
        label(R.string.account_sign_out).performScrollTo().performClick()
        label(R.string.account_sign_out_server).performScrollTo().assertIsDisplayed()
        label(R.string.portable_account_login).assertDoesNotExist()
        assertSecure(true)
        val confirm = compose.onNodeWithTag("account-sign-out-confirm")
        confirm.assertIsNotEnabled()
        label(R.string.profile_cancel).performClick()
        assertSecure(false)
        compose.runOnIdle { assertEquals(0, calls.get()) }
        label(R.string.account_sign_out).performScrollTo().performClick()
        label(R.string.portable_account_password).performScrollTo().performTextInput("fixture-password")
        try {
            confirm.assertIsEnabled().performClick()
            compose.waitUntil(5_000) { calls.get() == 1 }
            confirm.assertIsNotEnabled().performTouchInput { click() }
            label(R.string.account_sign_out_offline_help).assertDoesNotExist()
            label(R.string.account_sign_out_defer).assertDoesNotExist()
            label(R.string.profile_cancel).assertIsNotEnabled()
            compose.runOnIdle { confirmation.complete(true) }
            compose.waitUntil(5_000) { captured.get()?.all { it == '\u0000' } == true }
            label(R.string.profile_confirm_logout_title).assertDoesNotExist()
            assertSecure(false)
            assertEquals(1, calls.get())
        } finally {
            confirmation.complete(false)
        }
    }

    @Test
    fun failedSignOutNeverFallsBackWithoutExplicitLocalConfirmation() {
        val localCalls = AtomicInteger()
        val serverCalls = AtomicInteger()
        render(
            ProfilePairingUiState(connectedState(), portableAccount = PortableAccountUiState(
                PortableAccountStatus(publicId = "listener"), true, false, null,
            )),
            ProfilePairingActions(
                portableAccount = PortableAccountActions(signOut = { localCalls.incrementAndGet(); true }),
                confirmRemoteAction = { _, _, _ -> serverCalls.incrementAndGet(); false },
            ),
            showHero = false,
        )
        label(R.string.portable_account_title).performScrollTo().performClick()
        label(R.string.account_sign_out).performScrollTo().performClick()
        label(R.string.portable_account_password).performScrollTo().performTextInput("fixture-password")
        val confirm = compose.onNodeWithTag("account-sign-out-confirm")
        confirm.performClick()
        label(R.string.account_sign_out_unconfirmed).performScrollTo().assertIsDisplayed()
        confirm.assertIsNotEnabled()
        label(R.string.account_sign_out_offline_help).assertDoesNotExist()
        label(R.string.account_sign_out_defer).assertDoesNotExist()
        label(R.string.profile_cancel).performClick()
        compose.runOnIdle {
            assertEquals(1, serverCalls.get())
            assertEquals(0, localCalls.get())
        }
    }

    @Test
    fun signOutDefersOnlyAfterConfirmedOutageAndLocalPassword() {
        val connected = connectedState()
        val account = PortableAccountUiState(PortableAccountStatus(
            publicId = "listener", error = "ACCOUNT_SIGN_OUT_SERVER_UNAVAILABLE",
        ), true, false, null)
        val state = mutableStateOf(ProfilePairingUiState(connected, portableAccount = account))
        val attempts = AtomicInteger()
        val deferred = AtomicInteger()
        val result = CompletableDeferred<Boolean>()
        val secret = AtomicReference<CharArray>()
        render(
            state = { state.value },
            actions = ProfilePairingActions(
                confirmRemoteAction = { action, login, _ ->
                    assertEquals(ProfileRemoteAction.LOGOUT_CURRENT, action)
                    assertEquals("listener", login)
                    val code = if (attempts.incrementAndGet() == 1) "ACCOUNT_AUTHENTICATION_FAILED" else "ACCOUNT_SIGN_OUT_SERVER_UNAVAILABLE"
                    state.value = state.value.copy(portableAccount = account.copy(status = account.status.copy(error = code)))
                    false
                },
                portableAccount = PortableAccountActions(
                    signOut = { error("Never sign out locally without scheduling") },
                    signOutDeferred = { login, password ->
                        assertEquals("listener", login)
                        assertArrayEquals("local-password".toCharArray(), password)
                        secret.set(password)
                        deferred.incrementAndGet()
                        result.await()
                    },
                ),
            ),
            showHero = false,
        )
        val password = label(R.string.portable_account_password)
        val confirm = compose.onNodeWithTag("account-sign-out-confirm")
        val later = label(R.string.account_sign_out_defer)
        fun open() {
            label(R.string.account_sign_out).performScrollTo().performClick()
            later.assertDoesNotExist()
            label(R.string.account_sign_out_offline_help).assertDoesNotExist()
        }
        fun requestExit() {
            password.performScrollTo().performTextInput("fixture-password")
            confirm.performClick()
            label(R.string.account_sign_out_unavailable).performScrollTo().assertIsDisplayed()
            later.performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
            label(R.string.account_sign_out_deferred_title).assertIsDisplayed()
            compose.onNodeWithText(context.getString(R.string.account_sign_out_deferred_warning, connected.snapshot.apiOrigin))
                .performScrollTo().assertIsDisplayed()
            confirm.assertIsNotEnabled()
            assertSecure(true)
            assertEquals(0, deferred.get())
        }
        label(R.string.portable_account_title).performScrollTo().performClick()
        open()
        password.performScrollTo().performTextInput("wrong-password")
        confirm.performClick()
        assertPasswordErrorOnlyInDialog()
        later.assertDoesNotExist()
        requestExit()
        label(R.string.profile_cancel).performClick()
        assertSecure(false)
        open()
        requestExit()
        password.performScrollTo().performTextInput("local-password")
        try {
            confirm.assertIsEnabled().performClick()
            compose.waitUntil(5_000) { deferred.get() == 1 }
            confirm.assertIsNotEnabled().performTouchInput { click() }
            label(R.string.profile_cancel).assertIsNotEnabled()
            compose.runOnIdle { result.complete(true) }
            compose.waitUntil(5_000) { secret.get()?.all { it == '\u0000' } == true }
            confirm.assertDoesNotExist()
            assertSecure(false)
            assertEquals(3, attempts.get())
            assertEquals(1, deferred.get())
        } finally { result.complete(false) }
    }

    @Test
    fun signOutAtOfflineStartupWarnsAndKeepsAccountWhenSchedulingFails() {
        val previous = "https://old.example.test"
        val account = PortableAccountUiState(PortableAccountStatus(publicId = "listener"), true, false, null)
        val state = mutableStateOf(ProfilePairingUiState(
            pairing = PairingState.Blocked(PairingFailure.SERVER_UNAVAILABLE),
            portableAccount = account.copy(status = PortableAccountStatus(refreshing = true)),
            unreachableServerOrigin = previous,
        ))
        val captured = mutableListOf<CharArray>()
        render(
            state = { state.value },
            actions = ProfilePairingActions(
                confirmRemoteAction = { _, _, _ -> error("The server is already known to be unavailable") },
                portableAccount = PortableAccountActions(
                    signOut = { error("Deferred sign-out requires local authentication") },
                    signOutDeferred = { login, password ->
                        assertEquals("listener", login)
                        captured += password
                        val code = when {
                            !password.contentEquals("correct-password".toCharArray()) -> "ACCOUNT_AUTHENTICATION_FAILED"
                            captured.size == 2 -> "ACCOUNT_DEFERRED_LOGOUT_UNAVAILABLE"
                            else -> null
                        }
                        state.value = state.value.copy(portableAccount = account.copy(status = account.status.copy(error = code)))
                        code == null
                    },
                ),
            ),
            showHero = false,
        )
        label(R.string.portable_account_title).performScrollTo().performClick()
        label(R.string.account_sign_out).performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { state.value = state.value.copy(portableAccount = account) }
        label(R.string.account_sign_out).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.account_sign_out_deferred_warning, previous))
            .performScrollTo().assertIsDisplayed()
        label(R.string.account_sign_out_server).assertDoesNotExist()
        label(R.string.account_sign_out_local_warning).assertDoesNotExist()
        assertSecure(true)
        val confirm = compose.onNodeWithTag("account-sign-out-confirm")
        fun submit(password: String) {
            confirm.assertHeightIsAtLeast(48.dp).assertIsNotEnabled()
            label(R.string.portable_account_password).performScrollTo().performTextInput(password)
            confirm.assertIsEnabled().performClick()
        }
        submit("wrong-password")
        assertPasswordErrorOnlyInDialog()
        submit("correct-password")
        label(R.string.account_offline_password_invalid).assertDoesNotExist()
        label(R.string.account_sign_out_defer_failed).performScrollTo().assertIsDisplayed()
        assertSecure(true)
        submit("correct-password")
        confirm.assertDoesNotExist()
        assertSecure(false)
        compose.runOnIdle {
            assertEquals(3, captured.size)
            assertTrue(captured.all { secret -> secret.all { it == '\u0000' } })
        }
    }

    @Test
    fun savedBindingWithoutConnectionWarnsBeforeLocalSignOut() {
        val calls = AtomicInteger()
        render(
            ProfilePairingUiState(PairingState.NotConnected, portableAccount = PortableAccountUiState(
                PortableAccountStatus(publicId = "listener"), true, false, null,
            )),
            ProfilePairingActions(
                portableAccount = PortableAccountActions(signOut = { calls.incrementAndGet(); true }),
                confirmRemoteAction = { _, _, _ -> error("No active connection") },
            ),
            showHero = false,
        )
        label(R.string.portable_account_title).performScrollTo().performClick()
        label(R.string.account_sign_out).performScrollTo().performClick()
        label(R.string.account_sign_out_local_warning).performScrollTo().assertIsDisplayed()
        label(R.string.account_sign_out_server).assertDoesNotExist()
        label(R.string.account_sign_out_offline_help).assertDoesNotExist()
        label(R.string.account_sign_out_local_confirm).performClick()
        compose.runOnIdle { assertEquals(1, calls.get()) }
    }

    @Test
    fun settingsOpenAccountAndAllInvitationInputsFromTheirOwnHeadings() {
        val scans = AtomicInteger()
        val picks = AtomicInteger()
        val submitted = AtomicReference<String?>()
        render(
            ProfilePairingUiState(
                pairing = PairingState.NotConnected,
                portableAccount = PortableAccountUiState(PortableAccountStatus(), false, false, null),
                publicAccountRegistration = PublicAccountRegistrationState.Idle,
            ),
            ProfilePairingActions(
                scanPublicAccountInvitation = scans::incrementAndGet,
                pickPublicAccountInvitation = picks::incrementAndGet,
                redeemPublicAccountInvitation = submitted::set,
            ),
            showHero = false,
        )
        label(R.string.portable_account_login).assertDoesNotExist()
        label(R.string.profile_account_invite_document).assertDoesNotExist()
        label(R.string.profile_account_scan_qr).assertDoesNotExist()
        label(R.string.profile_account_open_file).assertDoesNotExist()
        label(R.string.portable_account_title).performScrollTo().performClick()
        label(R.string.portable_account_login).performScrollTo().assertIsDisplayed()
        label(R.string.portable_account_password).performScrollTo().assertIsDisplayed()
        label(R.string.portable_account_password).performTextInput("test-only-input")
        assertSecure(true)
        backFromPage()
        assertSecure(false)
        label(R.string.portable_account_login).assertDoesNotExist()
        label(R.string.portable_account_title).performScrollTo().performClick()
        assertSecure(false)
        backFromPage()
        label(R.string.profile_join_server).performScrollTo().performClick()
        val manual = label(R.string.profile_account_invite_document)
        manual.performScrollTo().assertIsDisplayed()
        label(R.string.profile_account_check_invite).assertIsNotEnabled()
        label(R.string.profile_account_scan_qr).performScrollTo().assertIsDisplayed().performClick()
        label(R.string.profile_account_open_file).performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(1, scans.get())
            assertEquals(1, picks.get())
            assertEquals(null, submitted.get())
        }
        manual.performScrollTo().performTextInput("fixture-invitation")
        assertSecure(true)
        backFromPage()
        assertSecure(false)
        label(R.string.profile_join_server).performScrollTo().performClick()
        label(R.string.profile_account_check_invite).assertIsNotEnabled()
        manual.performScrollTo().performTextInput("fixture-invitation")
        label(R.string.profile_account_check_invite).performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals("fixture-invitation", submitted.get()) }
    }

    @Test
    fun phoneAndOneTimeInvitationExplainDifferentApprovalsAndNeverStartEachOther() {
        val calls = mutableListOf<String>()
        val state = ProfilePairingUiState(
            connectedState(), selfPairing = SelfPairingUiState(canAddPhone = true),
            invitationManagement = InvitationManagementUiState(true, 1, 30),
        )
        val actions = ProfilePairingActions(
            selfPairing = SelfPairingActions(start = { calls += "phone" }),
            createInvitation = { calls += "invite-$it" },
        )
        render(state, actions, showHero = false)
        label(R.string.self_pairing_add_summary).performScrollTo().assertIsDisplayed()
        label(R.string.profile_device_invite_summary).performScrollTo().assertIsDisplayed()
        label(R.string.profile_create_invitation).assertDoesNotExist()
        label(R.string.profile_invitation_management_title).performScrollTo().performClick()
        compose.runOnIdle { assertTrue(calls.isEmpty()) }
        label(R.string.profile_create_invitation).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("invite-1"), calls) }
        backFromPage()
        label(R.string.self_pairing_add).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("invite-1", "phone"), calls) }
    }

    @Test
    fun phoneRowUsesOnlyTheAvailableActionAndShowsProgressWhenBusy() {
        val local = ProfilePairingUiState(PairingState.NotConnected, selfPairing = SelfPairingUiState(canScan = true))
        val state = mutableStateOf(local)
        val calls = mutableListOf<String>()
        val phone = SelfPairingActions(scan = { calls += "scan" }, start = { calls += "start" })
        render({ state.value }, ProfilePairingActions(selfPairing = phone), showHero = false)
        label(R.string.self_pairing_add).assertDoesNotExist()
        label(R.string.self_pairing_scan_summary).performScrollTo().assertIsDisplayed()
        label(R.string.self_pairing_scan).performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        compose.runOnIdle {
            state.value = ProfilePairingUiState(connectedState(), selfPairing = SelfPairingUiState(canAddPhone = true))
        }
        label(R.string.self_pairing_scan).assertDoesNotExist()
        label(R.string.self_pairing_add).performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf("scan", "start"), calls)
            state.value = state.value.copy(selfPairing = SelfPairingUiState(
                source = app.autplay.application.selfpairing.SelfPairingSourceState.Working, canAddPhone = true,
            ))
        }
        label(R.string.self_pairing_add).assertDoesNotExist()
        label(R.string.self_pairing_working).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun settingsShowInvitationProgressAndFailureEvenFromTheOverview() {
        val local = ProfilePairingUiState(
            PairingState.NotConnected, publicAccountRegistration = PublicAccountRegistrationState.Idle,
        )
        val state = mutableStateOf(local)
        render({ state.value }, ProfilePairingActions(), showHero = false)
        label(R.string.profile_account_check_invite).assertDoesNotExist()
        compose.runOnIdle { state.value = local.copy(publicAccountRegistration = PublicAccountRegistrationState.Importing) }
        label(R.string.profile_connection_checking).performScrollTo().assertIsDisplayed()
        label(R.string.profile_cancel).performScrollTo().assertIsEnabled()
        assertSecure(true)
        compose.runOnIdle {
            state.value = local.copy(publicAccountRegistration = PublicAccountRegistrationState.Blocked("INVALID_INVITATION"))
        }
        label(R.string.profile_registration_failed).performScrollTo().assertIsDisplayed()
        label(R.string.profile_account_invite_document).performScrollTo().assertIsDisplayed()
        assertSecure(false)
    }

    @Test
    fun settingsSurfaceUnsavedRecoveryAndPendingEnrollmentWithoutExtraTaps() {
        val status = PortableAccountStatus(publicId = "fixture_user", recoveryUnsaved = true)
        val account = PortableAccountUiState(status, false, false, null)
        val local = ProfilePairingUiState(PairingState.NotConnected, portableAccount = account)
        val state = mutableStateOf(local)
        render({ state.value }, ProfilePairingActions(), showHero = false)
        label(R.string.portable_account_recovery_unsaved).performScrollTo().assertIsDisplayed()
        label(R.string.portable_account_save_recovery).performScrollTo().assertIsEnabled()
        compose.onNodeWithTag("account-page-back").assertDoesNotExist()
        compose.runOnIdle {
            val pending = status.copy(recoveryUnsaved = false, pendingEnrollment = true)
            state.value = local.copy(portableAccount = account.copy(status = pending))
        }
        label(R.string.portable_account_pending).performScrollTo().assertIsDisplayed()
        label(R.string.profile_retry).performScrollTo().assertIsEnabled()
        label(R.string.profile_connect_optional).assertDoesNotExist()
    }

    @Test
    fun pendingPortableEnrollmentOffersOnlyItsOwnRetryUntilResolved() {
        val account = PortableAccountUiState(
            status = PortableAccountStatus(publicId = "fixture_user", recoveryUnsaved = false),
            bound = false, trustedServer = false, suggestedId = null,
        )
        val local = ProfilePairingUiState(PairingState.NotConnected, portableAccount = account)
        val state = mutableStateOf(local)
        val portableRetries = AtomicInteger()
        val pairingRetries = AtomicInteger()
        render(
            state = { state.value },
            actions = ProfilePairingActions(
                portableAccount = PortableAccountActions(retry = { portableRetries.incrementAndGet() }),
                retry = { pairingRetries.incrementAndGet() },
            ),
        )
        val retry = context.getString(R.string.profile_retry)
        val pending = context.getString(R.string.portable_account_pending)
        val connect = context.getString(R.string.profile_check_server)
        val scan = context.getString(R.string.profile_scan_server_qr)
        fun assertOnlyPortableRetry() {
            label(R.string.account_overview_incomplete).performScrollTo().assertIsDisplayed()
            label(R.string.profile_connection_connected).assertDoesNotExist()
            label(R.string.account_overview_local).assertDoesNotExist()
            label(R.string.profile_open_sync).assertDoesNotExist()
            compose.onNodeWithText(pending).performScrollTo().assertIsDisplayed()
            compose.onAllNodesWithText(retry).assertCountEquals(1)
            compose.onNodeWithText(retry).performScrollTo().assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithText(context.getString(R.string.profile_server_origin)).assertDoesNotExist()
            label(R.string.server_connection_section).assertDoesNotExist()
            label(R.string.server_change).assertDoesNotExist()
            compose.onNodeWithText(scan).assertDoesNotExist()
            compose.onNodeWithText(connect).assertDoesNotExist()
            compose.onNodeWithText(context.getString(R.string.profile_cancel)).assertDoesNotExist()
        }

        compose.onNodeWithText(connect).assertExists()
        compose.runOnIdle {
            state.value = local.copy(portableAccount = account.copy(status = account.status.copy(
                pendingEnrollment = true,
                pendingConnection = PendingAccountConnection("https://pending.example.test", "fixture_user", null),
            )))
        }
        assertOnlyPortableRetry()
        compose.onNodeWithText("https://pending.example.test").performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            state.value = state.value.copy(
                pairing = connectedState(),
                portableAccount = account.copy(bound = true, status = account.status.copy(pendingEnrollment = true)),
            )
        }
        assertOnlyPortableRetry()
        compose.runOnIdle {
            state.value = state.value.copy(pairing = PairingState.Blocked(PairingFailure.AUTH_ATTENTION_REQUIRED))
        }
        assertOnlyPortableRetry()
        compose.onNodeWithText(retry).performClick()
        compose.runOnIdle {
            assertEquals(1, portableRetries.get())
            assertEquals(0, pairingRetries.get())
            state.value = local.copy(portableAccount = account.copy(status = account.status.copy(pendingEnrollment = true, busy = true)))
        }
        compose.onNodeWithText(retry).assertIsNotEnabled()
        compose.onNodeWithText(context.getString(R.string.profile_connection_checking)).performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            state.value = local
        }
        compose.onNodeWithText(pending).assertDoesNotExist()
        compose.onNodeWithText(retry).assertDoesNotExist()
        compose.onNodeWithText(scan).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(connect).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun unavailableApprovalHasAnExplicitWayBackToSavedProfilePassword() {
        val saved = PortableAccountUiState(PortableAccountStatus(publicId = "listener"), false, true, "listener")
        val admission = mutableStateOf<AdmissionState>(AdmissionState.Unavailable)
        val submitted = AtomicReference<String?>()
        render({
            ProfilePairingUiState(PairingState.AwaitingTrust(connectedState().snapshot), trustConfirmed = true,
                portableAccount = saved, admission = AdmissionUiState(admission.value))
        }, ProfilePairingActions(
            admission = AdmissionActions(usePassword = { admission.value = AdmissionState.RequestReady }),
            portableAccount = PortableAccountActions(connect = { id, _, linkSaved ->
                assertTrue(linkSaved)
                submitted.set(id)
                true
            }),
        ), showHero = false)
        label(R.string.portable_account_password).assertDoesNotExist()
        label(R.string.profile_scan_invitation_qr).assertDoesNotExist()
        label(R.string.account_back_to_password).performScrollTo().performClick()
        label(R.string.admission_unavailable).assertDoesNotExist()
        label(R.string.portable_account_password_repeat).assertDoesNotExist()
        label(R.string.portable_account_password).performScrollTo().performTextInput("test-only-password")
        label(R.string.portable_account_connect).performScrollTo().performClick()
        compose.runOnIdle { assertEquals("listener", submitted.get()) }
    }

    @Test
    fun trustedServerSeparatesPasswordLoginFromNewServerRegistration() {
        val registered = AtomicReference<String?>()
        render(
            ProfilePairingUiState(PairingState.AwaitingTrust(connectedState().snapshot), trustConfirmed = true,
                portableAccount = PortableAccountUiState(PortableAccountStatus(), false, true, null),
                admission = AdmissionUiState()),
            ProfilePairingActions(portableAccount = PortableAccountActions(
                create = { _, _ -> error("Local creation cannot enroll a device") },
                connect = { _, _, _ -> error("Registration must not attempt sign-in") },
                registerNew = { login, password ->
                    assertEquals("secret-fixture", password.concatToString())
                    registered.set(login)
                    true
                },
            )),
            showHero = false,
        )
        label(R.string.portable_account_password_repeat).assertDoesNotExist()
        label(R.string.portable_account_password).performScrollTo().performTextInput("never-reuse")
        label(R.string.onboarding_register_mode).performScrollTo().performClick()
        label(R.string.portable_account_sign_in).assertDoesNotExist()
        label(R.string.portable_account_login).performScrollTo().performTextInput("@Listener")
        label(R.string.portable_account_password).performScrollTo().performTextInput("secret-fixture")
        label(R.string.portable_account_password_repeat).performScrollTo().performTextInput("secret-fixture")
        label(R.string.onboarding_create_on_server).performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals("listener", registered.get()) }
    }

    @Test
    fun trustedServerRegistersTheExistingOfflineProfileUnderItsOwnLogin() {
        val registered = AtomicReference<String?>()
        render(
            ProfilePairingUiState(PairingState.AwaitingTrust(connectedState().snapshot), trustConfirmed = true,
                portableAccount = PortableAccountUiState(PortableAccountStatus(), false, true, "listener"),
                admission = AdmissionUiState()),
            ProfilePairingActions(portableAccount = PortableAccountActions(
                registerNew = { _, _ -> error("Fresh registration would reject this existing profile") },
                registerProfile = { login, _ -> registered.set(login); true },
            )),
            showHero = false,
        )
        label(R.string.portable_account_login).performScrollTo().performTextInput("other")
        label(R.string.onboarding_register_mode).performScrollTo().performClick()
        label(R.string.portable_account_login).performScrollTo().assertIsNotEnabled()
        label(R.string.portable_account_password).performScrollTo().performTextInput("secret-fixture")
        label(R.string.portable_account_password_repeat).performScrollTo().performTextInput("secret-fixture")
        label(R.string.onboarding_create_on_server).performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals("listener", registered.get()) }
    }

    @Test
    fun approvedAdmissionRequiresExplicitAccountConfirmation() {
        val confirmations = AtomicInteger(0)
        val account = AdmissionAccount(UserId("66666666-6666-4666-8666-666666666666"), "Owner")
        render(
            ProfilePairingUiState(
                pairing = connectedState(),
                admission = AdmissionUiState(
                    AdmissionState.Approved(
                        approvedCheckpoint(),
                        account,
                    ),
                ),
            ),
            ProfilePairingActions(admission = AdmissionActions(confirmAccount = confirmations::incrementAndGet)),
        )
        compose.onNodeWithText(context.getString(R.string.admission_approved_account, account.label, account.userId.value))
            .performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, confirmations.get()) }
        label(R.string.admission_confirm_account).performScrollTo().assertIsDisplayed().performClick()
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
    fun missingDeviceDetailsDoNotInventSessionsOrActivityAndBusyAccountsCannotRevoke() {
        val account = PortableAccountUiState(PortableAccountStatus(publicId = "listener"), true, false, null)
        val connected = connectedState()
        val state = mutableStateOf(ProfilePairingUiState(
            pairing = connected, deviceLabel = "Current", portableAccount = account,
        ))
        render({ state.value }, ProfilePairingActions(), showHero = false)
        val here = context.getString(R.string.device_this_phone, "Current")
        openDevices()
        compose.onNodeWithText(here).performScrollTo().assertIsDisplayed()
        label(R.string.device_access_details_unavailable).performScrollTo().assertIsDisplayed()
        label(R.string.device_no_sessions).assertDoesNotExist()
        label(R.string.device_disconnect).assertDoesNotExist()
        val other = DeviceSummary(DeviceId("01000000-0000-4000-8000-000000000002"), "Older", false, lastSeenAtMs = 0)
        val current = DeviceSummary(connected.capabilities.deviceId, "Current", true, authorizationCount = 1)
        compose.runOnIdle {
            state.value = state.value.copy(devices = listOf(other, current),
                portableAccount = account.copy(status = account.status.copy(busy = true)))
        }
        compose.onAllNodesWithText(here).assertCountEquals(1)
        label(R.string.device_access_details_unavailable).assertDoesNotExist()
        compose.onNodeWithText(other.label).performScrollTo().performClick()
        label(R.string.device_sessions_unavailable).assertExists()
        val epoch = java.text.DateFormat.getDateTimeInstance(
            java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT, context.resources.configuration.locales[0],
        ).format(java.util.Date(0))
        compose.onNodeWithText(context.getString(R.string.device_last_seen, epoch)).assertDoesNotExist()
        label(R.string.device_disconnect).performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { state.value = state.value.copy(portableAccount = account) }
        label(R.string.device_disconnect).performScrollTo().assertIsEnabled().performClick()
        label(R.string.device_disconnect_explanation).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(devices = listOf(current)) }
        label(R.string.device_disconnect_explanation).assertDoesNotExist()
        assertSecure(false)
    }

    @Test
    fun rejectedAccessChangeReportsTheFailureWithoutRepeatingItOrKeepingThePassword() {
        val account = PortableAccountUiState(PortableAccountStatus(publicId = "listener"), true, false, null)
        val state = mutableStateOf(ProfilePairingUiState(connectedState(), portableAccount = account))
        val attempts = mutableListOf<CharArray>()
        render({ state.value }, ProfilePairingActions(confirmRemoteAction = { action, _, password ->
            assertEquals(ProfileRemoteAction.LOGOUT_ALL, action)
            attempts += password
            val error = if (attempts.size == 1) "ACCOUNT_AUTHENTICATION_FAILED" else "ACCOUNT_EXIT_UNAVAILABLE"
            state.value = state.value.copy(portableAccount = account.copy(status = account.status.copy(error = error)))
            false
        }), showHero = false)
        openDevices()
        compose.onNodeWithTag("profile-manage-access").performScrollTo().performClick()
        label(R.string.profile_logout_all).performScrollTo().performClick()
        label(R.string.portable_account_login).performScrollTo().performTextInput("listener")
        val password = label(R.string.portable_account_password)
        val confirm = label(R.string.device_access_confirm_logout_all)
        password.performScrollTo().performTextInput("first-password")
        confirm.performClick()
        label(R.string.device_access_credentials).performScrollTo().assertIsDisplayed()
        confirm.assertIsNotEnabled()
        password.performScrollTo().performTextInput("second-password")
        label(R.string.device_access_credentials).assertDoesNotExist()
        confirm.performClick()
        label(R.string.device_access_check_result).performScrollTo().assertIsDisplayed()
        confirm.assertIsNotEnabled()
        assertSecure(true)
        compose.runOnIdle {
            assertEquals(2, attempts.size)
            assertTrue(attempts.all { secret -> secret.all { it == '\u0000' } })
        }
    }

    @Test
    fun eachRegistrationHasItsOwnSessionCountAndDetailsEvenWithIdenticalNames() {
        val rows = (1..4).map { i ->
            DeviceSummary(
                DeviceId("01000000-0000-4000-8000-00000000000$i"), "Galaxy", i == 1, "2026-11-21",
                lastSeenAtMs = if (i == 1) 1000L else null, authorizationCount = i,
            )
        }
        render(ProfilePairingUiState(pairing = connectedState(), devices = rows.reversed()), showHero = false)
        openDevices()
        val phone = compose.onNodeWithText(context.getString(R.string.device_this_phone, "Galaxy"))
        for (i in 1..4) {
            compose.onNodeWithText(sessions(i)).performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp)
            if (i > 1) compose.onNodeWithText("00000$i", substring = true).assertExists()
        }
        assertTrue(phone.getUnclippedBoundsInRoot().top < compose.onNodeWithText(sessions(4)).getUnclippedBoundsInRoot().top)
        label(R.string.device_same_name_hint).assertDoesNotExist()
        phone.performScrollTo().performClick()
        label(R.string.device_same_name_hint).performScrollTo().assertIsDisplayed()
        val date = java.text.DateFormat.getDateTimeInstance(
            java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT, context.resources.configuration.locales[0],
        ).format(java.util.Date(1000L))
        compose.onNodeWithText(context.getString(R.string.device_last_seen, date)).performScrollTo().assertIsDisplayed()
        backFromPage()
        compose.onNodeWithText(sessions(2)).performScrollTo().performClick()
        compose.onNodeWithText("000002", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.device_last_seen, date)).assertDoesNotExist()
        label(R.string.device_disconnect).assertDoesNotExist()
        backFromPage()
        label(R.string.device_same_name_hint).assertDoesNotExist()
    }

    @Test
    fun devicePagesDistinguishMissingSessionDataFromNoSessionsAndReturnToTheFullList() {
        val rows = (1..5).map { i ->
            DeviceSummary(
                DeviceId("01000000-0000-4000-8000-00000000000$i"), "Phone $i", i == 1,
                authorizationCount = when (i) { 2 -> 0; 3 -> null; else -> i },
            )
        }
        render(ProfilePairingUiState(connectedState(), devices = rows), showHero = false)
        openDevices()
        compose.onNodeWithText(sessions(1)).performScrollTo().performClick()
        label(R.string.profile_authorizations_explained).performScrollTo().assertIsDisplayed()
        backFromPage()
        label(R.string.device_no_sessions).performScrollTo().performClick()
        label(R.string.profile_authorizations_explained).assertDoesNotExist()
        label(R.string.device_no_sessions_hint).performScrollTo().assertIsDisplayed()
        backFromPage()
        label(R.string.device_sessions_unavailable).performScrollTo().assertIsDisplayed().performClick()
        label(R.string.device_no_sessions_hint).assertDoesNotExist()
        label(R.string.profile_authorizations_explained).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Phone 5").assertDoesNotExist()
        backFromPage()
        compose.onNodeWithText("Phone 5").performScrollTo().assertIsDisplayed()
        label(R.string.device_show_fewer).assertDoesNotExist()
        backFromPage()
        compose.onNodeWithText("Phone 5").assertDoesNotExist()
    }

    @Test
    fun signedInAccountShowsSignOutAndDistinguishesReinstallFromCurrentPhone() {
        val current = app.autplay.application.profilepairing.DeviceSummary(
            app.autplay.domain.DeviceId("01000000-0000-4000-8000-000000000001"), "My phone", true)
        val previous = app.autplay.application.profilepairing.DeviceSummary(
            app.autplay.domain.DeviceId("01000000-0000-4000-8000-000000000002"), "My phone", false, "2026-11-21")
        val targets = mutableListOf<DeviceId>()
        render(ProfilePairingUiState(pairing = connectedState(), devices = listOf(current, previous),
            portableAccount = PortableAccountUiState(PortableAccountStatus(publicId = "listener"), true, true, null)),
            ProfilePairingActions(portableAccount = PortableAccountActions(revokeOtherDevice = { id, _, _ ->
                targets += id
                true
            })))
        compose.onNodeWithText(context.getString(R.string.portable_account_create)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.account_sign_out)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.device_this_phone, "My phone")).performScrollTo().performClick()
        label(R.string.device_disconnect).assertDoesNotExist()
        backFromPage()
        compose.onNodeWithText("000002", substring = true).performScrollTo().performClick()
        label(R.string.device_disconnect).performScrollTo().performClick()
        label(R.string.device_disconnect_explanation).assertIsDisplayed()
        label(R.string.device_access_confirm_revoke).assertIsNotEnabled()
        assertSecure(true)
        label(R.string.profile_cancel).performClick()
        compose.runOnIdle { assertTrue(targets.isEmpty()) }
        label(R.string.device_disconnect).performScrollTo().performClick()
        val login = label(R.string.portable_account_login)
        login.performScrollTo().performTextInput("listener")
        login.performImeAction()
        label(R.string.portable_account_password).assertIsFocused().performScrollTo().assertIsDisplayed().performTextInput("test-only-password")
        label(R.string.device_access_confirm_revoke).performClick()
        compose.runOnIdle { assertEquals(listOf(previous.deviceId), targets) }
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
        compose.onNodeWithTag("profile-manage-access").assertDoesNotExist()
        label(R.string.profile_logout_all).assertDoesNotExist()
        label(R.string.server_connection_section).assertDoesNotExist()
        compose.onNodeWithTag("account-server-menu").assertDoesNotExist()
        label(R.string.server_change).assertDoesNotExist()
        label(R.string.profile_revoke_device).assertDoesNotExist()
        label(R.string.account_sign_out).performScrollTo().performClick()
        label(R.string.account_sign_out_server).performScrollTo().assertIsDisplayed()
        label(R.string.portable_account_password).assertDoesNotExist()
        val confirm = compose.onNodeWithTag("account-sign-out-confirm")
        confirm.assertIsEnabled()
        assertSecure(false)
        compose.runOnIdle { assertEquals(0, calls.get()) }
        confirm.performClick()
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

        compose.onNodeWithText(context.resources.getQuantityString(R.plurals.profile_sync_pending_count, 2, 2)).assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, calls.get()) }
        compose.onNodeWithText(context.getString(R.string.profile_logout_all)).performScrollTo().performClick()
        val title = context.getString(R.string.profile_confirm_logout_all_title)
        val confirm = label(R.string.device_access_confirm_logout_all)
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
            label(R.string.device_access_working).assertIsDisplayed().assertIsNotEnabled().performTouchInput { click() }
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

        label(R.string.account_sign_out).assertIsNotEnabled()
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
    fun invitationCardKeepsTheSectionSpacingAndOpensItsOwnPage() {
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
        val serverHeader = compose.onNodeWithText(context.getString(R.string.profile_connected_devices))
        val headerBounds = serverHeader.getUnclippedBoundsInRoot()
        val invitationBounds = compose.onNodeWithTag("profile-invitation-management").getUnclippedBoundsInRoot()
        assertTrue(invitationBounds.top - headerBounds.bottom >= 15.dp)
        label(R.string.profile_create_invitation).assertDoesNotExist()
        label(R.string.profile_invitation_management_title).performClick()
        serverHeader.assertDoesNotExist()
        label(R.string.profile_create_invitation).assertIsEnabled()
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
            .performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription(context.getString(R.string.profile_invitation_secret_description))
            .performScrollTo().assertIsDisplayed()
        assertSecure(true)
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

    private fun render(
        state: ProfilePairingUiState,
        actions: ProfilePairingActions = ProfilePairingActions(),
        showHero: Boolean = true,
    ) = render(state = { state }, actions = actions, showHero = showHero)

    private fun render(state: () -> ProfilePairingUiState, actions: ProfilePairingActions, showHero: Boolean = true) {
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ProfilePairingScreen(state(), actions, showHero = showHero)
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
