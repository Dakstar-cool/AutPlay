package app.autplay.application.server

import androidx.room3.withWriteTransaction
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.RecommendationResponseSnapshotEntity
import app.autplay.data.local.entity.RemoteImportJobProjectionEntity
import app.autplay.data.local.entity.VaultUploadIntentEntity
import app.autplay.domain.ServerProfileId
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.flow.Flow

/** Durable references/status only; server response bodies and source URIs are not duplicated here. */
class ServerFeatureStateRepository(private val database: AutPlayDatabase) {
    private val dao = database.serverFeatureProjectionDao()

    fun observeRemoteImports(profileId: ServerProfileId, limit: Int = 20): Flow<List<RemoteImportJobProjectionEntity>> {
        require(limit in 1..100)
        return dao.observeRemoteImportJobs(profileId.value, limit)
    }

    fun observeVaultUploads(profileId: ServerProfileId, limit: Int = 20): Flow<List<VaultUploadIntentEntity>> {
        require(limit in 1..100)
        return dao.observeVaultUploadIntents(profileId.value, limit)
    }

    suspend fun recordImportStart(
        profileId: ServerProfileId,
        start: RemoteImportStart,
        nowMs: Long,
    ) {
        dao.upsertRemoteImportJob(pendingImport(profileId, start.importJobId, start.deliveryJobId, nowMs))
    }

    /** A replay of a saved collection must preserve any import report already read by the worker. */
    internal suspend fun rememberCollectionImport(profileId: ServerProfileId, importJobId: String, nowMs: Long) {
        dao.insertRemoteImportJobIfMissing(pendingImport(profileId, importJobId, null, nowMs))
    }

    private fun pendingImport(
        profileId: ServerProfileId,
        importJobId: String,
        deliveryJobId: String?,
        nowMs: Long,
    ): RemoteImportJobProjectionEntity = RemoteImportJobProjectionEntity(
        serverProfileId = profileId.value,
        importJobId = importJobId,
        deliveryJobId = deliveryJobId,
        state = "ACCEPTED",
        progressCurrent = 0,
        progressTotal = 0,
        reviewRequiredCount = 0,
        resolvedCount = 0,
        noMatchCount = 0,
        unresolvedCount = 0,
        failedCount = 0,
        lastErrorCode = null,
        updatedAtMs = nowMs,
    )

    suspend fun recordImportReport(
        profileId: ServerProfileId,
        report: RemoteImportReport,
        nowMs: Long,
    ) {
        val current = dao.remoteImportJob(profileId.value, report.importJobId)
        val counts = report.counts.mapKeys { (key, _) -> key.uppercase() }
        dao.upsertRemoteImportJob(
            RemoteImportJobProjectionEntity(
                serverProfileId = profileId.value,
                importJobId = report.importJobId,
                deliveryJobId = current?.deliveryJobId,
                state = report.state,
                progressCurrent = report.progressCurrent,
                progressTotal = report.progressTotal,
                reviewRequiredCount = counts["REVIEW_REQUIRED"] ?: 0,
                resolvedCount = (counts["AUTO_MATCH"] ?: 0) + (counts["MANUAL_MATCH"] ?: 0),
                noMatchCount = (counts["NO_MATCH"] ?: 0) + (counts["DEFERRED_EVIDENCE"] ?: 0),
                unresolvedCount = counts["MANUAL_UNRESOLVED"] ?: 0,
                failedCount = (counts["REJECTED"] ?: 0) + (counts["FAILED"] ?: 0),
                lastErrorCode = report.entries.firstNotNullOfOrNull(RemoteImportEntry::errorCode),
                updatedAtMs = nowMs,
            ),
        )
    }

