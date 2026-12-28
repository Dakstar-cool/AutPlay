package app.autplay.work

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.autplay.AutPlayRuntime
import app.autplay.application.server.ServerFeatureHttpException
import app.autplay.application.server.ServerFeatureRepository
import app.autplay.application.server.ServerFeatureStateRepository
import app.autplay.application.server.isSettled
import app.autplay.application.server.vaultUploadIntentId
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.data.local.entity.VaultUploadIntentEntity
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.ServerProfileId
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** Durable, resumable Vault upload. Work input contains only the local intent identifier. */
class VaultUploadWorker(
    appContext: Context,
    parameters: WorkerParameters,
) : CoroutineWorker(appContext, parameters) {
    private class UploadStopped : InterruptedIOException()
    private val uploads by lazy { ServerFeatureStateRepository(AutPlayRuntime.database(applicationContext)) }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val intentId = inputData.getString(KEY_INTENT_ID) ?: return@withContext Result.failure()
        val database = AutPlayRuntime.database(applicationContext)
        val dao = database.serverFeatureProjectionDao()
        var intent = dao.vaultUploadIntent(intentId) ?: return@withContext Result.success()
        if (intent.isSettled()) return@withContext Result.success()

        val settings = applicationNonSecretSettingsStore(applicationContext).settings.first()
        val user = settings.activeUserId
        val device = settings.deviceId
        if (
            settings.activeServerProfileId?.value != intent.serverProfileId ||
            settings.serverBaseUrl == null || user == null || device == null
        ) {
            uploads.saveUploadProgress(intent.copy(state = "BLOCKED_PROFILE", lastErrorCode = "SERVER_PROFILE_NOT_ACTIVE", updatedAtMs = now()))
            return@withContext Result.failure()
        }
        try {
            val server = AutPlayRuntime.serverFeatures(
                applicationContext,
                ClientEventBinding(user, device, ServerProfileId(intent.serverProfileId)),
            )
            if (intent.state == "CANCEL_REQUESTED") {
                return@withContext cancel(server, intent)
            }
            intent.serverUploadId?.let { uploadId ->
                val remote = server.vaultUploadStatus(uploadId)
                validateRemote(intent, remote)
                settleOrPoll(server, intent, remote)?.let { return@withContext it }
            }
            val local = database.localAudioDao().state(intent.localAudioStateId)
                ?: return@withContext terminalFailure(intent, "LOCAL_AUDIO_MISSING")
            val sourceUri = local.contentUri.toUri()
            val digest = digestSource { open(sourceUri) }
            intent = intent.copy(
                declaredSha256 = digest.sha256,
                expectedSize = digest.size,
                state = "UPLOADING",
                attemptCount = intent.attemptCount + 1,
                lastErrorCode = null,
                updatedAtMs = now(),
            )
            intent = uploads.saveUploadProgress(intent)
            stopIfRequested(server, intent)?.let { return@withContext it }

            val remote = if (intent.serverUploadId == null) {
                create(server, intent)
            } else {
                server.vaultUploadStatus(intent.serverUploadId)
            }
            check(remote.expectedSize == digest.size && remote.offset in 0..digest.size) {
                "VAULT_UPLOAD_STATE_INVALID"
            }
            if (intent.serverUploadId != null) check(intent.serverUploadId == remote.uploadId) {
                "VAULT_UPLOAD_ID_CONFLICT"
            }
            intent = intent.copy(serverUploadId = remote.uploadId, remoteOffset = remote.offset, updatedAtMs = now())
            intent = uploads.saveUploadProgress(intent)
            stopIfRequested(server, intent)?.let { return@withContext it }
            settleOrPoll(server, intent, remote)?.let { return@withContext it }

            // Reserve only the byte transfer. Sealing and ingest polling need no transfer slot.
            val admission = if (remote.offset < digest.size) {
                val binding = listOf(user.value, device.value, settings.m5Binding?.bindingCommitId.orEmpty()).joinToString("/")
                try {
                    server.openUploadAdmission(applicationContext, binding, intentId, remote.uploadId) {
                        if (isStopped || runBlocking { dao.vaultUploadIntent(intentId) }?.state == "CANCEL_REQUESTED") {
                            throw UploadStopped()
                        }
                    }
                } catch (stopped: UploadStopped) {
                    val pending = dao.vaultUploadIntent(intentId) ?: return@withContext Result.success()
                    return@withContext stopIfRequested(server, pending) ?: Result.retry()
                }
            } else null
            admission.use { lease ->
                open(sourceUri).use { input ->
                    skipFully(input, remote.offset)
                    var offset = remote.offset
                    var chunkIndex = offset / CHUNK_BYTES
                    val buffer = ByteArray(CHUNK_BYTES)
                    while (offset < digest.size) {
                        val current = dao.vaultUploadIntent(intentId) ?: return@withContext Result.success()
                        stopIfRequested(server, current)?.let { return@withContext it }
                        val wanted = minOf(buffer.size.toLong(), digest.size - offset).toInt()
                        val count = readFullyOrEof(input, buffer, wanted)
                        check(count == wanted) { "VAULT_UPLOAD_SOURCE_CHANGED" }
                        val chunk = buffer.copyOf(count)
                        val next = try {
                            server.appendVaultUpload(remote.uploadId, offset, chunkIndex, chunk, lease)
                        } catch (_: IOException) {
                            val pending = dao.vaultUploadIntent(intentId) ?: return@withContext Result.success()
                            stopIfRequested(server, pending)?.let { return@withContext it }
                            val status = server.vaultUploadStatus(remote.uploadId)
                            validateRemote(pending, status)
                            settleOrPoll(server, pending, status)?.let { return@withContext it }
                            if (status.offset != offset) status.offset else {
                                // One bounded retry only after the server confirmed no progress.
                                val retry = dao.vaultUploadIntent(intentId) ?: return@withContext Result.success()
                                stopIfRequested(server, retry)?.let { return@withContext it }
                                server.appendVaultUpload(remote.uploadId, offset, chunkIndex, chunk, lease, freshConnection = true)
                            }
                        }
                        check(next == offset + count) { "VAULT_UPLOAD_OFFSET_INVALID" }
                        offset = next
                        chunkIndex += 1
                        intent = uploads.saveUploadProgress(intent.copy(remoteOffset = offset, updatedAtMs = now()))
                        stopIfRequested(server, intent)?.let { return@withContext it }
                    }
                    check(input.read() == -1) { "VAULT_UPLOAD_SOURCE_CHANGED" }
                }
            }
            val latest = dao.vaultUploadIntent(intentId) ?: return@withContext Result.success()
            stopIfRequested(server, latest)?.let { return@withContext it }
            val completed = server.completeVaultUpload(remote.uploadId)
            check(completed.offset == digest.size) { "VAULT_UPLOAD_INCOMPLETE" }
            settleOrPoll(server, intent, completed) ?: error("VAULT_UPLOAD_STATE_INVALID")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val code = serverWorkErrorCode(error)
            val current = dao.vaultUploadIntent(intentId) ?: intent
            if (current.state == "CANCEL_REQUESTED") {
                uploads.saveUploadProgress(current.copy(lastErrorCode = code, updatedAtMs = now()))
                return@withContext if (runAttemptCount >= MAX_RETRIES || terminalServerWorkError(code)) {
                    Result.failure()
                } else Result.retry()
            }
            if (runAttemptCount >= MAX_RETRIES || code in NON_RETRYABLE_ERRORS || terminalServerWorkError(code)) {
                terminalFailure(current, code)
            } else {
                uploads.saveUploadProgress(
                    current.copy(state = "RETRY", lastErrorCode = code, updatedAtMs = now()),
                )
                Result.retry()
            }
        }
    }

    private suspend fun stopIfRequested(server: ServerFeatureRepository, intent: VaultUploadIntentEntity): Result? =
        when {
            intent.state == "CANCEL_REQUESTED" -> cancel(server, intent)
            intent.isSettled() -> Result.success()
            else -> null
        }

    private suspend fun create(server: ServerFeatureRepository, intent: VaultUploadIntentEntity) =
        server.createVaultUpload(
            intent.serverRecordingId,
            intent.expectedSize,
            intent.declaredSha256,
            "android:${intent.uploadIntentId}:${intent.declaredSha256}",
        )

    private suspend fun cancel(server: ServerFeatureRepository, intent: VaultUploadIntentEntity): Result {
        var saved = intent
        // A dropped create response can leave the ID unknown. Resolve the same
        // idempotency key before deleting, without opening or sending the file.
        if (intent.serverUploadId == null && intent.attemptCount > 0 && intent.expectedSize > 0 &&
            intent.declaredSha256.any { it != '0' }
        ) {
            val remote = create(server, intent)
            saved = uploads.saveUploadProgress(intent.copy(serverUploadId = remote.uploadId, updatedAtMs = now()))
        }
        saved.serverUploadId?.let { id ->
            try {
                server.cancelVaultUpload(id)
            } catch (error: ServerFeatureHttpException) {
                if (error.status != 409) throw error
                val remote = server.vaultUploadStatus(id)
                validateRemote(saved, remote)
                return settleOrPoll(server, saved, remote) ?: throw error
            }
        }
        uploads.saveUploadProgress(saved.copy(state = "CANCELLED", lastErrorCode = null, updatedAtMs = now()))
        return Result.success()
    }

    private suspend fun terminalFailure(intent: VaultUploadIntentEntity, code: String): Result {
        uploads.saveUploadProgress(
            intent.copy(state = "FAILED", lastErrorCode = code, updatedAtMs = now()),
        )
        return Result.failure()
    }

    private fun validateRemote(
        intent: VaultUploadIntentEntity,
        remote: app.autplay.application.server.VaultUploadResult,
    ) {
        check(remote.uploadId == intent.serverUploadId) { "VAULT_UPLOAD_ID_CONFLICT" }
        check(intent.expectedSize > 0 && remote.expectedSize == intent.expectedSize) { "VAULT_UPLOAD_STATE_INVALID" }
        check(remote.offset in 0..remote.expectedSize) { "VAULT_UPLOAD_STATE_INVALID" }
    }

    private suspend fun settleOrPoll(
        server: ServerFeatureRepository,
        intent: VaultUploadIntentEntity,
        remote: app.autplay.application.server.VaultUploadResult,
    ): Result? {
        val state = remote.state.uppercase()
        val outcome = vaultUploadOutcome(state)
        if (outcome == VaultUploadOutcome.OPEN) return null
        // Ingest verifies the object. Publish the selected track before acknowledging success
        // locally so a lost publication reply retries the same upload, never its audio bytes.
        if (outcome == VaultUploadOutcome.SUCCESS) {
            val database = AutPlayRuntime.database(applicationContext)
            val latest = database.serverFeatureProjectionDao().vaultUploadIntent(intent.uploadIntentId)
                ?: return Result.success()
            val audio = database.localAudioDao().state(latest.localAudioStateId)
            val track = audio?.let { database.libraryDao().trackRef(it.localUserTrackRefId) }
            latest.manualPublicationRef(track)?.let { ref -> server.publishMusicUpload(ref, remote.uploadId) }
        }
        val paused = outcome == VaultUploadOutcome.POLL && runAttemptCount >= MAX_INGEST_POLLS
        val localState = if (paused) "INGEST_POLLING_PAUSED" else state
        val errorCode = when {
            paused -> "VAULT_INGEST_POLLING_PAUSED"
            outcome == VaultUploadOutcome.FAILURE -> "VAULT_INGEST_$state"
            else -> null
        }
        uploads.saveUploadProgress(
            intent.copy(
                serverUploadId = remote.uploadId,
                remoteOffset = remote.offset,
                expectedSize = remote.expectedSize,
                state = localState,
                lastErrorCode = errorCode,
                updatedAtMs = now(),
            ),
        )
        return when {
            paused || outcome == VaultUploadOutcome.SUCCESS -> Result.success()
            outcome == VaultUploadOutcome.FAILURE -> Result.failure()
            else -> Result.retry()
        }
    }

    private fun open(uri: Uri): InputStream = applicationContext.contentResolver.openInputStream(uri)
        ?: error("LOCAL_AUDIO_UNAVAILABLE")

    private fun digestSource(openSource: () -> InputStream): SourceDigest {
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        openSource().use { input ->
            val buffer = ByteArray(64 * 1_024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                size += count
                require(size <= MAX_UPLOAD_BYTES) { "VAULT_UPLOAD_TOO_LARGE" }
                digest.update(buffer, 0, count)
            }
        }
        require(size > 0) { "VAULT_UPLOAD_EMPTY" }
        return SourceDigest(size, digest.digest().joinToString("") { "%02x".format(it) })
    }

    private fun skipFully(input: InputStream, count: Long) {
        var remaining = count
        while (remaining > 0) {
            val skipped = input.skip(remaining)
            if (skipped > 0) remaining -= skipped else {
                check(input.read() >= 0) { "VAULT_UPLOAD_SOURCE_CHANGED" }
                remaining -= 1
            }
        }
    }

    private fun readFullyOrEof(input: InputStream, buffer: ByteArray, length: Int): Int {
        var total = 0
        while (total < length) {
            val count = input.read(buffer, total, length - total)
            if (count < 0) break
            total += count
        }
        return total
    }

    private fun now(): Long = System.currentTimeMillis()
    private data class SourceDigest(val size: Long, val sha256: String)

    companion object {
        const val KEY_INTENT_ID = "vault_upload_intent_id"
        private const val CHUNK_BYTES = 1 * 1_024 * 1_024
        private const val MAX_RETRIES = 5
        private const val MAX_INGEST_POLLS = 12
        private const val MAX_UPLOAD_BYTES = 2L * 1_024 * 1_024 * 1_024
        private val NON_RETRYABLE_ERRORS = setOf(
            "LOCAL_AUDIO_MISSING", "LOCAL_AUDIO_UNAVAILABLE", "VAULT_UPLOAD_EMPTY", "VAULT_UPLOAD_TOO_LARGE",
            "VAULT_UPLOAD_SOURCE_CHANGED", "VAULT_UPLOAD_STATE_INVALID", "VAULT_UPLOAD_ID_CONFLICT",
        )
    }
}

