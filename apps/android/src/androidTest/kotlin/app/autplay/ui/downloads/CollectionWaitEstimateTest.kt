package app.autplay.ui.downloads

import app.autplay.work.CatalogDownloadProgress
import app.autplay.download.TransferProgress
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CollectionWaitEstimateTest {
    @Test fun sourceProgressSurvivesWorkerHandoffWithoutEstimatingAVaultWait() {
        val state = Json.parseToJsonElement("""{
            "phase":"downloading","total":160,"counts":{"vault":1,"missing":10},
            "wait_reason":"catalog_download_waiting_for_acquisition",
            "source_progress":{"total":149,"processed":21}
        }""").jsonObject
        val progress = requireNotNull(CatalogDownloadProgress.from(state))
        val restored = requireNotNull(CatalogDownloadProgress.from(progress.asData()))
        assertEquals(progress, restored)
        assertEquals(149, restored.sourceTotal)
        assertEquals(21, restored.sourceProcessed)
        assertNull(restored.waitSample(restored.waitReason))
        assertNull(restored.waitSample("catalog_download_waiting_for_turn"))
        assertNull(restored.copy(phase = "paused").waitSample(null))

        val sample = requireNotNull(restored.waitSample(null))
        assertEquals(CollectionWaitSample(11.0, 160), sample)
        val estimate = CollectionWaitEstimate(sample.total)
        assertNull(estimate.observe(1_000L, sample.processed))
        assertNull(estimate.observe(31_000L, 12.0))
        assertEquals(55..115, estimate.observe(61_000L, 13.0))
    }

    @Test fun playlistEstimateMeasuresRemainingBytesAtActiveTransferSpeed() {
        val active = TransferProgress(900_000, 1_000_000, 35_000.0)
        val pending = TransferProgress(0, 200_000)
        assertEquals(0..0, transferWaitMinutes(listOf(active, pending)))
        assertNull(transferWaitMinutes(listOf(active.copy(bytesPerSecond = null), pending)))
    }
}
