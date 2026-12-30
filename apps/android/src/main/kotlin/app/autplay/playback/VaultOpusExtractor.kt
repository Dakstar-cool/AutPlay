package app.autplay.playback

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSourceUtil
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.ForwardingExtractor
import androidx.media3.extractor.ForwardingExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.ogg.OggExtractor
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

@UnstableApi
internal class VaultPlaybackExtractors(delegate: ExtractorsFactory, private val cache: Cache? = null) : ForwardingExtractorsFactory(delegate) {
    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> {
        val extractors = super.createExtractors(uri, responseHeaders)
        if (uri.scheme == AndroidPlaybackSourceResolver.VAULT_SCHEME) {
            for (i in extractors.indices) {
                if (extractors[i].underlyingImplementation is OggExtractor) {
                    extractors[i] = VaultOpusExtractor(extractors[i], uri, cache)
                }
            }
        }
        return extractors
    }
}

/**
 * Media3's DefaultOggSeeker requests one maximum-size page before the first sample.
 * Try a smaller suffix once. Media3 still reads the real EOS page and constructs its
 * own seek map. A miss returns to the original search position before advancing it.
 */
@UnstableApi
private class VaultOpusExtractor(delegate: Extractor, private val uri: Uri, private val cache: Cache?) : ForwardingExtractor(delegate) {
    private var initial = true
    private var streamSerial: Int? = null
    private var targetGranule = 0L
    private data class Probe(val serial: Int, val size: Int)
    private var probe: Probe? = null
    private var originalSearch: Long? = null

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        if (initial) {
            if (input.position == 0L && input.length > MAX_PAGE_SIZE) probe = initialProbe(input)
            streamSerial = probe?.serial
            initial = false
        }
        val suffix = probe
        val fallback = originalSearch
        if (fallback != null && suffix != null) {
            val page = if (input.position == fallback + MAX_PAGE_SIZE - suffix.size) {
                lastPageOffset(input, suffix)
            } else -1
            originalSearch = null
            probe = null
            if (page < 0) {
                seekPosition.position = fallback
                return Extractor.RESULT_SEEK
            }
            input.skipFully(page)
            return super.read(input, seekPosition)
        }

