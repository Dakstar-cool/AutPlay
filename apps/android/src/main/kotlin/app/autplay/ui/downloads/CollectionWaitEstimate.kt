package app.autplay.ui.downloads

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import app.autplay.R
import app.autplay.work.CatalogDownloadProgress
import kotlin.math.ceil
import kotlin.math.floor
import kotlinx.coroutines.delay

internal enum class CollectionWaitStage { Sources, Vault, Device }

internal data class CollectionWaitSample(val stage: CollectionWaitStage, val processed: Double, val total: Int)

internal fun CatalogDownloadProgress.waitSample(waitReason: String?): CollectionWaitSample? {
    val waitingForOtherWork = waitReason != null && waitReason != "catalog_download_waiting_for_acquisition"
    if (phase != "downloading" || waitingForOtherWork) return null
    return if (sourceTotal > 0) CollectionWaitSample(CollectionWaitStage.Sources, sourceProcessed.toDouble(), sourceTotal)
    else CollectionWaitSample(CollectionWaitStage.Vault, processed.toDouble(), total)
}

internal class CollectionWaitEstimate(private val stage: CollectionWaitStage, private val total: Int) {
    private var startedAt = 0L
    private var startedAtCount: Double? = null
    private var highestCount = 0.0
    private var samples = 0

    fun observe(now: Long, count: Double): IntRange? {
        if (!count.isFinite() || count < 0 || count >= total) return null
        val initial = startedAtCount ?: run {
            startedAtCount = count
            highestCount = count
            startedAt = now
            return null
        }
        if (count > highestCount) {
            highestCount = count
            samples++
        }
        val device = stage == CollectionWaitStage.Device
        val elapsed = now - startedAt
        val processed = count - initial
        val minimumElapsed = if (device) 3_000L else 30_000L
        val minimumProcessed = if (device) 0.5 else 2.0
        if (samples < 2 || elapsed < minimumElapsed || processed < minimumProcessed) return null
        val remainingMinutes = (total - count) * elapsed / processed / 60_000.0
        if (remainingMinutes > 12 * 60) return null
        if (remainingMinutes * 1.5 < 1) return 0..0
        val step = if (remainingMinutes >= 15) 5 else 1
        val lower = (floor(remainingMinutes * 0.75 / step).toInt() * step).coerceAtLeast(1)
        val upper = (ceil(remainingMinutes * 1.5 / step).toInt() * step).coerceAtLeast(lower + 1)
        return lower..upper
    }
}

@Composable
internal fun collectionWaitLabel(operation: String?, sample: CollectionWaitSample?): String? {
    if (operation == null || sample == null || sample.total < 1 || sample.processed >= sample.total) return null
    val estimator = remember(operation, sample.stage, sample.total) { CollectionWaitEstimate(sample.stage, sample.total) }
    var minutes by remember(estimator) { mutableStateOf<IntRange?>(null) }
    LaunchedEffect(estimator, sample.processed) {
        minutes = estimator.observe(SystemClock.elapsedRealtime(), sample.processed)
        if (minutes != null) {
            delay(if (sample.stage == CollectionWaitStage.Device) 30_000L else 180_000L)
            minutes = null
        }
    }
    val range = minutes ?: return null
    val sources = sample.stage == CollectionWaitStage.Sources
    if (range.last == 0) {
        return stringResource(if (sources) R.string.download_wait_sources_under_minute else R.string.download_wait_under_minute)
    }
    val duration = stringResource(R.string.download_wait_range, range.first, range.last)
    return stringResource(if (sources) R.string.download_wait_sources else R.string.download_wait_remaining, duration)
}
