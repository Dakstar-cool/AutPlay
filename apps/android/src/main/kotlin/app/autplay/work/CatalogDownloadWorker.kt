package app.autplay.work

import android.content.Context
import android.os.SystemClock
import androidx.work.*
import app.autplay.application.download.DownloadIntentRepository
import app.autplay.application.server.ServerFeatureRepository
import app.autplay.application.server.localTarget
import app.autplay.domain.LocalId
import app.autplay.download.DownloadStorageClass
import app.autplay.download.CollectionDownloadStore
import app.autplay.AutPlayRuntime
import app.autplay.application.server.ServerFeatureHttpException
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.settings.applicationNonSecretSettingsStore
import java.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class CatalogDownloadWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    private val batches = CollectionDownloadStore(context)
    override suspend fun doWork(): Result {
        val settings = applicationNonSecretSettingsStore(applicationContext).settings.first()
        val profile = settings.activeServerProfileId ?: return Result.failure()
        val user = settings.activeUserId ?: return Result.failure()
        val device = settings.deviceId ?: return Result.failure()
        if (profile.value != inputData.getString("profile") || user.value != inputData.getString("user")) return Result.failure()
        val operation = inputData.getString("operation") ?: return Result.failure()
        val kind = inputData.getString("kind") ?: return Result.failure()
        val id = inputData.getString("id") ?: return Result.failure()
        val start = inputData.getBoolean("start", false)
        val vaultStage = kind == "artist" || inputData.getBoolean("vaultStage", false)
        var advances = 0
        var lastProgress: CatalogDownloadProgress? = null
        return try {
            val binding = ClientEventBinding(user, device, profile)
            val localCollection = kind in setOf("playlist", "library_release", "library_track")
            if (localCollection && !vaultStage) return downloadLibrary(binding, operation)
            if (kind == "library_phone") {
                val vault = batches.result(id) ?: return Result.failure()
                val ordered = batches.requestedInOrder(id).filter { it in vault.refs }
                return downloadLibrary(binding, operation, ordered, vault.unavailable)
            }
            val server = AutPlayRuntime.serverFeatures(applicationContext, binding)
            if (localCollection) return saveLibraryToVault(binding, server, operation)
            if (kind == "catalog_phone") {
                checkBinding(binding)
                val summary = CatalogDownloadProgress.from(server.catalogDownload(id, "status"))
                if (summary?.phase != "complete") {
                    return Result.failure(workDataOf("error" to "catalog_download_incomplete"))
                }
                return downloadFiles(binding, server, id, summary.unavailable, resultOperation = operation)
            }
            if (kind == "library_artist") return Result.failure()
            val observeOnly = inputData.getBoolean("observeCancellation", false) ||
                (kind == "artist" && batches.artistPhase(operation) == "cancelling")
            var state = try {
                server.catalogDownload(operation, "status")
            } catch (failure: ServerFeatureHttpException) {
                if (observeOnly || failure.errorCode != "catalog_download_missing") throw failure
                val name = inputData.getString("artist_name")
                val target = if (name == null) id else {
                    val ranking = server.artistRanking(id, name, inputData.getString("country"), inputData.getString("note"))
                    ranking["artist_mbid"]?.jsonPrimitive?.contentOrNull
                        ?: return Result.failure(workDataOf("error" to "catalog_artist_unresolved"))
                }
                checkBinding(binding)
                server.catalogDownloadPreview(operation, kind, target, inputData.getBoolean("alternatives", false),
                    deepCheck = inputData.getBoolean("deepCheck", false))
            }
            val startedAt = SystemClock.elapsedRealtime()
            while (advances < 45 && SystemClock.elapsedRealtime() - startedAt < 360_000L) {
                val progress = CatalogDownloadProgress.from(state)
                if (progress != null && progress != lastProgress) {
                    if (start && progress.phase !in setOf("complete", "cancelled")) {
                        batches.rememberProgress(operation, progress.checkpoint())
                    }
                    setProgress(progress.asData())
                    lastProgress = progress
                }
                val phase = state["phase"]?.jsonPrimitive?.content
                if (phase == "paused" || phase == "cancelled") {
                    if (kind == "artist") batches.setArtistPhase(operation, phase)
                    return Result.success(progress?.asData() ?: Data.EMPTY)
                }
                if (phase == "cancelling" || observeOnly) {
                    if (kind == "artist") batches.setArtistPhase(operation, "cancelling")
                    return continueOperation(operation, start, progress, delaySeconds = 30)
                }
                val retryAfter = progress?.retryAfterSeconds ?: 0
                if (retryAfter > 15) return continueOperation(operation, start, lastProgress, retryAfter.toLong())
                if (retryAfter > 0) delay(retryAfter * 1_000L)
                when (phase) {
                    "preview" -> {
                        if (!start) return Result.success()
                        checkBinding(binding)
                        state = server.catalogDownload(operation, "start")
                        continue
                    }
                    "complete" -> {
                        if (start) {
                            val summary = requireNotNull(progress)
                            val result = if (vaultStage) {
                                batches.finish(operation, emptySet(), summary.saved, summary.unavailable, vaultStage = true)
                                if (summary.saved > 0 && batches.phoneRequested(operation)) {
                                    enqueuePhone(applicationContext, profile.value, user.value, operation, catalogue = true).await()
                                }
                                Result.success(summary.asData())
                            } else downloadFiles(binding, server, operation, summary.unavailable)
                            AutPlayRuntime.database(applicationContext).catalogProjectionDao()
                                .expireVaultPages(profile.value, "${user.value}:RELEASE:")
                            AutPlayRuntime.syncScheduler(applicationContext).enqueue(DeferredWorkRequest(
                                DeferredWorkKind.SYNC, DeferredWorkSubject.Device(device), profile))
                            return result
                        }
                        return Result.success()
                    }
                    "downloading" -> if (retryAfter == 0 && state["counts"]?.jsonObject?.get("available")?.jsonPrimitive?.int == 0) delay(4_000)
                }
                if (applicationNonSecretSettingsStore(applicationContext).settings.first().let {
                    it.activeServerProfileId != profile || it.activeUserId != user || it.deviceId != device
                }) return Result.failure()
                state = server.catalogDownload(operation, "advance")
                advances++
            }
            continueOperation(operation, start, lastProgress)
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (error: ServerFeatureHttpException) {
            val retryable = error.retryable ?: (error.status == 429 || error.status >= 500)
            when {
                !retryable -> Result.failure(workDataOf("error" to error.errorCode))
                error.status == 429 -> continueOperation(operation, start, lastProgress,
                    ((error.retryAfterMs ?: 60_000) + 999) / 1_000, error.errorCode)
                advances > 0 -> continueOperation(operation, start, lastProgress, 30)
                runAttemptCount < 8 -> Result.retry()
                else -> Result.failure(workDataOf("error" to (error.errorCode ?: "UNAVAILABLE")))
            }
        } catch (_: java.io.IOException) {
            when {
                advances > 0 -> continueOperation(operation, start, lastProgress, delaySeconds = 30)
                runAttemptCount < 8 -> Result.retry()
                else -> Result.failure(workDataOf("error" to "UNAVAILABLE"))
            }
        }
    }

    private suspend fun continueOperation(
        operation: String, start: Boolean, progress: CatalogDownloadProgress?, delaySeconds: Long = 0,
        waitReason: String? = progress?.waitReason,
    ): Result {
        val manager = WorkManager.getInstance(applicationContext)
        val name = workName(operation, start)
        // A stopped worker can replay after its successor was already committed.
        if (manager.getWorkInfosForUniqueWorkFlow(name).first().none { it.state == WorkInfo.State.BLOCKED }) {
            val next = request(inputData).setInitialDelay(Duration.ofSeconds(delaySeconds))
            if (delaySeconds > 0) {
                val reason = waitReason?.takeIf { it.length in 1..128 } ?: CatalogDownloadProgress.GENERIC_WAIT
                next.addTag(CatalogDownloadProgress.WAIT_TAG + reason)
            }
            manager.enqueueUniqueWork(name, ExistingWorkPolicy.APPEND_OR_REPLACE, next.build()).await()
        }
        return Result.success(progress?.asData() ?: Data.EMPTY)
    }

    private suspend fun checkBinding(binding: ClientEventBinding) {
        val active = applicationNonSecretSettingsStore(applicationContext).settings.first()
        check(active.activeServerProfileId == binding.serverProfileId && active.activeUserId == binding.userId &&
            active.deviceId == binding.deviceId) { "DOWNLOAD_PROFILE_MISMATCH" }
    }

    private suspend fun saveLibraryToVault(
        binding: ClientEventBinding,
        server: ServerFeatureRepository,
        operation: String,
    ): Result {
        val database = AutPlayRuntime.database(applicationContext)
        val manager = WorkManager.getInstance(applicationContext)
        val profile = binding.serverProfileId.value
        val requested = batches.requestedInOrder(operation)
        val saved = linkedSetOf<String>()
        var waiting = 0
        val alreadyRequested = batches.uploadsRequested(operation)
        for (page in requested.chunked(500)) {
            val owned = database.libraryDao().trackRefs(page, page.size)
                .filter { it.serverProfileId == profile && it.deletedAtMs == null }
                .associateBy { it.localUserTrackRefId }
            for (ref in page.mapNotNull(owned::get)) {
                checkBinding(binding)
                val inVault = ref.serverUserTrackRefId?.let { id ->
                    try {
                        server.playbackVariantId(id) != null
                    } catch (failure: ServerFeatureHttpException) {
                        if (failure.status != 404 && failure.status != 410) throw failure
                        false
                    }
                } ?: false
                if (inVault) {
                    saved += ref.localUserTrackRefId
                    continue
                }
                val audio = database.localAudioDao().statesForPlayback(ref.localUserTrackRefId, 20).firstOrNull {
                    it.status == "AVAILABLE" && (it.persistedUriPermission || it.contentUri.startsWith("content://media/"))
                } ?: continue
                val name = PhoneVaultUploadWork.name(audio.localAudioStateId, profile)
                val work = manager.getWorkInfosForUniqueWorkFlow(name).first()
                if (work.any { !it.state.isFinished }) {
                    batches.rememberUploadRequest(operation, audio.localAudioStateId)
                    waiting++
                } else if (audio.localAudioStateId !in alreadyRequested) {
                    PhoneVaultUploadWork.enqueue(applicationContext, audio.localAudioStateId, profile, binding.userId.value).await()
                    batches.rememberUploadRequest(operation, audio.localAudioStateId)
                    waiting++
                }
            }
        }
        val total = requested.size + batches.missing(operation)
        setProgress(CatalogDownloadProgress("downloading", total, waiting, saved.size,
            (total - saved.size - waiting).coerceAtLeast(0)).asData())
        if (waiting > 0 && runAttemptCount < 60) return Result.retry()
        batches.finish(operation, saved, saved.size, total - saved.size, vaultStage = true)
        if (saved.isNotEmpty() && batches.phoneRequested(operation)) {
            enqueuePhone(applicationContext, profile, binding.userId.value, operation, catalogue = false).await()
        }
        return Result.success()
    }

    private suspend fun downloadLibrary(
        binding: ClientEventBinding,
        operation: String,
        requested: List<String> = batches.requestedInOrder(operation),
        initialUnavailable: Int = batches.missing(operation),
    ): Result {
        val db = AutPlayRuntime.database(applicationContext)
        val repository = DownloadIntentRepository(applicationContext, db)
        val admitted = mutableSetOf<String>()
        val profile = binding.serverProfileId.value
        for (page in requested.chunked(500)) {
            val offline = db.searchDao().offlineTrackIds(profile, page, permanentOnly = true).first().toSet()
            val owned = db.libraryDao().trackRefs(page, page.size)
                .filter { it.serverProfileId == profile && it.deletedAtMs == null }
                .mapTo(mutableSetOf()) { it.localUserTrackRefId }
            for (ref in page) {
                if (ref !in owned) continue
                checkBinding(binding)
                if (ref !in offline) {
                    try {
                        repository.requestPreferredVaultDownload(LocalId(ref), binding.serverProfileId,
                            DownloadStorageClass.USER_DOWNLOAD, System.currentTimeMillis())
                    } catch (e: ServerFeatureHttpException) {
                        if (e.status != 404 && e.status != 410) throw e
                        continue
                    } catch (e: IllegalStateException) {
                        if (e.message != "VAULT_VARIANT_UNKNOWN") throw e
                        continue
                    }
                }
                admitted += ref
            }
        }
        batches.finish(operation, admitted, 0, initialUnavailable + requested.size - admitted.size)
        return Result.success()
    }

    private suspend fun downloadFiles(
        binding: ClientEventBinding,
        server: ServerFeatureRepository,
        operation: String,
        serverUnavailable: Int,
        resultOperation: String = operation,
    ): Result {
        val db = AutPlayRuntime.database(applicationContext)
        val downloads = DownloadIntentRepository(applicationContext, db)
        var offset = 0
        var submitted = 0
        val refs = mutableSetOf<String>()
        var unavailable = 0
        do {
            val page = server.catalogDownloadFiles(operation, offset)
            unavailable += page.unavailable
            for ((reference, variant) in page.files) {
                checkBinding(binding)
                val local = reference.localTarget(db, binding.serverProfileId.value)
                if (db.searchDao().offlineTrackIds(binding.serverProfileId.value, listOf(local), permanentOnly = true).first().isEmpty()) {
                    downloads.requestVaultDownload(LocalId(local), binding.serverProfileId, variant,
                        DownloadStorageClass.USER_DOWNLOAD, System.currentTimeMillis())
                }
                submitted++
                refs += local
            }
            offset = page.nextOffset ?: break
        } while (true)
        batches.finish(resultOperation, refs, 0, unavailable + serverUnavailable)
        return Result.success(workDataOf("submitted" to submitted, "unavailable" to unavailable))
    }

    companion object {
        internal fun workName(operation: String, start: Boolean) = "catalog-download:$operation:$start"

        private fun request(data: Data) = OneTimeWorkRequestBuilder<CatalogDownloadWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(data)
            .setBackoffCriteria(BackoffPolicy.LINEAR, Duration.ofSeconds(30))

        internal fun observeCancellation(context: Context, profile: String, user: String,
                                         operation: String, artist: String): Operation {
            val data = workDataOf("profile" to profile, "user" to user, "operation" to operation,
                "kind" to "artist", "id" to artist, "start" to true, "observeCancellation" to true)
            return WorkManager.getInstance(context).enqueueUniqueWork(workName(operation, true),
                ExistingWorkPolicy.REPLACE, request(data).build())
        }

        internal fun enqueuePhone(context: Context, profile: String, user: String, vaultOperation: String, catalogue: Boolean): Operation {
            val operation = CollectionDownloadStore(context).phoneOperation(vaultOperation)
            val kind = if (catalogue) "catalog_phone" else "library_phone"
            return enqueue(context, profile, user, operation, kind, vaultOperation, alternatives = false, start = true)
        }

        fun enqueue(context: Context, profile: String, user: String, operation: String, kind: String, id: String,
                    alternatives: Boolean, start: Boolean, resolveArtist: app.autplay.application.artist.ArtistSummary? = null,
                    vaultStage: Boolean = false, deepCheck: Boolean = false): Operation {
            val data = workDataOf("profile" to profile, "user" to user, "operation" to operation,
                "kind" to kind, "id" to id, "alternatives" to alternatives, "start" to start, "vaultStage" to vaultStage,
                "deepCheck" to deepCheck, "artist_name" to resolveArtist?.name, "country" to resolveArtist?.countryCode, "note" to resolveArtist?.disambiguation)
            val manager = WorkManager.getInstance(context)
            val download = manager.enqueueUniqueWork(workName(operation, start), ExistingWorkPolicy.KEEP, request(data).build())
            if (start && kind == "artist") {
                val portrait = OneTimeWorkRequestBuilder<ArtistPortraitWorker>()
                    .setInputData(data)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .build()
                manager.enqueueUniqueWork("autplay-artist-portrait-$profile-$user-$id", ExistingWorkPolicy.KEEP, portrait)
            }
            return download
        }
    }
}