        val previous = input.position
        val result = super.read(input, seekPosition)
        if (suffix != null && result == Extractor.RESULT_SEEK) {
            val requested = seekPosition.position
            if (requested == input.length - MAX_PAGE_SIZE && requested > input.position) {
                originalSearch = requested
                seekPosition.position = input.length - suffix.size
            } else {
                probe = null
            }
        }
        val serial = streamSerial
        if (result == Extractor.RESULT_SEEK && cache != null && serial != null &&
            targetGranule > 0 && seekPosition.position < previous
        ) {
            // The Ogg seeker scans forward from its estimate. Skip a short uncached gap
            // only if the next complete cached page ends at or before the requested time.
            seekPosition.position = cachedOpusSeekPosition(
                cache, uri, serial, targetGranule, seekPosition.position, previous,
            )
        }
        return result
    }

    override fun seek(position: Long, timeUs: Long) {
        probe = null
        originalSearch = null
        targetGranule = if (position > 0 && timeUs > 0) Util.scaleLargeTimestamp(timeUs, 48_000L, 1_000_000L) else 0
        super.seek(position, timeUs)
    }

    private fun initialProbe(input: ExtractorInput): Probe? {
        val bytes = ByteArray(PROBE_BLOCK)
        if (!input.peekAndReset(bytes)) return null
        val page = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (page.getInt(0) != OGG_CAPTURE || page.get(4).toInt() != 0 || page.get(5).toInt() != 2 ||
            page.get(26).toInt() != 1 || !bytes.copyOfRange(28, 36).contentEquals(OPUS_HEAD)
        ) return null
        val serial = page.getInt(14)
        val tags = pageSize(page, 0) ?: return null
        val minimum = Probe(serial, MIN_PROBE_SIZE)
        val comments = pageSize(page, tags) ?: return minimum
        if (page.getInt(tags + 14) != serial || page.get(tags + 5).toInt() != 0) return minimum

        // A single OpusTags page must be read anyway. Leave multi-page tags
        // to Media3 instead of following an unbounded chain of continuations.
        val tagLaces = page.get(tags + 26).toInt() and 0xff
        val tagBody = tags + HEADER_SIZE + tagLaces
        if (page.get(tagBody - 1).toInt() == -1 ||
            !bytes.copyOfRange(tagBody, tagBody + OPUS_TAGS.size).contentEquals(OPUS_TAGS)
        ) return minimum
        val start = tags + comments
        val tableEnd = start + HEADER_SIZE + MAX_SEGMENTS
        val first = if (tableEnd <= bytes.size) page else peekPrefix(input, tableEnd) ?: return minimum
        val audio = pageSize(first, start) ?: return minimum
        if (audio >= MAX_PAGE_SIZE) return null
        val fallback = Probe(serial, maxOf(MIN_PROBE_SIZE, audio))
        if (first.getInt(start + 14) != serial || first.get(start + 5).toInt() != 0) return fallback
        val samples = first.getLong(start + 6)
        if (samples <= 0 || (samples > 48_000L && audio < MIN_PROBE_SIZE)) return fallback

        // Whole blocks occupied by headers do not contribute to the startup buffer.
        // Retain at most 32 KiB beyond them, without extending partial cache hits.
        val headerBlocks = tableEnd / MIN_PROBE_SIZE
        val wanted = minOf(start + 2 * audio, MAX_PREFIX_SIZE + headerBlocks * MIN_PROBE_SIZE)
        val required = minOf(wanted, maxOf(MAX_PREFIX_SIZE, tableEnd))
        val data = peekPrefix(input, required, wanted) ?: return fallback
        val segments = data.get(start + 26).toInt() and 0xff
        if (segments == MAX_SEGMENTS) {
            return packedSuffix(data, start, input.length - start, fallback)
        }
        val second = start + audio
        if (samples > 48_000L || pageSize(data, second) != audio || data.get(second + 5).toInt() != 0 ||
            data.getInt(second + 14) != serial || data.getLong(second + 6) != 2 * samples ||
            data.getInt(second + 18) != data.getInt(start + 18) + 1
        ) return fallback
        return predictSuffix(data, start, second, audio, input.length, fallback)
    }

    private fun peekPrefix(input: ExtractorInput, required: Int, wanted: Int = required): ByteBuffer? {
        // OpusHead, one comment page and the audio prefix fit within 96 KiB.
        if (wanted > MAX_LOOKAHEAD || required > input.length) return null
        val rounded = (wanted + PROBE_BLOCK - 1) / PROBE_BLOCK * PROBE_BLOCK
        val end = minOf(rounded.toLong(), input.length)
        val available = cache?.getCachedLength(uri.toString(), 0, end)?.let { kotlin.math.abs(it) } ?: end
        if (available < required) return null
        val prefix = ByteArray(available.toInt())
        if (!input.peekAndReset(prefix)) return null
        return ByteBuffer.wrap(prefix).order(ByteOrder.LITTLE_ENDIAN)
    }

    private fun regularPacketStride(data: ByteBuffer, table: Int, segments: Int): Int? {
        val last = (0 until segments).firstOrNull { data.get(table + it).toInt() != -1 } ?: return null
        val stride = last + 1
        if (2 * stride > segments) return null
        for (i in stride until segments) {
            if (data.get(table + i) != data.get(table + i % stride)) return null
        }
        return stride
    }

    // A muxer filling all 255 laces may split a packet between pages. For a
    // repeated packet of N laces, N full pages contain exactly 255 packets.
    private fun packedSuffix(data: ByteBuffer, start: Int, length: Long, fallback: Probe): Probe {
        val table = start + HEADER_SIZE
        val stride = regularPacketStride(data, table, MAX_SEGMENTS) ?: return fallback
        val last = stride - 1
        // Each non-terminal segment costs 255 bytes plus its lace.
        val packet = last * 256 + (data.get(table + last).toInt() and 0xff) + 1
        fun payload(laces: Int) = laces / stride * packet + laces % stride * 256
        var left = (length % (stride * HEADER_SIZE + MAX_SEGMENTS * packet)).toInt()
        repeat(stride) { index ->
            val before = payload(index * MAX_SEGMENTS)
            val full = HEADER_SIZE + payload((index + 1) * MAX_SEGMENTS) - before
            if (left <= full) {
                if (left <= HEADER_SIZE || (before + left - HEADER_SIZE) % packet != 0) return fallback
                return fallback.copy(size = minOf(fallback.size, left + PROBE_BLOCK))
            }
            left -= full
        }
        return fallback
    }

    private fun predictSuffix(data: ByteBuffer, start: Int, second: Int, audio: Int, length: Long, fallback: Probe): Probe {
        val prefix = data.array()
        // Equal complete packets predict the length of a partial final page. The real
        // EOS marker, serial and checksum are still required by lastPageOffset.
        val segments = prefix[start + 26].toInt() and 0xff
        if (prefix[second + 26] != prefix[start + 26]) return fallback
        val firstLace = start + HEADER_SIZE
        val stride = regularPacketStride(data, firstLace, segments) ?: return fallback
        if (segments % stride != 0) return fallback
        for (i in 0 until segments) {
            if (prefix[firstLace + i] != prefix[second + HEADER_SIZE + i]) return fallback
        }
        val packet = (audio - HEADER_SIZE) / (segments / stride)
        val remainder = ((length - start) % audio).toInt()
        return if (remainder >= HEADER_SIZE + packet && (remainder - HEADER_SIZE) % packet == 0) {
            // Allow a few packets to move between pages without a second trip to EOF.
            fallback.copy(size = minOf(fallback.size, remainder + PROBE_BLOCK))
        } else fallback
    }

    private fun lastPageOffset(input: ExtractorInput, suffix: Probe): Int {
        val bytes = ByteArray(suffix.size)
        if (!input.peekAndReset(bytes)) return -1
        val page = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (start in bytes.size - HEADER_SIZE downTo 0) {
            if (bytes[start] != 'O'.code.toByte() || page.getInt(start) != OGG_CAPTURE) continue
            // The final page (0x04) may start with a continued packet (0x01).
            if (page.get(start + 4).toInt() != 0 || page.get(start + 5).toInt() !in 4..5 ||
                page.getInt(start + 14) != suffix.serial || page.getLong(start + 6) <= 0
            ) continue
            if (pageSize(page, start) != bytes.size - start) continue
            val checksum = page.getInt(start + 22)
            // Ogg computes CRC over the complete page with a zeroed checksum field.
            page.putInt(start + 22, 0)
            return if (Util.crc32(bytes, start, bytes.size, 0) == checksum) start else -1
        }
        return -1
    }

    private fun ExtractorInput.peekAndReset(bytes: ByteArray): Boolean = try {
        peekFully(bytes, 0, bytes.size, true)
    } catch (_: EOFException) {
        false
    } finally {
        resetPeekPosition()
    }
}

