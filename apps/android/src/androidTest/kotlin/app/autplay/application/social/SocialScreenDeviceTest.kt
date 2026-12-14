package app.autplay.application.social

import android.app.KeyguardManager
import android.app.NotificationManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.lifecycleScope
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.ObserveSocialForeground
import app.autplay.R
import app.autplay.WaveRoomScreen
import app.autplay.application.wave.WaveUiState
import app.autplay.data.security.CredentialStore
import app.autplay.data.security.SessionCredentialEnvelope
import app.autplay.data.security.SessionCredentialEnvelopeCodec
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import app.autplay.mainSocialActions
import app.autplay.rememberSocialState
import app.autplay.ui.AutPlayTheme
import app.autplay.ui.social.SocialPanel
import java.io.IOException
import java.time.Duration
import java.time.OffsetDateTime
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Opt-in loopback scenario. Each odd step starts Alice's process, each even step Bob's. */
class SocialScreenDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dropSnapshots = AtomicBoolean()
    private val snapshots = AtomicInteger()
    private val client = OkHttpClient.Builder().followRedirects(false).callTimeout(Duration.ofSeconds(15))
        .addInterceptor { chain ->
            if (chain.request().url.encodedPath == "/social/snapshot") {
                snapshots.incrementAndGet()
                if (dropSnapshots.get()) throw IOException("Disconnected test client")
            }
            chain.proceed(chain.request())
        }.build()
    private lateinit var actor: String
    private lateinit var runtime: SocialRuntime
    private val owner = mutableStateOf<SocialRuntime?>(null)
    private val rooms = mutableStateOf(false)
    private val joins = mutableListOf<String>()

    @Test fun actionsFollowSonaAcrossRestarts() {
        val argument = InstrumentationRegistry.getArguments().getString("socialScreenStep")
        val live = InstrumentationRegistry.getArguments().getString("socialLiveRole")
        assumeTrue(context.packageName == "app.autplay.qa.musicshare" && (argument != null || live != null))
        val step = argument?.toInt() ?: 0
        if (live != null) {
            require(step == 0 && live in setOf("alice", "bob"))
            require(Build.HARDWARE in setOf("ranchu", "goldfish")) { "Use disposable emulators only" }
        } else require(step in 1..21)
        actor = live ?: if (step % 2 == 1) "alice" else "bob"
        val fixture = fixture("fixture")
        val peer = fixture.getValue(if (actor == "alice") "bob" else "alice").jsonPrimitive.content
        runtime = runtimeFor(actor)
        owner.value = runtime
        val scope = compose.activity.lifecycleScope
        val store = applicationNonSecretSettingsStore(context)
        compose.setContent {
            val active = owner.value
            if (live == "bob") ObserveSocialForeground(active)
            val state = rememberSocialState(active, null)
            val actions = mainSocialActions(scope, context, null, store, active, null, null, "") { error(it) }
            AutPlayTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (rooms.value) {
                        WaveRoomScreen(WaveUiState(), available = true, social = state, socialActions = actions)
                    } else {
                        SocialPanel(state, actions)
                    }
                }
            }
        }
        if (live != null) {
            if (live == "alice") hostLive(fixture, peer) else observeLive()
            return
        }
        refresh()
        when (step) {
            1, 5, 7, 11 -> {
                if (step == 7) {
                    sent(RoomInvitationStatus.ACCEPTED)
                    count(R.string.social_cancel, 0)
                }
                val data = if (step == 7) fixture("next-room") else fixture
                val room = data.getValue("room_id").jsonPrimitive.content
                change { runtime.createRoomInvitation(room, peer) }
                sent(RoomInvitationStatus.PENDING)
                count(R.string.social_cancel, 1)
            }
            2 -> {
                val id = pendingInvite()
                val alice = runtimeFor("alice")
                compose.runOnIdle { owner.value = null }
                joinButton(id).assertDoesNotExist()
                compose.runOnIdle { owner.value = alice }
                refresh(alice)
                joinButton(id).assertDoesNotExist()
                compose.runOnIdle { owner.value = runtime }
                joinButton(id).assertIsEnabled()
                dropSnapshots.set(true)
                change(offline = true) { clickRefresh() }
                joinButton(id).assertDoesNotExist()
                dropSnapshots.set(false)
                repeat(2) { change { clickRefresh() } }
                assertEquals(id, pendingInvite())
            }
            3 -> {
                sent(RoomInvitationStatus.PENDING)
                change { click(R.string.social_cancel) }
                count(R.string.social_cancel, 0)
                sent(RoomInvitationStatus.CANCELLED)
            }
            4 -> terminalInvite(RoomInvitationStatus.CANCELLED)
            6 -> {
                val id = pendingInvite()
                dropSnapshots.set(true)
                change(offline = true) { joinButton(id).performScrollTo().performClick() }
                joinButton(id).assertDoesNotExist()
                assertEquals(listOf(fixture.getValue("room_id").jsonPrimitive.content), joins)
                dropSnapshots.set(false)
                change { clickRefresh() }
                terminalInvite(RoomInvitationStatus.ACCEPTED)
            }
            8 -> pendingInvite()
            9 -> {
                sent(RoomInvitationStatus.PENDING)
                fixture("next-room")
                change { click(R.string.social_refresh) }
                sent(RoomInvitationStatus.UNAVAILABLE)
                count(R.string.social_cancel, 0)
            }
            10 -> terminalInvite(RoomInvitationStatus.UNAVAILABLE)
            12 -> {
                fixture("shorten")
                refresh()
                val id = pendingInvite()
                val expiry = snapshot().receivedInvitations.single { it.invitationId == id }.expiresAt
                expiresLocally(R.string.social_join, expiry)
                joinButton(id).assertDoesNotExist()
                fixture("cleanup")
                refresh()
                terminalInvite(RoomInvitationStatus.EXPIRED)
            }
            13, 20 -> {
                if (step == 13) sent(RoomInvitationStatus.EXPIRED)
                assertEquals(FriendshipStatus.FRIEND, snapshot().friends.single().status)
                noRequests()
                val title = context.getString(R.string.ui_friends_refresh_remove_title).removeSuffix("?")
                compose.onNodeWithText(title).performScrollTo().performClick()
                change {
                    compose.onNode(hasText(context.getString(R.string.social_remove)) and hasAnyAncestor(isDialog()))
                        .performClick()
                }
                assertTrue(snapshot().friends.isEmpty())
                compose.onNodeWithText(title).assertDoesNotExist()
            }
            14, 16, 18 -> {
                assertTrue(snapshot().friends.isEmpty())
                noRequests()
                change { runtime.importContactCard(fixture.getValue("alice_card").jsonObject.toString()) }
                assertEquals(FriendshipStatus.PENDING_OUTBOUND, snapshot().friends.single().status)
                count(R.string.social_cancel_request, 1)
            }
            15, 17, 19 -> {
                if (step == 15) {
                    fixture("shorten")
                    refresh()
                }
                assertEquals(FriendshipStatus.PENDING_INBOUND, snapshot().friends.single().status)
                count(R.string.social_accept, 1)
                count(R.string.social_decline, 1)
                if (step == 15) {
                    expiresLocally(R.string.social_accept, requireNotNull(snapshot().friends.single().requestExpiresAt))
                    noRequests()
                    fixture("cleanup")
                    refresh()
                } else {
                    if (step == 17) {
                        assertTrue(snapshot().supportsExpectedRequestId)
                        val old = requireNotNull(snapshot().friends.single().requestId)
                        val fresh = fixture("replace-request").getValue("request_id").jsonPrimitive.content
                        assertTrue(fresh != old)
                        assertEquals(old, snapshot().friends.single().requestId)
                        change(expectedError = "friend_request_unavailable") { click(R.string.social_decline) }
                        assertEquals(fresh, snapshot().friends.single().requestId)
                        count(R.string.social_accept, 1)
                        count(R.string.social_decline, 1)
                    }
                    change { click(if (step == 17) R.string.social_decline else R.string.social_accept) }
                }
                noRequests()
                if (step == 19) assertEquals(FriendshipStatus.FRIEND, snapshot().friends.single().status)
                else assertTrue(snapshot().friends.isEmpty())
            }
            21 -> {
                assertTrue(snapshot().friends.isEmpty())
                noRequests()
                count(R.string.social_join, 0)
                count(R.string.social_cancel, 0)
                fixture("finish")
            }
        }
        assertEquals(if (step == 6) 1 else 0, joins.size)
    }

    private fun snapshot() = runtime.state.value.snapshot

    private fun refresh(target: SocialRuntime = runtime) = change(target) {
        compose.runOnIdle { target.refreshSnapshot() }
    }

    private fun change(
        target: SocialRuntime = runtime,
        offline: Boolean = false,
        expectedError: String? = null,
        perform: () -> Unit,
    ) {
        val before = snapshots.get()
        perform()
        compose.waitUntil(20_000) { snapshots.get() > before && !target.state.value.loading }
        compose.waitForIdle()
        assertEquals(if (offline) "server_unavailable" else expectedError, target.state.value.errorCode)
        assertEquals(!offline, target.state.value.snapshotLoaded)
    }

    private fun count(label: Int, expected: Int) =
        compose.onAllNodesWithText(context.getString(label)).assertCountEquals(expected)

    private fun click(label: Int) = compose.onNodeWithText(context.getString(label))
        .performScrollTo().assertIsEnabled().performClick()

    private fun clickRefresh() =
        compose.onNodeWithTag("wave-refresh-invitations").performScrollTo().assertIsEnabled().performClick()

    private fun joinButton(id: String) = compose.onNodeWithTag("wave-accept-$id")

    private fun pendingInvite(): String {
        val invite = snapshot().receivedInvitations.single { it.status == RoomInvitationStatus.PENDING }
        compose.runOnIdle { rooms.value = false }
        count(R.string.social_join, 1)
        compose.runOnIdle { rooms.value = true }
        joinButton(invite.invitationId).performScrollTo().assertIsEnabled()
        return invite.invitationId
    }

    private fun terminalInvite(status: RoomInvitationStatus) {
        val received = snapshot().receivedInvitations
        assertTrue(received.any { it.status == status })
        assertTrue(received.none { it.status == RoomInvitationStatus.PENDING })
        compose.runOnIdle { rooms.value = true }
        received.forEach { joinButton(it.invitationId).assertDoesNotExist() }
        compose.runOnIdle { rooms.value = false }
        count(R.string.social_join, 0)
    }

    private fun sent(status: RoomInvitationStatus) {
        assertEquals(1, snapshot().sentInvitations.count { it.status == status })
    }

    private fun noRequests() {
        count(R.string.social_accept, 0)
        count(R.string.social_decline, 0)
        count(R.string.social_cancel_request, 0)
    }

    private fun expiresLocally(label: Int, expiry: String) {
        val before = snapshots.get()
        val buttons = compose.onAllNodesWithText(context.getString(label))
        buttons.assertCountEquals(1)
        // Server timestamps use wall time, whereas LaunchedEffect delays use the Compose test clock.
        val remaining = OffsetDateTime.parse(expiry).toInstant().toEpochMilli() - System.currentTimeMillis()
        check(remaining in 1..12_000) { "Unexpected remaining lifetime: $remaining ms" }
        SystemClock.sleep(remaining + 500)
        compose.mainClock.advanceTimeBy(12_000)
        buttons.assertCountEquals(0)
        assertEquals(before, snapshots.get())
    }

    private fun hostLive(data: JsonObject, peer: String) {
        val room = data.getValue("room_id").jsonPrimitive.content
        val card = data.getValue("bob_card").jsonObject.toString()
        refresh()
        awaitStage(1)
        change { runtime.createRoomInvitation(room, peer) }
        fixture("stage/2")
        awaitStage(3)
        change { click(R.string.social_cancel) }
        change { runtime.removeFriend(peer) }
        change { runtime.importContactCard(card) }
        fixture("stage/4")
        awaitStage(5)
        change { runtime.importContactCard(card) }
        fixture("stage/6")
        awaitStage(7)
        change { runtime.createRoomInvitation(room, peer) }
        fixture("stage/8")
        awaitStage(9)
        change { click(R.string.social_cancel) }
        fixture("stage/10")
        awaitStage(11)
        fixture("finish")
    }

    private fun observeLive() {
        fun incoming() = snapshot().friends.singleOrNull()?.status == FriendshipStatus.PENDING_INBOUND
        fun invited() = snapshot().receivedInvitations.any { it.status == RoomInvitationStatus.PENDING }
        awaitState("initial snapshot") { runtime.state.value.snapshotLoaded }
        noRequests()
        count(R.string.social_join, 0)
        fixture("stage/1")
        awaitStage(2)
        awaitState("foreground invitation") { invited() }
        count(R.string.social_join, 1)
        assertSilent()
        fixture("stage/3")
        awaitStage(4)
        awaitState("foreground request") { incoming() && !invited() }
        count(R.string.social_join, 0)
        count(R.string.social_accept, 1)
        assertSilent()
        change { click(R.string.social_decline) }
        whileLocked(5)
        awaitState("request after unlock", 20_000) { runtime.state.value.snapshotLoaded && incoming() }
        count(R.string.social_accept, 1)
        change { click(R.string.social_accept) }
        noRequests()
        whileLocked(7)
        awaitState("invitation after unlock", 20_000) { runtime.state.value.snapshotLoaded && invited() }
        pendingInvite()
        fixture("stage/9")
        awaitStage(10)
        change { clickRefresh() }
        terminalInvite(RoomInvitationStatus.CANCELLED)
        assertSilent()
        fixture("stage/11")
    }

    private fun assertSilent() {
        assertTrue(joins.isEmpty())
        val manager = context.getSystemService(NotificationManager::class.java)
        assertTrue(manager.activeNotifications.isEmpty())
        assertTrue(manager.notificationChannels.none { it.id in setOf("wave_invitations", "friend_requests") })
    }

    private fun whileLocked(stage: Int) {
        val power = context.getSystemService(PowerManager::class.java)
        val lock = context.getSystemService(KeyguardManager::class.java)
        check(!lock.isDeviceSecure && power.isInteractive && !lock.isKeyguardLocked)
        fun shell(command: String) {
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }
        }
        try {
            shell("input keyevent KEYCODE_SLEEP")
            awaitState("keyguard and stopped lifecycle", 20_000) {
                !power.isInteractive && lock.isKeyguardLocked && !runtime.state.value.snapshotLoaded
            }
            val before = snapshots.get()
            fixture("stage/$stage")
            awaitStage(stage + 1)
            assertTrue(!power.isInteractive && lock.isKeyguardLocked)
            assertEquals(before, snapshots.get())
            assertSilent()
        } finally {
            shell("input keyevent KEYCODE_WAKEUP")
            shell("wm dismiss-keyguard")
        }
        awaitState("unlocked", 15_000) { power.isInteractive && !lock.isKeyguardLocked }
    }

    private fun awaitStage(stage: Int) = awaitState("peer step $stage", 115_000, 500) {
        fixture("fixture").getValue("stage").jsonPrimitive.content.toInt() == stage
    }

    private fun awaitState(label: String, timeout: Long = 95_000, interval: Long = 100, ready: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (!ready()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for $label" }
            SystemClock.sleep(interval)
        }
    }

    private fun runtimeFor(name: String): SocialRuntime {
        val profile = ServerProfileId(LocalId.random().value)
        val store = object : CredentialStore {
            override suspend fun read(profileId: ServerProfileId): ByteArray? = if (profileId == profile)
                SessionCredentialEnvelopeCodec.encode(SessionCredentialEnvelope("qa-$name", null, 0)) else null
            override suspend fun write(profileId: ServerProfileId, material: ByteArray) = error("Unexpected rotation")
            override suspend fun clear(profileId: ServerProfileId) = Unit
        }
        return SocialRuntime(profile, OkHttpSocialPort(URL, store, client), compose.activity.lifecycleScope,
            onAcceptedRoom = { joins.add(it) })
    }

    private fun fixture(path: String): JsonObject {
        val builder = Request.Builder().url("$URL/$path").header("Authorization", "Bearer qa-$actor")
        if (path != "fixture") builder.post("{}".toRequestBody("application/json".toMediaType()))
        return client.newCall(builder.build()).execute().use {
            check(it.code == 200) { "Fixture $path returned ${it.code}" }
            Json.parseToJsonElement(it.body.string()).jsonObject
        }
    }

    private companion object { const val URL = "http://127.0.0.1:18538" }
}
