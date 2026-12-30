package app.autplay.download

import android.content.Context
import android.os.SystemClock
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.offline.DefaultDownloadIndex
import androidx.media3.exoplayer.offline.DefaultDownloaderFactory
import androidx.media3.exoplayer.offline.DownloaderFactory
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.Download
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import app.autplay.playback.VaultPlaybackDataSource
import app.autplay.playback.streamCacheDirectory
import app.autplay.data.settings.applicationNonSecretSettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Process-singleton Media3 download execution state and physically separate cache policies. */
@UnstableApi
object MediaDownloadComponents {
    private val lock = Any()
    @Volatile private var state: State? = null
    private val policyScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun get(context: Context): State = state ?: synchronized(lock) {
        state ?: create(context.applicationContext).also { state = it }
    }

    /** Serialize cold removal with first use. Opening DownloadManager here could resume transfers. */
    internal fun clearStreams(context: Context, clearOpen: (SimpleCache) -> Unit) {
        val cache = synchronized(lock) {
            val current = state
            if (current == null) {
                val directory = streamCacheDirectory(context)
                if (!directory.exists()) return
                if (Files.isSymbolicLink(context.cacheDir.toPath()) || SimpleCache.isCacheFolderLocked(directory))
                    throw IOException("Stream cache is in use")
                // Only cold removal is recursive. Do not follow a link to another store.
                Files.walk(directory.toPath()).use { paths ->
                    if (paths.anyMatch { Files.isSymbolicLink(it) }) throw IOException("Unexpected stream cache link")
                }
                val provider = StandaloneDatabaseProvider(context)
                try {
                    SimpleCache.delete(directory, provider)
                } finally {
                    provider.close()
                }
                if (directory.exists()) throw IOException("Stream cache could not be removed")
                return
            }
            if (current.streamCache === current.downloadCache) throw IOException("Caches are not separate")
            current.streamCache
        }
        clearOpen(cache)
    }

    /** Instrumentation seam for exercising the real DownloadService with deterministic bytes. */
    internal fun replaceForTests(replacement: State?): State? = synchronized(lock) {
        state.also { state = replacement }
    }

    private fun create(context: Context): State {
        val provider = StandaloneDatabaseProvider(context)
        val downloadCache = SimpleCache(
            File(context.filesDir, "media3-download-cache"),
            NoOpCacheEvictor(),
            provider,
        )
        val streamCache = SimpleCache(
            streamCacheDirectory(context),
            LeastRecentlyUsedCacheEvictor(STREAM_CACHE_BYTES),
            provider,
        )
        val http = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(false)
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(15_000)
        val executor = Executors.newFixedThreadPool(MAX_PARALLEL_DOWNLOADS)
        // The persisted request carries the local intent ID even after process restoration.
        // Leave the stable URI and cache key independent of the current admission.
        val downloaders = DownloaderFactory { request ->
            val upstream = VaultPlaybackDataSource.productionFactory(context, http, downloadIntentId = request.id)
            val cache = CacheDataSource.Factory().setCache(downloadCache).setUpstreamDataSourceFactory(upstream)
            DefaultDownloaderFactory(cache, executor).createDownloader(request)
        }
        val manager = DownloadManager(context, DefaultDownloadIndex(provider), downloaders).apply {
            maxParallelDownloads = MAX_PARALLEL_DOWNLOADS
            // Restored requests remain Wi-Fi-only until the persisted preference is loaded.
            setRequirements(downloadNetworkRequirements(allowMeteredNetwork = false))
        }
        policyScope.launch {
            applicationNonSecretSettingsStore(context).settings
                .map { it.downloadOnMeteredNetwork }
                .distinctUntilChanged()
                .collect { manager.setRequirements(downloadNetworkRequirements(it)) }
        }
        return State(provider, downloadCache, streamCache, manager, executor)
    }

    data class State(
        val databaseProvider: StandaloneDatabaseProvider,
        val downloadCache: SimpleCache,
        val streamCache: SimpleCache,
        val downloadManager: DownloadManager,
        val downloadExecutor: ExecutorService,
    ) {
        // Media3 reports state transitions to listeners, while byte counters advance between callbacks.
        internal val transferProgress by lazy {
            flow {
                val rates = mutableMapOf<String, TransferRate>()
                while (true) {
                    val downloads = downloadManager.currentDownloads
                    val now = SystemClock.elapsedRealtime()
                    rates.keys.retainAll(downloads.filter { it.state == Download.STATE_DOWNLOADING }.map { it.request.id }.toSet())
                    emit(downloads.associate { download ->
                        val id = download.request.id
                        val speed = if (download.state == Download.STATE_DOWNLOADING) {
                            rates.getOrPut(id, ::TransferRate).sample(now, download.bytesDownloaded)
                        } else null
                        id to TransferProgress(download.bytesDownloaded, download.contentLength, speed)
                    })
                    delay(if (downloadManager.isIdle) 1_500L else 500L)
                }
            }.stateIn(policyScope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), emptyMap())
        }
    }

    // Leave bandwidth for foreground playback and its single Media3 successor preload.
    private const val MAX_PARALLEL_DOWNLOADS = 1
    private const val STREAM_CACHE_BYTES = 128L * 1024 * 1024
}

internal data class TransferProgress(val bytes: Long, val total: Long, val bytesPerSecond: Double? = null) {
    val fraction: Double? get() = if (bytes >= 0 && total > 0) bytes.coerceAtMost(total).toDouble() / total else null
}

internal class TransferRate {
    private val samples = ArrayDeque<Pair<Long, Long>>()

    fun sample(nowMs: Long, bytes: Long): Double? {
        if (bytes < 0 || bytes < (samples.lastOrNull()?.second ?: 0L)) samples.clear()
        if (bytes < 0) return null
        samples.addLast(nowMs to bytes)
        while (nowMs - samples.first().first > 8_000L) samples.removeFirst()
        val (started, initialBytes) = samples.first()
        val elapsed = nowMs - started
        return if (elapsed < 2_000L || bytes <= initialBytes) null else (bytes - initialBytes) * 1_000.0 / elapsed
    }
}