private const val HEADER_SIZE = 27
private const val MAX_SEGMENTS = 255
private const val MAX_PAGE_SIZE = HEADER_SIZE + MAX_SEGMENTS * 256
private const val PROBE_BLOCK = 1024
private const val MAX_PREFIX_SIZE = 32 * 1024
private const val MAX_LOOKAHEAD = 96 * 1024
private const val MIN_PROBE_SIZE = 16 * 1024
private const val OGG_CAPTURE = 0x5367674f // OggS in little-endian order
private val OPUS_TAGS = "OpusTags".toByteArray(Charsets.US_ASCII)
private val OPUS_HEAD = "OpusHead".toByteArray(Charsets.US_ASCII)

/** Read only local bytes. A cache miss or an eviction must leave the normal seek untouched. */
@UnstableApi
internal fun cachedOpusSeekPosition(
    cache: Cache,
    uri: Uri,
    serial: Int,
    targetGranule: Long,
    estimate: Long,
    upperBound: Long,
): Long {
    val key = uri.toString()
    // An estimate may land inside the cached tail of a preceding page. Limit the
    // entire scan to one Ogg page and never cross the seeker's previous estimate.
    val limit = minOf(MAX_PAGE_SIZE.toLong(), upperBound - estimate)
    if (limit <= HEADER_SIZE) return estimate
    val prefix = cache.getCachedLength(key, estimate, limit).coerceAtLeast(0)
    if (prefix == limit) return estimate
    val gap = -cache.getCachedLength(key, estimate + prefix, limit - prefix)
    // The gap can exceed the initial suffix probe at higher bitrates. The one-page
    // search limit above still bounds the jump, even when the estimate is cached.
    if (gap <= 0 || prefix + gap >= limit) return estimate
    val start = estimate + prefix + gap
    val length = cache.getCachedLength(key, start, MAX_PAGE_SIZE.toLong())
    if (length < HEADER_SIZE) return estimate
    val source = protectedStreamReader(CacheDataSource(cache, null))
    val bytes = try {
        try {
            source.open(DataSpec.Builder().setUri(uri).setPosition(start).setLength(length).build())
            DataSourceUtil.readToEnd(source)
        } finally {
            source.close()
        }
    } catch (e: IOException) {
        if (Thread.currentThread().isInterrupted) throw e
        return estimate
    }
    val page = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val size = pageSize(page, 0) ?: return estimate
    if (size > bytes.size || page.get(4).toInt() != 0 || page.get(5).toInt() !in 0..1 ||
        page.getInt(14) != serial || page.getLong(6) !in 1..targetGranule
    ) return estimate
    val checksum = page.getInt(22)
    page.putInt(22, 0)
    return if (Util.crc32(bytes, 0, size, 0) == checksum) start else estimate
}

private fun pageSize(page: ByteBuffer, start: Int): Int? {
    if (start + HEADER_SIZE > page.limit() || page.getInt(start) != OGG_CAPTURE) return null
    val segments = page.get(start + 26).toInt() and 0xff
    val body = start + HEADER_SIZE + segments
    if (segments == 0 || body > page.limit()) return null
    var size = HEADER_SIZE + segments
    for (i in start + HEADER_SIZE until body) size += page.get(i).toInt() and 0xff
    return size
}
