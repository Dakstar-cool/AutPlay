package app.autplay.application.portableaccount

import app.autplay.data.security.BindingAuthorityWriteGate
import app.autplay.data.security.CredentialJournalSlots
import app.autplay.data.security.CredentialStore
import app.autplay.data.security.M5DeviceKeyStore
import app.autplay.data.security.M5RequestSigner
import app.autplay.data.security.SessionCredentialEnvelope
import app.autplay.data.security.SessionCredentialEnvelopeCodec
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.NonSecretSettingsStore
import java.time.Duration
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** Scheduler metadata contains only opaque work IDs. Matching happens in encrypted storage. */
interface DeferredLogoutQueue {
    suspend fun enqueue(id: UUID)
    suspend fun pending(): List<UUID>
    suspend fun cancel(id: UUID)
}

/** A pre-authorized exit from one old session family. It cannot authorize login or another action. */
internal class DeferredLogout private constructor(
    private val job: UUID,
    private val record: JsonObject,
) {
    private val request: JsonObject
        get() = record.getValue("payload").jsonObject.getValue("request").jsonObject

    // Sona retires previous sign-ins on the same device when it accepts a fresh login.
    // A local unlock, a token refresh or a different device does not establish that fact.
    private fun supersededBy(current: NonSecretSettings): Boolean {
        val active = current.m5Binding ?: return false
        val account = current.activeUserId?.value ?: return false
        val command = request
        return !current.accountSignedOut && current.activeServerProfileId != null &&
            current.portableAccountId == account && command.string("account_id") == account &&
            command.string("device_id") == current.deviceId?.value &&
            command.string("server_instance_id") == active.serverInstanceId &&
            command.number("identity_epoch") == active.identityEpoch &&
            command.string("identity_thumbprint_sha256") == active.identityThumbprintSha256 &&
            record.string("binding") != active.bindingCommitId &&
            command.string("family_id") != active.sessionFamilyId
    }

    /**
     * Called under BindingAuthorityWriteGate just before the old binding is removed.
     * Schedule first so a crash cannot leave a detached session with no work to deliver its exit.
     * The worker uses the same gate and ignores an interrupted handoff with the old binding intact.
     */
    suspend fun stage(credentials: CredentialStore, schedule: suspend (UUID) -> Unit) {
        try {
            schedule(job)
            save(credentials, record)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw IllegalStateException("ACCOUNT_DEFERRED_LOGOUT_UNAVAILABLE", failure)
        }
    }

    private suspend fun save(credentials: CredentialStore, entry: JsonObject) {
        val bytes = SessionCredentialEnvelopeCodec.encode(
            SessionCredentialEnvelope("deferred-logout", null, 0, portableAccountPendingCommand = entry.toString()),
        )
        try { credentials.write(CredentialJournalSlots.deferredLogout(job), bytes) }
        finally { bytes.fill(0) }
    }

    companion object {
        private const val DEVICE_DOMAIN = "AutPlay deferred logout v1\n"
        private val day = Duration.ofDays(1).toMillis()
        // Sona caps a portable session at 90 days. Rotation preserves its absolute expiration.
        private val retention = Duration.ofDays(90).toMillis()

        fun sign(
            account: UnlockedPortableAccount, keys: M5DeviceKeyStore, current: NonSecretSettings,
            nowMs: Long = System.currentTimeMillis(),
        ): DeferredLogout {
            val binding = requireNotNull(current.m5Binding)
            val operation = UUID.randomUUID()
            val request = buildJsonObject {
                put("contract_version", "v1")
                put("schema_version", 1)
                put("action", "LOGOUT_DEFERRED")
                put("operation_id", operation.toString())
                put("server_instance_id", binding.serverInstanceId)
                put("identity_epoch", binding.identityEpoch)
                put("identity_thumbprint_sha256", binding.identityThumbprintSha256)
                put("account_id", account.document.accountId)
                put("device_id", requireNotNull(current.deviceId).value)
                put("session_id", binding.sessionId)
                put("family_id", binding.sessionFamilyId)
            }
            val canonical = canonicalAccountRequest(request)
            try {
                val device = M5RequestSigner.sign(keys, binding.deviceKeyAlias, DEVICE_DOMAIN, canonical)
                val proof = account.sign("deferred-logout", canonical)
                val payload = try {
                    buildJsonObject {
                        put("request", request)
                        put("proof", Base64.getEncoder().encodeToString(proof))
                        put("device_signature_b64url", device.signatureB64Url)
                    }
                } finally { proof.fill(0) }
                return DeferredLogout(operation, buildJsonObject {
                    put("origin", requireNotNull(current.serverBaseUrl))
                    put("binding", binding.bindingCommitId)
                    put("expires", nowMs + retention)
                    put("payload", payload)
                })
            } finally { canonical.fill(0) }
        }

        private suspend fun read(job: UUID, credentials: CredentialStore): DeferredLogout? {
            val bytes = credentials.read(CredentialJournalSlots.deferredLogout(job)) ?: return null
            val entry = try {
                val envelope = SessionCredentialEnvelopeCodec.decode(bytes)
                Json.parseToJsonElement(requireNotNull(envelope.portableAccountPendingCommand)).jsonObject
            } finally { bytes.fill(0) }
            val logout = DeferredLogout(job, entry)
            require(logout.request.string("operation_id") == job.toString())
            require(logout.request.string("action") == "LOGOUT_DEFERRED")
            return logout
        }

        /** Called under the binding gate after durable login, before releasing the enrollment journal. */
        suspend fun discardSuperseded(
            queue: DeferredLogoutQueue, credentials: CredentialStore, current: NonSecretSettings,
        ) {
            val jobs = try {
                queue.pending()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // An unavailable scheduler must not undo login. The worker checks again on delivery.
                return
            }
            for (id in jobs) {
                try {
                    if (read(id, credentials)?.supersededBy(current) != true) continue
                    // Clear first. A worker already waiting for the gate then has nothing to send,
                    // even if cancellation fails or the process stops between these two operations.
                    credentials.clear(CredentialJournalSlots.deferredLogout(id))
                    queue.cancel(id)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // One unreadable slot or failed cancellation must not block unrelated work.
                    continue
                }
            }
        }

        private data class Attempt(val entry: JsonObject, val retryAt: Long?, val sendNow: Boolean)

        /** False requests ordinary backoff. True means finished or handed off to a delayed worker. */
        suspend fun deliver(
            job: UUID, credentials: CredentialStore, settings: NonSecretSettingsStore,
            nowMs: Long = System.currentTimeMillis(),
            scheduleAt: (suspend (Long) -> Unit)? = null,
            send: suspend (String, JsonObject) -> Boolean,
        ): Boolean {
            val slot = CredentialJournalSlots.deferredLogout(job)
            val pending = BindingAuthorityWriteGate.serialized {
                val logout = read(job, credentials) ?: return@serialized null
                val entry = logout.record
                val current = settings.settings.first()
                val active = current.m5Binding
                // clearLocalLocked erases credentials before updating settings. If the process
                // died between these writes, a stale checkpoint alone must not cancel delivery.
                val stillActive = when {
                    active == null -> false
                    active.bindingCommitId == entry.string("binding") -> {
                        val profile = requireNotNull(current.activeServerProfileId)
                        credentials.read(profile)?.let { it.fill(0); true } ?: false
                    }
                    else -> active.sessionFamilyId == logout.request.string("family_id")
                }
                val expires = entry.number("expires")
                if (stillActive || logout.supersededBy(current) || nowMs >= expires) {
                    credentials.clear(slot)
                    return@serialized null
                }
                // Use the original deadline so jobs queued by earlier versions keep their age.
                val reserved = if ("nextAttempt" in entry) entry.number("nextAttempt") else null
                when {
                    reserved != null && nowMs < reserved -> Attempt(entry, reserved, sendNow = false)
                    nowMs < expires - retention + day -> Attempt(entry, null, sendNow = true)
                    else -> {
                        // Reserve before network I/O. A restart during the request cannot send twice today.
                        val next = minOf(nowMs + day, expires)
                        logout.save(credentials, JsonObject(entry + ("nextAttempt" to JsonPrimitive(next))))
                        Attempt(entry, next, sendNow = true)
                    }
                }
            } ?: return true
            if (pending.sendNow && send(pending.entry.string("origin"), pending.entry.getValue("payload").jsonObject)) {
                credentials.clear(slot)
                return true
            }
            val retryAt = pending.retryAt ?: return false
            if (scheduleAt == null) return false
            BindingAuthorityWriteGate.serialized {
                // A new sign-in may have cancelled this exit while the request was in flight.
                if (read(job, credentials)?.record?.number("nextAttempt") == retryAt) scheduleAt(retryAt)
            }
            return true
        }
    }
}
