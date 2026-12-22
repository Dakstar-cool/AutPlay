package app.autplay.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ogg.OggExtractor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@UnstableApi
@RunWith(AndroidJUnit4::class)
class VaultOpusExtractorTest {
    private val vault = Uri.parse("autplay-vault://fixture/audio-variants/opus")
    private val local = Uri.parse("content://fixture/audio.opus")

    @Test fun regularPacketPagesAllowAShortCheckedSuffix() {
        val audio = recording(pages = 500, packets = 50, lastPackets = 7)
        val stock = inspect(audio, local)
        for (measured in listOf(false, true)) {
            val result = inspect(audio, vault, measured)
            assertEquals(audio.size - (1024L + 27 + 7 * 4), result.requests.first())
            assertEquals(stock.requests.drop(1), result.requests.drop(1))
            assertEquals(stock.duration, result.duration)
            assertEquals(stock.midpoint, result.midpoint)
        }
    }

    @Test fun shiftedPacketStillFitsTheFirstSuffixRead() {
        val audio = recording(pages = 500, packets = 50, lastPackets = 7, missing = 1)
        val stock = inspect(audio, local)
        val result = inspect(audio, vault)
        assertEquals(audio.size - (1024L + 27 + 6 * 4), result.requests.first())
        assertEquals(stock.requests.drop(1), result.requests.drop(1))
        assertEquals(stock.duration, result.duration)
        assertEquals(stock.midpoint, result.midpoint)
    }

