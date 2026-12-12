package com.xnotes.canvas

import com.xnotes.core.geometry.Pt
import com.xnotes.core.model.*

object ShapeInteraction {
    const val MIN_DRAG = 3.0
    const val ROUTE_MARGIN_DP = 12.0
    const val MAX_MARKS = 4000
    const val DOUBLE_TAP_MS = 320L
    const val OUTLINE_GRAB = 14.0
    const val TAPE_TAP_REACH = 4.0
    const val DRAG_SLOP = 6.0

    /** Items are in paint order. Connector taps can omit tape by leaving its reach unset. */
    fun pick(items: List<CanvasItem>, at: Pt, reach: Double, tapeReach: Double? = null): CanvasItem? =
        items.lastOrNull { item ->
            !item.locked && when (item) {
                is ShapeItem -> item.touches(at, reach)
                is ConnectorItem -> item.touches(at, reach)
                is TapeItem -> tapeReach != null && item.under(at, tapeReach)
                else -> false
            }
        }

    fun canReroute(c: ConnectorItem?): Boolean = c != null && !c.locked && (c.routing.orthogonal || c.waypoints.isNotEmpty())
}
