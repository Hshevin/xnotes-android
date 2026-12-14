@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.xnotes.platform.ios

import com.xnotes.core.geometry.Rect
import com.xnotes.core.infinite.BackgroundPattern
import com.xnotes.core.infinite.CanvasPdfLayout
import com.xnotes.core.infinite.InfiniteDocument
import com.xnotes.core.infinite.isFinite
import com.xnotes.core.model.*
import com.xnotes.core.pal.FontSpec
import com.xnotes.core.pal.Renderer
import com.xnotes.core.pal.TextFlags
import com.xnotes.core.pdf.LinkFinder
import com.xnotes.core.pdf.FlowLinks
import com.xnotes.core.pdf.FlowHeadings
import com.xnotes.core.pdf.MarkupPainter
import com.xnotes.core.pdf.Outline
import com.xnotes.core.pdf.OutlineNode
import com.xnotes.core.text.FlowFrame
import com.xnotes.core.text.FlowPainter
import com.xnotes.kio.fileIdentity
import com.xnotes.map.ui.MapPaint
import com.xnotes.storage.lite.LiteSession
import kotlinx.cinterop.*
import okio.Path
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFRetain
import platform.CoreGraphics.*
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSURL
import platform.PDFKit.PDFAnnotation
import platform.PDFKit.PDFDocument
import platform.PDFKit.kPDFDisplayBoxCropBox

object PdfExport {
    private val white = Rgba(255, 255, 255)
    private val black = Rgba(0, 0, 0)

    fun export(
        session: LiteSession,
        out: Path,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
        headingBookmarks: Boolean = true,
        code: FlowCodeProvider? = null,
    ): Boolean {
        if (isCancelled()) return false
        val note = session.note
        fileIdentity(out)?.let { target ->
            require(target != fileIdentity(session.path) && target != note?.pdfFile?.let(::fileIdentity))
        }
        return writePdf(out, isCancelled) { context ->
            if (note != null) paintNote(context, note, onProgress, isCancelled, headingBookmarks = headingBookmarks, code = code)
            else paintCanvas(context, checkNotNull(session.canvas), onProgress, isCancelled)
        }
    }

    /** Keep flow layout in the original note, even when exporting disjoint pages. */
    fun exportPages(
        doc: Document, indices: List<Int>, out: Path,
        progress: (Int, Int) -> Unit, cancelled: () -> Boolean, headingBookmarks: Boolean = true,
        code: FlowCodeProvider? = null,
    ): Boolean {
        require(indices.isNotEmpty() && fileIdentity(out) == null)
        return writePdf(out, cancelled) { context ->
            paintNote(context, doc, progress, cancelled, indices, headingBookmarks, code) && !cancelled()
        }
    }

    private fun headings(doc: Document, flow: FlowFrame, indices: List<Int>): List<OutlineNode<PdfBookmark>> {
        val found = FlowHeadings.find(doc.flow, flow).filter { it.page in indices }
        return Outline.remap(Outline.nest(found) { it.level }) { PdfBookmark(it.title, indices.indexOf(it.page)) }
    }

    private fun writeOutline(context: CGContextRef, roots: List<OutlineNode<PdfBookmark>>) {
        val title = CFBridgingRelease(CFRetain(kCGPDFOutlineTitle)) as String
        val destination = CFBridgingRelease(CFRetain(kCGPDFOutlineDestination)) as String
        val children = CFBridgingRelease(CFRetain(kCGPDFOutlineChildren)) as String
        fun entry(node: OutlineNode<PdfBookmark>): Map<String, Any> = buildMap {
            put(title, node.value.title)
            put(destination, node.value.pageIndex + 1)
            if (node.kids.isNotEmpty()) put(children, node.kids.map(::entry))
        }
        val outline = checkNotNull(CFBridgingRetain(mapOf(children to roots.map(::entry))))
        try { CGPDFContextSetOutline(context, outline.reinterpret()) } finally { CFRelease(outline) }
    }

