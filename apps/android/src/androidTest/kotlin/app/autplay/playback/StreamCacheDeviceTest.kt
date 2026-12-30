package app.autplay.playback

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceUtil
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@UnstableApi
@RunWith(AndroidJUnit4::class)
class StreamCacheDeviceTest {
    @Suppress("DEPRECATION") // File-only indexes keep both test caches out of the application's Media3 database.
    @Test fun clearSkipsBothReadersAndLeavesSameKeyInDownloads() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, "stream-clear-${UUID.randomUUID()}")
        val downloads = SimpleCache(File(root, "downloads"), NoOpCacheEvictor())
        val streams = SimpleCache(File(root, "streams"), NoOpCacheEvictor())
        val bytes = ByteArray(4096) { it.toByte() }
        val source = DataSource.Factory { ByteArrayDataSource(bytes) }
        val factory = cachedVaultDataSourceFactory(downloads, streams, source)
        val active = DataSpec(Uri.parse("autplay-vault://test/audio-variants/active"))
        val idle = DataSpec(Uri.parse("autplay-vault://test/audio-variants/idle"))
        fun read(factory: DataSource.Factory, request: DataSpec) {
            val reader = factory.createDataSource()
            try {
                reader.open(request)
                assertArrayEquals(bytes, DataSourceUtil.readToEnd(reader))
            } finally { reader.close() }
        }
        val first = factory.createDataSource()
        val second = factory.createDataSource()
        try {
            read(factory, active)
            read(factory, idle)
            read(CacheDataSource.Factory().setCache(downloads).setUpstreamDataSourceFactory(source), idle)
            assertEquals(2L * bytes.size, streams.cacheSpace)
            first.open(active)
            second.open(active)
            assertTrue(runCatching { clearInactiveStreams(streams) }.exceptionOrNull() is IOException)
            assertEquals(bytes.size.toLong(), streams.cacheSpace)
            first.close()
            assertTrue(runCatching { clearInactiveStreams(streams) }.exceptionOrNull() is IOException)
            assertArrayEquals(bytes, DataSourceUtil.readToEnd(second))
            second.close()
            clearInactiveStreams(streams)
            assertEquals(0L, streams.cacheSpace)
            assertEquals(bytes.size.toLong(), downloads.cacheSpace)
            read(CacheDataSource.Factory().setCache(downloads), idle)
        } finally {
            first.close()
            second.close()
            streams.release()
            downloads.release()
            root.deleteRecursively()
        }
    }
}
