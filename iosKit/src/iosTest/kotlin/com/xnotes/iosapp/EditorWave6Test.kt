@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.xnotes.iosapp

import kotlinx.cinterop.refTo

import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.infinite.InfiniteDocument
import com.xnotes.core.model.*
import com.xnotes.core.shapes.Head
import com.xnotes.core.shapes.ShapeKind
import com.xnotes.core.shapes.ShapePresets
import com.xnotes.core.tools.ShapeConfig
import com.xnotes.core.search.*
import com.xnotes.core.tools.Tool
import com.xnotes.format.CanvasCodec
import com.xnotes.format.DocumentCodec
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.platform.ios.CgImageCodec
import com.xnotes.platform.ios.CgSurfaceFactory
import com.xnotes.platform.ios.CgTextMeasurer
import com.xnotes.storage.lite.*
import platform.Foundation.NSData
import platform.Foundation.NSUserDefaults
import platform.UIKit.UIImagePNGRepresentation
import kotlin.test.*

class EditorWave6Test {
    private val fs = KFiles.system
    private val root = KFiles.tempDirectory() / "wave6-${Uuids.random()}"
    private val editors = mutableListOf<InkEditor>()

    @AfterTest fun cleanup() {
        editors.forEach { it.releaseOwner() }
        editors.clear()
        fs.deleteRecursively(root)
    }

    private fun openNote(pages: Int = 3): InkEditor {
        fs.createDirectories(root / "Documents")
        val path = root / "Documents" / "note-${Uuids.random()}.xnote"
        val doc = Document(MutableList(pages) { Page(600.0, 800.0) })
        fs.write(path) { DocumentCodec(CgImageCodec, CgTextMeasurer).write(doc, this) }
        val opened = assertIs<LiteOpen.Opened>(LiteStore(fs, root / "Documents", root / "Private", CgImageCodec, CgTextMeasurer).open(path))
        return InkEditor(opened.session, SaveWorker.Inline) {}.also { editors += it }
    }

    private fun openCanvas(): InkEditor {
        fs.createDirectories(root / "Documents")
        val path = root / "Documents" / "canvas-${Uuids.random()}.xcanvas"
        fs.write(path) { CanvasCodec(CgImageCodec, CgTextMeasurer).write(InfiniteDocument(), this) }
        val opened = assertIs<LiteOpen.Opened>(LiteStore(fs, root / "Documents", root / "Private", CgImageCodec, CgTextMeasurer).open(path))
        return InkEditor(opened.session, SaveWorker.Inline) {}.also { editors += it }
    }

    private fun pageSpace(pages: Int = 1) = object : InkSpace {
        override val origin = Pt.ZERO
        override val zoom = 1.0
        override fun paper(page: Int) = if (page in 0 until pages) Rect(0.0, page * 820.0, 600.0, 800.0) else null
        override fun pageAt(content: Pt) = (0 until pages).firstOrNull { paper(it)!!.contains(content) }
        override fun hasPage(page: Int) = page in 0 until pages
        override fun writable(page: Int) = page in 0 until pages
        override fun toPage(page: Int, content: Pt) = Pt(content.x, content.y - page * 820.0)
        override fun fromPage(page: Int, local: Pt) = Pt(local.x, local.y + page * 820.0)
        override fun night(page: Int) = false
    }

