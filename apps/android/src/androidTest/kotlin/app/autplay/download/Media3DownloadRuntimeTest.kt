package app.autplay.download

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.offline.DefaultDownloadIndex
import androidx.media3.exoplayer.offline.DefaultDownloaderFactory
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.DownloadService
import androidx.media3.exoplayer.scheduler.PlatformScheduler
import androidx.media3.exoplayer.scheduler.Requirements
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.AutPlayRuntime
import app.autplay.data.local.entity.DownloadIntentEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@UnstableApi
@RunWith(AndroidJUnit4::class)
class Media3DownloadRuntimeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test fun interruptedProgressiveDownloadResumesFromCachedRangeAndCompletes() {
        val directory = File(context.cacheDir, "p08-download-${System.nanoTime()}").apply { mkdirs() }
        val databaseProvider = StandaloneDatabaseProvider(context)
        val cache = SimpleCache(directory, NoOpCacheEvictor(), databaseProvider)
        val sourceFactory = InterruptingDataSourceFactory(ByteArray(64 * 1024) { (it % 251).toByte() })
        val executor = Executors.newFixedThreadPool(2)
        val manager = onMain {
            DownloadManager(context, databaseProvider, cache, sourceFactory, executor).apply {
                setRequirements(Requirements(0))
            }
        }
        val cacheKey = "range-resume-${UUID.randomUUID()}"
        val terminal = CountDownLatch(1)
        val result = AtomicReference<Download>()
        onMain {
            manager.addListener(object : DownloadManager.Listener {
                override fun onDownloadChanged(manager: DownloadManager, download: Download, finalException: Exception?) {
                    if (download.state == Download.STATE_COMPLETED || download.state == Download.STATE_FAILED) {
                        result.set(download)
                        terminal.countDown()
                    }
                }
            })
        }
        try {
            onMain {
                manager.addDownload(
                    DownloadRequest.Builder(cacheKey, Uri.parse("test://audio/range-resume"))
                        .setMimeType(MimeTypes.AUDIO_MPEG)
                        .setCustomCacheKey(cacheKey)
                        .build(),
                )
                manager.resumeDownloads()
            }
            assertTrue("Media3 download did not terminate", terminal.await(30, TimeUnit.SECONDS))
            assertEquals(Download.STATE_COMPLETED, result.get().state)
            assertTrue("Expected a resumed non-zero range", sourceFactory.openedAtNonZeroPosition)
            assertEquals(sourceFactory.payloadSize.toLong(), cache.getCachedBytes(cacheKey, 0, sourceFactory.payloadSize.toLong()))
        } finally {
            onMain { manager.release() }
            executor.shutdownNow()
            cache.release()
            databaseProvider.close()
            directory.deleteRecursively()
        }
    }

    @Test fun productionDownloadRuntimeIsSingletonAndBackgroundServiceIsRegistered() {
        val first = MediaDownloadComponents.get(context)
        val second = MediaDownloadComponents.get(context)
        assertSame(first.downloadManager, second.downloadManager)
        assertSame(first.downloadCache, second.downloadCache)
        val service = context.packageManager.getServiceInfo(
            ComponentName(context, AutPlayDownloadService::class.java),
            0,
        )
        assertNotNull(service)
        assertTrue(service.enabled)
        val schedulerService = context.packageManager.getServiceInfo(
            ComponentName(context, PlatformScheduler.PlatformSchedulerService::class.java),
            0,
        )
        assertTrue(schedulerService.enabled)
        assertTrue(schedulerService.exported)
        assertEquals("android.permission.BIND_JOB_SERVICE", schedulerService.permission)
        assertTrue(
            context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
                .requestedPermissions.orEmpty()
                .contains(android.Manifest.permission.RECEIVE_BOOT_COMPLETED),
        )
    }

    @Test fun realDownloadServiceReconcilesCompletionAfterServiceRecreation() =
        verifyServiceRecovery(missingAdd = false)

    @Test fun serviceStartupRestoresRequestedRoomIntentWithoutAddCommand() =
        verifyServiceRecovery(missingAdd = true)

    @Test fun serviceStartupRestoresPausedRoomIntentWithoutStartingTheTransfer() =
        verifyServiceRecovery(missingAdd = true, paused = true)

    private fun verifyServiceRecovery(missingAdd: Boolean, paused: Boolean = false) = runBlocking<Unit> {
        stopDownloadServiceAndClearHelper()
        val directory = File(context.cacheDir, "p08-service-download-${System.nanoTime()}").apply { mkdirs() }
        val databaseProvider = StandaloneDatabaseProvider(context)
        val cache = SimpleCache(directory, NoOpCacheEvictor(), databaseProvider)
        val sourceFactory = InterruptingDataSourceFactory(ByteArray(64 * 1024) { (it % 239).toByte() })
        val executor = Executors.newFixedThreadPool(2)
        val recoveryIndex = if (missingAdd) DefaultDownloadIndex(databaseProvider, "TestServiceRequested") else null
        val manager = onMain {
            val downloads = if (recoveryIndex == null) {
                DownloadManager(context, databaseProvider, cache, sourceFactory, executor)
            } else {
                val factory = CacheDataSource.Factory().setCache(cache).setUpstreamDataSourceFactory(sourceFactory)
                DownloadManager(context, recoveryIndex, DefaultDownloaderFactory(factory, executor))
            }
            downloads.apply {
                maxParallelDownloads = 1
                setRequirements(Requirements(0))
            }
        }
        val streamDirectory = File(context.cacheDir, "p08-service-stream-${System.nanoTime()}").apply { mkdirs() }
        val streamCache = SimpleCache(streamDirectory, NoOpCacheEvictor(), databaseProvider)
        val replacement = MediaDownloadComponents.State(databaseProvider, cache, streamCache, manager, executor)
        val previous = MediaDownloadComponents.replaceForTests(replacement)
        val database = AutPlayRuntime.database(context)
        val trackId = UUID.randomUUID().toString()
        val intentId = UUID.randomUUID().toString()
        database.libraryDao().upsertTrackRef(track(trackId))
        database.localAudioDao().upsertDownloadIntent(
            DownloadIntentEntity(
                downloadIntentId = intentId,
                localUserTrackRefId = trackId,
                serverAudioVariantId = UUID.randomUUID().toString(),
                media3DownloadId = intentId,
                desiredStorageClass = "PROACTIVE_CACHE",
                qualityPolicy = "DIRECT_ORIGINAL",
                sourcePolicy = "VAULT_ONLY",
                state = if (paused) "PAUSED" else "REQUESTED",
                failureCode = null,
                createdAtMs = 1,
                updatedAtMs = 1,
                completedAtMs = null,
                serverProfileId = UUID.randomUUID().toString(),
                lastAccessedAtMs = null,
            ),
        )
        val terminal = CountDownLatch(1)
        onMain {
            manager.addListener(object : DownloadManager.Listener {
                override fun onDownloadChanged(manager: DownloadManager, download: Download, finalException: Exception?) {
                    if (download.request.id == intentId && download.state == Download.STATE_COMPLETED) {
                        terminal.countDown()
                    }
                }
            })
        }
        try {
            if (recoveryIndex != null) {
                // Simulate process death after the Room write but before dispatching ADD.
                await("empty Media3 index initialization") { onMain { manager.isInitialized } }
                recoveryIndex.getDownloads().use { assertTrue("expected an empty index", !it.moveToNext()) }
                assertEquals(if (paused) "PAUSED" else "REQUESTED", database.localAudioDao().downloadIntent(intentId)?.state)
            } else {
                val request = DownloadRequest.Builder(intentId, Uri.parse("test://audio/service"))
                    .setMimeType(MimeTypes.AUDIO_MPEG)
                    .setCustomCacheKey(intentId)
                    .build()
                DownloadService.sendAddDownload(context, AutPlayDownloadService::class.java, request, false)
                assertTrue("expected injected interruption", sourceFactory.interrupted.await(10, TimeUnit.SECONDS))
                stopDownloadServiceAndClearHelper()
            }
            // This is the public Media3 service command path used after a service/process restart.
            // The test never resumes the DownloadManager directly or completes the download itself.
            DownloadService.sendResumeDownloads(context, AutPlayDownloadService::class.java, false)
            if (paused) {
                val index = requireNotNull(recoveryIndex)
                await("restored paused download") { index.getDownload(intentId)?.state == Download.STATE_STOPPED }
                val restored = requireNotNull(index.getDownload(intentId))
                assertTrue(restored.stopReason != Download.STOP_REASON_NONE)
                assertEquals(0L, restored.bytesDownloaded)
                assertEquals(1L, sourceFactory.interrupted.count)
                assertEquals("PAUSED", database.localAudioDao().downloadIntent(intentId)?.state)
                return@runBlocking
            }
            assertTrue("download did not resume through DownloadService", terminal.await(30, TimeUnit.SECONDS))
            await("Room completion reconciliation") {
                runBlocking { database.localAudioDao().downloadIntent(intentId)?.state == "COMPLETED" }
            }
            assertEquals("COMPLETED", database.localAudioDao().downloadIntent(intentId)?.state)
            if (recoveryIndex != null) {
                val recovered = requireNotNull(recoveryIndex.getDownload(intentId))
                val row = requireNotNull(database.localAudioDao().downloadIntent(intentId))
                assertEquals(Download.STATE_COMPLETED, recovered.state)
                assertEquals(row.serverProfileId, recovered.request.uri.authority)
                assertEquals(row.serverAudioVariantId, recovered.request.uri.lastPathSegment)
                assertEquals(sourceFactory.payloadSize.toLong(), recovered.bytesDownloaded)
            }
        } finally {
            stopDownloadServiceAndClearHelper()
            MediaDownloadComponents.replaceForTests(previous)
            onMain { manager.release() }
            recoveryIndex?.removeDownload(intentId)
            if (paused) {
                val row = requireNotNull(database.localAudioDao().downloadIntent(intentId))
                database.localAudioDao().upsertDownloadIntent(row.copy(state = "CANCELLED", failureCode = "CANCELED"))
            }
            executor.shutdownNow()
            streamCache.release()
            cache.release()
            databaseProvider.close()
            streamDirectory.deleteRecursively()
            directory.deleteRecursively()
        }
    }

    @Test fun repeatedRequestBeforeFirstCallbackDoesNotRestartMedia3() = runBlocking<Unit> {
        val actions = mutableListOf<String?>()
        val recorder = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun startService(service: Intent): ComponentName? {
                actions.add(service.action)
                return service.component
            }
        }
        val db = AutPlayRuntime.database(context)
        val repository = app.autplay.application.download.DownloadIntentRepository(recorder, db)
        val trackRef = app.autplay.domain.LocalId.random()
        val profile = app.autplay.domain.ServerProfileId(UUID.randomUUID().toString())
        val variant = UUID.randomUUID().toString()
        db.libraryDao().upsertTrackRef(track(trackRef.value))
        onMain { MediaDownloadComponents.get(context) }
        suspend fun request() = repository.requestVaultDownload(
            trackRef, profile, variant, DownloadStorageClass.USER_DOWNLOAD, 1, 64 * 1024L,
        )
        val first = request()
        try {
            assertEquals("REQUESTED", first.state)
            assertEquals(first.downloadIntentId, request().downloadIntentId)
            assertEquals(listOf(DownloadService.ACTION_ADD_DOWNLOAD, DownloadService.ACTION_INIT), actions)
        } finally {
            repository.cancel(first.downloadIntentId, profile.value, 2)
        }
    }

    @Test fun cancellingHidesTheRowEvenAfterALateMedia3Callback() = runBlocking {
        val db = AutPlayRuntime.database(context)
        val repository = app.autplay.application.download.DownloadIntentRepository(context, db)
        val trackId = UUID.randomUUID().toString()
        val intentId = UUID.randomUUID().toString()
        val profile = UUID.randomUUID().toString()
        db.libraryDao().upsertTrackRef(track(trackId))
        db.localAudioDao().upsertDownloadIntent(DownloadIntentEntity(intentId, trackId, null, intentId,
            "USER_DOWNLOAD", "DIRECT_ORIGINAL", "VAULT_ONLY", "REQUESTED", null, 1, 1, null, profile, null))
        assertEquals(intentId, repository.observePresentation(profile).first().single().stableId)
        repository.cancel(intentId, profile, 2)
        val request = DownloadRequest.Builder(intentId, Uri.parse("test://audio/cancel")).build()
        repository.reconcile(Download(request, Download.STATE_FAILED, 1, 3, -1L, 0, Download.FAILURE_REASON_UNKNOWN), IOException(), 3)
        assertEquals("CANCELLED", db.localAudioDao().downloadIntent(intentId)?.state)
        assertTrue(repository.observePresentation(profile).first().isEmpty())
    }

    private fun await(label: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        while (!condition() && android.os.SystemClock.elapsedRealtime() < deadline) {
            android.os.SystemClock.sleep(50)
        }
        assertTrue("Timed out waiting for $label", condition())
    }

    private fun <T> onMain(block: () -> T): T {
        val task = FutureTask(Callable(block))
        instrumentation.runOnMainSync(task)
        return task.get()
    }

    @Suppress("DEPRECATION")
    private fun stopDownloadServiceAndClearHelper() {
        context.stopService(Intent(context, AutPlayDownloadService::class.java))
        await("download service shutdown") {
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            manager.getRunningServices(Int.MAX_VALUE).none {
                it.service.className == AutPlayDownloadService::class.java.name
            }
        }
        DownloadService.clearDownloadManagerHelpers()
    }

    private fun track(id: String) = UserTrackRefEntity(
        localUserTrackRefId = id,
        serverUserTrackRefId = null,
        localRecordingId = null,
        serverRecordingId = null,
        resolutionStatus = "UNRESOLVED",
        rawTitle = "Download service",
        rawArtist = "AutPlay",
        rawAlbum = null,
        rawDurationMs = null,
        resolutionConfidence = null,
        syncState = "LOCAL_ONLY",
        serverRowVersion = null,
        lastLocalSequence = 0,
        createdAtMs = 1,
        updatedAtMs = 1,
        deletedAtMs = null,
    )

    private class InterruptingDataSourceFactory(private val payload: ByteArray) : DataSource.Factory {
        val payloadSize: Int get() = payload.size
        val openPositions = mutableListOf<Long>()
        val openedAtNonZeroPosition: Boolean get() = synchronized(openPositions) { openPositions.any { it > 0 } }
        val interrupted = CountDownLatch(1)
        private val failurePending = AtomicBoolean(true)

        override fun createDataSource(): DataSource = object : DataSource {
            private var position = 0
            private var openedUri: Uri? = null

            override fun open(dataSpec: DataSpec): Long {
                synchronized(openPositions) { openPositions += dataSpec.position }
                position = dataSpec.position.toInt()
                openedUri = dataSpec.uri
                return (payload.size - position).toLong()
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (position >= payload.size) return -1
                if (position >= FAILURE_AFTER_BYTES && failurePending.compareAndSet(true, false)) {
                    interrupted.countDown()
                    throw IOException("TEST_NETWORK_INTERRUPTION")
                }
                val untilFailure = if (failurePending.get()) {
                    (FAILURE_AFTER_BYTES - position).coerceAtLeast(1)
                } else {
                    length
                }
                val count = minOf(length, payload.size - position, untilFailure)
                payload.copyInto(buffer, offset, position, position + count)
                position += count
                return count
            }

            override fun getUri(): Uri? = openedUri
            override fun close() { openedUri = null }
            override fun addTransferListener(transferListener: TransferListener) = Unit
        }

        private companion object { const val FAILURE_AFTER_BYTES = 8 * 1024 }
    }
}
