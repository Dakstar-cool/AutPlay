package app.autplay.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties
import app.autplay.R
import app.autplay.application.recommendation.HomeWheelMix
import app.autplay.application.recommendation.WaveActivities
import app.autplay.application.search.LibrarySearchKind

/** Playlists and waves are local destinations, never wire values for the server search API. */
internal enum class LibrarySearchCategory(val label: Int, val field: LibrarySearchKind?) {
    Track(R.string.library_section_tracks, LibrarySearchKind.Track),
    Artist(R.string.library_section_artists, LibrarySearchKind.Artist),
    Album(R.string.library_section_albums, LibrarySearchKind.Album),
    Playlist(R.string.library_section_playlists, null),
    Wave(R.string.variation_wave, null),
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LibraryCategoryMenu(category: LibrarySearchCategory, select: (LibrarySearchCategory) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val imeVisible = WindowInsets.isImeVisible
    var keepInputFocus by remember { mutableStateOf(false) }
    BackHandler(enabled = open && keepInputFocus) { open = false }
    Box {
        IconButton(
            onClick = {
                // A focusable popup would take the active IME connection away from the query.
                keepInputFocus = imeVisible
                open = true
            },
            modifier = Modifier.testTag("search-kind-picker"),
        ) {
            Icon(painterResource(R.drawable.ic_autplay_more_vertical),
                stringResource(R.string.search_kind_label, stringResource(category.label)))
        }
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            properties = PopupProperties(focusable = !keepInputFocus),
        ) {
            LibrarySearchCategory.entries.forEach { option ->
                DropdownMenuItem(text = { Text(stringResource(option.label)) },
                    leadingIcon = { RadioButton(selected = option == category, onClick = null) },
                    modifier = Modifier.testTag("search-kind-${option.name.lowercase()}"),
                    onClick = {
                        open = false
                        if (category != option) select(option)
                    })
            }
        }
    }
}

@Composable
internal fun WaveSearchResults(
    query: String, mixes: Map<String, HomeWheelMix>, allowed: Boolean, padding: PaddingValues,
    play: (HomeWheelMix) -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val names = remember(context, mixes.keys) {
        namedWaveSearchIndex(context) + app.autplay.application.recommendation.PlaylistThemes.searchNames(mixes.keys)
    }
    val matches = remember(query, names) { WaveActivities.search(query, names) }
    LazyColumn(Modifier.testTag("wave-search-results"), contentPadding = PaddingValues(
        start = 16.dp, end = 16.dp, top = 12.dp, bottom = padding.calculateBottomPadding() + 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (matches.isEmpty()) item { Text(stringResource(R.string.search_empty)) }
        items(matches, key = { it }) { id ->
            val mix = mixes[id]
            val reason = when {
                mix == null -> stringResource(R.string.home_wheel_unavailable)
                !allowed -> stringResource(R.string.home_my_wave_locked)
                else -> null
            }
            val row = Modifier.testTag("wave-search-$id")
            ListItem(
                modifier = if (mix != null && allowed) row.clickable { play(mix) } else row,
                headlineContent = { Text(requireNotNull(homeWaveGenreLabel(id))) },
                supportingContent = if (reason == null) null else { { Text(reason) } },
                leadingContent = { AutPlayPlatformIcon(AutPlayIcon.Wave, null) },
                trailingContent = if (reason != null) null else { {
                    AutPlayPlatformIcon(AutPlayIcon.Play, stringResource(R.string.action_play))
                } },
            )
        }
    }
}
