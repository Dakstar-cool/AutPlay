package app.autplay.ui

import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.ComposeTestRule
import org.junit.Assert.*

internal data class RenderedSearchRow(val id: String, val provider: String, val cover: String)

internal fun SemanticsNodeInteractionsProvider.internetTrackNodes() =
    onAllNodes(SemanticsMatcher.keyIsDefined(InternetResultIndex), useUnmergedTree = true)

internal fun SemanticsNodeInteractionsProvider.internetTrackCount() =
    onNodeWithTag("internet-music-results").fetchSemanticsNode().config[InternetResultCount]

private fun SemanticsNode.providerLabels(labels: Set<String>): List<String> {
    val text = if (config.contains(SemanticsProperties.Text)) config[SemanticsProperties.Text] else emptyList()
    return text.map { it.text.substringBefore(" · ", "") }.filter { it in labels } +
        children.flatMap { it.providerLabels(labels) }
}

/** Both fixtures show the query above the list, followed by one header and the internet rows. */
internal fun ComposeTestRule.readInternetTracks(
    labels: Set<String>,
    capture: (String) -> Unit,
): List<RenderedSearchRow> {
    val count = internetTrackCount()
    check(count in 1..25)
    val rows = internetTrackNodes()
    val list = onNodeWithTag("search-product-list")
    val results = sortedMapOf<Int, RenderedSearchRow>()
    val shots = mutableSetOf(14, 21, count - 1)
    while (results.size < count) {
        val next = (0 until count).first { it !in results }
        if (next != 0) list.performScrollToIndex(next + 1)
        waitUntil(38_000) {
            val visible = rows.fetchSemanticsNodes().filter { it.boundsInRoot.height >= 4f }
            visible.any { it.config[InternetResultIndex] == next } &&
                visible.none { it.config[SemanticsProperties.TestTag].startsWith("internet-cover-pending-") }
        }
        val visible = rows.fetchSemanticsNodes().filter { it.boundsInRoot.height >= 4f }
        for (row in visible) {
            val index = row.config[InternetResultIndex]
            check(index in 0 until count)
            val tag = row.config[SemanticsProperties.TestTag].removePrefix("internet-cover-")
            val result = RenderedSearchRow(tag.substringAfter("-"), row.providerLabels(labels).single(), tag.substringBefore("-"))
            assertTrue(result.cover in setOf("ready", "original", "missing"))
            val prior = results.put(index, result)
            if (prior != null) assertEquals(prior, result)
        }
        check(next in results)
        if (next == 0) capture("top")
        for (index in shots.toList()) if (index in results) {
            capture(index.toString())
            shots.remove(index)
        }
    }
    assertEquals(count, results.values.map { it.id }.distinct().size)
    return results.values.toList()
}
