package app.autplay.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.ForwardingExtractorOutput
import androidx.media3.extractor.ForwardingTrackOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ogg.OggExtractor
import java.io.IOException

private const val AUDIO = "AutPlay-Audio"
private const val OPUS = "opus-128"
private const val DURATION = "AutPlay-Duration-Ms"

@androidx.annotation.OptIn(UnstableApi::class)
internal fun MediaItem.isNetworkTrack(): Boolean =
    localConfiguration?.uri?.scheme == AndroidPlaybackSourceResolver.VAULT_SCHEME &&
        mediaMetadata.extras?.getString("selected_source") == SelectedAudioSource.VAULT_STREAM.name

internal fun useEconomyStream(source: String?, audio: String?): Boolean =
    source == SelectedAudioSource.VAULT_STREAM.name && audio == OPUS

@androidx.annotation.OptIn(UnstableApi::class)
internal fun MediaItem.isEconomyStream(): Boolean =
    localConfiguration?.uri?.scheme == AndroidPlaybackSourceResolver.VAULT_SCHEME &&
        useEconomyStream(mediaMetadata.extras?.getString("selected_source"), localConfiguration?.uri?.getQueryParameter("audio"))

internal fun MediaItem.withEconomyStream(enabled: Boolean): MediaItem {
    if (!isNetworkTrack() || enabled == isEconomyStream()) return this
    // Only the stable internal URI changes. Authorization resolves a fresh HTTP URI for every open.
    val uri = requireNotNull(localConfiguration).uri.buildUpon().clearQuery()
    if (enabled) uri.appendQueryParameter("audio", OPUS)
    return buildUpon().setUri(uri.build()).build()
}

internal class EconomyUnavailable(cause: Throwable? = null) : IOException("OPUS_UNAVAILABLE", cause)

internal fun economyUnavailableStatus(code: Int): Boolean = code == 406 || code == 501

private fun Map<String, List<String>>.header(name: String): String? =
    entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.singleOrNull()

// Only seek points reach open(). They carry a time in milliseconds instead of a byte
// offset. Never pass one to the original cache or a Range header. A broken connection
// must resume from the player's time via service recovery, not by reading the prefix again.

@UnstableApi
internal class EconomyDataSource(private val source: DataSource) : DataSource by source {
    // DataSource's Java default returns an empty map. Kotlin interface delegation
    // does not forward that default to the authenticated HTTP source.
    override fun getResponseHeaders(): Map<String, List<String>> = source.responseHeaders

    override fun open(dataSpec: DataSpec): Long {
        val startMs = dataSpec.position
        val request = dataSpec.buildUpon()
            .setPosition(0).setLength(C.LENGTH_UNSET.toLong())
            .setHttpRequestHeaders(dataSpec.httpRequestHeaders + mapOf(
                AUDIO to OPUS, "AutPlay-Start-Ms" to startMs.toString(),
            )).build()
        try {
            source.open(request)
        } catch (error: HttpDataSource.InvalidResponseCodeException) {
            if (economyUnavailableStatus(error.responseCode)) throw EconomyUnavailable(error)
            throw error
        }
        val headers = source.responseHeaders
        val duration = headers.header(DURATION)?.toIntOrNull() ?: 0
        if (headers.header(AUDIO) != OPUS || duration <= startMs) throw EconomyUnavailable()
        return C.LENGTH_UNSET.toLong()
    }
}

@UnstableApi
internal class EconomyExtractors(private val gain: ServerLoudness?) : ExtractorsFactory {
    override fun createExtractors(): Array<Extractor> = emptyArray()

    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> {
        val durationMs = responseHeaders.header(DURATION)?.toLongOrNull() ?: throw EconomyUnavailable()
        return arrayOf(EconomyExtractor(durationMs, gain))
    }
}

@UnstableApi
internal class EconomyExtractor(
    private val durationMs: Long,
    private val gain: ServerLoudness?,
) : Extractor {
    private var ogg = OggExtractor()
    private lateinit var output: ExtractorOutput
    private var baseUs = 0L

    private val timeline = object : SeekMap {
        override fun isSeekable() = true
        override fun getDurationUs() = durationMs * 1_000
        override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
            val ms = (timeUs / 1_000).coerceIn(0, durationMs - 1)
            return SeekMap.SeekPoints(SeekPoint(ms * 1_000, ms))
        }
    }

    override fun sniff(input: ExtractorInput) = ogg.sniff(input)

    override fun init(output: ExtractorOutput) {
        this.output = object : ForwardingExtractorOutput(output) {
            override fun seekMap(seekMap: SeekMap) = super.seekMap(timeline)
            override fun track(id: Int, type: Int): TrackOutput {
                val track = super.track(id, type)
                return object : ForwardingTrackOutput(track) {
                    override fun format(format: Format) = super.format(
                        if (gain == null) format else format.buildUpon().setCustomData(gain).build(),
                    )

                    override fun sampleMetadata(
                        timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?,
                    ) = super.sampleMetadata(baseUs + timeUs, flags, size, offset, cryptoData)
                }
            }
        }
        ogg.init(this.output)
    }

    override fun seek(position: Long, timeUs: Long) {
        baseUs = position * 1_000
        // New OpusHead, serial number and granule origin, including backward seeks.
        ogg.release()
        ogg = OggExtractor().also { it.init(output) }
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder) = ogg.read(input, seekPosition)
    override fun release() = ogg.release()
}
