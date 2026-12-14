@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.xnotes.iosapp

import com.xnotes.core.geometry.*
import com.xnotes.core.infinite.Waypoint
import com.xnotes.core.model.*
import com.xnotes.core.pal.*
import com.xnotes.core.text.FlowLayout
import com.xnotes.core.tools.Tool
import com.xnotes.format.DocumentCodec
import com.xnotes.kio.*
import com.xnotes.platform.ios.*
import com.xnotes.storage.lite.*
import platform.CoreGraphics.CGPointMake
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSMakeRange
import platform.UIKit.UIImage
import platform.Foundation.NSData
import platform.Foundation.create
import kotlinx.cinterop.useContents
import kotlin.math.abs
import kotlin.test.*

class EditingViewportTest {
    private fun withEditor(kind: LiteKind, test: (InkEditor) -> Unit) {
        val root = KFiles.tempDirectory() / Uuids.random()
        val docs = (root / "Documents").also(KFiles.system::createDirectories)
        try {
            val store = LiteStore(KFiles.system, docs, root / "Private", CgImageCodec, CgTextMeasurer)
            val editor = InkEditor(assertIs<LiteOpen.Opened>(store.create(docs, "Viewport", kind)).session, SaveWorker.Inline) {}
            try { editor.select(Tool.TEXT); test(editor) } finally { editor.releaseOwner() }
        } finally { KFiles.system.deleteRecursively(root) }
    }

    private fun TextSurface.caret() = target!!.let { assertNotNull(it.caret(it.input.selection.end)) }

    @Test fun sidebarsExposeTheLeftMarginWithoutResizingTheNativeSurface() = withEditor(LiteKind.NOTE) { editor ->
        val host = PagedView(editor, false) { fail("page rendering failed") }
        try {
            host.setFrame(CGRectMake(0.0, 0.0, 900.0, 900.0))
            host.layoutIfNeeded()
            val fit = host.zoomScale
            for (panel in Panel.entries + null) {
                editor.panels.shown = panel
                host.configure(false)
                host.layoutIfNeeded()
                val cover = if (panel == null) 0.0 else 288.0
                assertEquals(900.0, host.bounds.useContents { size.width })
                assertEquals(cover, host.contentInset.useContents { left - right }, 0.001)
                assertEquals(fit * (900.0 - cover) / 900.0, host.zoomScale, 0.001)
            }
        } finally { host.close() }
    }

    @Test fun pairedPagesShareARowAndZoomControlsStayWithinTheLimits() = withEditor(LiteKind.NOTE) { editor ->
        val note = editor.session.note!!
        repeat(3) { editor.panels.add() }
        assertEquals(listOf(0..1, 2..3), ViewingMode.DOUBLE.rows(4))
        assertEquals(listOf(0..0, 1..2, 3..3), ViewingMode.COVER.rows(4))
        val pairs = PagePlacement(note, mode = ViewingMode.DOUBLE).places
        assertEquals(pairs[0].y, pairs[1].y)
        assertTrue(pairs[0].right < pairs[1].x && pairs[2].y > pairs[0].bottom)
        val cover = PagePlacement(note, mode = ViewingMode.COVER).places
        assertEquals(cover[2].x, cover[0].x, 0.001)

        val prefs = AppPreferences
        val host = PagedView(editor, false) { fail("page rendering failed") }
        try {
            host.setFrame(CGRectMake(0.0, 0.0, 900.0, 700.0)); host.layoutIfNeeded()
            val single = host.zoomScale
            editor.panels.focus(note.pages[2])
            editor.changeView(editor.view.copy(mode = ViewingMode.DOUBLE)); host.layoutIfNeeded()
            assertTrue(host.zoomScale < single * 0.6)
            assertSame(note.pages[2], editor.panels.page, "changing the layout keeps the page being read")
            val port = assertNotNull(editor.viewport)
            port.zoomBy(2.0); assertEquals(200, editor.zoomPercent)
            port.fitWidth(); assertEquals(100, editor.zoomPercent)
            port.fitAll()
            val sheet = PagePlacement(note, mode = ViewingMode.DOUBLE).shownRow(2)
            assertTrue(sheet.h * host.zoomScale <= 700.0)
            prefs.updateZoomLimits(null, 150, minMoved = false); host.configure(false)
            port.zoomBy(8.0); assertEquals(150, editor.zoomPercent)
            editor.zoomLocked = true
            port.fitWidth(); assertEquals(150, editor.zoomPercent)
        } finally { prefs.updateZoomLimits(null, null, minMoved = true); editor.resetView(); host.close() }
    }

