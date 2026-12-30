package app.autplay

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.autplay.application.library.CoreReleaseSummary
import app.autplay.application.library.HomeReleaseWindow
import app.autplay.application.recommendation.ReleasePeriod
import app.autplay.application.recommendation.matchesReleaseArtist
import app.autplay.application.recommendation.releasePeriod
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.dao.RecentRelevantReleaseRow
import app.autplay.ui.HomeReleaseStatus
import java.time.LocalDate

internal data class HomeReleaseFeed(
    val cards: List<CoreReleaseSummary> = emptyList(),
    val status: HomeReleaseStatus = HomeReleaseStatus.Ready,
    val lastRelease: CoreReleaseSummary? = null,
    val external: ExternalReleaseFeed = ExternalReleaseFeed(),
    val verifiedAudience: Boolean = false,
    // Keep eligible editions until Vault membership is known. A newer unavailable
    // edition must not mask a playable one in the same group or in the fallback.
    val editions: List<CoreReleaseSummary> = cards,
    val previous: List<CoreReleaseSummary> = listOfNotNull(lastRelease),
)

private val reissue = Regex(
    """\b(?:re[ -]?(?:issue(?:d)?|release(?:d)?|master(?:ed)?)|anniversary edition|переиздание|ремастер(?:инг)?)\b""",
    RegexOption.IGNORE_CASE)
internal fun isHomeReissue(title: String): Boolean = reissue.containsMatchIn(title)

/** Earliest known issue per confirmed group. For year-only evidence we can only exclude later years. */
private fun firstIssues(candidates: List<CoreReleaseSummary>, today: LocalDate): Map<String, String> {
    val first = mutableMapOf<String, String>()
    for (card in candidates) {
        val group = card.releaseGroup ?: continue
        val date = card.releaseDateText ?: continue
        val month = when {
            date.length == 4 && (date.toIntOrNull() ?: 0) in 1..today.year -> "$date-12"
            releasePeriod(date, today, 0) != null -> date.take(7)
            else -> continue
        }
        first[group] = minOf(first[group] ?: month, month)
    }
    return first
}

/** Use the original ISO value for ordering. Within a month a dated day sorts after the shorter YYYY-MM. */
internal fun releaseFeedOn(
    candidates: List<CoreReleaseSummary>, today: LocalDate, daysBack: Long,
    artists: Set<String>? = null, latestCount: Int = candidates.size,
): HomeReleaseFeed {
    val first = firstIssues(candidates, today)
    val recent = mutableListOf<CoreReleaseSummary>()
    val earlier = mutableListOf<CoreReleaseSummary>()
    for ((index, card) in candidates.withIndex()) {
        val date = card.releaseDateText ?: continue
        if (isHomeReissue(card.title) || first[card.releaseGroup]?.let { it < date.take(7) } == true) continue
        if (artists != null && !matchesReleaseArtist(card.artistName, artists)) continue
        when (releasePeriod(date, today, daysBack)) {
            // Only latest is curated. The full discography is evidence for old editions and the fallback.
            ReleasePeriod.Recent -> if (index < latestCount) recent += card
            ReleasePeriod.Earlier -> earlier += card
            null -> Unit
        }
    }
    val editions = recent.sortedByDescending { it.releaseDateText }.distinctBy { it.stableId }
    return HomeReleaseFeed(editions.distinctBy { it.releaseGroup ?: "edition:${it.stableId}" },
        lastRelease = earlier.maxByOrNull { it.releaseDateText.orEmpty() },
        editions = editions, previous = earlier.distinctBy { it.stableId })
}

