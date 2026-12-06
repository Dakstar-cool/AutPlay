package app.autplay.ui.history

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import app.autplay.ui.CenteredPlaybackList
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.application.history.HistoryCursor
import app.autplay.application.history.HistoryItem
import app.autplay.application.history.HistoryRepository
import app.autplay.ui.AutPlayTrackRow
import app.autplay.ui.AutPlayStateKind
import app.autplay.ui.AutPlayStateSurface
import java.text.DateFormat
import java.util.Date

data class CurrentHistoryListen(val id: String, val trackId: String, val title: String?, val artist: String?)

data class HistoryUiState(
    val items: List<HistoryItem> = emptyList(),
    val loading: Boolean = true,
    val loadingMore: Boolean = false,
    val error: Boolean = false,
    val nextCursor: HistoryCursor? = null,
    val current: CurrentHistoryListen? = null,
)

data class HistoryUiActions(
    val retry: () -> Unit = {},
    val loadMore: () -> Unit = {},
    val play: (HistoryItem) -> Unit = {},
    val open: (HistoryItem) -> Unit = {},
    val openLibrary: () -> Unit = {},
    val openPlayer: () -> Unit = {},
)

@Composable
fun HistoryScreen(state: HistoryUiState, actions: HistoryUiActions, contentPadding: PaddingValues) {
    val current = state.current
    val savedCurrentIndex = current?.let { listen -> state.items.indexOfFirst { it.listeningEventId == listen.id } } ?: -1
    val showActive = current != null && savedCurrentIndex == -1
    Column(Modifier.fillMaxSize().padding(contentPadding).padding(horizontal = 16.dp)) {
        Text(stringResource(R.string.nav_history), Modifier.padding(vertical = 12.dp), style = MaterialTheme.typography.headlineLarge)
        Text(pluralStringResource(R.plurals.history_recent_limit, HistoryRepository.MAX_PAGE_SIZE, HistoryRepository.MAX_PAGE_SIZE),
            modifier = Modifier.padding(bottom = 8.dp), style = MaterialTheme.typography.bodySmall)
        CenteredPlaybackList(
            currentIndex = if (showActive) 0 else savedCurrentIndex,
            currentKey = current?.id?.takeUnless { state.loading },
            modifier = Modifier.fillMaxSize().testTag("history-list").semantics { testTagsAsResourceId = true },
            spacing = 12.dp,
        ) {
            if (showActive) item(current.id) {
                AutPlayTrackRow(current.title ?: stringResource(R.string.track_untitled), current.artist, current.trackId,
                    onPlay = actions.openPlayer, selected = true, detail = stringResource(R.string.queue_current),
                    showPlayIcon = false, modifier = Modifier.testTag("history-${current.id}"))
            }
            if (state.loading && state.items.isEmpty()) {
                item("history-loading") { AutPlayStateSurface(AutPlayStateKind.Loading, stringResource(R.string.history_loading)) }
            } else if (state.error && state.items.isEmpty()) {
                item("history-error") {
                    AutPlayStateSurface(
                        AutPlayStateKind.Error,
                        stringResource(R.string.history_error),
                        actionLabel = stringResource(R.string.action_retry),
                        onAction = actions.retry,
                    )
                }
            } else if (state.items.isEmpty() && !showActive) {
                item("history-empty") {
                    AutPlayStateSurface(
                        AutPlayStateKind.Empty,
                        stringResource(R.string.history_empty),
                        actionLabel = stringResource(R.string.history_open_library),
                        onAction = actions.openLibrary,
                    )
                }
            }
            items(state.items, key = HistoryItem::listeningEventId) { event ->
                val listenedAt = stringResource(R.string.history_listened_at,
                    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(event.startedAtMs)))
                val duration = stringResource(R.string.history_played_duration, formatPlayedDuration(event.playedMs))
                val exclusion = if (event.excludedFromTaste) stringResource(R.string.history_taste_excluded) else null
                AutPlayTrackRow(
                    title = event.title ?: stringResource(R.string.track_untitled),
                    artist = event.artist,
                    trackId = event.localUserTrackRefId,
                    onPlay = event.localUserTrackRefId?.let { { actions.play(event) } },
                    selected = current?.id == event.listeningEventId,
                    detail = listOfNotNull(if (current?.id == event.listeningEventId) stringResource(R.string.queue_current) else null,
                        listenedAt, duration, exclusion).joinToString(" · "),
                    modifier = Modifier.testTag("history-${event.listeningEventId}"),
                ) {
                    if (event.localUserTrackRefId != null) {
                        TextButton(onClick = { actions.open(event) }, modifier = Modifier.testTag("history-open-${event.listeningEventId}")) {
                            Text(stringResource(R.string.action_open))
                        }
                    }
                }
            }
            if (state.nextCursor != null) {
                item("history-more") {
                    Button(
                        modifier = Modifier.fillMaxWidth().testTag("history-load-more"),
                        enabled = !state.loadingMore,
                        onClick = actions.loadMore,
                    ) { Text(stringResource(if (state.loadingMore) R.string.history_loading_more else R.string.history_load_more)) }
                }
            }
            if (state.error && state.items.isNotEmpty()) {
                item("history-more-error") { Text(stringResource(R.string.history_error), color = MaterialTheme.colorScheme.error) }
            }
        }
    }
}

private fun formatPlayedDuration(playedMs: Long): String {
    val totalSeconds = (playedMs.coerceAtLeast(0) / 1_000)
    return "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)
}
