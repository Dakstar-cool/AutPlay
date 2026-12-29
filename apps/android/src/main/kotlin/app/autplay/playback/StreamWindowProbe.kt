package app.autplay.playback

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException

/** QA only. A new open (including a seek) always begins with a small request. */
internal class StreamWindow(private val grow: Boolean) {
    var position = 0L
        private set
    var remaining = 0L
        private set
    var inRange = 0L
        private set
    private var total: Long? = null
    private var tag: String? = null

    fun begin(start: Long, length: Long) {
        position = start
        remaining = if (length < 0) Long.MAX_VALUE - start else length
        inRange = 0
        total = null
        tag = null
    }

    fun requestBytes(playing: Boolean): Long =
        minOf(remaining, if (grow && total != null && playing) 192L * 1024 else 48L * 1024)

    fun accept(range: String?, etag: String?, requested: Long) {
        val match = range?.let { CONTENT_RANGE.matchEntire(it) }
        val start = match?.groupValues?.get(1)?.toLongOrNull()
        val end = match?.groupValues?.get(2)?.toLongOrNull()
        val size = match?.groupValues?.get(3)?.toLongOrNull()
        if (start != position || end == null || size == null || size <= position ||
            end != position + minOf(requested, size - position) - 1 ||
            (total != null && (size != total || tag != etag))
        ) throw IOException("VAULT_PROBE_RANGE_MISMATCH")
        total = size
        tag = etag
        remaining = minOf(remaining, size - position)
        inRange = end - position + 1
    }

    fun consume(count: Int) {
        if (count < 0 || count > inRange) throw EOFException("VAULT_PROBE_SHORT_RANGE")
        position += count
        remaining -= count
        inRange -= count
    }

    private companion object {
        val CONTENT_RANGE = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)")
    }
}

/** Split only original playback misses below the cache. Each slice reopens through
 * the ordinary authorization and admission path. No speculative next request. */
@UnstableApi
internal fun streamWindowProbe(
    upstream: DataSource.Factory, mode: String, playing: () -> Boolean,
): DataSource.Factory = when (mode) {
    "fixed48", "48to192" -> DataSource.Factory {
        WindowedSource(upstream.createDataSource(), StreamWindow(mode == "48to192"), playing)
    }
    else -> upstream
}

@UnstableApi
private class WindowedSource(
    private val source: DataSource,
    private val window: StreamWindow,
    private val playing: () -> Boolean,
) : DataSource by source {
    private var original: DataSpec? = null

    override fun getResponseHeaders() = source.responseHeaders

    override fun open(dataSpec: DataSpec): Long {
        if (dataSpec.httpMethod != DataSpec.HTTP_METHOD_GET || dataSpec.httpBody != null ||
            dataSpec.uri.query != null || dataSpec.httpRequestHeaders.keys.any { !it.equals("Icy-MetaData", true) } ||
            (dataSpec.position == 0L && dataSpec.length != C.LENGTH_UNSET.toLong())
        ) return source.open(dataSpec)
        original = dataSpec
        window.begin(dataSpec.position, dataSpec.length)
        next(dataSpec)
        return window.remaining
    }

    private fun next(spec: DataSpec) {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
        val length = window.requestBytes(playing())
        source.open(spec.buildUpon().setPosition(window.position).setLength(length).build())
        val headers = source.responseHeaders
        fun header(key: String) = headers.entries.firstOrNull { it.key.equals(key, true) }?.value?.singleOrNull()
        window.accept(header("Content-Range"), header("ETag"), length)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val spec = original ?: return source.read(buffer, offset, length)
        if (length == 0) return 0
        if (window.remaining == 0L) return C.RESULT_END_OF_INPUT
        if (window.inRange == 0L) {
            source.close()
            next(spec)
        }
        return source.read(buffer, offset, minOf(length.toLong(), window.inRange).toInt()).also(window::consume)
    }

    override fun close() {
        original = null
        source.close()
    }
}
