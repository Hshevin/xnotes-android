package com.xnotes.iosapp

import com.xnotes.canvas.HandleId
import com.xnotes.canvas.Selected
import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.*
import com.xnotes.core.shapes.*
import com.xnotes.core.tools.ShapeConfig
import com.xnotes.core.tools.Tool
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.platform.ios.CgImageCodec
import com.xnotes.platform.ios.CgTextMeasurer
import com.xnotes.storage.lite.*
import kotlin.test.*

class ShapeInteractionTest {
    private val fs = KFiles.system
    private val root = KFiles.tempDirectory() / Uuids.random()
    private val docs = root / "Documents"
    private val store by lazy { LiteStore(fs, docs, root / "Private", CgImageCodec, CgTextMeasurer) }
    private lateinit var editor: InkEditor
    private lateinit var selection: ItemSelection
    private lateinit var draw: ShapeDrawController
    private lateinit var savedConfig: ShapeConfig
    private val canvas get() = editor.session.canvas
    private val pages get() = editor.session.note!!.pages
    private val items get() = selection.items(0)
    private val edits get() = selection.edits

    private fun setup(infinite: Boolean, readOnly: Boolean = false) {
        fs.createDirectories(docs)
        val opened = store.create(docs, "Shapes", if (infinite) LiteKind.CANVAS else LiteKind.NOTE)
        editor = InkEditor(assertIs<LiteOpen.Opened>(opened).session, SaveWorker.Inline, readOnly) {}
        savedConfig = editor.tools.shapeConfig
        if (!infinite) {
            pages.clear()
            repeat(2) { pages += Page(700.0, 700.0) }
            editor.panels.page = pages.first()
        }
        val space = object : InkSpace {
            override val origin = Pt.ZERO
            override val zoom = 1.0
            override val density = 2.0
            override fun paper(page: Int) = if (infinite) null else Rect(0.0, page * 720.0, 700.0, 700.0)
            override fun pageAt(content: Pt) = if (infinite) 0 else pages.indices.firstOrNull { paper(it)!!.contains(content) }
            override fun hasPage(page: Int) = if (infinite) page == 0 else page in pages.indices
            override fun writable(page: Int) = canvas?.layers?.writable ?: pages[page].layers.writable
            override fun toPage(page: Int, content: Pt) = content - Pt(0.0, page * 720.0)
            override fun fromPage(page: Int, local: Pt) = local + Pt(0.0, page * 720.0)
            override fun night(page: Int) = false
        }
        selection = ItemSelection(editor, space) {}
        editor.selection = selection
        draw = ShapeDrawController(editor, space) {}
        editor.shapeDraw = draw
        editor.select(Tool.SHAPE)
        chip("rectangle")
    }

    @AfterTest fun close() {
        if (::editor.isInitialized) {
            editor.tools.setShape(savedConfig)
            editor.releaseOwner()
        }
        fs.deleteRecursively(root)
    }

    private fun chip(key: String) {
        editor.tools.setShape(ShapeConfig(preset = key))
        draw.syncTool()
    }

    private fun <T : CanvasItem> add(item: T): T {
        val doc = canvas
        if (doc == null) pages.first().items.add(item) else doc.add(item)
        return item
    }

    private fun rect(x: Double, y: Double) =
        add(ShapeItem(ShapeKind.RECTANGLE, Pt(x, y), Pt(x + 100, y + 100), black, fillRgba = white))

    private fun select(item: CanvasItem) = selection.select(listOf(Selected(0, item)))
    private fun press(p: Pt) = assertTrue(draw.begin(p, draw::cancel))
    private fun tap(p: Pt, time: Long = 1000L) { press(p); draw.finish(false, time) }
    private fun draw(from: Pt, to: Pt) { press(from); draw.move(to); draw.finish(false) }
    private fun drag(from: Pt, to: Pt, finger: Boolean = false) {
        assertTrue(selection.beginGrab(from, finger, selection::cancel))
        selection.move(to)
        selection.finish(to)
    }
    private fun doubleTap(at: Pt) {
        for (time in listOf(1000L, 1200L)) {
            assertTrue(selection.beginGrab(at, false, selection::cancel))
            selection.finish(at, time)
        }
    }
    private fun replay(before: () -> Unit, after: () -> Unit) {
        val latest = editor.history.nextUndo
        assertNotNull(latest)
        after()
        editor.replay(true)
        before()
        editor.replay(false)
        assertSame(latest, editor.history.nextUndo)
        after()
    }

