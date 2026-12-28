package app.autplay.ui

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import kotlinx.coroutines.flow.first
import kotlin.math.abs
import kotlin.math.roundToInt

/** Center the opening row as the sheet settles. Never follow playback or override a drag. */
@Composable
internal fun CenteredPlaybackList(
    currentIndex: Int, currentKey: String?, modifier: Modifier, spacing: Dp,
    state: LazyListState = rememberLazyListState(),
    content: LazyListScope.() -> Unit,
) {
    var dragged by remember(state) { mutableStateOf(false) }
    var anchor by remember(state) { mutableStateOf<String?>(null) }
    val height by remember(state) { derivedStateOf { state.layoutInfo.viewportSize.height } }
    var before by remember { mutableIntStateOf(0) }
    var after by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    LazyColumn(modifier = modifier, state = state,
        contentPadding = with(density) { PaddingValues(top = before.toDp(), bottom = after.toDp()) },
        verticalArrangement = Arrangement.spacedBy(spacing), content = content)

    LaunchedEffect(state) {
        state.interactionSource.interactions.first { it is DragInteraction.Start }
        dragged = true
    }
    // A modal can first measure the list before applying the system bar insets.
    // Recompute for its final viewport even when the current entry hasn't changed.
    LaunchedEffect(state, currentKey, currentIndex, height, dragged) {
        if (dragged || height == 0 || currentKey == null || currentIndex < 0) return@LaunchedEffect
        if (anchor != null && anchor != currentKey) return@LaunchedEffect
        state.scrollToItem(currentIndex)
        repeat(3) {
            val delta = snapshotFlow {
                val layout = state.layoutInfo
                layout.visibleItemsInfo.firstOrNull { it.key == currentKey }?.let { row ->
                    row.offset + row.size / 2f - (layout.viewportStartOffset + layout.viewportEndOffset) / 2f
                }
            }.first { it != null } ?: return@LaunchedEffect
            val remaining = (delta - state.scrollBy(delta)).roundToInt()
            if (abs(remaining) <= 1) {
                anchor = currentKey
                return@LaunchedEffect
            }
            if (remaining < 0) before -= remaining else after += remaining
            snapshotFlow { state.layoutInfo }.first { it.beforeContentPadding == before && it.afterContentPadding == after }
        }
        anchor = currentKey
    }
}
