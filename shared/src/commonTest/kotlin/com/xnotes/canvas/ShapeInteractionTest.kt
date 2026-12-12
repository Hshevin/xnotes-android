package com.xnotes.canvas

import com.xnotes.core.geometry.Pt
import com.xnotes.core.model.*
import com.xnotes.core.shapes.ShapeKind
import kotlin.test.*

class ShapeInteractionTest {
    private val ink = Rgba(0, 0, 0)
    private fun shape(kind: ShapeKind) = ShapeItem(kind, Pt.ZERO, Pt(200.0, 100.0), ink)
    private fun grab(s: ShapeItem, p: Pt) = assertNotNull(ShapeDot.grab(s, p, 20.0, 48.0)).begin(s)

    @Test fun knobWinsOverVertexAndRestoresTheOriginalKind() {
        val s = shape(ShapeKind.TRIANGLE)
        val before = s.snapshotGeometry()
        val knob = grab(s, s.knobDots().single())
        knob.drag(Pt(140.0, 0.0))
        assertEquals(0.7, s.adj.first(), 1e-8)
        assertNull(knob.vertex)
        assertFalse(knob.delete())
        assertEquals(before, s.snapshotGeometry())
    }

    @Test fun edgeSplitsOnceAndOnlyOriginalVerticesCanBeRemoved() {
        val s = shape(ShapeKind.RECTANGLE)
        val before = s.snapshotGeometry()
        assertNull(ShapeDot.grab(s, Pt(100.0, 0.0), 20.0, 201.0))
        val dot = assertNotNull(ShapeDot.grab(s, Pt(100.0, 0.0), 20.0, 48.0))
        assertEquals(before, s.snapshotGeometry())
        val edge = dot.begin(s)
        assertNull(edge.vertex)
        edge.drag(Pt(90.0, -20.0))
        edge.drag(Pt(80.0, -40.0))
        assertEquals(5, s.vertexDots().size)
        assertTrue(s.vertexDots().any { it.at.distanceTo(Pt(80.0, -40.0)) < 1e-6 })
        edge.restore()
        assertEquals(before, s.snapshotGeometry())
        assertTrue(grab(s, Pt.ZERO).delete())
        assertEquals(3, s.vertexDots().size)
        val triangle = s.snapshotGeometry()
        assertFalse(grab(s, s.vertexDots().first().at).delete())
        assertEquals(triangle, s.snapshotGeometry())
    }

    @Test fun topmostEligibleShapeConnectorOrTapeWins() {
        val s = shape(ShapeKind.RECTANGLE)
        val at = Pt(100.0, 0.0)
        val c = ConnectorItem(Routing.STRAIGHT, ConnectorEnd(Pt.ZERO), ConnectorEnd(Pt(200.0, 0.0)), ink)
        val tape = TapeItem(TapeShape(TapeMode.STRAIGHT, listOf(c.start.at, c.end.at), 24.0), ink)
        val stack = listOf(s, c, tape)
        assertSame(tape, ShapeInteraction.pick(stack, at, 10.0, 4.0))
        assertSame(c, ShapeInteraction.pick(stack, at, 10.0))
        assertFalse(ShapeInteraction.canReroute(c))
        c.waypoints = listOf(at)
        assertTrue(ShapeInteraction.canReroute(c))
        c.locked = true
        assertFalse(ShapeInteraction.canReroute(c))
        assertSame(s, ShapeInteraction.pick(stack, at, 10.0))
    }
}