    @Test fun autoScrollDriftsAtPaperSpeedAndStopsAtTheEnd() = withEditor(LiteKind.NOTE) { editor ->
        val host = PagedView(editor, false) { fail("page rendering failed") }
        val window = platform.UIKit.UIWindow(CGRectMake(0.0, 0.0, 900.0, 700.0))
        fun run(seconds: Double) = platform.CoreFoundation.CFRunLoopRunInMode(platform.CoreFoundation.kCFRunLoopDefaultMode, seconds, false)
        try {
            host.setFrame(window.bounds); window.addSubview(host); window.setHidden(false); host.layoutIfNeeded()
            val top = host.contentOffset.useContents { y }
            editor.autoScroll = true; host.configure(false)
            run(1.0)
            val moved = host.contentOffset.useContents { y } - top
            val pace = AppPreferences.autoScrollSpeed / 10.0 * editor.session.note!!.dpi / 25.4 * host.zoomScale
            assertTrue(moved > pace * 0.5 && moved < pace * 1.5, "moved $moved at $pace a second")
            host.setContentOffset(CGPointMake(0.0, host.contentSize.useContents { height } - 700.0))
            run(0.3)
            assertFalse(editor.autoScroll)
        } finally { host.close(); window.setHidden(true) }
    }

    @Test fun canvasCenterUsesCurrentSidebarWidthOnFirstLayoutAndAfterResize() = withEditor(LiteKind.CANVAS) { editor ->
        editor.panels.shown = Panel.LAYERS
        val host = CanvasView(editor, false) { fail("canvas rendering failed") }
        try {
            for (width in listOf(750.0, 320.0, 270.0, 670.0)) {
                host.setFrame(CGRectMake(0.0, 0.0, width, 500.0))
                host.layoutSubviews()
                assertNotNull(editor.centerCanvas).invoke(Pt.ZERO)
                val viewport = assertNotNull(editor.liveCanvasView)
                val centered = -viewport.originX * viewport.scale / host.contentScaleFactor
                assertEquals((width + editor.sidebarCover(width)) / 2, centered, 0.01)
            }
            val keyboard = editor.textSurface!!.view
            val p = platform.CoreGraphics.CGPointMake(300.0, 250.0)
            assertTrue(keyboard.pointInside(p, null))
            editor.ruler.apply { toggle(); layout(670.0, 500.0); band.center = Pt(300.0, 250.0) }
            assertFalse(keyboard.pointInside(p, null))
            assertTrue(keyboard.pointInside(platform.CoreGraphics.CGPointMake(200.0, 30.0), null))
        } finally { host.close() }
    }

    @Test fun pageAttachmentRendersOnlyTheFocusedSheetRegardlessOfZoom() = withEditor(LiteKind.NOTE) { editor ->
        val note = editor.session.note!!
        note.pages.add(Page(800.0, 400.0))
        val host = PagedView(editor, false) { fail("page rendering failed") }
        try {
            host.setFrame(CGRectMake(0.0, 0.0, 320.0, 600.0))
            host.layoutIfNeeded()
            host.zoomScale = host.minimumZoomScale
            editor.panels.page = note.pages.last()
            val png = assertNotNull(editor.captureCurrentPageForAi?.invoke())
            val data = assertNotNull(NSData.create(base64EncodedString = png, options = 0u))
            val image = assertNotNull(UIImage.imageWithData(data))
            image.size.useContents {
                assertEquals(1568.0, width)
                assertEquals(784.0, height)
            }
        } finally { host.close() }
    }

