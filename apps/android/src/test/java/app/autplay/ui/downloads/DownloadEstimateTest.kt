package app.autplay.ui.downloads

import app.autplay.download.TransferProgress
import app.autplay.download.TransferRate
import app.autplay.work.CatalogDownloadProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DownloadEstimateTest {
    @Test fun phoneRateRequiresMeasuredProgressAndExpiresOnStall() {
        val rate = TransferRate()
        assertNull(rate.sample(0, 0))
        assertNull(rate.sample(1_000, 6_000))
        assertEquals(6_000.0, rate.sample(2_000, 12_000)!!, 0.01)
        assertNull(rate.sample(12_000, 12_000))
    }

    @Test fun byteEstimateIncludesQueuedFilesAndHidesWhileNothingTransfers() {
        val active = TransferProgress(200_000, 800_000, 10_000.0)
        assertEquals(1..2, transferWaitMinutes(listOf(active)))
        assertEquals(1..4, transferWaitMinutes(listOf(active, null)))
        assertEquals(3..8, transferWaitMinutes(listOf(active, null, null, null)))
        assertNull(transferWaitMinutes(listOf(active.copy(bytesPerSecond = null), null)))
    }

    @Test fun vaultEstimateStartsAfterTwoCompletedTracksAndDoesNotRunDuringSourceWait() {
        val progress = CatalogDownloadProgress("downloading", 20, 18, 2, 0, sourceTotal = 20, sourceProcessed = 12)
        assertNull(progress.waitSample("catalog_download_waiting_for_acquisition"))
        assertEquals(CollectionWaitSample(2.0, 20), progress.waitSample(null))
        val estimate = CollectionWaitEstimate(20)
        assertNull(estimate.observe(0, 2.0))
        assertNull(estimate.observe(15_000, 3.0))
        assertEquals(3..6, estimate.observe(30_000, 4.0))
    }
}