    private fun paintNote(
        context: OwnedContext, doc: Document, progress: (Int, Int) -> Unit, cancelled: () -> Boolean,
        indices: List<Int> = doc.pages.indices.toList(), headingBookmarks: Boolean, code: FlowCodeProvider?,
    ): Boolean {
        require(doc.pages.isNotEmpty() && doc.dpi > 0)
        val total = indices.size
        progress(0, total)
        if (cancelled()) return false
        val source = if (indices.any { doc.pages[it].pdfPage != null }) {
            PDFDocument(NSURL.fileURLWithPath(checkNotNull(doc.pdfFile).toString())).also { check(!it.isLocked()) }
        } else null
        val sources = indices.map { doc.pages[it].pdfPage }
        val destinations = Outline.pageMap(sources)
        val links = if (source == null) null else checkNotNull(IosPdfDocument.open(checkNotNull(doc.pdfFile)))
        links.use { pdf ->
            CgPageDrawing(doc, code = code).use { drawing ->
                val flow = if (doc.flow.isEmpty) null else drawing.layoutFlow(doc.pages, black)
                val flowLinks = flow?.let { FlowLinks.place(doc.flow, it).groupBy { link -> link.page } }
                indices.forEachIndexed { done, index ->
                    if (cancelled()) return false
                    val page = doc.pages[index]
                    autoreleasepool {
                        val cover = page.paperRect(doc)
                        context.page(cover, 72.0 / doc.dpi) { renderer ->
                            val paper = page.resolvedPageColor(doc, white) ?: white
                            renderer.fillRect(cover, paper)
                            paintPaperStrips(renderer, page.paperStrips(doc, paper))
                            paintSourceAndMarkups(context.ref, renderer, page, source, doc.dpi)
                            if (pdf != null && page.pdfPage != null) {
                                renderer.sourceLinks(pdf, page, doc.dpi, done, destinations)
                            }
                            drawing.paintTemplate(page, renderer, cover)
                            PageLayers.paint(page.visibleItems.forExport(), {
                                if (flow != null) FlowPainter.paintPage(renderer, flow, index, cover)
                                for (link in flowLinks?.get(index).orEmpty()) renderer.linkArea(0, link.rect, link.uri)
                            }) { item -> paintItem(renderer, item) }
                        }
                    }
                    progress(done + 1, total)
                }
                val originals = pdf?.let { Outline.remap(it.outlineForNote(sources)) { b -> b.takeIf { it.pageIndex >= 0 } } }.orEmpty()
                val outline = originals + if (flow != null && headingBookmarks) headings(doc, flow, indices) else emptyList()
                if (outline.isNotEmpty()) writeOutline(context.ref, outline)
            }
        }
        return true
    }

    private fun paintSourceAndMarkups(
        cg: CGContextRef, renderer: Renderer, page: Page, source: PDFDocument?, dpi: Int,
    ) {
        val index = page.pdfPage
        if (index == null) {
            MarkupPainter.paint(renderer, page.markups, dpi / 72.0)
            return
        }
        require(source != null && index >= 0 && index.toULong() < source.pageCount)
        val sourcePage = checkNotNull(source.pageAtIndex(index.toULong()))
        val pdfPage = checkNotNull(sourcePage.pageRef)
        val annotations = sourcePage.annotations.filterIsInstance<PDFAnnotation>().filter { it.shouldDisplay }
        val box = Rect(0.0, 0.0, page.sourceWidth, page.sourceHeight)
        // Quartz centers a small source in a larger destination without upscaling it.
        // Map its crop/rotation into a unit square, then scale that square to the note in pixels.
        val transform = CGPDFPageGetDrawingTransform(pdfPage, kCGPDFCropBox,
            CGRectMake(0.0, 0.0, 1.0, 1.0), PageTurn.normalize(page.pdfTurn) * 90, false)
        page.paintInBands(renderer) {
            renderer.fillRect(box, white)
            cg.saved {
                CGContextClipToRect(cg, box.cg())
                CGContextTranslateCTM(cg, 0.0, box.h)
                CGContextScaleCTM(cg, box.w, -box.h)
                CGContextConcatCTM(cg, transform)
                CGContextDrawPDFPage(cg, pdfPage)
                if (annotations.isNotEmpty()) {
                    // PDFKit applies the page's display transform again when drawing its annotations.
                    CGContextConcatCTM(cg, CGAffineTransformInvert(sourcePage.transformForBox(kPDFDisplayBoxCropBox)))
                    for (annotation in annotations) cg.saved { annotation.drawWithBox(kPDFDisplayBoxCropBox, cg) }
                }
            }
            MarkupPainter.paint(renderer, page.markups, dpi / 72.0)
        }
    }

    private fun paintCanvas(
        context: OwnedContext, doc: InfiniteDocument, progress: (Int, Int) -> Unit, cancelled: () -> Boolean,
    ): Boolean {
        val items = MapPaint.ordered(doc, CgTextMeasurer).forExport().filter { it.paintBounds().isFinite() }
        val layout = CanvasPdfLayout.of(items.map { it.paintBounds() }.reduceOrNull(Rect::union), doc.dpi)
        progress(0, items.size)
        if (cancelled()) return false
        context.page(layout.cover, layout.scale) { renderer ->
            val bg = doc.background
            renderer.fillRect(layout.cover, bg.paperColor ?: white)
            val period = bg.clampedSpacing * BackgroundPattern.levelMultiplier(bg.clampedSpacing, layout.zoomEquivalent(doc.dpi))
            paintPagePattern(renderer, bg.pattern, bg.patternColor, period, layout.cover, layout.cover)
            items.forEachIndexed { i, item ->
                if (cancelled()) return false
                autoreleasepool { paintItem(renderer, item) }
                progress(i + 1, items.size)
            }
        }
        return true
    }

