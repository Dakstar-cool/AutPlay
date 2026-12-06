package app.autplay.ui.downloads

import app.autplay.work.CatalogDownloadProgress
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CollectionWaitEstimateTest {
    @Test fun sourceProgressSurvivesWorkerHandoffAndProducesARange() {
        val state = Json.parseToJsonElement("""{
            "phase":"downloading","total":160,"counts":{"vault":1,"missing":10},
            "wait_reason":"catalog_download_waiting_for_acquisition",
            "source_progress":{"total":149,"processed":21}
        }""").jsonObject
        val progress = requireNotNull(CatalogDownloadProgress.from(state))
        val restored = requireNotNull(CatalogDownloadProgress.from(progress.asData()))
        assertEquals(progress, restored)
        val sample = requireNotNull(restored.waitSample(restored.waitReason))
        assertEquals(CollectionWaitSample(CollectionWaitStage.Sources, 21.0, 149), sample)
        assertNull(restored.waitSample("catalog_download_waiting_for_turn"))
        assertNull(restored.copy(phase = "paused").waitSample(null))

        val estimate = CollectionWaitEstimate(sample.stage, sample.total)
        assertNull(estimate.observe(1_000L, sample.processed))
        assertNull(estimate.observe(31_000L, 22.0))
        assertEquals(45..95, estimate.observe(61_000L, 23.0))
    }

    @Test fun playlistEstimateMeasuresOnlyNewTransfers() {
        val estimate = CollectionWaitEstimate(CollectionWaitStage.Device, 20)
        assertNull(estimate.observe(1_000L, 16.0))
        assertNull(estimate.observe(3_000L, 16.2))
        assertEquals(0..0, estimate.observe(5_000L, 17.0))
        assertNull(estimate.observe(8_000L, 20.0))
    }
}
