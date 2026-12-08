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
import app.autplay.download.TransferProgress
import app.autplay.work.CatalogDownloadProgress
import kotlin.math.ceil
import kotlin.math.floor
import kotlinx.coroutines.delay

internal data class CollectionWaitSample(val processed: Double, val total: Int)

internal fun CatalogDownloadProgress.waitSample(waitReason: String?): CollectionWaitSample? {
    if (phase != "downloading" || waitReason != null) return null
    return CollectionWaitSample(processed.toDouble(), total)
}

internal class CollectionWaitEstimate(private val total: Int) {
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
        val elapsed = now - startedAt
        val processed = count - initial
        if (samples < 2 || elapsed < 30_000L || processed < 2.0) return null
        return waitMinutes((total - count) * elapsed / processed / 60_000.0)
    }
}

@Composable
internal fun collectionWaitLabel(operation: String?, sample: CollectionWaitSample?): String? {
    if (operation == null || sample == null || sample.total < 1 || sample.processed >= sample.total) return null
    val estimator = remember(operation, sample.total) { CollectionWaitEstimate(sample.total) }
    var minutes by remember(estimator) { mutableStateOf<IntRange?>(null) }
    LaunchedEffect(estimator, sample.processed) {
        minutes = estimator.observe(SystemClock.elapsedRealtime(), sample.processed)
        if (minutes != null) {
            delay(180_000L)
            minutes = null
        }
    }
    return downloadWaitText(minutes)
}

internal fun transferWaitMinutes(files: Collection<TransferProgress?>): IntRange? {
    val knownLengths = files.filterNotNull().map(TransferProgress::total).filter { it > 0 }
    if (knownLengths.isEmpty()) return null
    val speed = files.sumOf { it?.bytesPerSecond ?: 0.0 }
    if (speed <= 0.0) return null
    val typicalLength = knownLengths.average()
    val remaining = files.sumOf { file ->
        val total = file?.total?.takeIf { it > 0 }?.toDouble() ?: typicalLength
        (total - (file?.bytes ?: 0).coerceAtLeast(0)).coerceAtLeast(0.0)
    }
    return if (remaining > 0) waitMinutes(remaining / speed / 60.0) else null
}

private fun waitMinutes(remaining: Double): IntRange? {
    if (!remaining.isFinite() || remaining !in 0.0..720.0) return null
    if (remaining * 1.5 < 1) return 0..0
    val step = if (remaining >= 15) 5 else 1
    val lower = (floor(remaining * 0.75 / step).toInt() * step).coerceAtLeast(1)
    val upper = (ceil(remaining * 1.5 / step).toInt() * step).coerceAtLeast(lower + 1)
    return lower..upper
}

@Composable
internal fun downloadWaitText(range: IntRange?): String? {
    if (range == null) return null
    if (range.last == 0) return stringResource(R.string.download_wait_under_minute)
    val duration = stringResource(R.string.download_wait_range, range.first, range.last)
    return stringResource(R.string.download_wait_remaining, duration)
}
