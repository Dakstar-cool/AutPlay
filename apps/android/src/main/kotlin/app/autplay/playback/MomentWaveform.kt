package app.autplay.playback

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.ConnectivityManager
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import app.autplay.WaveConnection
import app.autplay.data.settings.StreamQuality
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.download.MediaDownloadComponents
import app.autplay.waveConnection
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull

private const val MAX_VAULT_BYTES = 12 * 1024 * 1024

/** Optional analysis only. Neither an audio output nor a listening session is opened. */
@UnstableApi
internal suspend fun momentWaveform(context: Context, source: MomentSource): FloatArray? = withTimeoutOrNull(25_000) {
    try {
        val audio = source.source
        val vault = if (audio.source == SelectedAudioSource.LOCAL_URI) null
            else vaultAudio(context, audio) ?: return@withTimeoutOrNull null
        val task = currentCoroutineContext()
        runInterruptible(Dispatchers.IO) {
            val extractor = MediaExtractor()
            try {
                if (vault == null) extractor.setDataSource(context, audio.runtimeUri, null)
                else extractor.setDataSource(vault)
                val index = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                } ?: return@runInterruptible null
                extractor.selectTrack(index)
                val format = extractor.getTrackFormat(index)
                val bins = MomentBins(source.bounds)
                val endUs = source.bounds.endMs * 1000
                if (format.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_RAW) {
                    val pcm = ByteBuffer.allocateDirect(256 * 1024)
                    while (extractor.sampleTime in 0 until endUs) {
                        task.ensureActive()
                        pcm.clear()
                        val size = extractor.readSampleData(pcm, 0)
                        if (size <= 0) break
                        pcm.position(0).limit(size)
                        bins.add(pcm, extractor.sampleTime, format)
                        if (!extractor.advance()) break
                    }
                } else {
                    decodeWaveform(extractor, format, endUs, bins) { task.ensureActive() }
                }
                bins.levels()
            } finally {
                extractor.release()
            }
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        // Unsupported format, unavailable bytes or a revoked grant must not block editing.
        null
    }
}

/** Feed random extractor reads from one bounded compressed copy, never one HTTP range per seek. */
@UnstableApi
private suspend fun vaultAudio(context: Context, audio: ResolvedPlaybackSource): MediaDataSource? {
    val uri = audio.runtimeUri
    // Let active playback fill its reserve before any speculative Vault read.
    if (audio.source == SelectedAudioSource.VAULT_STREAM) PlaybackNetworkPriority.current.awaitAudio()
    val settings = applicationNonSecretSettingsStore(context).settings.first()
    if (settings.accountSignedOut || settings.activeServerProfileId?.value != uri.authority ||
        uri.scheme != AndroidPlaybackSourceResolver.VAULT_SCHEME) return null
    val task = currentCoroutineContext()
    return runInterruptible(Dispatchers.IO) {
        val components = MediaDownloadComponents.get(context)
        val key = uri.toString()
        val cached = listOf(components.downloadCache, components.streamCache).firstOrNull {
            val length = ContentMetadata.getContentLength(it.getContentMetadata(key))
            length > 0 && it.isCached(key, 0, length)
        }
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val reader = if (cached != null) {
            val source = CacheDataSource.Factory().setCache(cached).createDataSource()
            if (cached === components.streamCache) protectedStreamReader(source) else source
        } else {
            if (audio.source != SelectedAudioSource.VAULT_STREAM || settings.streamQuality != StreamQuality.ORIGINAL ||
                connectivity.waveConnection() != WaveConnection.FAST
            ) return@runInterruptible null
            PlaybackMediaSourceFactory.cachedVault(context).createDataSource()
        }
        try {
            val length = reader.open(DataSpec(uri))
            if (length !in 1..MAX_VAULT_BYTES.toLong()) return@runInterruptible null
            val bytes = ByteArray(length.toInt())
            var offset = 0
            var recheck = 1024 * 1024
            while (offset < bytes.size) {
                task.ensureActive()
                if (cached == null && offset >= recheck) {
                    if (connectivity.waveConnection() != WaveConnection.FAST) return@runInterruptible null
                    recheck += 1024 * 1024
                }
                val count = reader.read(bytes, offset, minOf(64 * 1024, bytes.size - offset))
                if (count <= 0) return@runInterruptible null
                offset += count
            }
            object : MediaDataSource() {
                override fun getSize() = length
                override fun close() = Unit
                override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                    if (size == 0) return 0
                    if (position !in 0 until length) return -1
                    val from = position.toInt()
                    val count = minOf(size, bytes.size - from)
                    bytes.copyInto(buffer, offset, from, from + count)
                    return count
                }
            }
        } finally {
            reader.close()
        }
    }
}