    @Test fun brushStylesAndCustomColorPersist() {
        val suite = "xnotes-wave6-${Uuids.random()}"
        val defaults = NSUserDefaults(suiteName = suite)
        try {
            val s = ToolSettings(defaults)
            s.setPenStyle(Tool.CALLIGRAPHY)
            s.setNeon(true)
            s.setStabilize(true)
            s.setOpacityEnabled(true)
            s.setOpacity(0.65)
            s.setCustomColor(Rgba(42, 128, 210))
            val shape = ShapeConfig(
                preset = "conn_elbow_arrow", strokeWidth = 4.0, fill = true, fillAlpha = 0.5, fillColor = Rgba(1, 2, 3), neon = true, neonStrength = 0.3,
                dashed = true, dashLength = 12.0, dashGap = 5.0, perfect = true, fromCentre = true, n = 7,
                headStart = Head.OPEN, headEnd = Head.FILLED, shapePage = 2, connectorPage = 1,
            )
            s.setShape(shape)
            s.setTapeMode(TapeMode.RECTANGLE)
            s.setTapePattern(TapePattern.GRID)

            val again = ToolSettings(defaults)
            assertEquals(Tool.CALLIGRAPHY, again.penStyle)
            assertTrue(again.neon)
            assertTrue(again.stabilize)
            assertTrue(again.opacityEnabled)
            assertEquals(0.65, again.opacity, 0.01)
            assertEquals(Rgba(42, 128, 210), again.ink(dark = false))
            assertEquals(shape, again.shapeConfig)
            assertEquals(TapeMode.RECTANGLE, again.tapeMode)
            assertEquals(TapePattern.GRID, again.tapePattern)

            val cfg = again.config(Tool.CALLIGRAPHY, dark = false)
            assertTrue(cfg.neon)
            assertTrue(cfg.stabilize)
            assertTrue(cfg.opacityEnabled)
            assertEquals(Rgba(42, 128, 210), cfg.rgba)

            // Picking a standard swatch clears custom color.
            again.pickColor(1)
            assertNull(again.customColor)
            assertEquals(ToolSettings.swatches(false)[1], again.ink(false))
        } finally {
            NSUserDefaults.standardUserDefaults.removePersistentDomainForName(suite)
        }
    }

    @Test fun tabSwitchRefusesReplacementsAndResolvesAMovedFileByIdentity() {
        val editor = openNote(1)
        val other = openCanvas()
        val store = LiteStore(fs, root / "Documents", root / "Private", CgImageCodec, CgTextMeasurer)
        val target = FileTab(other.session.path, other.session.documentId)
        val current = editor.session.path
        assertNull(target.copy(id = editor.session.documentId).openForSwitch(store, current) { error("Unexpected lookup") })
        assertNull(target.copy(path = current).openForSwitch(store, current) { error("Unexpected lookup") })
        val missing = target.copy(path = root / "Documents" / "lost.xcanvas")
        assertNull(missing.openForSwitch(store, current) { null })
        val reopened = assertNotNull(missing.openForSwitch(store, current) { id ->
            assertEquals(target.id, id)
            target.path
        })
        reopened.session.use { assertEquals(other.session.documentId, it.documentId) }
        assertFalse(editor.session.dirty)
    }

    @Test fun centredShapeCommitsSymmetricallyAndLinesStillUseEndpoints() {
        val editor = openNote(1)
        val shapes = ShapeDrawController(editor, pageSpace(1)) {}
        val before = editor.tools.shapeConfig
        try {
            for (type in listOf(ShapeKind.RECTANGLE, ShapeKind.LINE)) {
                editor.tools.setShape(ShapeConfig(preset = ShapePresets.forKind(type).key, fromCentre = true))
                assertTrue(shapes.begin(Pt(200.0, 200.0)) {})
                shapes.move(Pt(260.0, 280.0))
                shapes.finish(false)
                val item = assertIs<ShapeItem>(editor.session.note!!.pages.first().items.last())
                assertEquals(if (type == ShapeKind.LINE) Pt(200.0, 200.0) else Pt(140.0, 120.0), item.start)
                assertEquals(Pt(260.0, 280.0), item.end)
            }
        } finally {
            editor.tools.setShape(before)
        }
    }

    @Test fun shapeAndTapeDrawCommitAndPeelCleanly() {
        val editor = openNote(1)
        val space = pageSpace(1)
        val shapes = ShapeDrawController(editor, space) {}
        editor.tools.setShape(ShapeConfig())
        assertTrue(shapes.begin(Pt(20.0, 20.0)) {})
        shapes.move(Pt(140.0, 120.0))
        shapes.finish(cancelled = false)
        val page = editor.session.note!!.pages[0]
        assertEquals(1, page.items.size)
        assertIs<ShapeItem>(page.items[0])

        editor.replay(undo = true)
        assertTrue(page.items.isEmpty())
        editor.replay(undo = false)
        assertEquals(1, page.items.size)

        val tapes = TapeDrawController(editor, space) {}
        editor.tools.setTapeMode(TapeMode.STRAIGHT)
        assertTrue(tapes.begin(Pt(200.0, 200.0)) {})
        tapes.move(Pt(340.0, 200.0))
        tapes.finish(cancelled = false)
        val tape = assertIs<TapeItem>(page.items.last())
        assertFalse(tape.peeled)
        assertTrue(tapes.toggleTapeAt(Pt(270.0, 200.0)))
        assertTrue(tape.peeled)
        assertTrue(tapes.toggleTapeAt(Pt(270.0, 200.0)))
        assertFalse(tape.peeled)
    }

