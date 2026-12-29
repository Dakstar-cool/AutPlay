package app.autplay.work

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import app.autplay.application.portableaccount.DeferredLogout
import app.autplay.application.portableaccount.PortableAccountCrypto
import app.autplay.data.security.AndroidKeystoreCredentialStore
import app.autplay.data.security.AndroidM5DeviceKeyStore
import app.autplay.data.security.BindingAuthorityWriteGate
import app.autplay.data.security.CredentialJournalSlots
import app.autplay.data.settings.M5BindingCheckpoint
import app.autplay.data.settings.NonSecretSettings
import app.autplay.domain.DeviceId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real encrypted staging and WorkManager delivery. All IDs, keys and the server are local fixtures. */
@RunWith(AndroidJUnit4::class)
class DeferredLogoutWorkerTest {
    private fun uuid() = UUID.randomUUID().toString()

    private fun binding(alias: String, server: String, thumbprint: String): M5BindingCheckpoint {
        val session = uuid()
        return M5BindingCheckpoint(uuid(), server, 1, thumbprint, alias, session, session, 0)
    }

    private suspend fun AndroidKeystoreCredentialStore.hasProof(id: UUID): Boolean {
        val bytes = read(CredentialJournalSlots.deferredLogout(id)) ?: return false
        return try { bytes.isNotEmpty() } finally { bytes.fill(0) }
    }

