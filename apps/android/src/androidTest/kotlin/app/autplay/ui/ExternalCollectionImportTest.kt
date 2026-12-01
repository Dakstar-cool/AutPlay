package app.autplay.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room3.useWriterConnection
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import app.autplay.AutPlayRuntime
import app.autplay.R
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.security.AndroidKeystoreCredentialStore
import app.autplay.data.security.SessionCredentialEnvelope
import app.autplay.data.security.SessionCredentialEnvelopeCodec
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.DeviceId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ExternalCollectionImportTest {
    @get:Rule val compose = createComposeRule()

    @Test fun savedCollectionSurvivesReportFailureAndSchedulesSync() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val settings = applicationNonSecretSettingsStore(context)
        val previous = settings.settings.first()
        val credentials = AndroidKeystoreCredentialStore(context)
        val workManager = WorkManager.getInstance(context)
        val database = AutPlayRuntime.database(context)
        val dao = database.serverFeatureProjectionDao()
        val binding = ClientEventBinding(UserId(uuid()), DeviceId(uuid()), ServerProfileId(uuid()))
        val operation = uuid()
        val jobId = uuid()
        val confirmCalls = AtomicInteger()
        val reportCalls = AtomicInteger()
        val reportWork = "remote-import-$jobId"
        val syncWork = "autplay-deferred-sync-device-" + binding.deviceId.value + "-" + binding.serverProfileId.value

        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    when (request.method to request.requestUrl?.encodedPath) {
                        "GET" to "/api/v1/collection-imports" -> MockResponse().setBody("""{"imports":[]}""")
                        "POST" to "/api/v1/collection-imports" -> collection("PREVIEW", 1, null)
                        "POST" to "/api/v1/collection-imports/$operation/confirm" -> {
                            confirmCalls.incrementAndGet()
                            collection("SAVED", 2, jobId)
                        }
                        "GET" to "/api/v1/imports/$jobId" -> {
                            if (reportCalls.incrementAndGet() == 1) {
                                MockResponse().setResponseCode(503)
                            } else {
                                MockResponse().setBody("""{"import_job_id":"$jobId","state":"COMPLETED",
                                    "progress_current":1,"progress_total":1,"counts":{"AUTO_MATCH":1},"entries":[]}""")
                            }
                        }
                        else -> MockResponse().setResponseCode(503)
                    }

                private fun collection(state: String, revision: Int, job: String?): MockResponse {
                    val importJob = job?.let { "\"$it\"" } ?: "null"
                    return MockResponse().setBody("""{"operation_id":"$operation","revision":$revision,"state":"$state",
                        "name":"Test playlist","action":"PLAYLIST","expected":1,"read":1,"identified":1,"playable":1,
                        "complete":true,"import_job_id":$importJob,"entries":[{"title":"Test song"}]}""")
                }
            }
            server.start()
            try {
                credentials.write(binding.serverProfileId, SessionCredentialEnvelopeCodec.encode(
                    SessionCredentialEnvelope("qa-collection-import", null, 0),
                ))
                settings.update(NonSecretSettings(
                    activeServerProfileId = binding.serverProfileId,
                    activeUserId = binding.userId,
                    deviceId = binding.deviceId,
                    serverBaseUrl = server.url("/").toString().trimEnd('/'),
                ))
                compose.setContent {
                    AutPlayTheme {
                        ExternalCollectionDialog(binding, "https://music.yandex.ru/users/test/playlists/1", false) {}
                    }
                }
                compose.onNodeWithText(context.getString(R.string.playlist_preview)).performClick()
                val save = context.getString(R.string.ext_save_playlist)
                compose.waitUntil(10_000) { compose.onAllNodesWithText(save).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(save).performClick()

                val saved = context.getString(R.string.ext_playlist_saved)
                val failed = context.getString(R.string.ext_failed)
                compose.waitUntil(10_000) { compose.onAllNodesWithText(saved).fetchSemanticsNodes().isNotEmpty() }
                compose.waitUntil(20_000) { reportCalls.get() > 0 }
                withTimeout(20_000) {
                    workManager.getWorkInfosForUniqueWorkFlow(reportWork).first { jobs ->
                        jobs.any { it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount > 0 }
                    }
                }
                compose.onNodeWithText(saved).assertIsDisplayed()
                compose.onNodeWithText(failed).assertDoesNotExist()
                assertEquals("ACCEPTED", dao.remoteImportJob(binding.serverProfileId.value, jobId)?.state)
                assertTrue(workManager.getWorkInfosForUniqueWorkFlow(syncWork).first().isNotEmpty())

                withTimeout(55_000) {
                    workManager.getWorkInfosForUniqueWorkFlow(reportWork).first { jobs ->
                        jobs.any { it.state == WorkInfo.State.SUCCEEDED }
                    }
                }
                assertEquals("COMPLETED", dao.remoteImportJob(binding.serverProfileId.value, jobId)?.state)
                assertEquals(1, confirmCalls.get())
                assertEquals(2, reportCalls.get())
            } finally {
                workManager.cancelUniqueWork(reportWork).await()
                workManager.cancelUniqueWork(syncWork).await()
                settings.update(previous)
                credentials.clear(binding.serverProfileId)
                database.useWriterConnection { connection ->
                    connection.usePrepared(
                        "DELETE FROM remote_import_job_projection WHERE server_profile_id = ? AND import_job_id = ?",
                    ) {
                        it.bindText(1, binding.serverProfileId.value)
                        it.bindText(2, jobId)
                        it.step()
                    }
                }
            }
        }
        Unit
    }

    private fun uuid(): String = UUID.randomUUID().toString()
}
