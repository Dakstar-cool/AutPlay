package app.autplay.playback

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.SimpleCache
import app.autplay.download.MediaDownloadComponents
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun streamCacheDirectory(context: Context): File = File(context.cacheDir, "media3-stream-cache")

@androidx.annotation.OptIn(UnstableApi::class)
internal suspend fun clearStreamCache(context: Context) = withContext(Dispatchers.IO) {
    MediaDownloadComponents.clearStreams(context, ::clearInactiveStreams)
}

// Pin the entire resource across span changes, including while a paused player holds its source.
// Only registration and individual removals serialize. Reads and network I/O never hold this lock.
internal class StreamReaders {
    private val counts = mutableMapOf<String, Int>()

    @Synchronized fun acquire(key: String) {
        counts[key] = (counts[key] ?: 0) + 1
    }

    @Synchronized fun release(key: String) {
        val remaining = counts.getValue(key) - 1
        if (remaining == 0) counts.remove(key) else counts[key] = remaining
    }

    @Synchronized fun removeIfIdle(key: String, remove: (String) -> Unit) {
        if (key !in counts) remove(key)
    }
}

private val streamReaders = StreamReaders()

@UnstableApi
internal fun protectedStreamReader(source: DataSource): DataSource = object : DataSource by source {
    private var key: String? = null

    override fun open(dataSpec: DataSpec): Long {
        check(key == null)
        val opening = CacheKeyFactory.DEFAULT.buildCacheKey(dataSpec)
        streamReaders.acquire(opening)
        key = opening
        // Media3 requires close even if open fails.
        return source.open(dataSpec)
    }

    override fun close() {
        val closing = key ?: return
        try {
            source.close()
        } finally {
            streamReaders.release(closing)
            key = null
        }
    }
}

@UnstableApi
internal fun clearInactiveStreams(cache: SimpleCache) {
    cache.checkInitialization()
    for (key in cache.keys) streamReaders.removeIfIdle(key, cache::removeResource)
    if (cache.cacheSpace != 0L) throw IOException("Some stream data is still in use")
}
