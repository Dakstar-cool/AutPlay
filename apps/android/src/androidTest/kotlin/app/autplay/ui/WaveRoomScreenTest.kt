package app.autplay.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import app.autplay.WaveRoomActions
import app.autplay.WaveRoomScreen
import app.autplay.application.library.CoreLibraryEntrySummary
import app.autplay.application.social.FriendSummary
import app.autplay.application.social.FriendshipStatus
import app.autplay.application.social.RoomInvitationStatus
import app.autplay.application.social.RoomInvitationSummary
import app.autplay.application.social.SocialRuntimeState
import app.autplay.application.social.SocialSnapshot
import app.autplay.application.wave.WaveQueueItem
import app.autplay.ui.social.SocialActions
import app.autplay.application.wave.WaveUiState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class WaveRoomScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun hostCreatesAddsMusicAndConfirmsClose() {
        val state = mutableStateOf(WaveUiState())
        var created = 0
        var added: String? = null
        var closed = 0
        compose.setContent {
            AutPlayTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    WaveRoomScreen(state.value, available = true,
                        libraryEntries = listOf(CoreLibraryEntrySummary("library", "track", "Room song", "AutPlay", 0, "LOCAL", false, true)),
                        actions = WaveRoomActions(
                            create = { created++; state.value = WaveUiState(roomId = "room", isHost = true, roomCode = "01ABCDEFGH") },
                            addTrack = { added = it; state.value = state.value.copy(queue = listOf(WaveQueueItem("entry", "Room song", "AutPlay", true))) },
                            close = { closed++ },
                        ),
                    )
                }
            }
        }
        compose.onNodeWithTag("wave-create").performScrollTo().performClick()
        compose.onNodeWithTag("wave-start").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("wave-add-track").performScrollTo().performClick()
        compose.onNodeWithTag("wave-pick-track-0").performClick()
        compose.onNodeWithTag("wave-queue-entry").assertExists()
        compose.onNodeWithTag("wave-close").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(0, closed) }
        compose.onNodeWithTag("wave-close-confirm").performClick()
        compose.runOnIdle { assertEquals(1, created); assertEquals("track", added); assertEquals(1, closed) }
    }

    @Test fun joinNormalizesCodeAndPendingDisablesDuplicateSubmission() {
        val pending = mutableStateOf(false)
        var joined: String? = null
        compose.setContent {
            AutPlayTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    WaveRoomScreen(WaveUiState(), available = true, pending = pending.value,
                        actions = WaveRoomActions(join = { joined = it; pending.value = true }))
                }
            }
        }
        compose.onNodeWithTag("wave-code-input").performScrollTo().performTextInput("01abcdefgh")
        compose.onNodeWithTag("wave-join").performScrollTo().performClick().assertIsNotEnabled()
        compose.onNodeWithTag("wave-create").assertIsNotEnabled()
        compose.runOnIdle { assertEquals("01ABCDEFGH", joined) }
    }

    @Test fun incomingInvitationsOnlyJoinAfterAnExplicitTapInRooms() {
        val pending = RoomInvitationSummary(
            "11111111-1111-4111-8111-111111111111", "22222222-2222-4222-8222-222222222222",
            "epoch", RoomInvitationStatus.PENDING, "2099-01-01T00:00:00Z",
        )
        val ended = pending.copy(
            invitationId = "33333333-3333-4333-8333-333333333333", status = RoomInvitationStatus.EXPIRED,
        )
        val received = mutableStateOf(listOf(ended))
        val joined = mutableListOf<String>()
        compose.setContent {
            AutPlayTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    WaveRoomScreen(WaveUiState(), available = true,
                        social = SocialRuntimeState(snapshot = SocialSnapshot(receivedInvitations = received.value)),
                        socialActions = SocialActions(acceptInvitation = { joined.add(it) }),
                    )
                }
            }
        }
        compose.onNodeWithTag("wave-accept-${ended.invitationId}").assertDoesNotExist()
        compose.runOnIdle { received.value = listOf(ended, pending) }
        compose.onNodeWithTag("wave-accept-${pending.invitationId}").assertExists()
        compose.runOnIdle { assertEquals(emptyList<String>(), joined) }
        compose.onNodeWithTag("wave-accept-${pending.invitationId}").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf(pending.invitationId), joined)
            received.value = listOf(ended)
        }
        compose.onNodeWithTag("wave-accept-${pending.invitationId}").assertDoesNotExist()
    }

    @Test fun roomRefreshDropsUnavailableActionsAndNeverJoinsAfterRemoteAcceptance() {
        val invite = RoomInvitationSummary(
            "11111111-1111-4111-8111-111111111111", "22222222-2222-4222-8222-222222222222",
            "epoch", RoomInvitationStatus.PENDING, "2099-01-01T00:00:00Z",
        )
        val state = mutableStateOf(SocialRuntimeState())
        var next = invite
        var refreshes = 0
        compose.setContent {
            AutPlayTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    WaveRoomScreen(WaveUiState(), available = true, social = state.value,
                        socialActions = SocialActions(
                            refreshInvitations = {
                                refreshes++
                                state.value = SocialRuntimeState(snapshot = SocialSnapshot(receivedInvitations = listOf(next)))
                            },
                            acceptInvitation = { error("Unexpected automatic join") },
                        ),
                    )
                }
            }
        }
        val refresh = compose.onNodeWithTag("wave-refresh-invitations")
        val join = compose.onNodeWithTag("wave-accept-${invite.invitationId}")
        val terminal = listOf(RoomInvitationStatus.ACCEPTED, RoomInvitationStatus.CANCELLED, RoomInvitationStatus.EXPIRED,
            RoomInvitationStatus.UNAVAILABLE, RoomInvitationStatus.FULL)
        for (status in terminal) {
            join.assertDoesNotExist()
            compose.runOnIdle { next = invite }
            refresh.performScrollTo().performClick()
            join.assertExists()
            compose.runOnIdle { next = invite.copy(status = status) }
            refresh.performScrollTo().performClick()
            join.assertDoesNotExist()
        }
        compose.runOnIdle {
            assertEquals(2 * terminal.size, refreshes)
            state.value = state.value.copy(loading = true)
        }
        refresh.assertIsNotEnabled()
    }

    @Test fun hostCanInviteAConfirmedFriendFromTheRoom() {
        val friend = "11111111-1111-4111-8111-111111111111"
        val unconfirmed = "22222222-2222-4222-8222-222222222222"
        var invited: String? = null
        compose.setContent {
            AutPlayTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    WaveRoomScreen(WaveUiState(roomId = "room", isHost = true), available = true,
                        social = SocialRuntimeState(snapshot = SocialSnapshot(friends = listOf(
                            FriendSummary(friend, "Anna", FriendshipStatus.FRIEND),
                            FriendSummary(unconfirmed, "Denis", FriendshipStatus.PENDING_OUTBOUND),
                        ))),
                        socialActions = SocialActions(inviteFriend = { invited = it }),
                    )
                }
            }
        }
        compose.onNodeWithTag("wave-invite-friends").performScrollTo().performClick()
        compose.onNodeWithTag("wave-invite-friend-$unconfirmed").assertDoesNotExist()
        compose.onNodeWithTag("wave-invite-friend-$friend").performClick()
        compose.runOnIdle { assertEquals(friend, invited) }
    }

    @Test fun memberSeesQueueAndLeaveWithoutHostControls() {
        var left = 0
        compose.setContent {
            AutPlayTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    WaveRoomScreen(WaveUiState(roomId = "room", queue = listOf(WaveQueueItem("entry", "Member song", null, false))),
                        available = true, actions = WaveRoomActions(leave = { left++ }))
                }
            }
        }
        compose.onNodeWithText("Member song").assertExists()
        compose.onNodeWithTag("wave-add-track").assertDoesNotExist()
        compose.onNodeWithTag("wave-start").assertDoesNotExist()
        compose.onNodeWithTag("wave-close").assertDoesNotExist()
        compose.onNodeWithTag("wave-leave").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, left) }
    }
}