    @Test fun pdfInkFollowsTheFilterInBothThemes() {
        for (dark in listOf(true, false)) {
            assertTrue(pageNightInk(dark, white, true, IosPdfColorFilter.DARK_INVERT))
            assertFalse(pageNightInk(dark, white, true, IosPdfColorFilter.NONE))
            assertFalse(pageNightInk(dark, white, false, IosPdfColorFilter.DARK_INVERT))
        }
    }

    @Test fun tappingBelowFlowFillsToThirdPageAndUndoesOnlyTheFill() = withEditor(LiteKind.NOTE) { editor ->
        val note = editor.session.note!!
        editor.panels.add(); editor.panels.add()
        val host = PagedView(editor, false) { fail("page rendering failed") }
        try {
            val surface = editor.textSurface!!
            assertTrue(surface.start(PagePlacement(note).places.first().center, false)); surface.view.insertText("first")
            val mark = surface.caret(); val original = note.flow.paragraphs.size
            val point = PagePlacement(note).places.last().center
            surface.hit(point); surface.drag(point)
            assertEquals(original, note.flow.paragraphs.size)
            assertTrue(surface.start(point, true))
            assertEquals(2, surface.caret().page)
            assertTrue(abs(surface.screen(surface.caret()).centerY - point.y) < FlowLayout(CgTextMeasurer).defaultSlotHeight(note.flow))
            val padded = note.flow.plainText()
            assertTrue(surface.start(surface.screen(mark).center, true)); assertEquals(padded, note.flow.plainText())
            editor.replay(true); assertEquals("first", note.flow.plainText()); assertEquals(3, note.pages.size)
        } finally { host.close() }
    }

    @Test fun overflowingEditAndAutoPagesReplayTogether() = withEditor(LiteKind.NOTE) { editor ->
        val note = editor.session.note!!
        val host = PagedView(editor, false) { fail("page rendering failed") }
        try {
            val surface = editor.textSurface!!
            assertTrue(surface.start(PagePlacement(note).places.single().center, false))
            val text = List(140) { "row" }.joinToString("\n")
            surface.view.insertText(text)
            val last = surface.caret().page
            assertTrue(last > 0); assertEquals(last + 1, note.pages.size)
            val pages = note.pages.toList()
            editor.replay(true); assertEquals(1, note.pages.size); assertEquals("", note.flow.plainText()); assertFalse(editor.canUndo)
            editor.replay(false); assertEquals(pages, note.pages); assertEquals(text, note.flow.plainText())
        } finally { host.close() }
    }

    @Test fun pagedCaretFollowsTypingAndViewportResizeWithoutZoom() = withEditor(LiteKind.NOTE) { editor ->
        val host = PagedView(editor, false) { fail("page rendering failed") }
        try {
            host.setFrame(CGRectMake(0.0, 0.0, 600.0, 300.0)); host.layoutSubviews()
            val zoom = host.zoomScale; val surface = editor.textSurface!!
            assertTrue(surface.start(Pt(70.0, 75.0), false))
            surface.view.insertText("line\n".repeat(24)); host.layoutSubviews()
            assertTrue(surface.screen(surface.caret()).bottom <= 277)
            host.setFrame(CGRectMake(0.0, 0.0, 600.0, 125.0)); host.layoutIfNeeded(); surface.view.layoutIfNeeded()
            assertTrue(surface.screen(surface.caret()).bottom <= 102)
            val visible = surface.screen(surface.caret()); surface.format("bold"); assertEquals(visible, surface.screen(surface.caret()))
            host.setContentOffset(CGPointMake(0.0, 0.0)); assertTrue(surface.screen(surface.caret()).bottom > 125)
            surface.format("italic"); assertTrue(surface.screen(surface.caret()).bottom <= 102)
            assertEquals(zoom, host.zoomScale)
        } finally { host.close() }
    }