    @Test fun readingModePageNumberingPageStyleAndCanvasBackgroundUndoRedo() {
        val noteEditor = openNote(4)
        assertFalse(noteEditor.effectiveReadOnly)
        noteEditor.toggleReadingMode()
        assertTrue(noteEditor.effectiveReadOnly)
        noteEditor.toggleReadingMode()
        assertFalse(noteEditor.effectiveReadOnly)

        val doc = noteEditor.session.note!!
        noteEditor.panels.setBodyStartPage(2)
        assertEquals(2, doc.bodyStartPage)
        val numbering = PageNumbering(doc.pages.size, doc.bodyStartPage ?: 0)
        assertEquals("i", numbering.displayLabel(0, byBody = true))
        assertEquals("1", numbering.displayLabel(2, byBody = true))
        noteEditor.replay(undo = true)
        assertNull(doc.bodyStartPage)

        noteEditor.panels.setPageStyle(allPages = true) { it.copy(template = PagePattern.GRID.id, pageColor = Rgba(251, 248, 239)) }
        assertEquals(PagePattern.GRID.id, doc.style.template)
        assertEquals(Rgba(251, 248, 239), doc.style.pageColor)
        noteEditor.replay(undo = true)
        assertNull(doc.style.template)

        val canvasEditor = openCanvas()
        val canvas = canvasEditor.session.canvas!!
        canvasEditor.panels.setCanvasBackground { it.copy(pattern = PagePattern.DOTS, paperColor = Rgba(30, 30, 30)) }
        assertEquals(PagePattern.DOTS, canvas.background.pattern)
        assertEquals(Rgba(30, 30, 30), canvas.background.paperColor)
        canvasEditor.replay(undo = true)
        assertEquals(PagePattern.GRID, canvas.background.pattern)
    }

    @Test fun imageInsertAndCropAreUndoable() {
        val editor = openNote(1)
        val surf = CgSurfaceFactory.create(80, 40)
        val pngData: NSData = try {
            surf.fill(Rgba(120, 120, 120))
            checkNotNull(UIImagePNGRepresentation(surf.image()))
        } finally { surf.recycle() }
        val bytes = ByteArray(pngData.length.toInt()).also { out ->
            val src = pngData.bytes!!
            platform.posix.memcpy(out.refTo(0), src, pngData.length)
        }
        assertTrue(IosImageInserter.insert(editor, bytes))
        val page = editor.session.note!!.pages[0]
        val img = assertIs<ImageItem>(page.items.single())
        assertNull(img.part)

        applyImageCrop(editor, img, 0.1, 0.1, 0.9, 0.9)
        assertNotNull(img.part)
        assertEquals(0.8, img.part!!.w, 0.001)
        editor.replay(undo = true)
        assertNull(img.part)

        val destination = Rect(140.0, 160.0, 80.0, 40.0)
        val layer = page.layers.create("Highlights")
        assertTrue(IosImageInserter.insert(editor, bytes, ScreenshotPlacement(page, destination)))
        val pasted = assertIs<ImageItem>(page.items.last())
        assertEquals(layer.id, pasted.layerId)
        assertEquals(destination, pasted.rect)
        editor.replay(true)
        assertSame(img, page.items.single())
        page.layers.update(layer.id) { it.copy(locked = true) }
        assertFalse(IosImageInserter.insert(editor, bytes, ScreenshotPlacement(page, destination)))
        assertSame(img, page.items.single())

        val canvas = openCanvas()
        assertTrue(IosImageInserter.insert(canvas, bytes, ScreenshotPlacement(null, destination)))
        assertEquals(destination, assertIs<ImageItem>(canvas.session.canvas!!.items.single()).rect)
        canvas.replay(true)
        assertTrue(canvas.session.canvas!!.items.isEmpty())
    }