    @Test fun noteConnectorDrawAndDrag() = connector(false)
    @Test fun canvasConnectorDrawAndDrag() = connector(true)

    private fun connector(infinite: Boolean) {
        setup(infinite)
        val a = rect(30.0, 200.0)
        val b = rect(520.0, 200.0)
        val obstacle = rect(270.0, 200.0)
        val target = rect(520.0, 430.0)
        chip("conn_elbow")
        val start = Pt(130.0, 250.0)
        val end = Pt(520.0, 250.0)
        assertTrue(draw.marking)
        assertTrue(start in draw.marks(0, Rect(0.0, 0.0, 700.0, 700.0), 4000))
        assertEquals(listOf(start), draw.hot(start + Pt(19.0, 0.0)))
        press(start + Pt(4.0, 4.0))
        draw.move(end - Pt(5.0, 2.0))
        assertEquals(listOf(start, end), draw.hot(null))
        val line = assertIs<ConnectorItem>(draw.preview())
        assertTrue(line.route().any { it.y < obstacle.start.y || it.y > obstacle.end.y })
        assertFalse(line in items)
        draw.finish(false)
        assertSame(line, selection.connector)
        assertNull(selection.frame)
        assertTrue(edits.canReroute)
        assertSame(line, edits.labelTarget)
        replay({ assertFalse(line in items); assertFalse(editor.canUndo) }, {
            assertSame(line, items.last())
            assertSame(a, line.start.target)
            assertSame(b, line.end.target)
        })
        editor.select(Tool.LASSO)
        select(line)
        val next = Pt(520.0, 480.0)
        val previous = line.snapshotGeometry()
        selection.begin(end)
        selection.move(next)
        assertTrue(draw.marking)
        assertEquals(listOf(next), draw.hot(null))
        assertSame(target, line.end.target)
        selection.cancel()
        assertFalse(draw.marking)
        assertEquals(previous, line.snapshotGeometry())
        drag(end, next, finger = true)
        replay({ assertSame(b, line.end.target) }, { assertSame(target, line.end.target) })
        select(target)
        drag(target.box.center, target.box.center + Pt(0.0, 80.0))
        replay({ assertEquals(next, line.end.at) }, { assertEquals(next + Pt(0.0, 80.0), line.end.at) })
    }

    @Test fun notePolygonCloseOpenAndAbort() = polygon(false)
    @Test fun canvasPolygonCloseOpenAndAbort() = polygon(true)

    private fun polygon(infinite: Boolean) {
        setup(infinite)
        chip(ShapePresets.FREE_POLYGON)
        assertFalse(editor.selecting)
        val a = Pt(100.0, 100.0)
        val b = Pt(300.0, 100.0)
        val c = Pt(150.0, 300.0)
        press(a)
        draw.cancel()
        assertEquals(0, draw.corners)
        tap(a)
        press(c)
        assertNotNull(draw.preview())
        draw.cancel()
        assertEquals(1, draw.corners)
        assertFalse(editor.active)
        tap(b)
        assertTrue(editor.canUndo)
        assertEquals(ShapeKind.POLYLINE, assertIs<ShapeItem>(draw.preview()).shape)
        tap(c)
        tap(a + Pt(3.0, 2.0))
        assertTrue(editor.selecting)
        val closed = assertIs<ShapeItem>(selection.single?.item)
        assertEquals(ShapeKind.POLYGON, closed.shape)
        assertEquals(3, closed.vertexDots().size)
        assertEquals(0, draw.corners)
        replay({ assertTrue(items.isEmpty()) }, { assertSame(closed, items.single()) })
        tap(a)
        tap(b, 1800)
        tap(b, 1950)
        val open = assertIs<ShapeItem>(items.last())
        assertEquals(ShapeKind.POLYLINE, open.shape)
        assertEquals(2, open.vertexDots().size)
        assertSame(open, selection.single?.item)
        tap(c)
        assertTrue(selection.members.isEmpty())
        assertEquals(0, draw.corners)
    }