    @Test fun composingAcrossLastPageShowsCaretButDoesNotPublishPreviewPages() = withEditor(LiteKind.NOTE) { editor ->
        val host = PagedView(editor, false) { fail("page rendering failed") }
        try {
            host.setFrame(CGRectMake(0.0, 0.0, 600.0, 360.0)); host.layoutSubviews()
            val surface = editor.textSurface!!; val note = editor.session.note!!
            assertTrue(surface.start(Pt(70.0, 75.0), false)); surface.view.insertText("saved")
            val composition = "\nmore".repeat(140)
            surface.view.setMarkedText(composition, NSMakeRange(composition.length.toULong(), 0u))
            surface.viewportChanged(Rect(0.0, 190.0, 600.0, 170.0))
            assertTrue(surface.caret().page > 0); assertTrue(surface.screen(surface.caret()).bottom <= 167)
            assertEquals(1, note.pages.size); editor.save(background = true)
            val stored = KFiles.system.read(editor.session.path) { DocumentCodec(CgImageCodec, CgTextMeasurer).read(this) }
            assertEquals("saved", stored.flow.plainText()); assertEquals(1, stored.pages.size)
            surface.view.unmarkText(); assertEquals(surface.caret().page + 1, note.pages.size)
            editor.replay(true); assertEquals("saved", note.flow.plainText()); assertEquals(1, note.pages.size)
        } finally { host.close() }
    }

    @Test fun keyboardFrameChangesRevealCaretAndRespectFloatingKeyboardPosition() = withEditor(LiteKind.CANVAS) { editor ->
        val host = CanvasView(editor, false) { fail("canvas rendering failed") }
        try {
            host.setFrame(CGRectMake(0.0, 0.0, 650.0, 430.0)); host.layoutSubviews()
            val surface = editor.textSurface!!
            assertTrue(surface.start(Pt(330.0, 350.0), true)); val first = surface.screen(surface.caret())
            val floating = Rect(first.right + 60.0, 150.0, 120.0, 220.0)
            surface.viewportChanged(floating); assertEquals(first, surface.screen(surface.caret()))
            for (top in listOf(260.0, 170.0)) {
                val keyboard = Rect(0.0, top, 650.0, 430.0 - top); surface.viewportChanged(keyboard)
                val visible = surface.screen(surface.caret()); assertEquals(top - 24, visible.bottom, 0.01)
                surface.viewportChanged(keyboard); assertEquals(visible, surface.screen(surface.caret()))
                surface.view.insertText("字"); surface.view.insertText("\n"); assertTrue(surface.screen(surface.caret()).bottom <= top - 23.9)
                surface.view.deleteBackward(); assertTrue(surface.screen(surface.caret()).bottom <= top - 23.9)
            }
        } finally { host.close() }
    }

    @Test fun canvasCaretFollowsMarkedAndCommittedTextWithoutZoom() = withEditor(LiteKind.CANVAS) { editor ->
        val host = CanvasView(editor, false) { fail("canvas rendering failed") }
        try {
            host.setFrame(CGRectMake(0.0, 0.0, 600.0, 240.0)); host.layoutSubviews()
            val surface = editor.textSurface!!
            val ruler = TextMark(0, Rect(0.0, 0.0, 100.0, 100.0)); val width = surface.screen(ruler).w
            assertTrue(surface.start(Pt(150.0, 215.0), true))
            assertTrue(surface.screen(surface.caret()).bottom <= 217)
            surface.view.setMarkedText("abc\ndef", NSMakeRange(7u, 0u)); assertTrue(surface.screen(surface.caret()).bottom <= 217)
            surface.view.insertText("word\n"); surface.view.deleteBackward(); assertTrue(surface.screen(surface.caret()).bottom <= 217)
            assertEquals(width, surface.screen(ruler).w)
        } finally { host.close() }
    }