    @Test fun canvasCropUndoAndRedoRefreshHitTestingAcrossCells() {
        val editor = openCanvas()
        val canvas = editor.session.canvas!!
        val image = ImageItem(ImageData(root / "image", 400, 100), Rect(-80.0, 20.0, 400.0, 100.0))
        canvas.add(image)
        val edge = Rect(-70.0, 40.0, 5.0, 5.0)
        assertTrue(image in canvas.itemsIn(edge))
        applyImageCrop(editor, image, 0.4, 0.0, 1.0, 1.0)
        assertFalse(image in canvas.itemsIn(edge))
        editor.replay(true)
        assertTrue(image in canvas.itemsIn(edge))
        editor.replay(false)
        assertFalse(image in canvas.itemsIn(edge))
        canvas.remove(image)
    }

    @Test fun richTextFormattingControlsWork() {
        val editor = openNote(1)
        val doc = editor.session.note!!
        val images = PageImages(doc, false)
        val surface = TextSurface(editor, pageSpace(1), images) { false }
        try {
            editor.invalidate = { images.invalidateFlow() }
            editor.select(Tool.TEXT)
            surface.configure()
            assertTrue(surface.start(Pt(90.0, 90.0), true))
            surface.view.insertText("Hello")
            editor.search.attachProviders(null) { images.flow(false) }
            val para = doc.flow.paragraphs.indexOfFirst { it.runs.isNotEmpty() }
            val hit = SearchHit(0, SearchTarget.Flow(para), SearchText.of("Hello"), 0, 5)
            assertTrue(editor.search.rectsForHit(hit).any { it.w > 0 && it.h > 0 })
            surface.view.selectAll(null)
            surface.format("heading")
            assertEquals(1, doc.flow.paragraphs.first().headingLevel)
            surface.format("underline")
            assertTrue(doc.flow.paragraphs.first().runs.all { it.style.underline })
            surface.format("strike")
            assertTrue(doc.flow.paragraphs.first().runs.all { it.style.strike })
            surface.format("ordered")
            assertEquals(com.xnotes.core.text.ListKind.ORDERED, doc.flow.paragraphs.first().list)
            surface.format("check")
            assertEquals(com.xnotes.core.text.ListKind.CHECK, doc.flow.paragraphs.first().list)
            surface.format("code")
            assertTrue(doc.flow.paragraphs.first().runs.all { it.style.code })
            surface.format("quote")
            assertNotNull(doc.flow.paragraphs.first().quote)
            surface.format("table")
            val table = assertNotNull(doc.flow.paragraphs.firstNotNullOfOrNull { it.table })
            assertSame(table, surface.look?.table)

            // A column drag shows live, but only letting go is an edit; a cancelled one leaves nothing behind.
            val before = table.snapshot()
            val wide = before.copy(widths = listOf(0.5, 0.25, 0.25))
            assertNotNull(surface.dragTable(table)).run { show(wide); assertEquals(wide, table.snapshot()); assertTrue(editor.active); finish(false) }
            assertEquals(before, table.snapshot()); assertFalse(editor.active)
            assertNotNull(surface.dragTable(table)).run { show(wide); finish(true) }
            assertEquals(wide, table.snapshot())
            editor.replay(undo = true)
            assertEquals(before, table.snapshot())

            surface.editTable(table)
            surface.edit { deleteTable(table) }
            assertNull(surface.editingTable, "the handles go with the table")
        } finally {
            surface.close()
            images.close()
        }
    }