internal fun VaultUploadIntentEntity.manualPublicationRef(track: UserTrackRefEntity?): String? {
    if (state == "CANCEL_REQUESTED" || isSettled() || track == null || track.deletedAtMs != null) return null
    if (track.serverProfileId != serverProfileId || track.serverRecordingId != serverRecordingId) return null
    // Operation-scoped imports are published by PhoneVaultUploadWorker after the transfer.
    if (uploadIntentId != vaultUploadIntentId(serverProfileId, localAudioStateId, serverRecordingId)) return null
    return track.serverUserTrackRefId
}

internal enum class VaultUploadOutcome { OPEN, POLL, SUCCESS, FAILURE }

internal fun vaultUploadOutcome(serverState: String): VaultUploadOutcome = when (serverState.uppercase()) {
    "OPEN" -> VaultUploadOutcome.OPEN
    "SEALED", "PROCESSING", "COMMIT_PREPARED" -> VaultUploadOutcome.POLL
    "COMMITTED", "REUSED" -> VaultUploadOutcome.SUCCESS
    "QUARANTINED", "FAILED", "CANCELLED", "EXPIRED" -> VaultUploadOutcome.FAILURE
    else -> throw IllegalStateException("VAULT_UPLOAD_STATE_INVALID")
}

object VaultUploadWorkScheduler {
    fun enqueue(context: Context, intentId: String) {
        val request = OneTimeWorkRequestBuilder<VaultUploadWorker>()
            .setInputData(Data.Builder().putString(VaultUploadWorker.KEY_INTENT_ID, intentId).build())
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, Duration.ofSeconds(30))
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            "vault-upload-$intentId",
            ExistingWorkPolicy.KEEP,
            request,
        )
    }
}
