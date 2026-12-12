package com.xnotes.iosapp

import com.xnotes.canvas.Selected
import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.*
import com.xnotes.core.pal.FontFace
import com.xnotes.core.shapes.ShapeKind
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.platform.ios.CgImageCodec
import com.xnotes.platform.ios.CgTextMeasurer
import com.xnotes.storage.lite.*
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Image
import kotlin.math.ceil
import kotlin.test.*

class SelectionEditsTest {
    private val fs = KFiles.system
    private val root = KFiles.tempDirectory() / Uuids.random()
    private val ink = Rgba(150, 30, 45)
    private val tint = Rgba(30, 140, 180, 128)
    private lateinit var editor: InkEditor
    private lateinit var selection: ItemSelection
    private val edits get() = selection.edits
    private val pages get() = editor.session.note!!.pages
    private val canvas get() = editor.session.canvas

    private fun setup(infinite: Boolean, readOnly: Boolean = false) {
        val docs = (root / "Documents").also(fs::createDirectories)
        val store = LiteStore(fs, docs, root / "Private", CgImageCodec, CgTextMeasurer)
        val created = store.create(docs, "Items", if (infinite) LiteKind.CANVAS else LiteKind.NOTE)
        editor = InkEditor(assertIs<LiteOpen.Opened>(created).session, SaveWorker.Inline, readOnly) {}
        if (!infinite) {
            pages.clear()
            repeat(2) { pages += Page(600.0, 600.0) }
            editor.panels.page = pages.first()
        }
        val space = object : InkSpace {
            override val origin = Pt.ZERO
            override val zoom = 1.0
            override fun paper(page: Int) = if (infinite) null else Rect(0.0, page * 610.0, 600.0, 600.0)
            override fun pageAt(content: Pt) = if (infinite) 0 else pages.indices.firstOrNull { paper(it)!!.contains(content) }
            override fun hasPage(page: Int) = if (infinite) page == 0 else page in pages.indices
            override fun writable(page: Int) = canvas?.layers?.writable ?: pages[page].layers.writable
            override fun toPage(page: Int, content: Pt) = content - Pt(0.0, page * 610.0)
            override fun fromPage(page: Int, local: Pt) = Pt(0.0, page * 610.0) + local
            override fun night(page: Int) = false
        }
        selection = ItemSelection(editor, space) {}
        editor.selection = selection
    }

    @AfterTest fun close() {
        if (::editor.isInitialized) editor.releaseOwner()
        fs.deleteRecursively(root)
    }

    private fun shape(x: Double, page: Int = 0) = ShapeItem(
        ShapeKind.RECTANGLE, Pt(x, 100.0), Pt(x + 80, 160.0), black, 3.0, tint,
    ).also { add(it, page) }

    private fun add(item: CanvasItem, page: Int = 0) {
        val model = canvas
        if (model == null) pages[page].items.add(item) else model.add(item)
    }

    private fun select(vararg items: CanvasItem) = selection.select(items.map { Selected(0, it) })

    /** Each action leaves exactly one additional history entry, including a cross-page action. */
    private fun step(action: () -> Unit, before: () -> Unit, after: () -> Unit) {
        val old = editor.history.nextUndo
        before()
        action()
        assertNotSame(old, editor.history.nextUndo)
        after()
        editor.replay(true)
        assertSame(old, editor.history.nextUndo)
        before()
        editor.replay(false)
        after()
    }

    @Test fun noteArrangeGroupUngroupLockUnlockAndMoveLayer() = structural(false)
    @Test fun canvasArrangeGroupUngroupLockUnlockAndMoveLayer() = structural(true)

    private fun structural(infinite: Boolean) {
        setup(infinite)
        val a = shape(100.0)
        val b = shape(150.0)
        val layers = editor.panels.layers
        val target = layers.create("top")
        layers.select(DrawingLayers.DEFAULT)
        fun order() = canvas?.items ?: pages[0].items
        select(a)
        step({ edits.arrange(Arrange.FORWARD) }, { assertSame(a, order().first()) }, { assertSame(b, order().first()) })
        select(a, b)
        assertTrue(edits.canGroup)
        step({ edits.group() }, { assertNull(a.group); assertNull(b.group) }, { assertNotNull(a.group); assertEquals(a.group, b.group) })
        select(a)
        assertEquals(2, selection.members.size)
        assertTrue(edits.canUngroup)
        assertFalse(edits.canGroup)
        step({ edits.ungroup() }, { assertNotNull(a.group); assertEquals(a.group, b.group) }, { assertNull(a.group); assertNull(b.group) })
        select(a)
        val point = Pt(160.0, 130.0)
        step({ edits.lock() }, { assertFalse(a.locked) }, { assertTrue(a.locked); assertTrue(selection.members.isEmpty()) })
        assertSame(a, edits.lockedAt(point))
        step({ edits.unlock(a) }, { assertTrue(a.locked) }, { assertFalse(a.locked); assertNull(edits.lockedAt(point)) })
        select(a, b)
        step({ edits.moveToLayer(target.id) },
            { assertTrue(order().all { it.layerId == DrawingLayers.DEFAULT }) },
            { assertTrue(order().all { it.layerId == target.id }); assertTrue(selection.members.isEmpty()) })
    }