    @Test fun holdSnapUsesBufferedActualTailIgnoresPredictionsAndSteersLine() {
        val editor = openNote(1)
        editor.tools.setShapeSnap(true)
        editor.select(Tool.PEN)
        val space = pageSpace(1)

        // Draw a circle whose final closing points are still buffered in PencilFeed (forcePending=true)
        // while bogus distant predicted points are attached.
        val circleGesture = InkGesture(editor, space, pressure = true)
        val cx = 300.0; val cy = 300.0; val r = 90.0; val steps = 36
        fun circlePt(i: Int): com.xnotes.pen.pencil.PencilSample {
            val a = (i.toDouble() / steps) * 2.0 * kotlin.math.PI
            return com.xnotes.pen.pencil.PencilSample(
                x = cx + kotlin.math.cos(a) * r,
                y = cy + kotlin.math.sin(a) * r,
                force = 0.5,
                maxForce = 1.0,
                timeSec = 1.0 + i * 0.005,
                forcePending = i >= steps - 6,
                estimationIndex = if (i >= steps - 6) i.toLong() else null,
            )
        }
        circleGesture.begin(circlePt(0))
        val bogusPredicted = listOf(
            com.xnotes.pen.pencil.PencilSample(cx + 500.0, cy + 500.0, 0.5, 1.0, 1.5, forcePending = false, estimationIndex = null),
        )
        for (i in 1..steps) {
            circleGesture.move(listOf(circlePt(i)), if (i == steps) bogusPredicted else emptyList())
        }
        assertTrue(circleGesture.trySnapShape(), "Circle with buffered forcePending closing samples should snap")
        assertEquals(ShapeKind.ELLIPSE, circleGesture.snappedShape?.kind)
        val previewItem = assertNotNull(circleGesture.snappedShapeItem())
        assertEquals(ShapeKind.ELLIPSE, previewItem.shape)
        circleGesture.finish(emptyList(), cancelled = false)
        assertIs<ShapeItem>(editor.session.note!!.pages[0].items.single())

        // Draw a horizontal-ish line, snap, then steer the endpoint slightly off horizontal -> axis-snapped.
        val lineGesture = InkGesture(editor, space, pressure = false)
        lineGesture.begin(com.xnotes.pen.pencil.PencilSample(100.0, 500.0, 0.5, 1.0, 2.0, forcePending = false, estimationIndex = null))
        for (i in 1..15) {
            lineGesture.move(
                listOf(com.xnotes.pen.pencil.PencilSample(100.0 + i * 15.0, 500.0, 0.5, 1.0, 2.0 + i * 0.01, forcePending = false, estimationIndex = null)),
                emptyList(),
            )
        }
        assertTrue(lineGesture.trySnapShape())
        assertEquals(ShapeKind.LINE, lineGesture.snappedShape?.kind)
        assertTrue(lineGesture.adjustSnappedEnd(Pt(400.0, 504.0)))
        assertEquals(500.0, lineGesture.snappedShape!!.end.y, 0.01)
        lineGesture.finish(emptyList(), cancelled = false)
        assertEquals(2, editor.session.note!!.pages[0].items.size)

        editor.select(Tool.HIGHLIGHTER)
        editor.tools.setHighlighterStraight(false)
        val highlighter = InkGesture(editor, space, pressure = false)
        highlighter.begin(circlePt(0))
        for (i in 1..steps) highlighter.move(listOf(circlePt(i)), emptyList())
        assertTrue(highlighter.trySnapShape())
        highlighter.preview { _, stroke -> assertTrue(stroke.straight) }
        highlighter.finish(emptyList(), cancelled = false)
        val trace = assertIs<com.xnotes.core.model.Stroke>(editor.session.note!!.pages[0].items.last())
        assertEquals(Tool.HIGHLIGHTER, trace.tool)
        assertTrue(trace.straight)
        assertTrue(trace.samples.size > 8)
        editor.replay(true)
        assertEquals(2, editor.session.note!!.pages[0].items.size)
    }

    @Test fun pagedMinZoomAllowsShrinkingBelowFitWidth() {
        for (fit in listOf(0.4, 0.75, 1.0, 1.5, 2.5)) {
            val min = computePagedMinZoom(fit)
            assertTrue(min < fit, "min zoom $min should be strictly less than fit $fit")
            assertTrue(min >= 0.12, "min zoom $min should stay above floor")
        }
    }
}
