package app.autplay.application.social

import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.data.security.CredentialStore
import app.autplay.data.security.SessionCredentialEnvelope
import app.autplay.data.security.SessionCredentialEnvelopeCodec
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import java.time.Duration
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Run odd steps on Alice's QA installation and even steps on Bob's, restarting each time. */
class SocialDeviceTest {
    @Test fun refreshAcrossInstallations(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val argument = InstrumentationRegistry.getArguments().getString("socialStep")
        assumeTrue(context.packageName == "app.autplay.qa.musicshare" && argument != null)
        val step = requireNotNull(argument).toInt()
        require(step in 1..9)
        val actor = if (step % 2 == 1) "alice" else "bob"
        val token = "qa-$actor"
        val url = "http://127.0.0.1:18538"
        val client = OkHttpClient.Builder().followRedirects(false).callTimeout(Duration.ofSeconds(15)).build()
        val fixture = client.newCall(Request.Builder().url("$url/fixture").build()).execute().use {
            check(it.code == 200)
            Json.parseToJsonElement(it.body.string()).jsonObject
        }
        val other = fixture.getValue(if (actor == "alice") "bob" else "alice").jsonPrimitive.content
        val room = fixture.getValue("room_id").jsonPrimitive.content
        val profile = ServerProfileId(LocalId.random().value)
        val credentials = object : CredentialStore {
            override suspend fun read(profileId: ServerProfileId): ByteArray? = if (profileId == profile)
                SessionCredentialEnvelopeCodec.encode(SessionCredentialEnvelope(token, null, 0)) else null
            override suspend fun write(profileId: ServerProfileId, material: ByteArray) = error("Unexpected rotation")
            override suspend fun clear(profileId: ServerProfileId) = Unit
        }
        val port = OkHttpSocialPort(url, credentials, client)
        fun <T> SocialResult<T>.verified(): T = when (this) {
            is SocialResult.Success -> value
            is SocialResult.Failure -> error("Social step $step failed: $code")
        }
        suspend fun snapshot(expected: FriendshipStatus?): SocialSnapshot {
            val current = port.snapshot(profile).verified()
            if (expected == null) {
                assertTrue(current.friends.isEmpty())
            } else {
                val person = current.friends.single()
                assertTrue(person.accountId == other)
                assertEquals(expected, person.status)
            }
            if (step >= 4) {
                assertTrue((current.sentInvitations + current.receivedInvitations).none {
                    it.status == RoomInvitationStatus.PENDING
                })
            }
            return current
        }
        suspend fun decide(action: FriendshipAction) {
            port.friendshipCommand(profile, FriendshipCommand(LocalId.random().value, action, targetAccountId = other)).verified()
        }
        when (step) {
            1 -> {
                assertTrue(snapshot(FriendshipStatus.FRIEND).sentInvitations.isEmpty())
                val invite = port.createRoomInvitation(profile, room, other, LocalId.random().value).verified()
                assertEquals(RoomInvitationStatus.PENDING, invite.status)
                assertTrue(snapshot(FriendshipStatus.FRIEND).sentInvitations.single().invitationId == invite.invitationId)
            }
            2 -> repeat(2) {
                val invite = snapshot(FriendshipStatus.FRIEND).receivedInvitations.single()
                assertTrue(invite.roomId == room)
                assertEquals(RoomInvitationStatus.PENDING, invite.status)
            }
            3 -> {
                val invite = snapshot(FriendshipStatus.FRIEND).sentInvitations.single()
                assertEquals(RoomInvitationStatus.PENDING, invite.status)
                val cancelled = port.cancelRoomInvitation(profile, invite.invitationId, LocalId.random().value).verified()
                assertEquals(RoomInvitationStatus.CANCELLED, cancelled.status)
                decide(FriendshipAction.REMOVE_FRIEND)
                snapshot(null)
            }
            4, 6 -> {
                val current = snapshot(null)
                if (step == 4) assertEquals(RoomInvitationStatus.CANCELLED, current.receivedInvitations.single().status)
                val card = fixture.getValue("alice_card").jsonObject
                assertTrue(card.getValue("account_id").jsonPrimitive.content == other)
                port.friendshipCommand(profile, FriendshipCommand(
                    LocalId.random().value, FriendshipAction.SEND_REQUEST, contactCard = card,
                )).verified()
                snapshot(FriendshipStatus.PENDING_OUTBOUND)
            }
            5, 7 -> {
                snapshot(FriendshipStatus.PENDING_INBOUND)
                decide(if (step == 5) FriendshipAction.DECLINE_REQUEST else FriendshipAction.ACCEPT_REQUEST)
                snapshot(if (step == 5) null else FriendshipStatus.FRIEND)
            }
            8 -> {
                snapshot(FriendshipStatus.FRIEND)
                decide(FriendshipAction.REMOVE_FRIEND)
                snapshot(null)
            }
            9 -> {
                snapshot(null)
                val finish = Request.Builder().url("$url/finish").header("Authorization", "Bearer $token")
                    .post("{}".toRequestBody("application/json".toMediaType())).build()
                client.newCall(finish).execute().use { assertEquals(200, it.code) }
            }
            else -> error("Invalid social step")
        }
        Unit
    }
}
