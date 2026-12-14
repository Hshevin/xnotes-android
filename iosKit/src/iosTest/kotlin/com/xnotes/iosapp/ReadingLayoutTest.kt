@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.xnotes.iosapp

import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.Document
import com.xnotes.core.model.Page
import com.xnotes.core.tools.Tool
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.pen.pencil.PencilSample
import com.xnotes.platform.ios.CgImageCodec
import com.xnotes.platform.ios.CgTextMeasurer
import com.xnotes.storage.lite.*
import kotlinx.cinterop.useContents
import platform.CoreGraphics.CGRectMake
import platform.UIKit.UIImageView
import platform.UIKit.UIView
import kotlin.test.*

class ReadingLayoutTest {
    private fun withNote(pages: Int, test: (InkEditor) -> Unit) {
        val root = KFiles.tempDirectory() / Uuids.random()
        val docs = (root / "Documents").also(KFiles.system::createDirectories)
        try {
            val store = LiteStore(KFiles.system, docs, root / "Private", CgImageCodec, CgTextMeasurer)
            val editor = InkEditor(assertIs<LiteOpen.Opened>(store.create(docs, "Reading", LiteKind.NOTE)).session, SaveWorker.Inline) {}
            repeat(pages - 1) { editor.panels.add() }
            editor.panels.page = editor.session.note!!.pages.first()
            try { test(editor) } finally { editor.resetView(); editor.releaseOwner() }
        } finally { KFiles.system.deleteRecursively(root) }
    }

    @Test fun importedPdfGetsDisplayTilesAtFitAndSmallZoom() {
        val root = KFiles.tempDirectory() / Uuids.random()
        val docs = (root / "Documents").also(KFiles.system::createDirectories)
        try {
            val store = LiteStore(KFiles.system, docs, root / "Private", CgImageCodec, CgTextMeasurer)
            val session = assertIs<LiteOpen.Opened>(store.importPdf(docs, "Reading", testPagePdf(root, "Paper", 72))).session
            val editor = InkEditor(session, SaveWorker.Inline) {}
            val host = PagedView(editor, false) { fail("PDF rendering failed") }
            try {
                host.contentScaleFactor = 2.0
                host.setFrame(CGRectMake(0.0, 0.0, 1000.0, 700.0))
                host.layoutIfNeeded()
                fun tiles() = host.subviews.filterIsInstance<UIView>()
                    .flatMap { it.subviews.filterIsInstance<UIImageView>() }
                    .flatMap { it.subviews.filterIsInstance<UIImageView>() }
                fun awaitTiles(): List<UIImageView> {
                    repeat(100) {
                        val ready = tiles()
                        if (ready.size >= 2) return ready
                        platform.CoreFoundation.CFRunLoopRunInMode(platform.CoreFoundation.kCFRunLoopDefaultMode, 0.03, false)
                    }
                    fail("Expected multiple PDF tiles")
                }
                val fit = awaitTiles()
                editor.viewport!!.zoomBy(1.1)
                host.layoutIfNeeded()
                assertTrue(fit.all { it.superview == null })
                val zoomed = awaitTiles()
                assertTrue(zoomed.all { it.image != null })
            } finally {
                host.close()
                editor.resetView()
                editor.releaseOwner()
            }
        } finally { KFiles.system.deleteRecursively(root) }
    }

    @Test fun aTurnedLayoutStillReadsDownTheScreen() {
        val doc = Document(mutableListOf(Page(100.0, 200.0), Page(100.0, 200.0), Page(300.0, 100.0)))
        for (vertical in listOf(true, false)) for (mode in ViewingMode.entries) for (angle in NoteView.ROTATIONS) {
            val place = PagePlacement(doc, mode = mode, rotation = angle, vertical = vertical, aspect = 1.4)
            place.shown.forEachIndexed { i, r ->
                val back = place.toShown(place.places[i])
                assertEquals(r.x, back.x, 1e-6); assertEquals(r.y, back.y, 1e-6)
                assertEquals(r.w, back.w, 1e-6); assertEquals(r.h, back.h, 1e-6)
                val view = place.places[i]
                assertEquals(place.frames[i].w, view.w, 1e-6, "the sheet itself is never turned in its own space")
                assertTrue(view.x >= 0 && view.y >= 0 && view.right <= place.width + 1e-6 && view.bottom <= place.height + 1e-6)
                assertTrue(i == 0 || if (vertical) r.centerY >= place.shown[i - 1].centerY else r.x > place.shown[i - 1].x)
            }
        }
    }