private fun decodeWaveform(
    extractor: MediaExtractor, input: MediaFormat, endUs: Long, bins: MomentBins, checkActive: () -> Unit,
) {
    val codec = MediaCodec.createDecoderByType(requireNotNull(input.getString(MediaFormat.KEY_MIME)))
    try {
        codec.configure(input, null, null, 0)
        codec.start()
        val info = MediaCodec.BufferInfo()
        var draining = false
        var output: MediaFormat? = null
        while (true) {
            checkActive()
            val next = if (draining) -1 else codec.dequeueInputBuffer(0)
            if (next >= 0) {
                val time = extractor.sampleTime
                val size = if (time in 0 until endUs) extractor.readSampleData(checkNotNull(codec.getInputBuffer(next)), 0) else -1
                if (size < 0) {
                    codec.queueInputBuffer(next, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    draining = true
                } else {
                    codec.queueInputBuffer(next, 0, size, time, 0)
                    extractor.advance()
                }
            }
            val decoded = codec.dequeueOutputBuffer(info, if (next < 0) 2_000L else 0L)
            if (decoded == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) output = codec.outputFormat
            if (decoded < 0) continue
            try {
                if (info.size > 0) {
                    val pcm = checkNotNull(codec.getOutputBuffer(decoded))
                    bins.add(pcm, info.presentationTimeUs, output ?: codec.outputFormat)
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            } finally {
                codec.releaseOutputBuffer(decoded, false)
            }
        }
    } finally {
        codec.release()
    }
}

/** Bin by original presentation time, including when a PCM buffer straddles either trim edge. */
internal class MomentBins(window: PlaybackWindow, private val count: Int = 224) {
    private val startUs = window.startMs * 1000
    private val durationUs = (window.endMs - window.startMs) * 1000
    private val power = DoubleArray(count)
    private val samples = IntArray(count)

    fun add(pcm: ByteBuffer, ptsUs: Long, format: MediaFormat) {
        val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) format.getInteger(MediaFormat.KEY_PCM_ENCODING)
            else AudioFormat.ENCODING_PCM_16BIT
        require(encoding == AudioFormat.ENCODING_PCM_16BIT || encoding == AudioFormat.ENCODING_PCM_FLOAT)
        add(pcm, ptsUs, format.getInteger(MediaFormat.KEY_SAMPLE_RATE), format.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
            encoding == AudioFormat.ENCODING_PCM_FLOAT)
    }

    fun add(pcm: ByteBuffer, ptsUs: Long, rate: Int, channels: Int, floatingPoint: Boolean) {
        require(rate in 1..384_000 && channels in 1..32)
        pcm.order(ByteOrder.nativeOrder())
        val frameSize = channels * if (floatingPoint) 4 else 2
        val frames = pcm.remaining() / frameSize
        for (frame in 0 until frames) {
            val elapsed = ptsUs - startUs + frame * 1_000_000L / rate
            if (elapsed >= durationUs) break
            if (elapsed < 0) {
                pcm.position(pcm.position() + frameSize)
                continue
            }
            val bin = (elapsed * count / durationUs).toInt()
            repeat(channels) {
                val value = if (floatingPoint) pcm.float.toDouble().coerceIn(-1.0, 1.0) else pcm.short / 32768.0
                power[bin] += value * value
            }
            samples[bin] += channels
        }
    }

    fun levels(): FloatArray? {
        // A truncated stream must not be shown as a long run of recorded silence.
        if (samples.count { it > 0 } * 100 < count * 95) return null
        val levels = FloatArray(count) { sqrt(power[it] / samples[it].coerceAtLeast(1)).toFloat() }
        val peak = levels.maxOrNull() ?: return null
        if (!peak.isFinite()) return null
        if (peak > 0) for (i in levels.indices) levels[i] /= peak
        return levels
    }
}
