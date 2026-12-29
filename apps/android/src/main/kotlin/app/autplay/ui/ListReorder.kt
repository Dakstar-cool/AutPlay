package app.autplay.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import app.autplay.R
import kotlin.math.abs

@Composable
internal fun rememberListReorderState(listState: LazyListState, rowContentType: Any): ListReorderState {
    val dragState = remember(listState, rowContentType) { ListReorderState(listState, rowContentType) }
    LaunchedEffect(dragState.activeId) {
        while (dragState.activeId != null) {
            withFrameNanos { }
            val scroll = dragState.edgeScroll()
            if (scroll != 0f) listState.scrollBy(scroll)
            dragState.findTarget()
        }
    }
    return dragState
}

@Composable
internal fun Modifier.listReorderModifier(
    dragState: ListReorderState,
    enabled: Boolean,
    onDrop: (String, ListDropTarget) -> Unit,
): Modifier {
    val drop by rememberUpdatedState(onDrop)
    if (!enabled) return this
    return pointerInput(dragState) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            // Only the handle hit by Compose marks this down. Keep the gesture here so
            // autoscrolling the source row out of composition does not cancel the drag.
            dragState.pressedHandle = null
            awaitPointerEvent(PointerEventPass.Main)
            val entryId = dragState.pressedHandle ?: return@awaitEachGesture
            if (!dragState.start(entryId, down.position.y)) return@awaitEachGesture
            down.consume()
            try {
                var dropped = false
                // Handle grip events before the list can turn the same gesture into a scroll.
                while (true) {
                    val change = awaitPointerEvent(PointerEventPass.Initial).changes
                        .firstOrNull { it.id == down.id } ?: break
                    if (change.changedToUpIgnoreConsumed()) {
                        change.consume()
                        dropped = true
                        break
                    }
                    if (!change.pressed || change.isConsumed) break
                    dragState.move(change.positionChange().y)
                    change.consume()
                }
                val target = dragState.destination
                if (dropped && target != null) drop(entryId, target)
            } finally {
                dragState.finish()
            }
        }
    }
}

@Composable
internal fun ReorderListRow(drag: ListReorderState, id: String, content: @Composable (Modifier) -> Unit) {
    val drop = drag.destination?.takeIf { it.id == id }
    val dragging = drag.activeId == id
    Box(if (dragging) Modifier.zIndex(1f) else Modifier) {
        content(if (dragging) Modifier.graphicsLayer { translationY = drag.translation(id) } else Modifier)
        if (drop != null) HorizontalDivider(
            Modifier.align(if (drop.after) Alignment.BottomCenter else Alignment.TopCenter),
            thickness = 3.dp, color = MaterialTheme.colorScheme.primary,
        )
    }
}

@Composable
internal fun ListReorderHandle(
    drag: ListReorderState,
    id: String,
    tag: String,
    moveUp: (() -> Unit)?,
    moveDown: (() -> Unit)?,
    moveUpLabel: String,
    moveDownLabel: String,
    label: String = stringResource(R.string.playlist_drag_entry),
) {
    Box(
        Modifier.size(48.dp).pointerInput(drag, id) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                drag.pressedHandle = id
            }
        }.testTag(tag).semantics {
            contentDescription = label
            customActions = listOfNotNull(
                moveUp?.let { move -> CustomAccessibilityAction(moveUpLabel) { move(); true } },
                moveDown?.let { move -> CustomAccessibilityAction(moveDownLabel) { move(); true } },
            )
        },
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(R.drawable.ic_autplay_drag), null, Modifier.size(24.dp))
    }
}

internal data class ListDropTarget(val id: String, val after: Boolean)

internal class ListReorderState(
    private val list: LazyListState,
    private val rowContentType: Any,
) {
    var pressedHandle: String? = null
    var activeId by mutableStateOf<String?>(null)
        private set
    var destination by mutableStateOf<ListDropTarget?>(null)
        private set
    private var pointerY by mutableFloatStateOf(0f)
    private var initialCenterOffset = 0f

    fun start(id: String, y: Float): Boolean {
        val item = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id } ?: return false
        activeId = id
        pointerY = y
        initialCenterOffset = y - (item.offset + item.size / 2f - list.layoutInfo.viewportStartOffset)
        return true
    }

    fun move(delta: Float) {
        pointerY += delta
        findTarget()
    }

    fun findTarget() {
        val source = activeId ?: return
        val center = pointerY - initialCenterOffset + list.layoutInfo.viewportStartOffset
        val nearest = list.layoutInfo.visibleItemsInfo.asSequence()
            .filter { it.contentType == rowContentType && it.key != source }
            .minByOrNull { abs(center - (it.offset + it.size / 2f)) }
        destination = nearest?.let { ListDropTarget(it.key as String, center >= it.offset + it.size / 2f) }
    }

    fun translation(id: String): Float {
        if (activeId != id) return 0f
        val item = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id } ?: return 0f
        return pointerY - initialCenterOffset - (item.offset + item.size / 2f - list.layoutInfo.viewportStartOffset)
    }

    fun edgeScroll(): Float {
        val height = list.layoutInfo.viewportSize.height
        val zone = height * 0.12f
        if (zone <= 0f) return 0f
        return when {
            pointerY < zone -> -24f * ((zone - pointerY) / zone).coerceIn(0f, 1f)
            pointerY > height - zone -> 24f * ((pointerY - height + zone) / zone).coerceIn(0f, 1f)
            else -> 0f
        }
    }

    fun finish() {
        activeId = null
        destination = null
    }
}
