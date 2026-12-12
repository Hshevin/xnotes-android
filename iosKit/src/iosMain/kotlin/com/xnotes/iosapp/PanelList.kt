package com.xnotes.iosapp

import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import kotlinx.coroutines.delay

@Composable
internal fun <T : Any> PanelList(rows: List<T>, keyOf: (T) -> Any, current: T, enabled: Boolean, line: Color,
                                 modifier: Modifier = Modifier, move: ((T, T) -> Unit)?,
                                 held: ((T) -> Unit)? = null, row: @Composable (T) -> Unit) {
    val state = rememberLazyListState(rows.indexOf(current).coerceAtLeast(0))
    var moving by remember { mutableStateOf<Int?>(null) }
    var fingerY by remember { mutableFloatStateOf(0f) }
    fun at(y: Float) = state.layoutInfo.visibleItemsInfo.minByOrNull { kotlin.math.abs(it.offset + it.size / 2 - y) }?.index
    val target = if (moving != null) at(fingerY) else null
    val drop by rememberUpdatedState(move)
    val hold by rememberUpdatedState(held)
    var dragged by remember { mutableStateOf(false) }
    LaunchedEffect(moving) {
        if (moving != null) while (true) {
            val edge = state.layoutInfo.visibleItemsInfo.firstOrNull()?.size?.div(2f) ?: break
            if (fingerY < edge) state.scrollBy(-edge / 3)
            else if (fingerY > state.layoutInfo.viewportEndOffset - edge) state.scrollBy(edge / 3)
            delay(32)
        }
    }
    LazyColumn(state = state, modifier = modifier.fillMaxWidth().pointerInput(rows, enabled, move != null) {
        if (!enabled || move == null) return@pointerInput
        try {
            detectDragGesturesAfterLongPress(onDragStart = { point -> fingerY = point.y; moving = at(fingerY); dragged = false },
                onDragCancel = { moving = null }, onDragEnd = {
                    val from = moving; val to = at(fingerY); moving = null
                    val fn = drop
                    if (fn != null && from != null && to != null && from != to) fn(rows[from], rows[to])
                    // Held and let go without dragging it anywhere.
                    else if (from != null && !dragged) hold?.invoke(rows[from])
                }) { change, _ -> change.consume(); fingerY = change.position.y; dragged = true }
        } finally { moving = null }
    }) {
        itemsIndexed(rows, key = { _, item -> keyOf(item) }) { index, item ->
            Column(Modifier.graphicsLayer { alpha = if (moving == index) 0.35f else 1f }) {
                // The page lands above a row it is dragged up to, and below one it is dragged down to.
                val drops = target == index && moving != target
                if (drops && index < (moving ?: 0)) Spacer(Modifier.fillMaxWidth().height(Space.s2).background(line))
                row(item)
                if (drops && index > (moving ?: 0)) Spacer(Modifier.fillMaxWidth().height(Space.s2).background(line))
            }
        }
    }
}
