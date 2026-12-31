package app.autplay.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.ui.core.DetailKind
import app.autplay.ui.core.DetailTarget
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

public enum class HomeReleaseStatus { Ready, Empty, PartialDate, Updating, Delayed, Unavailable }

internal fun HomeReleaseUiItem.detailTarget(): DetailTarget = if (catalogueOnly) {
    DetailTarget(DetailKind.CatalogRelease, id, title, artist, dateText)
} else DetailTarget(DetailKind.Release, id)

internal fun HomeReleaseStatus.emptyMessage(): Int? = when (this) {
    HomeReleaseStatus.Ready -> null
    HomeReleaseStatus.Empty -> R.string.home_empty_releases
    HomeReleaseStatus.PartialDate -> R.string.release_feed_partial_date
    HomeReleaseStatus.Updating -> R.string.release_feed_updating
    HomeReleaseStatus.Delayed -> R.string.release_feed_delayed
    HomeReleaseStatus.Unavailable -> R.string.release_feed_unavailable
}

/** Browsing does not mark releases as seen, dismiss them, or create recommendation feedback. */
@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun HomeReleaseSection(
    releases: List<HomeReleaseUiItem>,
    status: HomeReleaseStatus,
    lastRelease: HomeReleaseUiItem? = null,
    onOpenRelease: (String) -> Unit,
) {
    val message = status.emptyMessage()
    // The sheet has its own Android window. Format its dates in the same language as Home.
    val locale = LocalConfiguration.current.locales[0]
    val tiles = remember(releases) {
        releases.filterNot { it.catalogueOnly }.sortedWith(
            compareBy<HomeReleaseUiItem> { it.artistRank }.thenByDescending { it.dateText },
        )
    }
    val empty = tiles.isEmpty()
    if (empty && message == null) {
        val last = lastRelease?.takeUnless { it.catalogueOnly } ?: return
        val date = releaseDateLabel(last.dateText, locale) ?: return
        LastRelease(last, date) { onOpenRelease(last.id) }
        return
    }
    var showAll by rememberSaveable { mutableStateOf(false) }
    val title = stringResource(R.string.home_release_feed_title)
    val largeText = LocalDensity.current.fontScale >= 1.5f
    Column(Modifier.testTag("home-releases-section"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
            if (!empty) TextButton(onClick = { showAll = true }, modifier = Modifier.testTag("home-releases-all")) {
                Text(stringResource(R.string.home_release_feed_all))
            }
        }
        if (empty && message != null) {
            Text(
                stringResource(message),
                Modifier.testTag("home-release-status").semantics { liveRegion = LiveRegionMode.Polite },
                color = AutPlayTokens.colors.mutedText,
            )
            return@Column
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val coverWidth = if (largeText) (maxWidth * 0.8f).coerceIn(200.dp, 300.dp)
                else ((maxWidth - 20.dp) / 2.15f).coerceIn(120.dp, 216.dp)
            LazyRow(
                modifier = Modifier.fillMaxWidth().testTag("home-release-strip"),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(tiles, key = HomeReleaseUiItem::id) { release ->
                    ReleaseCover(release, locale, Modifier.width(coverWidth), onOpenRelease)
                }
            }
        }
    }
    if (showAll && !empty) {
        ModalBottomSheet(
            onDismissRequest = { showAll = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = AutPlayTokens.colors.raisedSurface,
            tonalElevation = 0.dp,
        ) {
            Column(Modifier.fillMaxWidth().fillMaxHeight(0.8f).testTag("home-releases-sheet")) {
                Text(title, Modifier.padding(horizontal = 20.dp, vertical = 12.dp).semantics { heading() },
                    style = MaterialTheme.typography.headlineSmall)
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(if (largeText) 220.dp else 132.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.weight(1f).fillMaxWidth().testTag("home-releases-list"),
                    contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 28.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    gridItems(tiles, key = HomeReleaseUiItem::id) { release ->
                        ReleaseCover(release, locale, Modifier.fillMaxWidth()) { id ->
                            showAll = false
                            onOpenRelease(id)
                        }
                    }
                }
            }
        }
    }
}

internal fun releaseDateLabel(date: String?, locale: Locale): String? = try {
    when (date?.length) {
        7 -> YearMonth.parse(date).format(DateTimeFormatter.ofPattern("LLLL uuuu", locale))
        10 -> LocalDate.parse(date).format(DateTimeFormatter.ofPattern(
            if (locale.language == "ru") "d MMMM uuuu" else "MMMM d, uuuu", locale))
        else -> null
    }
} catch (_: DateTimeParseException) { null }

@Composable
private fun LastRelease(release: HomeReleaseUiItem, date: String, onClick: () -> Unit) {
    Column(Modifier.testTag("home-releases-section"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(R.string.home_release_feed_title), Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleLarge)
        Text(stringResource(R.string.release_feed_last), style = MaterialTheme.typography.labelLarge,
            color = AutPlayTokens.colors.mutedText)
        Row(Modifier.fillMaxWidth().testTag("home-release:${release.id}").clickable(role = Role.Button, onClick = onClick),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            AutPlayArtwork(release.title, size = 56.dp, trackId = release.artworkTrackId, catalogCoverId = release.releaseMbid)
            Column(Modifier.weight(1f)) {
                Text(release.title, style = MaterialTheme.typography.titleMedium)
                Text(release.artist, style = MaterialTheme.typography.bodyMedium, color = AutPlayTokens.colors.mutedText)
                Text(date, style = MaterialTheme.typography.bodySmall, color = AutPlayTokens.colors.mutedText)
            }
            AutPlayPlatformIcon(AutPlayIcon.ChevronDown, null, Modifier.rotate(-90f), tint = AutPlayTokens.colors.mutedText)
        }
    }
}

@Composable
private fun ReleaseCover(release: HomeReleaseUiItem, locale: Locale, modifier: Modifier, onOpenRelease: (String) -> Unit) {
    val caption = releaseDateLabel(release.dateText, locale)
    Column(modifier) {
        CollectionCoverTile(release.title, release.artworkTrackId, release.artist,
            Modifier.fillMaxWidth().testTag("home-release:${release.id}"),
            caption = caption, catalogCoverId = release.releaseMbid) { onOpenRelease(release.id) }
        if (release.fromSubscription) Text(stringResource(R.string.subscription_release),
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
    }
}
