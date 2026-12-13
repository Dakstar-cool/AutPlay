package app.autplay.application.social

import app.autplay.domain.ServerProfileId
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SocialRuntimeTest {
    @Test fun `invitation and both request directions expire between successive polls`() {
        val now = java.time.Instant.parse("2026-12-12T03:00:00Z").toEpochMilli()
        val source = SocialSnapshot(
            friends = listOf(
                friend.copy(status = FriendshipStatus.PENDING_INBOUND, requestExpiresAt = "2026-12-12T06:00:01+03:00"),
                friend.copy(status = FriendshipStatus.PENDING_OUTBOUND, requestExpiresAt = "2026-12-12T03:00:03Z"),
            ),
            sentInvitations = listOf(invitation.copy(expiresAt = "2026-12-12T03:00:02Z")),
            receivedInvitations = listOf(invitation.copy(expiresAt = "2026-12-12T03:00:02Z")),
        )
        val first = source.forDisplay(true, now)
        assertEquals(source, first.snapshot)
        assertEquals(now + 1000, first.nextExpiryMs)
        val second = source.forDisplay(true, now + 1000)
        assertEquals(FriendshipStatus.PENDING_OUTBOUND, second.snapshot.friends.single().status)
        assertEquals(now + 2000, second.nextExpiryMs)
        val third = source.forDisplay(true, now + 2000)
        assertEquals(RoomInvitationStatus.EXPIRED, third.snapshot.sentInvitations.single().status)
        assertEquals(RoomInvitationStatus.EXPIRED, third.snapshot.receivedInvitations.single().status)
        assertEquals(now + 3000, third.nextExpiryMs)
        assertTrue(source.forDisplay(true, now + 3000).snapshot.friends.isEmpty())
        assertNull(source.forDisplay(true, now + 3000).nextExpiryMs)
        assertEquals(pending, pending.forDisplay(true, now).snapshot)
    }

    @Test fun `successful acceptance followed by a failed GET never reopens old actions`() {
        val port = FakePort(SocialResult.Success(pending))
        val runtime = SocialRuntime(PROFILE, port, CoroutineScope(Dispatchers.Unconfined))
        runtime.refreshSnapshot()
        port.acceptResult = SocialResult.Success(AcceptedRoomInvitation(invitation.roomId))
        port.snapshotResult = SocialResult.Failure("server_unavailable")
        runtime.acceptRoomInvitation(invitation.invitationId)
        val state = runtime.state.value
        assertEquals(invitation.roomId, state.acceptedRoomId)
        assertEquals(1, port.acceptances)
        assertEquals(pending, state.snapshot)
        assertFalse(state.snapshotLoaded)
        assertEquals(SocialSnapshot(), state.snapshot.forDisplay(state.snapshotLoaded, 0).snapshot)
        port.snapshotResult = SocialResult.Success(SocialSnapshot(friends = listOf(friend)))
        runtime.refreshSnapshot()
        assertTrue(runtime.state.value.snapshotLoaded)
        assertEquals(listOf(friend), runtime.state.value.snapshot.friends)
        assertEquals(1, port.acceptances)
    }

    @Test fun `return after a lost connection replaces pending actions without joining on this device`() {
        val port = FakePort(SocialResult.Success(pending))
        val joins = mutableListOf<String>()
        val runtime = SocialRuntime(PROFILE, port, CoroutineScope(Dispatchers.Unconfined), onAcceptedRoom = { joins.add(it) })
        runtime.refreshSnapshot()
        runtime.refreshSnapshot()
        assertEquals(pending, runtime.state.value.snapshot)

        port.snapshotResult = SocialResult.Failure("server_unavailable")
        runtime.refreshSnapshot()
        assertEquals("server_unavailable", runtime.state.value.errorCode)
        assertEquals(pending, runtime.state.value.snapshot)

        // The second device accepted both requests while this one was offline.
        val updated = SocialSnapshot(
            friends = listOf(friend),
            receivedInvitations = listOf(invitation.copy(status = RoomInvitationStatus.ACCEPTED)),
        )
        port.snapshotResult = SocialResult.Success(updated)
        repeat(2) { runtime.refreshSnapshot() }
        assertEquals(updated, runtime.state.value.snapshot)
        assertNull(runtime.state.value.errorCode)
        assertNull(runtime.state.value.acceptedRoomId)
        assertTrue(joins.isEmpty())
        assertEquals(0, port.acceptances)
    }

    @Test fun `a response started before backgrounding cannot restore a revoked invitation or request`() {
        lateinit var old: Continuation<SocialResult<SocialSnapshot>>
        val port = FakePort(SocialResult.Success(SocialSnapshot())).apply {
            snapshotCall = { suspendCoroutine { old = it } }
        }
        val runtime = SocialRuntime(PROFILE, port, CoroutineScope(Dispatchers.Unconfined))
        runtime.refreshSnapshot()
        runtime.refreshSnapshot()
        assertEquals(1, port.snapshots)
        assertTrue(runtime.state.value.loading)
        runtime.pauseSnapshots()
        port.snapshotCall = null
        runtime.resumeSnapshots()
        old.resume(SocialResult.Success(pending))
        assertEquals(2, port.snapshots)
        assertFalse(runtime.state.value.loading)
        assertTrue(runtime.state.value.snapshotLoaded)
        assertEquals(SocialSnapshot(), runtime.state.value.snapshot)
    }

    @Test fun `a decision completed while locked waits for foreground before reading the list`() {
        for (result in listOf(SocialResult.Success(Unit), SocialResult.Failure("friend_request_unavailable"))) {
            val reply = CompletableDeferred<SocialResult<Unit>>()
            val port = FakePort(SocialResult.Success(pending)).apply { commandCall = { reply.await() } }
            val runtime = SocialRuntime(PROFILE, port, CoroutineScope(Dispatchers.Unconfined))
            runtime.resumeSnapshots()
            runtime.declineFriend(pending.friends.single())
            runtime.pauseSnapshots()
            assertTrue(runtime.state.value.loading)
            reply.complete(result)
            assertFalse(runtime.state.value.loading)
            assertFalse(runtime.state.value.snapshotLoaded)
            assertEquals(1, port.snapshots)
            port.snapshotResult = SocialResult.Success(SocialSnapshot())
            runtime.resumeSnapshots()
            assertEquals(2, port.snapshots)
            assertTrue(runtime.state.value.snapshotLoaded)
            assertTrue(runtime.state.value.snapshot.friends.isEmpty())
            assertEquals(1, port.commands)
        }
    }

    @Test fun `a stale decision refetches exactly once without retrying the command or entering the room`() {
        val port = FakePort(SocialResult.Success(pending))
        val runtime = SocialRuntime(PROFILE, port, CoroutineScope(Dispatchers.Unconfined),
            onAcceptedRoom = { error("No room accepted here") })
        runtime.refreshSnapshot()
        val closed = invitation.copy(status = RoomInvitationStatus.UNAVAILABLE)
        port.snapshotResult = SocialResult.Success(pending.copy(receivedInvitations = listOf(closed)))
        runtime.acceptRoomInvitation(invitation.invitationId)
        assertEquals(1, port.acceptances)
        assertEquals(2, port.snapshots)
        assertEquals(listOf(closed), runtime.state.value.snapshot.receivedInvitations)
        assertEquals("room_invitation_unavailable", runtime.state.value.errorCode)

        port.snapshotResult = SocialResult.Success(SocialSnapshot())
        port.commandResult = SocialResult.Failure("friendship_required")
        runtime.acceptFriend(pending.friends.single())
        assertEquals(1, port.commands)
        assertEquals(3, port.snapshots)
        assertEquals(SocialSnapshot(), runtime.state.value.snapshot)
        assertEquals("friendship_required", runtime.state.value.errorCode)
        assertFalse(runtime.state.value.loading)
    }

    @Test fun `replacement requires a new decision and a conflict never retries without the ID`() {
        val first = pending.friends.single().copy(requestId = "33333333-3333-4333-8333-333333333333")
        val replacement = first.copy(requestId = "66666666-6666-4666-8666-666666666666")
        val original = SocialSnapshot(friends = listOf(first), supportsExpectedRequestId = true)
        val port = FakePort(SocialResult.Success(original))
        val runtime = SocialRuntime(PROFILE, port, CoroutineScope(Dispatchers.Unconfined))
        runtime.refreshSnapshot()
        port.snapshotResult = SocialResult.Success(original.copy(friends = listOf(replacement)))
        port.commandResult = SocialResult.Failure("friend_request_unavailable")
        runtime.acceptFriend(first)
        assertEquals(first.requestId, port.lastCommand?.expectedRequestId)
        assertEquals(2, port.snapshots)
        assertEquals(listOf(replacement), runtime.state.value.snapshot.friends)
        runtime.declineFriend(first)
        runtime.cancelFriendRequest(replacement)
        assertEquals(1, port.commands)
        port.commandResult = SocialResult.Success(Unit)
        port.snapshotResult = SocialResult.Success(SocialSnapshot())
        runtime.declineFriend(replacement)
        assertEquals(2, port.commands)
        assertEquals(replacement.requestId, port.lastCommand?.expectedRequestId)
    }

    @Test fun `legacy snapshot keeps account commands even with incoming IDs and no outgoing ID`() {
        val incoming = pending.friends.single().copy(requestId = "33333333-3333-4333-8333-333333333333")
        val outgoing = friend.copy(status = FriendshipStatus.PENDING_OUTBOUND)
        val port = FakePort(SocialResult.Success(SocialSnapshot(friends = listOf(incoming, outgoing))))
        val runtime = SocialRuntime(PROFILE, port, CoroutineScope(Dispatchers.Unconfined))
        runtime.refreshSnapshot()
        runtime.acceptFriend(incoming)
        assertEquals(FriendshipAction.ACCEPT_REQUEST, port.lastCommand?.action)
        assertNull(port.lastCommand?.expectedRequestId)
        runtime.cancelFriendRequest(outgoing)
        assertEquals(FriendshipAction.CANCEL_REQUEST, port.lastCommand?.action)
        assertNull(port.lastCommand?.expectedRequestId)
    }

    @Test fun `expired or offline pending rows cannot dispatch a captured click`() {
        val inbound = pending.friends.single().copy(requestExpiresAt = "2026-01-01T00:00:00Z")
        val port = FakePort(SocialResult.Success(SocialSnapshot(friends = listOf(inbound))))
        var now = 0L
        val runtime = SocialRuntime(PROFILE, port, CoroutineScope(Dispatchers.Unconfined), nowMs = { now })
        runtime.refreshSnapshot()
        now = java.time.Instant.parse(requireNotNull(inbound.requestExpiresAt)).toEpochMilli()
        runtime.acceptFriend(inbound)
        now = 0L
        port.snapshotResult = SocialResult.Failure("server_unavailable")
        runtime.refreshSnapshot()
        runtime.declineFriend(inbound)
        assertEquals(0, port.commands)
    }

    @Test fun `only the accepting client joins when two clients share an account`() {
        val port = FakePort(SocialResult.Success(pending))
        val joined = mutableListOf<String>()
        val first = SocialRuntime(PROFILE, port, CoroutineScope(Dispatchers.Unconfined), onAcceptedRoom = { joined.add(it) })
        val second = SocialRuntime(PROFILE, port, CoroutineScope(Dispatchers.Unconfined),
            onAcceptedRoom = { error("Only an explicit tap should join") })
        first.refreshSnapshot()
        second.refreshSnapshot()
        val accepted = pending.copy(receivedInvitations = listOf(invitation.copy(status = RoomInvitationStatus.ACCEPTED)))
        port.acceptResult = SocialResult.Success(AcceptedRoomInvitation(invitation.roomId))
        port.snapshotResult = SocialResult.Success(accepted)
        first.acceptRoomInvitation(invitation.invitationId)
        assertEquals(accepted, first.state.value.snapshot)
        assertEquals(pending, second.state.value.snapshot)
        second.refreshSnapshot()
        assertEquals(accepted, second.state.value.snapshot)
        assertEquals(listOf(invitation.roomId), joined)
        assertNull(second.state.value.acceptedRoomId)
        assertEquals(1, port.acceptances)
    }

    @Test fun `failed refresh retains the prior server snapshot`() = runBlocking {
        val port = FakePort(SocialResult.Success(SocialSnapshot(friends = listOf(friend))))
        val runtime = SocialRuntime(ServerProfileId("22222222-2222-4222-8222-222222222222"), port, CoroutineScope(Dispatchers.Unconfined))
        runtime.load()
        port.snapshotResult = SocialResult.Failure("server_unavailable")
        runtime.load()
        assertEquals(listOf(friend), runtime.state.value.snapshot.friends)
        assertEquals("server_unavailable", runtime.state.value.errorCode)
        assertFalse(runtime.state.value.loading)
    }

    @Test fun `presence throttling on reentry cannot publish or overwrite a snapshot error`() {
        val port = FakePort(SocialResult.Success(SocialSnapshot(friends = listOf(friend)))).apply {
            heartbeatResult = SocialResult.Failure("rate_limited")
        }
        var clock = 100_000L
        val runtime = SocialRuntime(PROFILE, port, CoroutineScope(Dispatchers.Unconfined), nowMs = { clock })
        runtime.resumeSnapshots()
        runtime.heartbeatWhileActive()
        assertTrue(runtime.state.value.snapshotLoaded)
        assertNull(runtime.state.value.errorCode)
        assertEquals(listOf(friend), runtime.state.value.snapshot.friends)

        port.snapshotResult = SocialResult.Failure("server_unavailable")
        runtime.refreshSnapshot()
        clock += 30_000L
        runtime.heartbeatWhileActive()
        assertEquals(2, port.heartbeats)
        assertEquals("server_unavailable", runtime.state.value.errorCode)
        assertFalse(runtime.state.value.snapshotLoaded)

        port.snapshotResult = SocialResult.Failure("rate_limited")
        runtime.refreshSnapshot()
        assertEquals("rate_limited", runtime.state.value.errorCode)
    }

    @Test fun `heartbeat is bounded to one call every thirty seconds`() {
        val port = FakePort(SocialResult.Success(SocialSnapshot()))
        var clock = 100_000L
        val runtime = SocialRuntime(ServerProfileId("33333333-3333-4333-8333-333333333333"), port, CoroutineScope(Dispatchers.Unconfined), nowMs = { clock })
        runtime.heartbeatWhileActive(); runtime.heartbeatWhileActive()
        clock += 30_000L; runtime.heartbeatWhileActive()
        assertEquals(2, port.heartbeats)
    }

    @Test fun `visibility waits for acknowledgement and failed off remains confirmed on`() {
        val port = FakePort(SocialResult.Success(SocialSnapshot())).apply {
            settingsResult = SocialResult.Success(ProfileStatisticsSettings(enabled = true, revision = 4))
        }
        val runtime = SocialRuntime(PROFILE, port, CoroutineScope(Dispatchers.Unconfined))
        runtime.loadProfileStatisticsSettings()
        assertEquals(ProfileStatisticsSettingsState.Confirmed(true, 4), runtime.state.value.statisticsSettings)

        port.updateSettingsResult = SocialResult.Failure("server_unavailable")
        runtime.setProfileStatisticsVisibility(false)

        assertEquals(ProfileStatisticsSettingsState.Confirmed(true, 4), runtime.state.value.statisticsSettings)
        assertEquals("server_unavailable", runtime.state.value.statisticsSettingsErrorCode)
        assertEquals(4L, port.lastExpectedRevision)
        assertFalse(port.lastRequestedEnabled!!)
    }

    @Test fun `enable uses confirmed revision and only changes after server receipt`() {
        val port = FakePort(SocialResult.Success(SocialSnapshot())).apply {
            settingsResult = SocialResult.Success(ProfileStatisticsSettings(enabled = false, revision = 7))
            updateSettingsTransform = { operationId ->
                SocialResult.Success(ProfileStatisticsSettingsReceipt(operationId, ProfileStatisticsSettings(enabled = true, revision = 8)))
            }
        }
        val runtime = SocialRuntime(PROFILE, port, CoroutineScope(Dispatchers.Unconfined))
        runtime.loadProfileStatisticsSettings()
        runtime.setProfileStatisticsVisibility(true)

        assertEquals(ProfileStatisticsSettingsState.Confirmed(true, 8), runtime.state.value.statisticsSettings)
        assertEquals(7L, port.lastExpectedRevision)
        assertTrue(port.lastRequestedEnabled!!)
        assertNull(runtime.state.value.statisticsSettingsErrorCode)
    }

    @Test fun `mismatched update receipt never changes confirmed visibility`() {
        val port = FakePort(SocialResult.Success(SocialSnapshot())).apply {
            settingsResult = SocialResult.Success(ProfileStatisticsSettings(enabled = false, revision = 7))
            updateSettingsResult = SocialResult.Success(
                ProfileStatisticsSettingsReceipt("33333333-3333-4333-8333-333333333333", ProfileStatisticsSettings(enabled = true, revision = 8)),
            )
        }
        val runtime = SocialRuntime(PROFILE, port, CoroutineScope(Dispatchers.Unconfined))
        runtime.loadProfileStatisticsSettings()
        runtime.setProfileStatisticsVisibility(true)
        assertEquals(ProfileStatisticsSettingsState.Confirmed(false, 7), runtime.state.value.statisticsSettings)
        assertEquals("server_unavailable", runtime.state.value.statisticsSettingsErrorCode)
    }

    @Test fun `friend aggregate is volatile and denial clears prior values`() {
        val accountId = friend.accountId
        val visible = SharedProfileStatistics(
            throughUtcDate = "2026-08-24",
            windows = listOf(
                SharedProfileStatisticsWindow(
                    SharedStatisticsWindowKind.Last7CompleteDays,
                    playSessionCount = 2,
                    listenedMs = 3_000,
                    uniqueTrackCount = 1,
                ),
            ),
        )
        val port = FakePort(SocialResult.Success(SocialSnapshot(friends = listOf(friend)))).apply {
            friendStatisticsResult = SocialResult.Success(visible)
        }
        val runtime = SocialRuntime(PROFILE, port, CoroutineScope(Dispatchers.Unconfined))
        runtime.load()
        runtime.loadFriendProfileStatistics(accountId)
        assertEquals(FriendProfileStatisticsState.Visible(accountId, visible), runtime.state.value.friendStatistics)

        port.friendStatisticsResult = SocialResult.Failure("profile_statistics_unavailable")
        runtime.loadFriendProfileStatistics(accountId)
        assertEquals(FriendProfileStatisticsState.Unavailable(accountId), runtime.state.value.friendStatistics)
        runtime.removeFriend(accountId)
        assertEquals(FriendProfileStatisticsState.Idle, runtime.state.value.friendStatistics)
    }

    @Test fun `late friend response cannot restore after clear or removal`() = runBlocking {
        val deferred = CompletableDeferred<SocialResult<SharedProfileStatistics>>()
        val port = FakePort(SocialResult.Success(SocialSnapshot(friends = listOf(friend)))).apply {
            friendStatisticsCall = { deferred.await() }
        }
        val runtime = SocialRuntime(PROFILE, port, CoroutineScope(Dispatchers.Unconfined))
        runtime.load()
        runtime.loadFriendProfileStatistics(friend.accountId)
        runtime.clearFriendProfileStatistics()
        deferred.complete(SocialResult.Success(sharedStatistics()))
        assertEquals(FriendProfileStatisticsState.Idle, runtime.state.value.friendStatistics)

        val second = CompletableDeferred<SocialResult<SharedProfileStatistics>>()
        port.friendStatisticsCall = { second.await() }
        runtime.loadFriendProfileStatistics(friend.accountId)
        runtime.removeFriend(friend.accountId)
        second.complete(SocialResult.Success(sharedStatistics()))
        assertEquals(FriendProfileStatisticsState.Idle, runtime.state.value.friendStatistics)
    }

    @Test fun `superseding friend request only accepts newest response for confirmed friend`() = runBlocking {
        val first = CompletableDeferred<SocialResult<SharedProfileStatistics>>()
        val second = CompletableDeferred<SocialResult<SharedProfileStatistics>>()
        var calls = 0
        val port = FakePort(SocialResult.Success(SocialSnapshot(friends = listOf(friend)))).apply {
            friendStatisticsCall = { if (calls++ == 0) first.await() else second.await() }
        }
        val runtime = SocialRuntime(PROFILE, port, CoroutineScope(Dispatchers.Unconfined))
        runtime.load()
        runtime.loadFriendProfileStatistics(friend.accountId)
        runtime.loadFriendProfileStatistics(friend.accountId)
        first.complete(SocialResult.Success(sharedStatistics(1)))
        second.complete(SocialResult.Success(sharedStatistics(2)))
        assertEquals(FriendProfileStatisticsState.Visible(friend.accountId, sharedStatistics(2)), runtime.state.value.friendStatistics)
    }

    private fun sharedStatistics(count: Long = 2) = SharedProfileStatistics(
        "2026-08-24", listOf(SharedProfileStatisticsWindow(SharedStatisticsWindowKind.Last7CompleteDays, count, 3_000, 1)),
    )

    private class FakePort(var snapshotResult: SocialResult<SocialSnapshot>) : SocialPort {
        var heartbeats = 0
        var heartbeatResult: SocialResult<Unit> = SocialResult.Success(Unit)
        var snapshots = 0
        var commands = 0
        var lastCommand: FriendshipCommand? = null
        var acceptances = 0
        var snapshotCall: (suspend () -> SocialResult<SocialSnapshot>)? = null
        var commandResult: SocialResult<Unit> = SocialResult.Success(Unit)
        var commandCall: (suspend () -> SocialResult<Unit>)? = null
        var acceptResult: SocialResult<AcceptedRoomInvitation> = SocialResult.Failure("room_invitation_unavailable")
        var settingsResult: SocialResult<ProfileStatisticsSettings> = SocialResult.Failure("server_unavailable")
        var updateSettingsResult: SocialResult<ProfileStatisticsSettingsReceipt> = SocialResult.Failure("server_unavailable")
        var updateSettingsTransform: ((String) -> SocialResult<ProfileStatisticsSettingsReceipt>)? = null
        var friendStatisticsResult: SocialResult<SharedProfileStatistics> = SocialResult.Failure("profile_statistics_unavailable")
        var friendStatisticsCall: suspend () -> SocialResult<SharedProfileStatistics> = { friendStatisticsResult }
        var lastExpectedRevision: Long? = null
        var lastRequestedEnabled: Boolean? = null
        override suspend fun contactCard(profileId: ServerProfileId) = SocialResult.Failure("server_unavailable")
        override suspend fun snapshot(profileId: ServerProfileId): SocialResult<SocialSnapshot> {
            snapshots++
            return snapshotCall?.invoke() ?: snapshotResult
        }
        override suspend fun friendshipCommand(profileId: ServerProfileId, command: FriendshipCommand): SocialResult<Unit> {
            commands++
            lastCommand = command
            return commandCall?.invoke() ?: commandResult
        }
        override suspend fun updatePresence(profileId: ServerProfileId, operationId: String, settings: PresenceSettings): SocialResult<PresenceSettings> = SocialResult.Success(settings)
        override suspend fun profileStatisticsSettings(profileId: ServerProfileId) = settingsResult
        override suspend fun updateProfileStatisticsSettings(profileId: ServerProfileId, operationId: String, expectedRevision: Long, enabled: Boolean): SocialResult<ProfileStatisticsSettingsReceipt> {
            lastExpectedRevision = expectedRevision
            lastRequestedEnabled = enabled
            return updateSettingsTransform?.invoke(operationId) ?: updateSettingsResult
        }
        override suspend fun friendProfileStatistics(profileId: ServerProfileId, friendAccountId: String) = friendStatisticsCall()
        override suspend fun heartbeat(profileId: ServerProfileId, operationId: String): SocialResult<Unit> {
            heartbeats++
            return heartbeatResult
        }
        override suspend fun createRoomInvitation(profileId: ServerProfileId, roomId: String, targetAccountId: String, operationId: String): SocialResult<RoomInvitationSummary> = SocialResult.Failure("room_invitation_unavailable")
        override suspend fun cancelRoomInvitation(profileId: ServerProfileId, invitationId: String, operationId: String): SocialResult<RoomInvitationSummary> = SocialResult.Failure("room_invitation_unavailable")
        override suspend fun acceptRoomInvitation(profileId: ServerProfileId, invitationId: String, operationId: String): SocialResult<AcceptedRoomInvitation> {
            acceptances++
            return acceptResult
        }
    }
    private companion object {
        val friend = FriendSummary("11111111-1111-4111-8111-111111111111", "Friend", FriendshipStatus.FRIEND)
        val invitation = RoomInvitationSummary(
            "44444444-4444-4444-8444-444444444444", "55555555-5555-4555-8555-555555555555",
            "1", RoomInvitationStatus.PENDING, "2099-01-01T00:00:00Z",
        )
        val pending = SocialSnapshot(
            friends = listOf(friend.copy(status = FriendshipStatus.PENDING_INBOUND)),
            receivedInvitations = listOf(invitation),
        )
        val PROFILE = ServerProfileId("22222222-2222-4222-8222-222222222222")
    }
}