    @Test fun noteRestyleFillMirrorAndTransparentPng() = appearance(false)
    @Test fun canvasRestyleFillMirrorAndTransparentPng() = appearance(true)

    private fun appearance(infinite: Boolean) {
        setup(infinite)
        val a = shape(100.0)
        val b = shape(300.0).apply {
            strokeRgba = white; strokeWidth = 7.0; fillRgba = ink
            label = ShapeLabel("B", TextStyle(ink, 12.0, FontFace.SANS), CgTextMeasurer)
        }
        select(a, b)
        assertEquals(SelectionEdits.Look(null, null, null, true, true, true), edits.look)
        step({ edits.restyle(ink, 11.0) },
            {
                assertEquals(black, a.strokeRgba); assertEquals(7.0, b.strokeWidth); assertEquals(white, b.strokeRgba)
                assertEquals(ink, b.fillRgba); assertEquals(ink, b.label?.style?.rgba)
            },
            { assertEquals(ink, a.strokeRgba); assertEquals(11.0, b.strokeWidth); assertEquals(ink, b.strokeRgba) })
        select(a)
        assertEquals(SelectionEdits.Look(ink, 11.0, tint, true, true, true), edits.look)
        step({ edits.refill(null) }, { assertEquals(tint, a.fillRgba) }, { assertEquals(ink.copy(a = tint.a), a.fillRgba) })
        select(a, b)
        step({ edits.mirror(false) },
            { assertTrue(a.bounds().centerX < b.bounds().centerX); assertTrue(canvas?.itemsIn(a.bounds())?.contains(a) != false) },
            { assertTrue(a.bounds().centerX > b.bounds().centerX); assertTrue(canvas?.itemsIn(a.bounds())?.contains(a) != false) })
        select(a, b)
        val before = editor.history.nextUndo
        val png = assertNotNull(edits.copyAsImage())
        assertContentEquals(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10), png.copyOf(8))
        val bounds = a.paintBounds().union(b.paintBounds())
        val image = Image.makeFromEncoded(png)
        val bitmap = Bitmap.makeFromImage(image)
        try {
            assertEquals(ceil(bounds.w * 2).toInt(), image.width)
            assertEquals(ceil(bounds.h * 2).toInt(), image.height)
            assertEquals(0, bitmap.getColor(image.width / 2, image.height / 2))
            assertNotEquals(0, bitmap.getColor(80, image.height / 2))
        } finally { bitmap.close(); image.close() }
        edits.restyle(ink, 11.0)
        assertSame(before, editor.history.nextUndo)
        val text = if (infinite) {
            val label = ShapeLabel("text", TextStyle(black, 16.0, FontFace.SANS), CgTextMeasurer)
            assertNotNull(label.asGlyphs(Rect(0.0, 0.0, 200.0, 60.0), { it }, 0.0))
        } else TextItem(Pt.ZERO, text = "text", measurer = CgTextMeasurer)
        add(text)
        select(a, text)
        assertFalse(edits.look.canMirror)
        edits.mirror(true)
        assertSame(before, editor.history.nextUndo)
    }

    @Test fun noteRejectsLockedHiddenActiveAndDetachedTargets() = blocked(false)
    @Test fun canvasRejectsLockedHiddenActiveAndDetachedTargets() = blocked(true)

    private fun blocked(infinite: Boolean) {
        setup(infinite)
        val a = shape(100.0)
        val b = shape(200.0)
        val pinned = shape(340.0).apply { locked = true }
        val layers = editor.panels.layers
        val target = layers.create("other")
        layers.select(DrawingLayers.DEFAULT)
        select(a, b)
        fun reject() {
            edits.restyle(ink, 7.0); edits.refill(ink); edits.mirror(false)
            edits.group(); edits.lock(); edits.arrange(Arrange.FRONT)
            edits.moveToLayer(target.id); edits.unlock(pinned)
            assertNull(edits.lockedAt(pinned.box.center))
            assertTrue(pinned.locked); assertFalse(a.locked); assertNull(a.group)
            assertEquals(black, a.strokeRgba); assertEquals(tint, b.fillRgba)
            assertEquals(100.0, a.box.x); assertEquals(DrawingLayers.DEFAULT, a.layerId)
            assertFalse(editor.canUndo)
        }
        layers.update(DrawingLayers.DEFAULT) { it.copy(locked = true) }
        reject()
        layers.update(DrawingLayers.DEFAULT) { it.copy(locked = false, visible = false) }
        reject()
        layers.update(DrawingLayers.DEFAULT) { it.copy(visible = true) }
        editor.begin()
        reject()
        editor.end(null, true)
        layers.update(target.id) { it.copy(locked = true) }
        edits.moveToLayer(target.id)
        layers.update(target.id) { it.copy(locked = false, visible = false) }
        edits.moveToLayer(target.id)
        val foreign = ShapeItem(ShapeKind.RECTANGLE, Pt.ZERO, Pt(20.0, 20.0), black).apply { locked = true }
        edits.unlock(foreign)
        assertTrue(foreign.locked)
        assertFalse(editor.canUndo)
    }

    @Test fun readOnlySessionIgnoresCommands() {
        setup(false, readOnly = true)
        val a = shape(100.0)
        val pinned = shape(300.0).apply { locked = true }
        select(a)
        edits.lock(); edits.unlock(pinned); edits.restyle(white, 7.0); edits.refill(ink)
        edits.mirror(false); edits.arrange(Arrange.FRONT)
        assertFalse(a.locked); assertTrue(pinned.locked); assertEquals(black, a.strokeRgba)
        assertFalse(editor.canUndo)
    }

    @Test fun crossPageSelectionKeepsGroupsLocalAndMirrorsAcrossThePageGap() {
        setup(false)
        val first = listOf(shape(100.0), shape(300.0))
        val last = listOf(shape(150.0, 1), shape(350.0, 1))
        fun bothPages() {
            selection.begin(Pt(40.0, 40.0))
            selection.finish(Pt(500.0, 800.0))
            assertEquals(4, selection.members.size)
        }
        bothPages()
        val png = assertNotNull(edits.copyAsImage())
        val image = Image.makeFromEncoded(png)
        try { assertTrue(image.height > 1220) } finally { image.close() }
        step({ edits.group() }, { assertTrue((first + last).all { it.group == null }) }, {
            assertTrue(Groups.hasGroup(first)); assertTrue(Groups.hasGroup(last))
            assertNotEquals(first[0].group, last[0].group)
        })
        bothPages()
        step({ edits.mirror(true) }, {
            assertEquals(first, pages[0].items.toList())
            assertEquals(last, pages[1].items.toList())
        }, {
            assertEquals(last, pages[0].items.toList())
            assertEquals(first, pages[1].items.toList())
        })
        val target = pages[0].layers.create("only here")
        pages[0].layers.select(DrawingLayers.DEFAULT)
        bothPages()
        step({ edits.moveToLayer(target.id) }, { assertTrue((first + last).all { it.layerId == DrawingLayers.DEFAULT }) }, {
            assertTrue(last.all { it.layerId == target.id })
            assertTrue(first.all { it.layerId == DrawingLayers.DEFAULT })
        })
    }

    @Test fun mirrorNeverDetachesAConnectorOnAProtectedLayer() {
        setup(false)
        val a = shape(100.0)
        val b = shape(300.0, 1)
        val p = pages[0]
        val port = Glue.points(a).first().at
        val wire = ConnectorItem(Routing.STRAIGHT, ConnectorEnd(port, a, 0), ConnectorEnd(Pt(420.0, 520.0)), black)
        val other = p.layers.create("wire")
        add(wire)
        p.layers.select(DrawingLayers.DEFAULT)
        val before = a.bounds() to b.bounds()
        for (locked in listOf(true, false)) {
            p.layers.update(other.id) { it.copy(locked = locked, visible = locked) }
            selection.select(listOf(Selected(0, a), Selected(1, b)))
            edits.mirror(true)
            assertEquals(before, a.bounds() to b.bounds())
            assertSame(a, wire.start.target)
            assertSame(a, p.items.first())
            assertFalse(editor.canUndo)
            assertFalse(editor.active)
        }
    }
}
