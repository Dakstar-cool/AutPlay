package app.autplay.playback

import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.room3.useWriterConnection
import androidx.room3.withWriteTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import androidx.work.await
import app.autplay.AutPlayRuntime
import app.autplay.application.playback.OnlinePlaybackCheckpoint
import app.autplay.myWaveNetworkAvailable
import app.autplay.work.DeferredWorkKind
import app.autplay.work.DeferredWorkRequest
import app.autplay.work.DeferredWorkSubject
import app.autplay.work.uniqueName
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@UnstableApi
@RunWith(AndroidJUnit4::class)
class PlaybackAuthorizationPriorityTest {
    @Test fun pendingVaultAuthorizationDefersOptionalArtworkUntilPlayback() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue("Online playback requires Android to report an active network", myWaveNetworkAvailable(context))
        val fixture = PlaybackServiceLifecycleTest.Fixture(1)
        val owner = fixture.binding()
        val profile = owner.serverProfileId.value
        val entry = fixture.entries.single().value
        val ref = UUID.randomUUID().toString()
        val sha = "b".repeat(64)
        val online = "/api/v1/online-playback"
        val artwork = "/api/v1/music/user-tracks/$ref/artwork/$sha"
        val stream = "/api/v1/stream/audio-variants/${fixture.audioIds.single()}"
        val audio = fixtureBytes()
        val acquiring = CountDownLatch(1)
        val grant = CountDownLatch(1)
        val coverRequested = CountDownLatch(1)
        try {
            fixture.vaultServer(object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath
                    if (path == online) {
                        // A 404 on an initial poll disables acquisition for the entire profile.
                        if (request.method == "GET") return MockResponse().setBody("""{"state":"idle"}""")
                        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        when (body["action"]?.jsonPrimitive?.content) {
                            "acquire" -> {
                                val checkpoint = body["checkpoint"]?.jsonObject?.let { OnlinePlaybackCheckpoint.fromJson(it) }
                                if (checkpoint?.currentEntryId != entry || checkpoint.items.singleOrNull()?.trackRefId != ref) {
                                    return MockResponse().setResponseCode(400)
                                }
                                acquiring.countDown()
                                if (!grant.await(3, TimeUnit.SECONDS)) return MockResponse().setResponseCode(504)
                            }
                            "release" -> return MockResponse().setBody("""{"state":"idle"}""")
                            "checkpoint" -> Unit
                            else -> return MockResponse().setResponseCode(400)
                        }
                        return MockResponse().setBody("""{"state":"granted","lease_id":"fixture","lease_ms":60000}""")
                    }
                    if (path == artwork && request.method == "GET") {
                        coverRequested.countDown()
                        return MockResponse().setBody("fixture cover")
                    }
                    if (path != stream) return MockResponse().setResponseCode(404)
                    if (request.method == "GET") {
                        fixture.remoteEntered.countDown()
                        if (!fixture.remoteRelease.await(10, TimeUnit.SECONDS)) return MockResponse().setResponseCode(504)
                    }
                    return audioResponse(request, audio)
                }
            }, setOf(online, artwork))
            val repository = AutPlayRuntime.serverFeatures(context, owner)
            fixture.start(listOf("vault")) {
                // Both the ordinary queue and its track must belong to this online profile.
                fixture.database.withWriteTransaction {
                    val queue = fixture.database.queueDao()
                    val snapshot = requireNotNull(queue.activeSnapshotOnce())
                    assertEquals(entry, snapshot.currentEntryId)
                    queue.upsertSnapshot(snapshot.copy(serverProfileId = profile))
                    val library = fixture.database.libraryDao()
                    val track = requireNotNull(library.trackRef(fixture.tracks.single()))
                    library.upsertTrackRef(track.copy(serverProfileId = profile, serverUserTrackRefId = ref))
                }
            }
            assertTrue("Vault autoplay must request ownership of this entry", acquiring.await(5, TimeUnit.SECONDS))
            assertFalse(fixture.main { requireNotNull(fixture.controller).playWhenReady })
            val cover = async(start = CoroutineStart.UNDISPATCHED) { repository.metadataArtwork(ref, sha) }
            val overtookAuthorization = coverRequested.await(400, TimeUnit.MILLISECONDS)
            assertFalse("playback began before authorization", fixture.main { requireNotNull(fixture.controller).playWhenReady })
            grant.countDown()
            assertTrue("Vault stream opened", fixture.remoteEntered.await(5, TimeUnit.SECONDS))
            fixture.await("authorized entry waiting for its first bytes") { fixture.main {
                val player = requireNotNull(fixture.controller)
                player.currentMediaItem?.mediaId == entry && player.playWhenReady && player.playbackState == Player.STATE_BUFFERING
            } }
            val overtookAudio = coverRequested.await(300, TimeUnit.MILLISECONDS)
            fixture.remoteRelease.countDown()
            fixture.await("authorized entry playing") { fixture.main {
                val player = requireNotNull(fixture.controller)
                player.currentMediaItem?.mediaId == entry && player.isPlaying && player.currentPosition >= 250
            } }
            assertEquals("fixture cover", withTimeout(5_000) { cover.await() }.decodeToString())
            assertFalse("artwork overtook pending Vault authorization", overtookAuthorization)
            assertFalse("artwork overtook the first audio bytes", overtookAudio)
        } finally {
            grant.countDown()
            fixture.remoteRelease.countDown()
            try {
                fixture.close()
            } finally {
                // Profile-bound listens can schedule sync and leave journal rows beyond fixture.close().
                val sync = DeferredWorkRequest(DeferredWorkKind.SYNC, DeferredWorkSubject.Device(owner.deviceId), owner.serverProfileId)
                WorkManager.getInstance(context).cancelUniqueWork(sync.uniqueName()).await()
                fixture.database.useWriterConnection { connection ->
                    for (table in listOf("offline_journal_event", "sync_runtime_status", "sync_bootstrap_state", "sync_cursor")) {
                        connection.usePrepared("DELETE FROM $table WHERE server_profile_id=?") {
                            it.bindText(1, profile)
                            it.step()
                        }
                    }
                    connection.usePrepared("DELETE FROM journal_lineage WHERE device_id=? AND user_id=?") {
                        it.bindText(1, owner.deviceId.value)
                        it.bindText(2, owner.userId.value)
                        it.step()
                    }
                }
            }
        }
    }
}