    @Test fun sideBySideRestsOnWholeRowsAndHidesNeighbours() = withNote(3) { editor ->
        val host = PagedView(editor, false) { fail("page rendering failed") }
        try {
            editor.changeView(editor.view.copy(verticalScroll = false))
            host.setFrame(CGRectMake(0.0, 0.0, 1000.0, 700.0)); host.layoutIfNeeded()
            val place = PagePlacement(editor.session.note!!, vertical = false, aspect = 1000.0 / 700)
            fun window() = host.contentOffset.useContents { Rect(x, y, 1000.0, 700.0) } / host.zoomScale
            for (index in listOf(1, 2, 0)) {
                editor.panels.focus(editor.session.note!!.pages[index]); host.layoutIfNeeded()
                val seen = window()
                assertEquals(place.shown[index].centerX, seen.centerX, 1.0)
                assertTrue(place.shown.filterIndexed { i, _ -> i != index }.none { it.intersects(seen) }, "page $index shows alone")
            }
            editor.viewport!!.turnPage(1)
            assertSame(editor.session.note!!.pages[1], editor.panels.page)
            editor.viewport!!.turnPage(9)
            assertSame(editor.session.note!!.pages[2], editor.panels.page)
        } finally { host.close() }
    }

    @Test fun aTurnedStageFillsTheScreenAndKeepsThePageBeingRead() = withNote(4) { editor ->
        val host = PagedView(editor, false) { fail("page rendering failed") }
        val stage = PageStage(editor, host)
        try {
            stage.setFrame(CGRectMake(0.0, 0.0, 900.0, 600.0)); stage.layoutIfNeeded(); host.layoutIfNeeded()
            editor.panels.focus(editor.session.note!!.pages[2])
            for (angle in listOf(90, 180, 270, 0)) {
                editor.changeView(editor.view.copy(rotation = angle)); stage.layoutIfNeeded(); host.layoutIfNeeded()
                val (w, h) = host.bounds.useContents { size.width to size.height }
                assertEquals(if (angle % 180 == 0) 900.0 to 600.0 else 600.0 to 900.0, w to h)
                val shown = host.convertRect(host.bounds, toView = stage).useContents { Rect(origin.x, origin.y, size.width, size.height) }
                assertEquals(900.0, shown.w, 0.01); assertEquals(0.0, shown.x, 0.01)
                assertSame(editor.session.note!!.pages[2], editor.panels.page, "turning to $angle")
            }
        } finally { host.close() }
    }

    @Test fun wandInkFadesWithoutTouchingTheNote() = withNote(1) { editor ->
        val host = PagedView(editor, false) { fail("page rendering failed") }
        fun run(seconds: Double) = platform.CoreFoundation.CFRunLoopRunInMode(platform.CoreFoundation.kCFRunLoopDefaultMode, seconds, false)
        try {
            host.setFrame(CGRectMake(0.0, 0.0, 900.0, 700.0)); host.layoutIfNeeded()
            editor.select(Tool.PEN)
            val before = editor.canUndo
            editor.toggleWand()
            val space = editor.dropSpace!!
            fun at(x: Double) = PencilSample(x, 120.0, x / 1000, 1.0, 1.0, null, false)
            InkGesture(editor, space, pressure = false).apply { begin(at(100.0)); move(listOf(at(140.0), at(200.0)), emptyList()); finish(listOf(at(240.0)), false) }
            assertEquals(1, editor.fading!!.strokes.size)
            assertTrue(editor.session.note!!.pages.single().items.isEmpty())
            assertEquals(before, editor.canUndo)
            run(2.2)
            assertTrue(editor.fading!!.strokes.isEmpty())
            editor.toggleWand()
            InkGesture(editor, space, pressure = false).apply { begin(at(100.0)); move(listOf(at(200.0)), emptyList()); finish(listOf(at(240.0)), false) }
            assertEquals(1, editor.session.note!!.pages.single().items.size)
        } finally { host.close() }
    }

    private operator fun Rect.div(z: Double) = Rect(x / z, y / z, w / z, h / z)
}
