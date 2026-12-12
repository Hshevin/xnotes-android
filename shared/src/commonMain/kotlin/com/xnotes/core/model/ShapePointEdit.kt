package com.xnotes.core.model

import com.xnotes.core.geometry.Pt
import com.xnotes.core.shapes.PathSpot

/** Picking a control does not change the shape: a finger can probe it before taking over a pan. */
class ShapeDot private constructor(val at: Pt, private val knob: Int, private val spot: PathSpot?, private val edge: Boolean) {
    fun begin(shape: ShapeItem): ShapePointEdit {
        val before = shape.snapshotGeometry()
        if (spot != null) shape.toFree()
        val moved = if (edge && spot != null) shape.splitEdge(spot) ?: spot else spot
        return ShapePointEdit(shape, before, knob, moved, spot.takeUnless { edge })
    }

    companion object {
        /** Knobs can coincide with vertices. A vertex in turn takes priority over an edge. */
        fun grab(shape: ShapeItem, p: Pt, reach: Double, minEdge: Double): ShapeDot? {
            val knob = shape.knobDots().withIndex().minByOrNull { it.value.distanceTo(p) }
            if (knob != null && knob.value.distanceTo(p) <= reach) return ShapeDot(knob.value, knob.index, null, false)
            val vertex = shape.vertexDots().minByOrNull { it.at.distanceTo(p) }
            if (vertex != null && vertex.at.distanceTo(p) <= reach) return ShapeDot(vertex.at, -1, vertex.spot, false)
            val edge = shape.edgeDots(minEdge).minByOrNull { it.at.distanceTo(p) } ?: return null
            return if (edge.at.distanceTo(p) <= reach) ShapeDot(edge.at, -1, edge.spot, true) else null
        }
    }
}

/** A drag always starts from the same outline, including any split. Only an original vertex can be deleted. */
class ShapePointEdit internal constructor(
    private val shape: ShapeItem,
    val before: GeometrySnapshot,
    private val knob: Int,
    private val moved: PathSpot?,
    val vertex: PathSpot?,
) {
    private val base = if (knob >= 0) before else shape.snapshotGeometry()

    fun drag(to: Pt) {
        shape.restoreGeometry(base)
        if (knob >= 0) shape.dragKnob(knob, to) else shape.moveVertex(checkNotNull(moved), to)
    }

    fun restore() = shape.restoreGeometry(before)

    fun delete(): Boolean {
        restore()
        val spot = vertex ?: return false
        shape.toFree()
        if (shape.deleteVertex(spot)) return true
        restore()
        return false
    }
}
