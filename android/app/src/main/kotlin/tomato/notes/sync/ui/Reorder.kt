package tomato.notes.sync.ui

import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex

// Moves items of a list by dragging. The order changes only here while dragging, and is saved when the finger lifts.
@Stable
class Reorder(private val list: LazyListState) {
    // The order while dragging; null = nothing is being dragged
    var order by mutableStateOf<List<String>?>(null)
        private set
    var dragged by mutableStateOf<String?>(null)
        private set
    private var top by mutableFloatStateOf(0f)

    private fun place(id: String?) = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id }

    fun shift(id: String): Float = if (id == dragged) place(id)?.let { top - it.offset } ?: 0f else 0f

    fun start(id: String, ids: List<String>) {
        val item = place(id) ?: return
        top = item.offset.toFloat()
        order = ids
        dragged = id
    }

    fun drag(amount: Float) {
        top += amount
        settle()
    }

    // Changes places with a neighbor once that one is half covered
    private fun settle() {
        val ids = order ?: return
        val item = place(dragged) ?: return
        val index = ids.indexOf(dragged)
        val above = place(ids.getOrNull(index - 1))
        val below = place(ids.getOrNull(index + 1))
        val target = when {
            above != null && above.offset < item.offset && top < above.offset + above.size / 2f -> above
            below != null && below.offset > item.offset && top + item.size > below.offset + below.size / 2f -> below
            else -> return
        }
        // The list holds on to its first visible item, which would scroll it along
        if (list.firstVisibleItemIndex == item.index || list.firstVisibleItemIndex == target.index) {
            list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
        }
        order = ids.toMutableList().apply {
            remove(item.key)
            add(ids.indexOf(target.key), item.key as String)
        }
    }

    // Returns the new order when it changed
    fun stop(ids: List<String>): List<String>? = order.takeIf { it != ids }.also {
        order = null
        dragged = null
    }

    // -1 = held near the top, 1 = near the bottom, 0 = anywhere else
    fun edge(size: Float): Int {
        val item = place(dragged) ?: return 0
        val layout = list.layoutInfo
        return when {
            top < layout.viewportStartOffset + size && list.canScrollBackward -> -1
            top + item.size > layout.viewportEndOffset - layout.afterContentPadding - size && list.canScrollForward -> 1
            else -> 0
        }
    }

    suspend fun scroll(step: Float) {
        while (true) {
            withFrameNanos { }
            list.scrollBy(step)
            settle()
        }
    }
}

@Composable
fun rememberReorder(list: LazyListState): Reorder {
    val reorder = remember(list) { Reorder(list) }
    val (edgeSize, step) = with(LocalDensity.current) { 40.dp.toPx() to 6.dp.toPx() }
    val edge by remember(reorder, edgeSize) { derivedStateOf { reorder.edge(edgeSize) } }
    if (edge != 0) {
        LaunchedEffect(reorder, edge) { reorder.scroll(edge * step) }
    }
    return reorder
}

// For the whole item
fun Modifier.movedBy(reorder: Reorder, id: String) = zIndex(if (reorder.dragged == id) 1f else 0f)
    .graphicsLayer { translationY = reorder.shift(id) }

// For the part that is dragged: a handle at once, a whole item after a long press
@Composable
fun Modifier.dragToMove(reorder: Reorder, id: String, ids: List<String>, longPress: Boolean, onMoved: (List<String>) -> Unit): Modifier {
    val haptics = LocalHapticFeedback.current
    val currentIds by rememberUpdatedState(ids)
    val moved by rememberUpdatedState(onMoved)
    return pointerInput(reorder, id, longPress) {
        val start: (Offset) -> Unit = {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            reorder.start(id, currentIds)
        }
        val drag: (PointerInputChange, Offset) -> Unit = { change, amount ->
            change.consume()
            reorder.drag(amount.y)
        }
        val stop: () -> Unit = { reorder.stop(currentIds)?.let(moved) }
        if (longPress) {
            detectDragGesturesAfterLongPress(start, stop, stop, drag)
        } else {
            detectDragGestures(start, stop, stop, drag)
        }
    }
}
