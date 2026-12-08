package app.autplay.ui.downloads

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.autplay.R
import app.autplay.work.CatalogDownloadProgress
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import app.autplay.data.security.AndroidKeystoreCredentialStore
import app.autplay.data.security.SessionCredentialEnvelope
import app.autplay.data.security.SessionCredentialEnvelopeCodec
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.DeviceId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import app.autplay.ui.AutPlayTheme
import app.autplay.ui.CatalogDownloadAction
import app.autplay.download.CollectionDownloadStore
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class CatalogDownloadProgressTest {
    @get:Rule val compose = createComposeRule()

    @Test fun serverWaitReasonsSurviveWorkerProgressAndDelayedContinuation() {
        val acquisition = "catalog_download_waiting_for_acquisition"
        val state = Json.parseToJsonElement(
            """{"phase":"downloading","counts":{"queued":2},"wait_reason":"$acquisition"}"""
        ).jsonObject
        val progress = requireNotNull(CatalogDownloadProgress.from(state))
        val current = WorkInfo(id = UUID.randomUUID(), state = WorkInfo.State.RUNNING, tags = emptySet())
        val queued = WorkInfo(id = UUID.randomUUID(), state = WorkInfo.State.ENQUEUED,
            tags = setOf(CatalogDownloadProgress.WAIT_TAG + "music_search_rate_limit"))
        val restored = CatalogDownloadProgress.from(progress.asData())
        assertEquals(progress, restored)
        val oldResponse = Json.parseToJsonElement("""{"phase":"inspect","counts":{}}""").jsonObject
        assertEquals(null, CatalogDownloadProgress.from(oldResponse)?.waitReason)
        assertEquals(acquisition, CatalogDownloadProgress.currentWait(current, restored))
        assertEquals("music_search_rate_limit", CatalogDownloadProgress.currentWait(queued, null))
        assertEquals(null, CatalogDownloadProgress.currentWait(queued, progress.copy(waitReason = null)))
        assertEquals(CatalogDownloadProgress.GENERIC_WAIT,
            CatalogDownloadProgress.currentWait(current, progress.copy(waitReason = null, retryAfterSeconds = 2)))
        assertEquals(R.string.download_catalog_waiting, catalogWaitLabel("future_reason"))
    }

    @Test fun vaultDiscographyShowsProgressAndFilledIconAtItsOriginalPosition() = verifyDiscography(partial = false)
    @Test fun localArtistStartsTheResolvedDiscographyInVault() = verifyDiscography(partial = false, resolveName = true)
    @Test fun unavailableRecordingsLeaveAnInlineRetry() = verifyDiscography(partial = true)
    @Test fun interruptedDiscographyResumesTheSameOperationAfterAFullWorkerBatch() =
        verifyDiscography(partial = false, interruptAfterBatch = true)

    private fun verifyDiscography(partial: Boolean, interruptAfterBatch: Boolean = false, resolveName: Boolean = false): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = applicationNonSecretSettingsStore(context)
        val previous = store.settings.first()
        val profile = ServerProfileId(UUID.randomUUID().toString())
        val user = UserId(UUID.randomUUID().toString())
        val artist = UUID.randomUUID().toString()
        val mbid = UUID.randomUUID().toString()
        val submitted = AtomicBoolean()
        val storeKey = "${profile.value}:${user.value}:full-discography:$artist:false"
        val stage = AtomicInteger()
        val discoveryPages = AtomicInteger()
        val interrupted = AtomicBoolean()
        val previews = AtomicInteger()
        val credentials = AndroidKeystoreCredentialStore(context)
        val manager = WorkManager.getInstance(context)
        val batch = CollectionDownloadStore(context)
        val visible = mutableStateOf(true)
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (resolveName && request.requestUrl?.encodedPath?.endsWith("/ranking") == true) {
                        return MockResponse().setBody("""{"source":"ListenBrainz","artist_mbid":"$mbid","counts":{}}""")
                    }
                    if (request.method == "GET" && request.path?.contains("/downloads/") == true && previews.get() == 0) {
                        return MockResponse().setResponseCode(404).setBody("""{"error":{"code":"catalog_download_missing"}}""")
                    }
                    if (request.path?.endsWith("/preview") == true) {
                        previews.incrementAndGet()
                        if (resolveName) submitted.set(request.body.readUtf8().contains(mbid))
                    }
                    if (request.path?.contains("/music/discovery/downloads/") != true) return MockResponse().setResponseCode(404)
                    if (interruptAfterBatch && request.path?.endsWith("/advance") == true && stage.get() == -1) {
                        val page = discoveryPages.incrementAndGet()
                        if (page <= 45) return MockResponse().setBody(
                            """{"phase":"discovery","total":$page,"counts":{"pending":$page}}""")
                        if (interrupted.compareAndSet(false, true)) return MockResponse().setResponseCode(503)
                            .setBody("""{"error":{"code":"music_discovery_unavailable","retryable":false}}""")
                    }
                    val (phase, saved, missing) = when {
                        request.path?.endsWith("/preview") == true || (request.method == "GET" && stage.get() == -1) ->
                            Triple("discovery", 0, 0)
                        request.path?.endsWith("/advance") == true && stage.compareAndSet(-1, 0) -> Triple("preview", 0, 0)
                        stage.get() == 0 -> Triple("downloading", 1, 0)
                        stage.get() == 1 && partial -> Triple("downloading", 2, 1)
                        stage.get() == 1 -> Triple("downloading", 3, 0)
                        partial -> Triple("complete", 3, 1)
                        else -> Triple("complete", 4, 0)
                    }
                    return MockResponse().setBody("""{"phase":"$phase","total":4,"counts":{"vault":$saved,"missing":$missing,"queued":${4-saved-missing},"available":0}}""")
                }
            }
            server.start()
            val account = NonSecretSettings(activeServerProfileId = profile, activeUserId = user,
                deviceId = DeviceId(UUID.randomUUID().toString()), serverBaseUrl = server.url("/").toString().trimEnd('/'))
            fun waitText(text: String, visible: Boolean = true) = compose.waitUntil(15_000) {
                compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() == visible
            }
            try {
                credentials.write(profile, SessionCredentialEnvelopeCodec.encode(SessionCredentialEnvelope("qa-catalog-progress", null, 0)))
                store.update(account)
                stage.set(-1)
                compose.setContent { AutPlayTheme {
                    if (visible.value) CatalogDownloadAction("artist", artist, "Ice Nine Kills",
                        libraryArtist = if (resolveName) app.autplay.application.artist.ArtistSummary(
                            app.autplay.application.artist.ArtistKey(profile, app.autplay.application.artist.ArtistId(artist)),
                            "Ice Nine Kills", null, "UNKNOWN", null, null, null) else null)
                } }
                val tag = "download-artist-$artist"
                compose.waitUntil(10_000) { compose.onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }
                fun downloadToVault() {
                    compose.onNodeWithTag(tag).performClick()
                    compose.onNodeWithTag("download-target-vault").performClick()
                }
                downloadToVault()
                if (interruptAfterBatch) {
                    compose.waitUntil(60_000) {
                        compose.onAllNodes(hasText(context.getString(R.string.download_retry_inline))).fetchSemanticsNodes().isNotEmpty()
                    }
                    val original = requireNotNull(batch.operation(storeKey))
                    val jobs = manager.getWorkInfosForUniqueWorkFlow("catalog-download:$original:true").first()
                    assertEquals(setOf(WorkInfo.State.SUCCEEDED, WorkInfo.State.FAILED), jobs.map { it.state }.toSet())
                    downloadToVault()
                    assertEquals(original, batch.operation(storeKey))
                }
                waitText(context.getString(R.string.download_catalog_processed, 1, 4))
                if (resolveName) assertEquals(true, submitted.get())
                val name = "catalog-download:${requireNotNull(batch.operation(storeKey))}:true"
                compose.runOnIdle { visible.value = false }
                compose.waitForIdle()
                stage.set(1)
                compose.runOnIdle { visible.value = true }
                waitText(context.getString(R.string.download_catalog_processed, 3, 4))
                stage.set(2)
                val result = withTimeout(15_000) {
                    manager.getWorkInfosForUniqueWorkFlow(name).first { jobs ->
                        jobs.isNotEmpty() && jobs.all { it.state.isFinished }
                    }
                }
                assertEquals(WorkInfo.State.SUCCEEDED, result.single { it.state != WorkInfo.State.CANCELLED }.state)
                assertEquals(1, previews.get())
                if (partial) {
                    waitText(context.getString(R.string.download_partial, 3, 4))
                    compose.onNodeWithTag("download-saved-$artist", useUnmergedTree = true).assertDoesNotExist()
                } else {
                    val saved = androidx.compose.ui.test.hasTestTag("download-saved-$artist")
                    compose.waitUntil(8_000) { compose.onAllNodes(saved, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
                    store.update(account.copy(activeUserId = UserId(UUID.randomUUID().toString())))
                    compose.waitUntil(8_000) { compose.onAllNodes(saved, useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
                }
            } finally {
                batch.operation(storeKey)?.let { manager.cancelUniqueWork("catalog-download:$it:true").result.get() }
                store.update(previous)
                credentials.clear(profile)
            }
        }
    }
}