    @Test fun noteInterruptedPolygonStaysOnOriginalPage() = interrupted(false)
    @Test fun canvasInterruptedPolygonKeepsOnlyReleasedCorners() = interrupted(true)

    private fun interrupted(infinite: Boolean) {
        setup(infinite)
        chip(ShapePresets.FREE_POLYGON)
        val a = Pt(100.0, 100.0)
        val b = Pt(300.0, 200.0)
        tap(a)
        editor.select(Tool.PEN)
        assertTrue(items.isEmpty())
        editor.select(Tool.SHAPE)
        tap(a); tap(b)
        editor.select(Tool.SELECT)
        assertEquals(ShapeKind.POLYLINE, assertIs<ShapeItem>(items.single()).shape)
        assertEquals(0, draw.corners)
        editor.select(Tool.SHAPE)
        tap(a); tap(b)
        editor.replay(true)
        assertEquals(0, draw.corners)
        assertEquals(1, items.size)
        editor.replay(false)
        assertEquals(2, items.size)
        tap(a); tap(b)
        if (!infinite) editor.panels.focus(pages[1]) else chip("rectangle")
        assertEquals(0, draw.corners)
        assertEquals(3, items.size)
        chip(ShapePresets.FREE_POLYGON)
        val shift = if (infinite) Pt.ZERO else Pt(0.0, 720.0)
        tap(a + shift); tap(b + shift)
        press(Pt(400.0, 400.0) + shift)
        editor.save(background = true)
        assertFalse(editor.active)
        assertFalse(editor.session.dirty)
        assertEquals(0, draw.corners)
        val saved = assertIs<LiteOpen.Opened>(store.open(editor.session.path)).session
        saved.use {
            val poly = assertIs<ShapeItem>(it.canvas?.items?.last() ?: it.note!!.pages[1].items.single())
            assertEquals(listOf(a, b), poly.vertexDots().map { dot -> dot.at })
        }
    }

    @Test fun noteShapeSelectionAndControls() = controls(false)
    @Test fun canvasShapeSelectionAndControls() = controls(true)

    private fun controls(infinite: Boolean) {
        setup(infinite)
        val first = Pt(100.0, 100.0)
        val last = Pt(380.0, 320.0)
        val blank = Pt(610.0, 610.0)
        draw(first, last)
        val shape = assertIs<ShapeItem>(selection.single?.item)
        assertTrue(editor.selecting)
        assertTrue(edits.canLabel)
        draw(blank, blank + Pt(35.0, 20.0))
        assertTrue(selection.members.isEmpty())
        assertEquals(1, items.size)
        tap(first)
        assertSame(shape, selection.single?.item)
        val edge = shape.edgeDots().first().at
        val before = shape.snapshotGeometry()
        selection.begin(edge)
        selection.move(edge + Pt(50.0, 50.0))
        selection.cancel()
        assertEquals(before, shape.snapshotGeometry())
        drag(edge, edge + Pt(45.0, 50.0))
        assertEquals(5, shape.vertexDots().size)
        val vertex = shape.vertexDots()[1].at
        drag(vertex, vertex + Pt(12.0, 22.0))
        val moved = shape.vertexDots()[1].at
        assertTrue(moved.distanceTo(vertex + Pt(12.0, 22.0)) < 1e-6)
        doubleTap(moved)
        replay({ assertEquals(5, shape.vertexDots().size) }, { assertEquals(4, shape.vertexDots().size) })
        chip("triangle")
        draw(first, last)
        val triangle = assertIs<ShapeItem>(items.last())
        editor.select(Tool.SELECT)
        select(triangle)
        drag(triangle.knobDots().single(), Pt(170.0, 100.0), finger = true)
        replay({ assertEquals(0.5, triangle.adj.first()) }, { assertEquals(0.25, triangle.adj.first(), 1e-6) })
        editor.select(Tool.SHAPE)
        select(triangle)
        val corner = selection.handles.single { it.id == HandleId.BR }.content
        drag(corner, corner + Pt(50.0, 50.0))
        assertTrue(triangle.box.w > 280.0)
        val grip = assertNotNull(selection.grip)
        val center = selection.frame!!.center
        drag(grip, center + Pt(150.0, -150.0))
        assertTrue(triangle.rotation > 0.1)
    }