/** A catalogue hit is discovery evidence only. Resolve every route against this profile's Vault. */
internal fun deliveredHomeReleases(
    recent: List<CoreReleaseSummary>, previous: List<CoreReleaseSummary>,
    targets: Map<String, HomeVaultTarget>, library: List<CoreReleaseSummary>,
    weekly: List<RecentRelevantReleaseRow>,
    status: HomeReleaseStatus = HomeReleaseStatus.Ready,
): HomeReleaseFeed {
    val ids = targets.mapValues { it.value.id }
    fun delivered(candidates: List<CoreReleaseSummary>): List<CoreReleaseSummary> {
        val playable = candidates.mapNotNull { card ->
            val mbid = card.mbid ?: return@mapNotNull null
            if (mbid !in targets) return@mapNotNull null
            card.copy(stableId = mbid, catalogueOnly = true)
        }.sortedByDescending { it.releaseDateText }
        return mergeHomeWeeklyReleases(emptyList(), playable, library = library,
            ownedIds = ids, weekly = weekly).filterNot { it.catalogueOnly }.map { card ->
            card.copy(artworkTrackId = card.artworkTrackId ?: targets[card.mbid]?.artworkTrackId)
        }
    }
    val cards = delivered(recent)
    if (cards.isNotEmpty()) return HomeReleaseFeed(cards)
    val last = delivered(previous).firstOrNull()
    // Keep an already playable fallback while the catalogue checks newer editions.
    if (last != null) return HomeReleaseFeed(lastRelease = last)
    return HomeReleaseFeed(status = if (status == HomeReleaseStatus.Ready) HomeReleaseStatus.Empty else status)
}

@Composable
internal fun rememberHomeReleaseFeed(
    context: Context, binding: ClientEventBinding?, window: HomeReleaseWindow,
    weekly: List<RecentRelevantReleaseRow>, local: HomeReleaseFeed,
    personal: HomeReleaseFeed, taste: ReleaseTaste,
): HomeReleaseFeed {
    if (binding == null) return HomeReleaseFeed()
    val recent = remember(personal.editions, local.editions) { personal.editions + local.editions }
    val previous = remember(personal.previous, local.previous) { personal.previous + local.previous }
    val mbids = remember(recent, previous) {
        (recent + previous).mapNotNull { it.mbid }.distinct().sorted()
    }
    // A new artist adds IDs to the same owner's list. Keep the existing matches during
    // that lookup. deliveredHomeReleases only uses IDs still present in the feed.
    val vault = key(binding) {
        val flow = remember(mbids) {
            homeVaultTargets(AutPlayRuntime.database(context).catalogProjectionDao(), binding.serverProfileId.value, mbids)
        }
        flow.collectAsStateWithLifecycle(initialValue = null).value
    }
    val feed = remember(recent, previous, window.visible, weekly, vault, personal.status) {
        val status = if (vault == null && mbids.isNotEmpty() && personal.status == HomeReleaseStatus.Ready)
            HomeReleaseStatus.Updating else personal.status
        deliveredHomeReleases(recent, previous, vault.orEmpty(), window.visible, weekly, status)
    }
    return remember(feed, recent, taste) {
        feed.copy(cards = orderReleases(feed.cards, recent, taste))
    }
}

/** A year alone cannot identify a month. Ignore years outside the feed. */
internal fun ArtistOverview.releaseStatus(today: LocalDate, daysBack: Long): HomeReleaseStatus {
    if (refreshing || !latestComplete) return HomeReleaseStatus.Updating
    val start = today.minusDays(daysBack)
    val incomplete = (latest.items + releases.items).distinctBy { it.entityId }.any { item ->
        if (item.browseTarget == null) return@any false
        val date = item.releaseDate ?: return@any true
        if (date.length != 4) return@any false
        date in start.toString().take(date.length)..today.toString().take(date.length)
    }
    return if (incomplete) HomeReleaseStatus.PartialDate else HomeReleaseStatus.Ready
}

internal fun Iterable<HomeReleaseStatus>.combinedReleaseStatus(): HomeReleaseStatus = when {
    HomeReleaseStatus.Updating in this -> HomeReleaseStatus.Updating
    HomeReleaseStatus.Unavailable in this -> HomeReleaseStatus.Unavailable
    HomeReleaseStatus.Delayed in this -> HomeReleaseStatus.Delayed
    HomeReleaseStatus.PartialDate in this -> HomeReleaseStatus.PartialDate
    else -> HomeReleaseStatus.Ready
}
