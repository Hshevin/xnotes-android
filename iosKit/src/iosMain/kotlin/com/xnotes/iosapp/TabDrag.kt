package com.xnotes.iosapp

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.LayoutCoordinates
import com.xnotes.core.tabs.StripLayout
import com.xnotes.core.tabs.TabStrip
import kotlin.math.abs

/** One coordinate system for hit testing, the space left by a lifted tab and the final order. */
internal class TabTrack(val strip: TabStrip, private val layout: StripLayout, width: Float) {
    private val units = strip.units()
    private val widths = layout.widths(units, { layout.maxW }, strip.shown, width)
    val placed = layout.place(units, widths)
    val overflow = placed.trackW > width

    fun reordered(id: Long, distance: Float, detach: Boolean = false): TabStrip {
        val unit = placed.units.firstOrNull { id in it.ids } ?: return strip
        val half = detach && unit.ids.size == 2
        val rest = if (half) strip.withoutHalf(id).first else units.filterNot { id in it }
        // Measure from the gap the tab left, so a wide pair doesn't jump over a narrow neighbour at pickup.
        val origin = if (half) placed.tabs.first { it.id == id }.x else unit.x
        val slot = layout.insertionIndex(rest, widths, origin + distance)
        return if (half) strip.detach(id, slot) else strip.moveUnit(id, slot)
    }

    fun preview(next: TabStrip) = if (next == strip) placed else layout.place(next.units(), widths)
}

internal enum class TabDrop { OPEN, REPLACE, SWAP }

internal data class TabLanding(
    val source: TabStrip,
    val next: TabStrip,
    val sideB: Boolean,
    val fraction: Float,
    val action: TabDrop,
)

internal fun TabStrip.landing(
    id: Long, detach: Boolean, point: Offset, panes: Rect, stacked: Boolean, ratio: Float,
): TabLanding? {
    if (point !in panes || id !in this) return null
    val first = if (split) ratio else 0.5f
    val sideB = if (stacked) point.y > panes.top + first * panes.height else point.x > panes.left + first * panes.width
    val fraction = if (sideB) 1f - first else first
    if (mateOf(id) != null) {
        if (!detach || id !in shown || (id == b) == sideB) return null
        return TabLanding(this, swapSides(id), sideB, fraction, TabDrop.SWAP)
    }
    val next = join(id, right = sideB)
    if (next == this) return null
    return TabLanding(this, next, sideB, fraction, if (split) TabDrop.REPLACE else TabDrop.OPEN)
}

internal class TabDragState {
    var panes by mutableStateOf(Rect.Zero)
    var track: LayoutCoordinates? = null
    var drag by mutableStateOf<Drag?>(null)

    data class Drag(
        val id: Long, val detach: Boolean, val point: Offset, val distance: Float,
        val order: TabStrip?, val landing: TabLanding?,
    )
}

private suspend fun AwaitPointerEventScope.press(down: PointerInputChange): PointerEvent {
    while (true) {
        val event = awaitPointerEvent()
        val change = event.changes.singleOrNull() ?: return event
        if (change.id != down.id || change.isConsumed || !change.pressed ||
            (change.position - down.position).getDistance() > viewConfiguration.touchSlop) return event
    }
}

/** The fixed track owns the pointer so animated titles and pair changes can't move its reference point. */
internal fun Modifier.tabGestures(
    window: WindowWorkspace, state: TabDragState, track: TabTrack, haptic: HapticFeedback,
    slack: Float, showMenu: (Long) -> Unit,
): Modifier = pointerInput(track, window.canResize, window.stacked, window.ratio, state.panes) {
    if (!window.canResize) return@pointerInput
    val strip = track.strip
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        // A close button has its own click and accessibility action.
        if (down.isConsumed) return@awaitEachGesture
        val tab = track.placed.tabs.firstOrNull { down.position.x >= it.x && down.position.x < it.x + it.w }
            ?: return@awaitEachGesture
        down.consume()
        val quick = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) { press(down) }
        val held = quick == null
        if (held) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        var change = (quick ?: press(down)).changes.singleOrNull() ?: return@awaitEachGesture
        if (change.id != down.id || change.isConsumed) return@awaitEachGesture
        if (!change.pressed) {
            change.consume()
            if (held) showMenu(tab.id) else window.changeTabs(strip.select(tab.id))
            return@awaitEachGesture
        }
        val delta = change.position - down.position
        // Leave a short sideways swipe to the strip's scroll view when there are more tabs than fit.
        if (!held && track.overflow && abs(delta.x) >= abs(delta.y)) return@awaitEachGesture
        val detach = held && tab.half
        try {
            while (change.id == down.id && !change.isConsumed) {
                val point = state.track?.takeIf { it.isAttached }?.localToWindow(change.position) ?: break
                val dx = change.position.x - down.position.x
                val reorder = change.position.y in -slack..(size.height + slack) &&
                    point.x >= state.panes.left && point.x < state.panes.right
                val order = if (reorder) track.reordered(tab.id, dx, detach) else null
                val landing = if (reorder) null else strip.landing(tab.id, detach, point, state.panes, window.stacked, window.ratio)
                change.consume()
                if (!change.pressed) {
                    if (window.canResize && strip == window.tabs.strip) {
                        if (order != null) window.changeTabs(order)
                        else if (landing != null) window.dropTab(landing)
                    }
                    break
                }
                state.drag = TabDragState.Drag(tab.id, detach, point, dx, order, landing)
                change = awaitPointerEvent().changes.singleOrNull() ?: break
            }
        } finally {
            state.drag = null
        }
    }
}