    @Test fun pictureRendererAdaptsExactlyBlackIncludingAlphaAndGlyphs() {
        val rect = Rect(3.0, 2.0, 53.0, 30.0); val font = FontSpec(18.0)
        val operations = listOf<(Renderer, Rgba) -> Unit>(
            { renderer, color -> renderer.fillRect(rect, color) },
            { renderer, color -> renderer.strokeRect(rect, Pen(color, 3.0)) },
            { renderer, color -> renderer.drawText("Aa", rect, font, color) },
            { renderer, color -> renderer.drawTextTurned("Aa", rect, font, color, TextFlags(), 0.1) },
            { renderer, color -> renderer.drawTextRun("Aa", 4.0, 23.0, font, color) },
        )
        fun pixels(night: Boolean, color: Rgba, op: (Renderer, Rgba) -> Unit): List<Rgba> {
            val bitmap = CgSurfaceFactory.create(64, 40)
            return try {
                bitmap.fill(Rgba(0, 0, 0, 0))
                bitmap.withRenderer(night) { op(it, color) }
                List(64 * 40) { bitmap.pixel(it % 64, it / 64) }
            } finally { bitmap.recycle() }
        }
        for (op in operations) {
            val expected = pixels(false, white.withAlpha(95), op)
            assertTrue(expected.any { it.a > 0 })
            assertTrue(expected == pixels(true, black.withAlpha(95), op), "night picture differs from translucent white")
            val near = Rgba(1, 1, 1); assertTrue(pixels(false, near, op) == pixels(true, near, op))
        }
    }

    @Test fun retiringTheOldPaneKeepsTheReplacementBindings() {
        for (kind in listOf(LiteKind.CANVAS, LiteKind.NOTE)) withEditor(kind) { editor ->
            fun mount(dark: Boolean) = if (kind == LiteKind.CANVAS) {
                CanvasView(editor, dark) { fail("canvas rendering failed") }
            } else {
                PagedView(editor, dark) { fail("page rendering failed") }
            }
            fun platform.UIKit.UIView.retire() = if (this is CanvasView) close() else (this as PagedView).close()
            val old = mount(false)
            val current = mount(true)
            val capture = assertNotNull(editor.captureCurrentPageForAi)
            val highlight = assertNotNull(editor.search.onHighlightChanged)
            val invalidate = assertNotNull(editor.invalidate)
            try {
                editor.noteZoom(1.83)
                old.setFrame(CGRectMake(0.0, 0.0, 430.0, 300.0))
                old.layoutSubviews()
                assertEquals(183, editor.zoomPercent)
                old.retire()
                assertSame(capture, editor.captureCurrentPageForAi)
                assertSame(highlight, editor.search.onHighlightChanged)
                assertSame(invalidate, editor.invalidate)
                if (kind == LiteKind.CANVAS) {
                    assertNotNull(editor.audio.followCanvasItem)
                    assertNotNull(editor.audio.onCanvasItemChanged)
                } else {
                    assertNotNull(editor.audio.followPageItem)
                    assertNotNull(editor.audio.visiblePageCenter)
                }
            } finally { current.retire() }
            assertNull(editor.captureCurrentPageForAi)
            assertNull(editor.search.onHighlightChanged)
            assertNull(editor.invalidate)
        }
    }

    @Test fun canvasRecreationRetainsOriginAndZoomInsteadOfCenteringOrFittingAgain() = withEditor(LiteKind.CANVAS) { editor ->
        val doc = editor.session.canvas!!
        doc.lastView = Waypoint("", 423.0, -137.0, 2.5)
        val ruler = TextMark(0, Rect(0.0, 0.0, 100.0, 100.0))
        fun host(dark: Boolean, width: Double) = CanvasView(editor, dark) { fail("rendering failed") }.apply {
            setFrame(CGRectMake(0.0, 0.0, width, 300.0)); layoutSubviews()
        }
        val first = host(false, 430.0)
        val live = try {
            val surface = editor.textSurface!!; val before = surface.screen(ruler)
            assertEquals(250.0 / first.contentScaleFactor, before.w, 0.0001)
            assertTrue(surface.start(Pt(390.0, 285.0), true))
            surface.screen(ruler).also { assertNotEquals(before.topLeft, it.topLeft) }
        } finally { first.close() }
        for (dark in listOf(true, false)) {
            val next = host(dark, 510.0)
            try { assertEquals(live, editor.textSurface!!.screen(ruler)); assertFalse(editor.session.dirty) } finally { next.close() }
        }
    }
}