    private fun paintItem(renderer: Renderer, item: CanvasItem) {
        item.paint(renderer)
        if (item is Stroke) item.releaseGeometry()
    }

    private inline fun OwnedContext.page(cover: Rect, scale: Double, paint: (PdfRenderer) -> Unit) {
        require(cover.isFinite() && cover.w > 0 && cover.h > 0 && scale.isFinite() && scale > 0)
        val width = (cover.w * scale).coerceAtLeast(1.0)
        val height = (cover.h * scale).coerceAtLeast(1.0)
        CGContextBeginPage(ref, CGRectMake(0.0, 0.0, width, height))
        try {
            CGContextTranslateCTM(ref, 0.0, height)
            CGContextScaleCTM(ref, scale, -scale)
            CGContextTranslateCTM(ref, -cover.left, -cover.top)
            paint(PdfRenderer(this))
        } finally { CGContextEndPage(ref) }
    }
}

/** Quartz expects annotation bounds in PDF coordinates, independent of the drawing transform. */
private class PdfRenderer(context: OwnedContext) : CgRenderer(null, context, nightInk = false) {
    private val pdfContext = context.ref
    override val writesText get() = true

    private inline fun withRef(value: Any, block: (COpaquePointer) -> Unit) {
        val ref = CFBridgingRetain(value) ?: return
        try { block(ref) } finally { CFRelease(ref) }
    }

    private fun bounds(rect: Rect): CValue<CGRect>? {
        if (!rect.isFinite() || rect.w <= 0 || rect.h <= 0) return null
        val clipped = CGRectIntersection(rect.cg(), CGContextGetClipBoundingBox(pdfContext))
        if (CGRectIsEmpty(clipped)) return null
        return CGContextConvertRectToDeviceSpace(pdfContext, clipped)
    }

    override fun linkArea(index: Int, rect: Rect, uri: String) {
        val target = NSURL.URLWithString(uri)?.takeIf { it.scheme != null } ?: return
        val area = bounds(rect) ?: return
        withRef(target) { CGPDFContextSetURLForRect(pdfContext, it.reinterpret(), area) }
    }

    // Shape and connector labels use Core Text directly, outside the rich-text flow.
    override fun drawText(text: String, rect: Rect, font: FontSpec, color: Rgba, flags: TextFlags) {
        super.drawText(text, rect, font, color, flags)
        val links = LinkFinder.find(text)
        if (links.isEmpty()) return
        val lines = CgTextMeasurer.labelCaretLines(text, font, rect.w, flags.wordWrap)
        val height = CgTextMeasurer.lineHeight(font)
        val top = rect.top + if (flags.alignTop) 0.0 else (rect.h - height * lines.size) / 2
        pdfContext.saved {
            CGContextClipToRect(pdfContext, rect.cg())
            for ((line, row) in lines.withIndex()) {
                val (start, offsets) = row
                val left = rect.left - if (flags.alignLeft) offsets.first() else 0.0
                val y = top + line * height
                for (link in links) {
                    val a = maxOf(0, link.start - start)
                    val b = minOf(offsets.lastIndex, link.end - start)
                    if (a < b) linkArea(0, Rect.ltrb(left + offsets[a], y, left + offsets[b], y + height), link.uri)
                }
            }
        }
    }

    fun sourceLinks(pdf: IosPdfDocument, page: Page, dpi: Int, output: Int, destinations: Map<Int, Int>) {
        val source = page.pdfPage ?: return
        if (destinations[source] == output) withRef("page-$output") {
            CGPDFContextAddDestinationAtPoint(pdfContext, it.reinterpret(), CGContextConvertPointToDeviceSpace(pdfContext, CGPointMake(0.0, 0.0)))
        }
        val scale = dpi / 72.0
        for (link in pdf.pageLinks(source, page.pdfTurn)) {
            val uri = link.uri
            val dest = destinations[link.destPage]
            if (uri == null && dest == null) continue
            val xs = Rooms.pieces(page.rooms, maxOf(0.0, link.left * scale), minOf(page.sourceWidth, link.right * scale), true)
            val ys = Rooms.pieces(page.rooms, maxOf(0.0, link.top * scale), minOf(page.sourceHeight, link.bottom * scale), false)
            for (x in xs) for (y in ys) {
                val rect = Rect(x.from + x.shift, y.from + y.shift, x.to - x.from, y.to - y.from)
                if (uri != null) linkArea(0, rect, uri)
                else {
                    val area = bounds(rect) ?: continue
                    withRef("page-$dest") { CGPDFContextSetDestinationForRect(pdfContext, it.reinterpret(), area) }
                }
            }
        }
    }
}
