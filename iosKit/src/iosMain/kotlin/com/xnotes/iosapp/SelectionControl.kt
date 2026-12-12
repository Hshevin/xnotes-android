package com.xnotes.iosapp

import com.xnotes.canvas.HandleId
import com.xnotes.canvas.ResizeMath
import com.xnotes.canvas.Selected
import com.xnotes.canvas.ShapeInteraction
import com.xnotes.core.geometry.Affine
import com.xnotes.core.geometry.Pt
import com.xnotes.core.history.Command
import com.xnotes.core.history.TransformItems
import com.xnotes.core.infinite.InfiniteDocument
import com.xnotes.core.infinite.OnCanvas
import com.xnotes.core.infinite.OverlayTessellator
import com.xnotes.core.model.*
import com.xnotes.core.shapes.PathSpot
import com.xnotes.iosapp.ui.theme.MinTouchTarget

internal val InkSpace.controlReach get() = maxOf(MinTouchTarget.value / 2.0, OverlayTessellator.DOT_TOUCH_PX) / zoom
internal val InkSpace.routeMargin get() = ShapeInteraction.ROUTE_MARGIN_DP / zoom
internal val InkSpace.minEdge get() = OverlayTessellator.EDGE_DOT_MIN_PX / (zoom * density)

/** A point edit and every line that follows it share a single snapshot and undo step. */
internal class SelectionGeometry(
    row: Selected, selection: ItemSelection, private val canvas: InfiniteDocument?,
) {
    private val item = row.item
    private val glue = GlueFollow.of(listOf(item), selection.editable(row.pageIndex),
        selection.items(row.pageIndex).toHashSet()::contains, rigid = false, pin = false)
    private val affected = listOf(item) + glue.items
    private val before = listOf(item.snapshotGeometry()) + glue.startSnapshots

    fun changed() {
        glue.follow(Affine.IDENTITY)
        canvas?.itemsChanged(affected)
    }

    fun restore() {
        item.restoreGeometry(before.first())
        glue.restore()
        canvas?.itemsChanged(affected)
    }

    fun command(): Command? {
        val after = affected.map(CanvasItem::snapshotGeometry)
        if (before == after) return null
        val edit = TransformItems(affected, before, after)
        return if (canvas == null) edit else OnCanvas(canvas, edit, affected)
    }
}

internal data class ControlTap(val row: Selected, val vertex: PathSpot?, val waypoint: Int?, val time: Long) {
    fun repeats(previous: ControlTap?) = previous != null && row == previous.row &&
        vertex == previous.vertex && waypoint == previous.waypoint && time - previous.time in 0..ShapeInteraction.DOUBLE_TAP_MS
}

internal class SelectionControl(
    private val row: Selected,
    private val selection: ItemSelection,
    private val editor: InkEditor,
    dot: ShapeDot? = null,
    val joint: ConnectorEdit? = null,
    private val endpoint: HandleId? = null,
) {
    private val geometry = SelectionGeometry(row, selection, editor.session.canvas)
    private val point = dot?.begin(row.item as ShapeItem)
    private val space get() = selection.space
    val marking get() = joint?.grab == ConnectorEdit.Grab.START || joint?.grab == ConnectorEdit.Grab.END
    val hot get() = joint?.hot?.let { space.fromPage(row.pageIndex, it.point.at) }

    fun drag(content: Pt) {
        val local = space.toPage(row.pageIndex, content)
        when {
            joint != null -> {
                val candidates = if (marking) {
                    val fixed = if (joint.grab == ConnectorEdit.Grab.START) joint.connector.end else joint.connector.start
                    editor.shapeCandidates(row.pageIndex, Glue.routeArea(fixed.at, local, space.routeMargin))
                } else emptyList()
                joint.drag(local, candidates, space.controlReach, space.routeMargin)
            }
            point != null -> point.drag(local)
            endpoint != null -> {
                val shape = row.item as ShapeItem
                val (first, last) = ResizeMath.resizeOpenShape(shape.start, shape.end, endpoint, local)
                shape.start = first
                shape.end = last
            }
            else -> (row.item as Labelled).slideLabel(local)
        }
        geometry.changed()
    }

    fun cancel() = geometry.restore()
    fun commit() = geometry.command()

    fun tap(time: Long, previous: ControlTap?): ControlTap? {
        geometry.restore()
        val vertex = point?.vertex
        val waypoint = joint?.takeIf { it.grab == ConnectorEdit.Grab.WAYPOINT }?.index
        if (vertex == null && waypoint == null) return null
        val tap = ControlTap(row, vertex, waypoint, time)
        if (!tap.repeats(previous)) return tap
        if (waypoint != null) joint!!.connector.removeWaypoint(waypoint)
        else if (point?.delete() != true) return null
        geometry.changed()
        return null
    }
}