    @Test fun noteWaypointsAndSegments() = joints(false)
    @Test fun canvasWaypointsAndSegments() = joints(true)

    private fun joints(infinite: Boolean) {
        setup(infinite)
        chip("conn_straight")
        draw(Pt(100.0, 100.0), Pt(500.0, 100.0))
        val line = assertNotNull(selection.connector)
        val p = Pt(300.0, 300.0)
        drag(line.midpointDots().single(), p)
        assertEquals(listOf(p), line.waypoints)
        val q = Pt(200.0, 280.0)
        drag(p, q)
        assertEquals(listOf(q), line.waypoints)
        doubleTap(q)
        replay({ assertEquals(listOf(q), line.waypoints) }, { assertTrue(line.waypoints.isEmpty()) })
        select(line)
        drag(line.midpointDots().single(), p)
        assertTrue(edits.canReroute)
        edits.reroute()
        replay({ assertEquals(listOf(p), line.waypoints) }, { assertTrue(line.waypoints.isEmpty()) })
        val square = add(ConnectorItem(Routing.ELBOW, ConnectorEnd(Pt(20.0, 120.0)), ConnectorEnd(Pt(520.0, 450.0)), black))
        square.elbow = Elbow(Axis.H, doubleArrayOf(200.0))
        select(square)
        val middle = square.segmentHandles().single()
        drag(middle, middle + Pt(110.0, 15.0))
        replay({ assertEquals(200.0, square.elbow.coords.single()) }, { assertEquals(310.0, square.elbow.coords.single()) })
    }

    @Test fun noteCountTapeAndLocks() = protection(false)
    @Test fun canvasCountTapeAndLocks() = protection(true)

    private fun protection(infinite: Boolean) {
        setup(infinite)
        chip("star")
        draw(Pt(100.0, 100.0), Pt(300.0, 300.0))
        val star = assertIs<ShapeItem>(items.single())
        assertEquals(SelectionEdits.Count(CountKind.POINTS, 5, 3..24), edits.count)
        edits.setCount(100)
        replay({ assertEquals(5, star.n) }, { assertEquals(24, star.n) })
        val a = rect(400.0, 100.0)
        val mid = a.box.center
        val tape = add(TapeItem(TapeShape(TapeMode.STRAIGHT, listOf(mid - Pt(60.0, 0.0), mid + Pt(60.0, 0.0)), 35.0), black))
        tap(mid)
        assertTrue(tape.peeled)
        tap(mid)
        assertFalse(tape.peeled)
        select(tape)
        assertEquals(TapePattern.SOLID, edits.tapePattern)
        edits.setTapePattern(TapePattern.GRID)
        replay({ assertEquals(TapePattern.SOLID, tape.pattern) }, { assertEquals(TapePattern.GRID, tape.pattern) })
        val history = editor.history.nextUndo
        val anchor = Glue.points(a).first().at
        val pinned = add(ConnectorItem(Routing.STRAIGHT, ConnectorEnd(anchor, a, 0), ConnectorEnd(Pt(600.0, 450.0)), black))
        pinned.locked = true
        select(a)
        selection.delete()
        assertTrue(a in items)
        assertSame(a, pinned.start.target)
        if (!infinite) {
            drag(mid, mid + Pt(0.0, 720.0))
            assertEquals(mid, a.box.center)
            assertTrue(a in items)
            assertSame(a, pinned.start.target)
        }
        assertSame(history, editor.history.nextUndo)
        select(star)
        star.locked = true
        assertFalse(edits.canLabel)
        assertNull(edits.count)
        edits.setCount(4)
        assertFalse(selection.beginGrab(star.knobDots().single(), true, selection::cancel))
        assertEquals(24, star.n)
        chip("conn_elbow")
        assertNull(draw.hot(star.knobDots().single()).singleOrNull())
        val layers = editor.panels.layers
        layers.update(layers.activeId) { it.copy(locked = true) }
        assertFalse(draw.begin(mid, draw::cancel))
        layers.update(layers.activeId) { it.copy(locked = false, visible = false) }
        assertFalse(draw.begin(mid, draw::cancel))
        layers.update(layers.activeId) { it.copy(visible = true) }
        select(a)
        selection.begin(mid)
        selection.move(mid + Pt(50.0, 50.0))
        layers.update(layers.activeId) { it.copy(locked = true) }
        selection.finish(mid + Pt(50.0, 50.0))
        assertEquals(mid, a.box.center)
        assertSame(history, editor.history.nextUndo)
    }