    suspend fun enqueueVaultUpload(
        profileId: ServerProfileId,
        localAudioStateId: String,
        serverRecordingId: String,
        knownSha256: ByteArray?,
        knownSize: Long?,
        nowMs: Long,
        operationId: String? = null,
    ): VaultUploadIntentEntity = database.withWriteTransaction {
        val intentId = vaultUploadIntentId(profileId.value, localAudioStateId, serverRecordingId, operationId)
        dao.vaultUploadIntent(intentId)?.let { return@withWriteTransaction it }
        val row = VaultUploadIntentEntity(
            uploadIntentId = intentId,
            serverProfileId = profileId.value,
            localAudioStateId = localAudioStateId,
            serverRecordingId = serverRecordingId,
            declaredSha256 = knownSha256?.toHex() ?: ZERO_SHA256,
            expectedSize = knownSize ?: 0L,
            serverUploadId = null,
            remoteOffset = 0,
            state = "QUEUED",
            attemptCount = 0,
            lastErrorCode = null,
            createdAtMs = nowMs,
            updatedAtMs = nowMs,
        )
        dao.upsertVaultUploadIntent(row)
        row
    }

    suspend fun cancelVaultUpload(intentId: String, nowMs: Long): VaultUploadIntentEntity? =
        database.withWriteTransaction {
            val current = dao.vaultUploadIntent(intentId) ?: return@withWriteTransaction null
            if (current.isSettled() || current.state == "CANCEL_REQUESTED") return@withWriteTransaction current
            val updated = current.copy(state = "CANCEL_REQUESTED", updatedAtMs = nowMs)
            dao.upsertVaultUploadIntent(updated)
            updated
        }

    /** A reply to an in-flight request may carry a new upload ID even after the user cancelled. */
    internal suspend fun saveUploadProgress(update: VaultUploadIntentEntity): VaultUploadIntentEntity =
        database.withWriteTransaction {
            val current = checkNotNull(dao.vaultUploadIntent(update.uploadIntentId))
            val saved = current.mergeUploadProgress(update)
            if (saved != current) dao.upsertVaultUploadIntent(saved)
            saved
        }

    suspend fun recordRecommendation(
        profileId: ServerProfileId,
        result: ServerRecommendationResult,
        nowMs: Long,
    ) {
        val stable = buildString {
            append(result.requestId).append('\n').append(result.replay)
            result.items.forEach { item ->
                append('\n').append(item.recordingId).append(':').append(item.sourceRank)
                    .append(':').append(item.score).append(':').append(item.reasonCode).append(':').append(item.section)
            }
        }.toByteArray(StandardCharsets.UTF_8)
        dao.upsertRecommendationResponseSnapshot(
            RecommendationResponseSnapshotEntity(
                serverProfileId = profileId.value,
                recommendationRequestId = result.requestId,
                replay = result.replay,
                itemCount = result.items.size,
                responseSha256 = MessageDigest.getInstance("SHA-256").digest(stable).toHex(),
                receivedAtMs = nowMs,
            ),
        )
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private companion object {
        const val ZERO_SHA256 = "0000000000000000000000000000000000000000000000000000000000000000"
    }
}

internal fun vaultUploadIntentId(
    profile: String,
    audio: String,
    recording: String,
    operation: String? = null,
): String {
    val key = "vault-upload:$profile:$audio:$recording" + (operation?.let { ":$it" } ?: "")
    return UUID.nameUUIDFromBytes(key.toByteArray(StandardCharsets.UTF_8)).toString()
}

private val finishedUploads = setOf(
    "COMMITTED", "REUSED", "QUARANTINED", "FAILED", "CANCELLED", "EXPIRED", "INGEST_POLLING_PAUSED",
)

internal fun VaultUploadIntentEntity.isSettled(): Boolean = state in finishedUploads

internal fun VaultUploadIntentEntity.mergeUploadProgress(update: VaultUploadIntentEntity): VaultUploadIntentEntity {
    require(uploadIntentId == update.uploadIntentId)
    if (isSettled()) return this
    if (state != "CANCEL_REQUESTED" || update.isSettled()) return update
    return copy(
        serverUploadId = update.serverUploadId ?: serverUploadId,
        remoteOffset = maxOf(remoteOffset, update.remoteOffset),
        lastErrorCode = update.lastErrorCode,
        updatedAtMs = maxOf(updatedAtMs, update.updatedAtMs),
    )
}
