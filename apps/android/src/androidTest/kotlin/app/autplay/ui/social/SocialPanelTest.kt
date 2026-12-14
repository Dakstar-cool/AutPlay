package app.autplay.ui.social

import androidx.activity.ComponentActivity
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.lifecycleScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.R
import app.autplay.application.social.AggregatePresence
import app.autplay.application.social.FriendSummary
import app.autplay.application.social.FriendProfileStatisticsState
import app.autplay.application.social.FriendshipAction
import app.autplay.application.social.FriendshipCommand
import app.autplay.application.social.FriendshipStatus
import app.autplay.application.social.PresenceSettings
import app.autplay.application.social.ContactCard
import app.autplay.application.social.PublicIdLookupState
import app.autplay.application.social.RoomInvitationStatus
import app.autplay.application.social.RoomInvitationSummary
import app.autplay.application.social.SocialPort
import app.autplay.application.social.SocialResult
import app.autplay.application.social.SocialRuntime
import app.autplay.application.social.SocialRuntimeState
import app.autplay.application.social.SocialSnapshot
import app.autplay.application.social.SharedProfileStatistics
import app.autplay.application.social.SharedProfileStatisticsWindow
import app.autplay.application.social.SharedStatisticsWindowKind
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.ServerProfileId
import app.autplay.mainSocialActions
import app.autplay.rememberSocialState
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SocialPanelTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun presenceIsPrivateByDefaultAndEachOptInIsExplicit() {
        val updated = AtomicReference<PresenceSettings?>()
        render(
            SocialRuntimeState(snapshotLoaded = true),
            SocialActions(setPresence = updated::set),
        )

        compose.onNodeWithText(context.getString(R.string.social_presence_private_default))
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithContentDescription(context.getString(R.string.social_presence_visible))
            .performScrollTo()
            .performClick()
        compose.runOnIdle {
            assertEquals(PresenceSettings(true, false, false), updated.get())
        }
    }

    @Test
    fun inviteControlsExposeOnlyAllowedActionsAndTerminalStates() {
        val invitedAccount = AtomicReference<String?>()
        val acceptedInvitation = AtomicReference<String?>()
        val cancelledInvitation = AtomicReference<String?>()
        val pendingReceived = invitation("11111111-1111-4111-8111-111111111111", RoomInvitationStatus.PENDING)
        val fullReceived = invitation("22222222-2222-4222-8222-222222222222", RoomInvitationStatus.FULL)
        val pendingSent = invitation("33333333-3333-4333-8333-333333333333", RoomInvitationStatus.PENDING)
        render(
            SocialRuntimeState(
                snapshot = SocialSnapshot(
                    friends = listOf(
                        FriendSummary(AVAILABLE_FRIEND, "Available friend", FriendshipStatus.FRIEND, AggregatePresence.AVAILABLE_TO_INVITE),
                        FriendSummary(ONLINE_FRIEND, "Online friend", FriendshipStatus.FRIEND, AggregatePresence.ONLINE),
                    ),
                    sentInvitations = listOf(pendingSent),
                    receivedInvitations = listOf(pendingReceived, fullReceived),
                ),
            ),
            SocialActions(
                inviteFriend = invitedAccount::set,
                acceptInvitation = acceptedInvitation::set,
                cancelInvitation = cancelledInvitation::set,
            ),
        )

        compose.onAllNodesWithText(context.getString(R.string.social_invite_to_wave)).assertCountEquals(1)
        compose.onNodeWithText(context.getString(R.string.social_invite_to_wave)).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.social_join)).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.social_cancel)).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.social_room_full)).performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(AVAILABLE_FRIEND, invitedAccount.get())
            assertEquals(pendingReceived.invitationId, acceptedInvitation.get())
            assertEquals(pendingSent.invitationId, cancelledInvitation.get())
        }
    }

    @Test
    fun removingAFriendRequiresConfirmationAndRefreshesOnlyTheChosenAccount() {
        val profile = ServerProfileId("22222222-2222-4222-8222-222222222222")
        val alice = FriendSummary(AVAILABLE_FRIEND, "Alice", FriendshipStatus.FRIEND)
        val bob = FriendSummary(ONLINE_FRIEND, "Bob", FriendshipStatus.FRIEND)
        val port = RemovalPort(SocialSnapshot(friends = listOf(alice, bob)))
        val scope = compose.activity.lifecycleScope
        val runtime = SocialRuntime(profile, port, scope)
        val actions = mainSocialActions(
            scope = scope, context = context, binding = null, settingsStore = applicationNonSecretSettingsStore(context),
            socialRuntime = runtime, waveCoordinator = null, sharedWaveControls = null, shareContactTitle = "",
            reportError = { error(it) },
        )
        compose.setContent {
            MaterialTheme {
                SocialPanel(runtime.state.collectAsState().value, actions, Modifier.verticalScroll(rememberScrollState()))
            }
        }
        compose.runOnIdle { runtime.refreshSnapshot() }
        val remove = context.getString(R.string.ui_friends_refresh_remove_title).removeSuffix("?")
        val buttons = compose.onAllNodesWithText(remove)
        val title = compose.onNodeWithText(context.getString(R.string.ui_friends_refresh_remove_title))
        val selected = compose.onNode(hasText("Bob") and hasAnyAncestor(isDialog()))
        fun selectBob() {
            buttons.assertCountEquals(2)
            buttons[1].performScrollTo().assertIsDisplayed().performClick()
            title.assertIsDisplayed()
            selected.assertIsDisplayed()
        }
        compose.onNodeWithText(context.getString(R.string.ui_friends_refresh_confirmed, 2))
            .performScrollTo().assertIsDisplayed()
        selectBob()
        compose.onNodeWithText(context.getString(R.string.social_cancel)).performClick()
        title.assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(0, port.commands.size)
            assertEquals(listOf(alice, bob), runtime.state.value.snapshot.friends)
        }

        selectBob()
        compose.runOnIdle {
            port.current = SocialSnapshot(friends = listOf(bob, alice))
            runtime.refreshSnapshot()
        }
        selected.assertIsDisplayed()
        compose.onNode(hasText(context.getString(R.string.social_remove)) and hasAnyAncestor(isDialog())).performClick()
        compose.runOnIdle {
            val (owner, command) = port.commands.single()
            assertEquals(profile, owner)
            assertEquals(FriendshipAction.REMOVE_FRIEND, command.action)
            assertEquals(bob.accountId, command.targetAccountId)
            assertNull(command.contactCard)
        }
        // Keep the last authoritative list until the new snapshot arrives.
        buttons.assertCountEquals(2)
        buttons[0].assertIsNotEnabled()
        compose.runOnIdle { port.updated.complete(SocialSnapshot(friends = listOf(alice))) }
        compose.onNodeWithText(context.getString(R.string.ui_friends_refresh_confirmed, 1))
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Bob").assertDoesNotExist()
        compose.onNodeWithText("Alice").performScrollTo().assertIsDisplayed()
        buttons.assertCountEquals(1)
        compose.runOnIdle { assertEquals(1, port.commands.size) }
    }

    @Test
    fun friendStatisticsActionShowsVisibleAndUnavailableBoundedStates() {
        val requested = AtomicReference<String?>()
        val statistics = SharedProfileStatistics(
            throughUtcDate = "2026-08-24",
            windows = listOf(
                SharedProfileStatisticsWindow(
                    SharedStatisticsWindowKind.Last7CompleteDays,
                    playSessionCount = 4,
                    listenedMs = 3_600_000,
                    uniqueTrackCount = 2,
                ),
            ),
        )
        render(
            SocialRuntimeState(
                snapshot = SocialSnapshot(
                    friends = listOf(FriendSummary(ONLINE_FRIEND, "Online friend", FriendshipStatus.FRIEND)),
                ),
                friendStatistics = FriendProfileStatisticsState.Visible(ONLINE_FRIEND, statistics),
            ),
            SocialActions(viewFriendStatistics = requested::set),
        )

        compose.onNodeWithText(context.getString(R.string.statistics_view)).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.statistics_friend_through, "2026-08-24"))
            .performScrollTo()
            .assertIsDisplayed()
        compose.runOnIdle { assertEquals(ONLINE_FRIEND, requested.get()) }
    }

    @Test
    fun friendStatisticsDenialIsNonDisclosing() {
        render(
            SocialRuntimeState(
                snapshot = SocialSnapshot(
                    friends = listOf(FriendSummary(ONLINE_FRIEND, "Online friend", FriendshipStatus.FRIEND)),
                ),
                friendStatistics = FriendProfileStatisticsState.Unavailable(ONLINE_FRIEND),
            ),
            SocialActions(),
        )
        compose.onNodeWithText(context.getString(R.string.statistics_unavailable))
            .performScrollTo()
            .assertIsDisplayed()
    }

    @Test
    fun refreshedRequestsAndProfileChangesNeverExposeAnOldAction() {
        val inbound = FriendSummary(AVAILABLE_FRIEND, "Alice", FriendshipStatus.PENDING_INBOUND)
        val outbound = FriendSummary(ONLINE_FRIEND, "Bob", FriendshipStatus.PENDING_OUTBOUND)
        val pending = SocialSnapshot(friends = listOf(inbound, outbound))
        val port = RemovalPort(pending)
        val scope = compose.activity.lifecycleScope
        val first = SocialRuntime(ServerProfileId("22222222-2222-4222-8222-222222222222"), port, scope)
        val second = SocialRuntime(ServerProfileId("33333333-3333-4333-8333-333333333333"), RemovalPort(SocialSnapshot()), scope)
        val owner = mutableStateOf<SocialRuntime?>(first)
        val otherFrames = mutableListOf<SocialSnapshot>()
        compose.setContent {
            MaterialTheme {
                val active = owner.value
                val state = rememberSocialState(active, null)
                SideEffect { if (active !== first) otherFrames.add(state.snapshot) }
                SocialPanel(state, SocialActions(refresh = { active?.refreshSnapshot() }), Modifier.verticalScroll(rememberScrollState()))
            }
        }
        val refresh = compose.onNodeWithText(context.getString(R.string.social_refresh))
        val accept = compose.onNodeWithText(context.getString(R.string.social_accept))
        val decline = compose.onNodeWithText(context.getString(R.string.social_decline))
        val cancel = compose.onNodeWithText(context.getString(R.string.social_cancel_request))
        repeat(2) { refresh.performScrollTo().performClick() }
        accept.assertExists()
        decline.assertExists()
        cancel.assertExists()
        compose.runOnIdle { port.current = SocialSnapshot(friends = listOf(inbound.copy(status = FriendshipStatus.FRIEND))) }
        refresh.performScrollTo().performClick()
        accept.assertDoesNotExist()
        decline.assertDoesNotExist()
        cancel.assertDoesNotExist()
        compose.onNodeWithText("Alice").assertExists()
        compose.onNodeWithText("Bob").assertDoesNotExist()
        compose.runOnIdle { port.current = pending }
        refresh.performScrollTo().performClick()
        accept.assertExists()
        compose.runOnIdle { owner.value = second }
        accept.assertDoesNotExist()
        cancel.assertDoesNotExist()
        compose.runOnIdle { owner.value = null }
        compose.onNodeWithText("Alice").assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(otherFrames.isNotEmpty())
            assertTrue(otherFrames.all { it.friends.isEmpty() })
            assertTrue(port.commands.isEmpty())
        }
    }

    @Test
    fun crossedRequestsStayInSeparateListsUntilAnExplicitDecision() {
        val accepted = AtomicReference<FriendSummary?>()
        val declined = AtomicReference<FriendSummary?>()
        val cancelled = AtomicReference<FriendSummary?>()
        val inbound = FriendSummary(ONLINE_FRIEND, "Alice", FriendshipStatus.PENDING_INBOUND,
            requestId = "33333333-3333-4333-8333-333333333333")
        val outbound = FriendSummary(ONLINE_FRIEND, "Alice", FriendshipStatus.PENDING_OUTBOUND,
            requestId = "44444444-4444-4444-8444-444444444444")
        render(
            SocialRuntimeState(
                snapshotLoaded = true,
                snapshot = SocialSnapshot(friends = listOf(inbound, outbound), supportsExpectedRequestId = true),
            ),
            SocialActions(acceptFriend = accepted::set, declineFriend = declined::set, cancelFriendRequest = cancelled::set),
        )
        compose.onNodeWithText(context.getString(R.string.ui_friends_refresh_incoming, 1)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.ui_friends_refresh_outgoing, 1)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.ui_friends_refresh_confirmed, 0)).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertNull(accepted.get()); assertNull(declined.get()); assertNull(cancelled.get()) }
        compose.onNodeWithText(context.getString(R.string.social_accept)).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.social_decline)).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.social_cancel_request)).performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(inbound, accepted.get())
            assertEquals(inbound, declined.get())
            assertEquals(outbound, cancelled.get())
        }
    }

    @Test
    fun exactIdLookupShowsAUserAndRequiresASeparateSendAction() {
        val lookedUp = AtomicReference<String?>()
        val sent = AtomicReference(false)
        val state = mutableStateOf(SocialRuntimeState(snapshotLoaded = true))
        val card = ContactCard(
            "77777777-7777-4777-8777-777777777777", ONLINE_FRIEND, "Alice",
            "2026-10-06T12:00:00Z", "2026-11-05T12:00:00Z", "a".repeat(86),
        )
        compose.setContent {
            MaterialTheme {
                SocialPanel(state.value, SocialActions(
                    lookupPublicId = {
                        lookedUp.set(it)
                        state.value = state.value.copy(publicIdLookup = PublicIdLookupState.Found(it, card))
                    },
                    sendFoundFriendRequest = { sent.set(true) },
                ), Modifier.verticalScroll(rememberScrollState()))
            }
        }
        compose.onNodeWithText(context.getString(R.string.ui_friends_refresh_exact_id)).performScrollTo().performTextInput("@ALICE")
        compose.onNodeWithText(context.getString(R.string.ui_friends_refresh_find)).performScrollTo().performClick()
        compose.onNodeWithText("Alice").performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            assertEquals("alice", lookedUp.get())
            assertEquals(false, sent.get())
            state.value = state.value.copy(snapshotLoaded = false, errorCode = "server_unavailable")
        }
        val send = compose.onNodeWithText(context.getString(R.string.ui_friends_refresh_send_request))
        send.performScrollTo().assertIsNotEnabled()
        compose.runOnIdle {
            state.value = state.value.copy(snapshotLoaded = true, errorCode = null)
            assertEquals(false, sent.get())
        }
        send.performScrollTo().performClick()
        compose.runOnIdle { assertEquals(true, sent.get()) }
    }

    private fun render(state: SocialRuntimeState, actions: SocialActions) {
        compose.setContent {
            MaterialTheme {
                SocialPanel(state, actions, Modifier.verticalScroll(rememberScrollState()))
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
    }

    private fun invitation(id: String, status: RoomInvitationStatus) = RoomInvitationSummary(
        invitationId = id,
        roomId = "44444444-4444-4444-8444-444444444444",
        roomEpoch = "7",
        status = status,
        expiresAt = "2026-08-25T12:00:00Z",
    )

    private class RemovalPort(var current: SocialSnapshot) : SocialPort {
        val commands = mutableListOf<Pair<ServerProfileId, FriendshipCommand>>()
        val updated = CompletableDeferred<SocialSnapshot>()
        override suspend fun ownPublicId(profileId: ServerProfileId) = SocialResult.Success("fixture")
        override suspend fun snapshot(profileId: ServerProfileId) =
            SocialResult.Success(if (commands.isEmpty()) current else updated.await())
        override suspend fun friendshipCommand(profileId: ServerProfileId, command: FriendshipCommand): SocialResult<Unit> {
            commands += profileId to command
            return SocialResult.Success(Unit)
        }
        override suspend fun contactCard(profileId: ServerProfileId) = error("Unexpected contact card")
        override suspend fun updatePresence(profileId: ServerProfileId, operationId: String, settings: PresenceSettings) = error("Unexpected presence")
        override suspend fun profileStatisticsSettings(profileId: ServerProfileId) = error("Unexpected settings")
        override suspend fun updateProfileStatisticsSettings(profileId: ServerProfileId, operationId: String,
            expectedRevision: Long, enabled: Boolean) = error("Unexpected settings update")
        override suspend fun friendProfileStatistics(profileId: ServerProfileId, friendAccountId: String) = error("Unexpected statistics")
        override suspend fun heartbeat(profileId: ServerProfileId, operationId: String) = error("Unexpected heartbeat")
        override suspend fun createRoomInvitation(profileId: ServerProfileId, roomId: String,
            targetAccountId: String, operationId: String) = error("Unexpected invitation")
        override suspend fun cancelRoomInvitation(profileId: ServerProfileId, invitationId: String,
            operationId: String) = error("Unexpected cancellation")
        override suspend fun acceptRoomInvitation(profileId: ServerProfileId, invitationId: String,
            operationId: String) = error("Unexpected acceptance")
    }

    private companion object {
        const val AVAILABLE_FRIEND = "55555555-5555-4555-8555-555555555555"
        const val ONLINE_FRIEND = "66666666-6666-4666-8666-666666666666"
    }
}