    @Test fun partialCachedPrefixDoesNotTriggerTheLongerLookahead() {
        val root = java.io.File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "prefix-${java.util.UUID.randomUUID()}")
        val cache = SimpleCache(root, NoOpCacheEvictor())
        try {
            val audio = recording(pages = 50, packets = 50, lastPackets = 25, paddedPages = true)
            val key = vault.toString()
            val span = cache.startReadWrite(key, 0, 1024)
            try {
                val file = cache.startFile(key, 0, 1024)
                file.writeBytes(audio.copyOf(1024))
                cache.commitFile(file, 1024)
            } finally {
                cache.releaseHoleSpan(span)
            }
            assertEquals(audio.size - 16_384L, inspect(audio, vault, cache = cache).requests.first())
            val packed = packedRecording(690, 0)
            assertEquals(packed.size - 33_303L, inspect(packed, vault, cache = cache).requests.first())
            val tagged = packedRecording(690, 1800)
            assertEquals(tagged.size - 16_384L, inspect(tagged, vault, cache = cache).requests.first())
        } finally {
            cache.release()
            root.deleteRecursively()
        }
    }

    @Test fun longCommentUsesOnlyTheAvailableCachedPrefix() {
        val root = java.io.File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "tags-${java.util.UUID.randomUUID()}")
        val cache = SimpleCache(root, NoOpCacheEvictor())
        try {
            val audio = packedRecording(550, 24_000)
            val key = vault.toString()
            val span = cache.startReadWrite(key, 0, 32_768)
            try {
                val file = cache.startFile(key, 0, 32_768)
                file.writeBytes(audio.copyOf(32_768))
                cache.commitFile(file, 32_768)
            } finally {
                cache.releaseHoleSpan(span)
            }
            val cold = inspect(audio, vault)
            val warm = inspect(audio, vault, cache = cache)
            assertEquals(49_152L, cold.initialBytes)
            assertEquals(32_768L, warm.initialBytes)
            assertEquals(cold.requests, warm.requests)
            assertEquals(cold.duration, warm.duration)
            assertEquals(cold.midpoint, warm.midpoint)
        } finally {
            cache.release()
            root.deleteRecursively()
        }
    }

    @Test fun misleadingPacketSizesCannotOverrideTheRealEos() {
        val audio = recording(pages = 50, packets = 50, lastPackets = 25, missing = 11, paddedPages = true)
        val stock = inspect(audio, local)
        val result = inspect(audio, vault)
        assertEquals(audio.size - (1024L + 27 + 14 * 102), result.requests.first())
        assertEquals(stock.requests, result.requests.drop(1))
        assertEquals(stock.duration, result.duration)
        assertEquals(stock.midpoint, result.midpoint)
    }

    @Test fun fullLacingTablesPredictBothKindsOfFinalPageAfterLongComments() {
        for (comments in listOf(0, 1800, 24_000, 40_000, 60_000)) {
            for (packets in listOf(550, 690)) {
                val audio = packedRecording(packets, comments)
                val stock = inspect(audio, local)
                // Two laces per packet. The second case continues the preceding packet.
                val tail = 27 + (packets - 510) * 260 - if (packets == 550) 0 else 127 * 260 + 256
                for (measured in listOf(false, true)) {
                    val result = inspect(audio, vault, measured)
                    assertEquals(audio.size - 1024L - tail, result.requests.first())
                    assertEquals(stock.requests.drop(1), result.requests.drop(1))
                    assertEquals(stock.duration, result.duration)
                    assertEquals(stock.midpoint, result.midpoint)
                }
            }
        }
    }

    @Test fun multiPageCommentKeepsMedia3Fallback() {
        val audio = packedRecording(710, 66_000)
        val stock = inspect(audio, local)
        val result = inspect(audio, vault)
        assertEquals(listOf(audio.size - 16_384L) + stock.requests, result.requests)
        assertEquals(stock.duration, result.duration)
        assertEquals(stock.midpoint, result.midpoint)
    }

    @Test fun packedPredictionCannotBypassChecksumOrStreamIdentity() {
        for (audio in listOf(packedRecording(690, 1800, 9), packedRecording(690, 1800).also { it[it.lastIndex] = 1 })) {
            val result = inspect(audio, vault)
            assertEquals(audio.size - 65_307L, result.requests[1])
            assertEquals(inspect(audio, local).duration, result.duration)
        }
    }

    @Test fun smallFinalPagePreservesMedia3DurationAndSeekPoints() {
        val audio = recording()
        val stock = inspect(audio, local)
        assertEquals(audio.size - 65_307L, stock.requests.first())
        for (measured in listOf(false, true)) {
            val result = inspect(audio, vault, measured)
            assertEquals(audio.size - 16_384L, result.requests.first())
            assertEquals(stock.requests.drop(1), result.requests.drop(1))
            assertEquals(stock.duration, result.duration)
            assertEquals(stock.midpoint, result.midpoint)
        }
    }

    @Test fun largeFirstPageIncreasesTheProbeWithoutRepeatingTheSearch() {
        val audio = recording(large = true, largeFirst = true)
        val stock = inspect(audio, local)
        val result = inspect(audio, vault)
        assertEquals(audio.size - (27L + 250 * 102), result.requests.first())
        assertEquals(stock.requests.drop(1), result.requests.drop(1))
        assertEquals(stock.duration, result.duration)
        assertEquals(stock.midpoint, result.midpoint)
    }

    @Test fun lastPacketMayContinueAcrossPages() {
        val audio = recording(continued = true)
        val stock = inspect(audio, local)
        val result = inspect(audio, vault)
        assertEquals(audio.size - 16_384L, result.requests.first())
        assertEquals(stock.requests.drop(1), result.requests.drop(1))
        assertEquals(stock.duration, result.duration)
        assertEquals(stock.midpoint, result.midpoint)
    }

    @Test fun largeFinalPageRestoresOriginalSearch() {
        val audio = recording(large = true)
        val stock = inspect(audio, local)
        val result = inspect(audio, vault)
        assertEquals(listOf(audio.size - 16_384L) + stock.requests, result.requests)
        assertEquals(stock.duration, result.duration)
        assertEquals(stock.midpoint, result.midpoint)
    }

    @Test fun invalidChecksumOrDifferentStreamCannotSupplyTheShortProbe() {
        val damaged = recording().also { it[it.lastIndex] = 1 }
        for (audio in listOf(damaged, recording(lastSerial = 9))) {
            val result = inspect(audio, vault)
            assertEquals(listOf(audio.size - 16_384L, audio.size - 65_307L), result.requests.take(2))
        }
    }

    @Test fun shortAndUnknownLengthStreamsKeepStockBehavior() {
        val audio = recording(pages = 2)
        assertEquals(inspect(audio, local), inspect(audio, vault))
        val unknown = inspect(recording(), vault, knownLength = false)
        assertTrue(unknown.requests.isEmpty())
        assertEquals(C.TIME_UNSET, unknown.duration)
    }

    @Test fun onlyVerifiedCachedPagesBeforeTheTargetMayReplaceASeekEstimate() {
        val root = java.io.File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "opus-${java.util.UUID.randomUUID()}")
        val cache = SimpleCache(root, NoOpCacheEvictor())
        try {
            val audio = recording()
            val offset = 47 + 44 // OpusHead and OpusTags
            val start = 10_000L
            val estimate = 8_000L
            val samples = 250 * 960L
            fun lookup(uri: Uri, serial: Int = 7, time: Long = samples, limit: Long = 20_000L, from: Long = estimate) =
                cachedOpusSeekPosition(cache, uri, serial, time, from, limit)
            fun save(uri: Uri, data: ByteArray, at: Long = start) {
                val span = cache.startReadWrite(uri.toString(), at, data.size.toLong())
                try {
                    val file = cache.startFile(uri.toString(), at, data.size.toLong())
                    file.writeBytes(data)
                    cache.commitFile(file, data.size.toLong())
                } finally {
                    cache.releaseHoleSpan(span)
                }
            }

            assertEquals(estimate, lookup(vault))
            val page = audio.copyOfRange(offset, offset + 1027)
            save(vault, page)
            assertEquals(start, lookup(vault))
            save(vault, ByteArray(500), at = estimate)
            assertEquals(start, lookup(vault))
            assertEquals(estimate, lookup(vault, serial = 8))
            assertEquals(estimate, lookup(vault, time = samples - 1))
            assertEquals(estimate, lookup(vault, limit = start))
            val partial = Uri.withAppendedPath(vault, "partial")
            save(partial, page.copyOf(200))
            assertEquals(estimate, lookup(partial))
            // The 208 kbps fixture resumes 27,385 bytes before a complete cached page.
            val wide = Uri.withAppendedPath(vault, "wide")
            val boundary = 756_329L
            val wideEstimate = 728_944L
            save(wide, page, boundary)
            assertEquals(boundary, lookup(wide, from = wideEstimate, limit = 1_022_197L))
            assertEquals(wideEstimate, lookup(wide, from = wideEstimate, limit = boundary))
            assertEquals(wideEstimate, lookup(wide, from = wideEstimate, time = samples - 1, limit = 1_022_197L))
            val distant = boundary - 65_307L
            assertEquals(distant, lookup(wide, from = distant, limit = 1_022_197L))
            save(wide, ByteArray(500), at = wideEstimate)
            assertEquals(boundary, lookup(wide, from = wideEstimate, limit = 1_022_197L))
            val corrupt = Uri.withAppendedPath(vault, "corrupt")
            save(corrupt, page.apply { this[lastIndex] = 0 })
            assertEquals(estimate, lookup(corrupt))
        } finally {
            cache.release()
            root.deleteRecursively()
        }
    }

    private data class Result(val requests: List<Long>, val duration: Long, val midpoint: Long, val initialBytes: Long)

    private fun inspect(
        bytes: ByteArray,
        uri: Uri,
        measured: Boolean = false,
        knownLength: Boolean = true,
        cache: androidx.media3.datasource.cache.Cache? = null,
    ): Result {
        val factory = if (measured) MeasuredAudioExtractors(ServerLoudness(-2.0, .8)) else playbackExtractorsFactory(cache)
        val extractor = factory.createExtractors(uri, emptyMap()).single { it.underlyingImplementation is OggExtractor }
        val source = ByteArrayDataSource(bytes)
        val requests = mutableListOf<Long>()
        var initialBytes = 0L
        fun at(position: Long): DefaultExtractorInput {
            source.open(DataSpec.Builder().setUri(uri).setPosition(position).build())
            val length = if (knownLength) bytes.size.toLong() else C.LENGTH_UNSET.toLong()
            return DefaultExtractorInput({ buffer, offset, count ->
                source.read(buffer, offset, count).also {
                    if (position == 0L && requests.isEmpty() && it > 0) initialBytes += it
                }
            }, position, length)
        }
        try {
            var input = at(0)
            assertTrue(extractor.sniff(input))
            input.resetPeekPosition()
            var map: SeekMap? = null
            extractor.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput = DiscardingTrackOutput()
                override fun endTracks() = Unit
                override fun seekMap(seekMap: SeekMap) { map = seekMap }
            })
            val target = PositionHolder()
            repeat(16) {
                when (extractor.read(input, target)) {
                    Extractor.RESULT_SEEK -> {
                        source.close()
                        requests += target.position
                        input = at(target.position)
                    }
                    Extractor.RESULT_END_OF_INPUT -> error("No seek map")
                }
                map?.let {
                    assertEquals(knownLength, it.isSeekable)
                    return Result(requests, it.durationUs, it.getSeekPoints(it.durationUs / 2).first.position, initialBytes)
                }
            }
            error("Repeated duration seeks")
        } finally {
            source.close()
            extractor.release()
        }
    }

    /** A run of 258-byte padded silence packets, cut at 255 laces even inside a packet. */
    private fun packedRecording(packets: Int, padding: Int, lastSerial: Int = 7): ByteArray {
        val out = ByteArrayOutputStream()
        var sequence = 0
        fun page(flags: Int, samples: Long, laces: ByteArray, payload: ByteArray, serial: Int = 7) {
            val b = ByteBuffer.allocate(27 + laces.size + payload.size).order(ByteOrder.LITTLE_ENDIAN)
            b.put("OggS".toByteArray()).put(0).put(flags.toByte()).putLong(samples)
            b.putInt(serial).putInt(sequence++).putInt(0).put(laces.size.toByte()).put(laces).put(payload)
            b.putInt(22, Util.crc32(b.array(), 0, b.capacity(), 0))
            out.write(b.array())
        }
        page(2, 0, byteArrayOf(19), "OpusHead".toByteArray() + byteArrayOf(1, 1, 0, 0, -128, -69, 0, 0, 0, 0, 0))
        val tags = "OpusTags".toByteArray() + ByteArray(8 + padding)
        val continued = tags.size >= 255 * 255
        if (continued) page(0, -1, ByteArray(255) { -1 }, tags.copyOf(255 * 255))
        val rest = if (continued) tags.copyOfRange(255 * 255, tags.size) else tags
        val tagLaces = ByteArray(rest.size / 255) { -1 } + (rest.size % 255).toByte()
        page(if (continued) 1 else 0, 0, tagLaces, rest)
        val packet = byteArrayOf(-5, 65, -3, -1, -2) + ByteArray(253)
        val audio = ByteArray(packets * packet.size) { packet[it % packet.size] }
        var offset = 0
        for (start in 0 until 2 * packets step 255) {
            val count = minOf(255, 2 * packets - start)
            val laces = ByteArray(count) { if ((it + start) % 2 == 0) -1 else 3 }
            val end = offset + laces.sumOf { it.toInt() and 0xff }
            val last = end == audio.size
            val flags = start % 2 + if (last) 4 else 0
            page(flags, (start + count) / 2 * 960L, laces, audio.copyOfRange(offset, end), if (last) lastSerial else 7)
            offset = end
        }
        return out.toByteArray()
    }

    /** 20 ms Opus silence packets, with optional padding and a packet spanning two pages. */
    internal fun recording(
        pages: Int = 110,
        large: Boolean = false,
        lastSerial: Int = 7,
        largeFirst: Boolean = false,
        continued: Boolean = false,
        packets: Int = 250,
        lastPackets: Int = 200,
        missing: Int = 0,
        paddedPages: Boolean = false,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        var sequence = 0
        fun page(flags: Int, samples: Long, packet: ByteArray, count: Int = 1, serial: Int = 7) {
            val b = ByteBuffer.allocate(27 + count * (1 + packet.size)).order(ByteOrder.LITTLE_ENDIAN)
            b.put("OggS".toByteArray()).put(0).put(flags.toByte()).putLong(samples)
            b.putInt(serial).putInt(sequence++).putInt(0).put(count.toByte())
            repeat(count) { b.put(packet.size.toByte()) }
            repeat(count) { b.put(packet) }
            b.putInt(22, Util.crc32(b.array(), 0, b.capacity(), 0))
            out.write(b.array())
        }
        page(2, 0, "OpusHead".toByteArray() + byteArrayOf(1, 1, 0, 0, -128, -69, 0, 0, 0, 0, 0))
        page(0, 0, "OpusTags".toByteArray() + ByteArray(8))
        val silence = byteArrayOf(-8, -1, -2)
        val padded = byteArrayOf(-5, 65, 96, -1, -2) + ByteArray(96)
        var granule = 0L
        repeat(pages) {
            val count = if (it == 3) packets - missing else packets
            granule += count * 960L
            page(0, granule, if (paddedPages || (it == 0 && largeFirst)) padded else silence, count)
        }
        if (continued) {
            val split = byteArrayOf(-5, 65, -3, -1, -2) + ByteArray(253)
            page(0, -1L, split.copyOf(255))
            page(5, granule + 960, split.copyOfRange(255, split.size))
        } else {
            page(4, granule + lastPackets * 960L, if (paddedPages || large) padded else silence, lastPackets, lastSerial)
        }
        return out.toByteArray()
    }
}