    @Test fun noteFingerDismissLineAndConnectorBody() = fingerAndLine(false)
    @Test fun canvasFingerDismissLineAndConnectorBody() = fingerAndLine(true)

    private fun fingerAndLine(infinite: Boolean) {
        setup(infinite)
        val first = Pt(120.0, 110.0)
        val last = Pt(520.0, 110.0)
        val blank = Pt(600.0, 600.0)
        chip(ShapePresets.forKind(ShapeKind.LINE).key)
        draw(first, last)
        val shape = assertIs<ShapeItem>(items.single())
        assertNull(selection.grip)
        assertEquals(listOf(HandleId.START, HandleId.END), selection.handles.map { it.id })
        selection.dismissOutside(first)
        assertSame(shape, selection.single?.item)
        assertFalse(selection.beginGrab(blank, true, selection::cancel))
        assertSame(shape, selection.single?.item)
        selection.dismissOutside(blank)
        assertTrue(selection.members.isEmpty())
        tap(first)
        val end = Pt(550.0, 190.0)
        drag(last + Pt(21.0, 0.0), end, finger = true)
        replay({ assertEquals(last, shape.end) }, { assertEquals(end, shape.end) })

        val a = rect(50.0, 330.0)
        val b = rect(540.0, 330.0)
        chip("conn_straight")
        draw(Pt(150.0, 380.0), Pt(540.0, 380.0))
        val line = assertNotNull(selection.connector)
        val previous = line.snapshotGeometry()
        val from = Pt(235.0, 380.0)
        val to = from + Pt(0.0, 120.0)
        assertTrue(selection.beginGrab(from, true, selection::cancel))
        selection.move(to)
        editor.save(background = true)
        assertEquals(previous, line.snapshotGeometry())
        drag(from, to, finger = true)
        replay({
            assertEquals(previous, line.snapshotGeometry())
            assertSame(a, line.start.target)
            assertSame(b, line.end.target)
        }, {
            assertFalse(line.start.glued || line.end.glued)
            assertEquals(500.0, line.start.at.y)
        })
    }

    @Test fun noteReadOnlyRejectsDrawingAndControlEdits() = readOnly(false)
    @Test fun canvasReadOnlyRejectsDrawingAndControlEdits() = readOnly(true)

    private fun readOnly(infinite: Boolean) {
        setup(infinite, readOnly = true)
        val item = rect(150.0, 100.0)
        select(item)
        assertFalse(draw.begin(item.start, draw::cancel))
        selection.begin(item.start)
        assertFalse(editor.active)
        assertFalse(edits.canLabel)
        assertFalse(editor.canUndo)
    }
}
