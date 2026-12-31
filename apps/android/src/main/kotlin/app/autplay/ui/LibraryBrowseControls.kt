package app.autplay.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.ui.core.LibraryFilter
import app.autplay.ui.core.LibrarySection
import app.autplay.ui.core.LibrarySort

@Composable
internal fun LibraryBrowseControls(
    state: LibraryScreenUiState,
    onFilterChange: (LibraryFilter) -> Unit,
    onSortChange: (LibrarySort) -> Unit,
    likedArtistsOnly: Boolean,
    onArtistFilterChange: (Boolean) -> Unit,
    grouping: LikedGrouping,
    onGroupChange: (LikedGrouping) -> Unit,
) {
    if (state.section == LibrarySection.Tracks) {
        val removed = state.filter == LibraryFilter.Removed
        var expanded by remember { mutableStateOf(false) }
        val loved = state.filter == LibraryFilter.Loved
        val sortLabel = if (loved) librarySortLabel(state.sort) + ", " + groupingLabel(grouping)
            else librarySortLabel(state.sort)
        Box(Modifier.padding(horizontal = AutPlayTokens.dimensions.screenPadding)) {
            TextButton(onClick = { expanded = true },
                modifier = Modifier.testTag("library-sort").semantics { stateDescription = sortLabel }) {
                Icon(painterResource(R.drawable.ic_autplay_sort), null)
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.library_sort_label))
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                if (!loved) AutPlayDropdownMenuItem(
                    text = { Text(stringResource(if (removed) R.string.library_show_current_tracks else R.string.library_removed_tracks)) },
                    modifier = Modifier.testTag("library-removed"),
                    onClick = {
                        expanded = false
                        onFilterChange(if (removed) LibraryFilter.OnDevice else LibraryFilter.Removed)
                    },
                )
                LibrarySort.entries.forEach { sort ->
                    AutPlayDropdownMenuItem(
                        text = { Text(librarySortLabel(sort)) },
                        trailingIcon = { if (sort == state.sort) AutPlayPlatformIcon(AutPlayIcon.Check, null) },
                        modifier = Modifier.testTag("library-sort-$sort").semantics { selected = state.sort == sort },
                        onClick = {
                            expanded = false
                            onSortChange(sort)
                        },
                    )
                }
                if (loved) {
                    HorizontalDivider()
                    Text(stringResource(R.string.liked_grouping),
                        Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    LikedGrouping.entries.forEach { option ->
                        val available = option != LikedGrouping.Mood
                        AutPlayDropdownMenuItem(
                            text = { Text(groupingLabel(option)) },
                            enabled = available,
                            trailingIcon = {
                                if (!available) Text(stringResource(R.string.liked_group_soon),
                                    style = MaterialTheme.typography.labelSmall)
                                else if (option == grouping) AutPlayPlatformIcon(AutPlayIcon.Check, null)
                            },
                            modifier = Modifier.testTag("library-group-$option").semantics { selected = grouping == option },
                            onClick = {
                                expanded = false
                                onGroupChange(option)
                            },
                        )
                    }
                }
            }
        }
    }
    if (state.section == LibrarySection.Artists) {
        Row(Modifier.fillMaxWidth().padding(horizontal = AutPlayTokens.dimensions.screenPadding)
            .horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            AutPlayChip(stringResource(R.string.library_artists_added), !likedArtistsOnly, { onArtistFilterChange(false) },
                Modifier.testTag("library-artists-added").semantics { selected = !likedArtistsOnly })
            AutPlayChip(stringResource(R.string.library_artists_liked), likedArtistsOnly, { onArtistFilterChange(true) },
                Modifier.testTag("library-artists-liked").semantics { selected = likedArtistsOnly })
        }
    }
}

@Composable
private fun groupingLabel(grouping: LikedGrouping): String = stringResource(when (grouping) {
    LikedGrouping.Flat -> R.string.liked_group_flat
    LikedGrouping.Month -> R.string.liked_group_month
    LikedGrouping.Genre -> R.string.liked_group_genre
    LikedGrouping.Mood -> R.string.liked_group_mood
})