    @Test fun queuedExitUsesTheOldOriginOnceAndErasesItsProofAfterReceipt() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val work = WorkManager.getInstance(context)
        val queue = WorkManagerDeferredLogoutQueue(context)
        val credentials = AndroidKeystoreCredentialStore(context)
        val keys = AndroidM5DeviceKeyStore()
        val alias = "autplay-logout-test-" + UUID.randomUUID()
        val password = "fixture7!".toCharArray()
        var scheduled: UUID? = null
        try {
            keys.ensure(alias)
            MockWebServer().use { server ->
                server.start()
                val session = UUID.randomUUID().toString()
                val account = PortableAccountCrypto.create("fixture_logout", password).use { it.document }
                val captured = NonSecretSettings(
                    activeUserId = UserId(account.accountId),
                    deviceId = DeviceId(UUID.randomUUID().toString()),
                    serverBaseUrl = server.url("/").toString().trimEnd('/'),
                    m5Binding = M5BindingCheckpoint(UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                        1, "a".repeat(64), alias, session, session, 0),
                )
                val exit = PortableAccountCrypto.unlock(account, password).use { DeferredLogout.sign(it, keys, captured) }
                password.fill('\u0000')
                BindingAuthorityWriteGate.serialized {
                    exit.stage(credentials) { id ->
                        scheduled = id
                        server.enqueue(MockResponse().setBody(
                            """{"contract_version":"v1","schema_version":1,"operation_id":"$id","outcome":"APPLIED","terminal_at":"2026-12-29T12:00:00Z"}""",
                        ))
                        queue.enqueue(id)
                    }
                    assertEquals(0, server.requestCount)
                }
                val id = requireNotNull(scheduled)
                val result = withTimeout(60_000) {
                    work.getWorkInfoByIdFlow(id).first { it?.state?.isFinished == true }
                }
                assertEquals(WorkInfo.State.SUCCEEDED, result?.state)
                val sent = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                assertEquals(1, server.requestCount)
                assertEquals("/api/v1/account/sessions/deferred-logout", sent.path)
                assertNull(sent.getHeader("Authorization"))
                val payload = Json.parseToJsonElement(sent.body.readUtf8()).jsonObject
                val request = payload.getValue("request").jsonObject
                assertEquals(session, request.getValue("session_id").jsonPrimitive.content)
                assertEquals(id.toString(), request.getValue("operation_id").jsonPrimitive.content)
                assertNull(credentials.read(CredentialJournalSlots.deferredLogout(id)))
            }
        } finally {
            password.fill('\u0000')
            scheduled?.let {
                queue.cancel(it)
                credentials.clear(CredentialJournalSlots.deferredLogout(it))
            }
            keys.delete(alias)
        }
    }

    @Test fun afterOneDayAnUnavailableServerSchedulesOneDailyRetryThatLoginCanCancel() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val work = WorkManager.getInstance(context)
        val queue = WorkManagerDeferredLogoutQueue(context)
        val credentials = AndroidKeystoreCredentialStore(context)
        val keys = AndroidM5DeviceKeyStore()
        val alias = "autplay-logout-test-" + uuid()
        val password = "fixture7!".toCharArray()
        var scheduled: UUID? = null
        try {
            keys.ensure(alias)
            MockWebServer().use { server ->
                server.start()
                server.enqueue(MockResponse().setResponseCode(503))
                val origin = server.url("/").toString().trimEnd('/')
                val instance = uuid()
                val account = PortableAccountCrypto.create("fixture_logout", password).use { it.document }
                val previous = NonSecretSettings(
                    activeServerProfileId = ServerProfileId(uuid()),
                    activeUserId = UserId(account.accountId),
                    deviceId = DeviceId(uuid()),
                    portableAccountId = account.accountId,
                    portableAccountKeyThumbprint = account.keyThumbprint,
                    serverBaseUrl = origin,
                    streamBaseUrl = origin,
                    m5Binding = binding(alias, instance, "a".repeat(64)),
                )
                val exit = PortableAccountCrypto.unlock(account, password).use {
                    DeferredLogout.sign(
                        it, keys, previous,
                        nowMs = System.currentTimeMillis() - Duration.ofHours(25).toMillis(),
                    )
                }
                password.fill('\u0000')
                val day = Duration.ofHours(24).toMillis()
                val earliestRetry = System.currentTimeMillis() + day
                BindingAuthorityWriteGate.serialized {
                    exit.stage(credentials) { id ->
                        scheduled = id
                        queue.enqueue(id)
                    }
                    assertEquals(0, server.requestCount)
                }
                val id = requireNotNull(scheduled)
                val result = withTimeout(60_000) {
                    work.getWorkInfoByIdFlow(id).first { it?.state?.isFinished == true }
                }
                assertEquals(WorkInfo.State.SUCCEEDED, result?.state)
                assertEquals(1, server.requestCount)
                // Simulate process death after the successor was committed but before returning success.
                queue.scheduleNext(id, id, System.currentTimeMillis() + day)
                val jobs = withTimeout(5_000) {
                    work.getWorkInfosByTagFlow("autplay-logout:$id").first { infos ->
                        infos.any { !it.state.isFinished }
                    }
                }
                val retry = jobs.single { !it.state.isFinished }
                assertNotEquals(id, retry.id)
                assertEquals(WorkInfo.State.ENQUEUED, retry.state)
                assertTrue(DeferredLogoutWorker::class.java.name in retry.tags)
                val latestRetry = System.currentTimeMillis() + day
                assertTrue(retry.nextScheduleTimeMillis in earliestRetry..latestRetry)
                assertEquals(listOf(id), queue.pending().filter { it == id || it == retry.id })
                assertTrue(credentials.hasProof(id))

                val current = previous.copy(
                    activeServerProfileId = ServerProfileId(uuid()),
                    m5Binding = binding(alias, instance, "a".repeat(64)),
                )
                BindingAuthorityWriteGate.serialized {
                    DeferredLogout.discardSuperseded(queue, credentials, current)
                }
                assertEquals(WorkInfo.State.CANCELLED, work.getWorkInfoById(retry.id).get(5, TimeUnit.SECONDS)?.state)
                assertTrue(queue.pending().none { it == id || it == retry.id })
                assertFalse(credentials.hasProof(id))
                assertEquals(1, server.requestCount)
            }
        } finally {
            password.fill('\u0000')
            scheduled?.let { id ->
                queue.cancel(id)
                credentials.clear(CredentialJournalSlots.deferredLogout(id))
            }
            keys.delete(alias)
        }
    }

    @Test fun signingBackInCancelsOnlyThePreviousLogoutForThatServer() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val work = WorkManager.getInstance(context)
        val queue = WorkManagerDeferredLogoutQueue(context)
        val credentials = AndroidKeystoreCredentialStore(context)
        val keys = AndroidM5DeviceKeyStore()
        val alias = "autplay-logout-test-" + UUID.randomUUID()
        val password = "fixture7!".toCharArray()
        val scheduled = mutableListOf<UUID>()
        try {
            keys.ensure(alias)
            val account = PortableAccountCrypto.create("fixture_logout", password).use { it.document }
            val server = uuid()
            val previous = NonSecretSettings(
                activeServerProfileId = ServerProfileId(uuid()),
                activeUserId = UserId(account.accountId),
                deviceId = DeviceId(uuid()),
                portableAccountId = account.accountId,
                portableAccountKeyThumbprint = account.keyThumbprint,
                serverBaseUrl = "https://first.example.test",
                streamBaseUrl = "https://first.example.test",
                m5Binding = binding(alias, server, "a".repeat(64)),
            )
            val other = previous.copy(
                activeServerProfileId = ServerProfileId(uuid()),
                serverBaseUrl = "https://other.example.test",
                streamBaseUrl = "https://other.example.test",
                m5Binding = binding(alias, uuid(), "b".repeat(64)),
            )
            val exits = PortableAccountCrypto.unlock(account, password).use { unlocked ->
                listOf(previous, other).map { DeferredLogout.sign(unlocked, keys, it) }
            }
            password.fill('\u0000')
            BindingAuthorityWriteGate.serialized {
                for (exit in exits) {
                    exit.stage(credentials) { id ->
                        scheduled += id
                        // Keep both requests queued without starting a network delivery.
                        val request = OneTimeWorkRequestBuilder<DeferredLogoutWorker>()
                            .setId(id)
                            .setInitialDelay(Duration.ofHours(1))
                            .build()
                        work.enqueue(request).await()
                    }
                }
            }
            val (superseded, retained) = scheduled
            assertTrue(queue.pending().containsAll(scheduled))
            assertTrue(credentials.hasProof(superseded))
            assertTrue(credentials.hasProof(retained))

            val current = previous.copy(
                activeServerProfileId = ServerProfileId(uuid()),
                m5Binding = binding(alias, server, "a".repeat(64)),
            )
            BindingAuthorityWriteGate.serialized {
                DeferredLogout.discardSuperseded(queue, credentials, current)
            }

            val pending = queue.pending()
            assertFalse(superseded in pending)
            assertTrue(retained in pending)
            assertEquals(WorkInfo.State.CANCELLED, work.getWorkInfoById(superseded).get(5, TimeUnit.SECONDS)?.state)
            assertEquals(WorkInfo.State.ENQUEUED, work.getWorkInfoById(retained).get(5, TimeUnit.SECONDS)?.state)
            assertFalse(credentials.hasProof(superseded))
            assertTrue(credentials.hasProof(retained))
        } finally {
            password.fill('\u0000')
            keys.delete(alias)
            for (id in scheduled) {
                queue.cancel(id)
                credentials.clear(CredentialJournalSlots.deferredLogout(id))
            }
        }
    }
}
