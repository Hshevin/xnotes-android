package com.xnotes.iosapp

import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.*
import com.xnotes.core.pal.*
import com.xnotes.core.pdf.MarkupPainter
import com.xnotes.core.pdf.PageText
import com.xnotes.core.template.TemplateCatalog
import com.xnotes.core.text.*
import com.xnotes.nativelibs.Pdfium
import com.xnotes.nativelibs.PdfiumDocument
import com.xnotes.nativelibs.PdfiumLink
import com.xnotes.platform.ios.*
import com.xnotes.storage.lite.LiteNoteSetup
import platform.UIKit.UIImage
import kotlin.math.roundToInt

internal val black = Rgba(0, 0, 0)
internal val white = Rgba(255, 255, 255)

/** Render the new-note form's selected sheet with the same paper and templates as an opened note. */
fun previewNotePage(setup: LiteNoteSetup, catalog: TemplateCatalog, cover: Boolean, edge: Int, dark: Boolean): UIImage {
    val doc = setup.newDocument { _, _ -> }
    val index = if (!cover && setup.cover != null) 1 else 0
    return PageImages(doc, dark, catalog).use { it.page(index, edge) }
}

internal class PageImages(private val doc: Document, private val dark: Boolean, catalog: TemplateCatalog? = null) : AutoCloseable {
    private val drawing = CgPageDrawing(doc, catalog)
    private val frames = mutableMapOf<Boolean, FlowFrame>()
    val slotHeight get() = drawing.slotHeight
    private var previewPages = emptyList<Page>()
    val displayPages get() = if (previewPages.isEmpty()) doc.pages else doc.pages + previewPages
    private val textCache = LinkedHashMap<Pair<Int, Int>, PageText?>()
    private val linkCache = LinkedHashMap<Pair<Int, Int>, List<PdfiumLink>>()

    fun invalidateFlow() = frames.clear()
    fun flow(night: Boolean) = frames.getOrPut(night) {
        drawing.layoutFlow(displayPages, if (night) white else black)
    }
    fun clearPreviewPages() {
        if (previewPages.isNotEmpty()) { previewPages = emptyList(); invalidateFlow() }
    }
    fun overflowPages(preview: Boolean): List<Page> {
        clearPreviewPages(); invalidateFlow()
        val (width, height) = doc.blankPageSize(doc.pages.last())
        var needed = flow(false).extraPagesNeeded
        while (needed > 0) {
            previewPages = previewPages + List(needed) { Page(width, height) }; invalidateFlow()
            needed = flow(false).extraPagesNeeded
        }
        return previewPages.also { if (!preview) clearPreviewPages() }
    }
    private var pdf: PdfiumDocument? = null
    private fun openPdf(): PdfiumDocument? {
        val file = doc.pdfFile ?: return null
        return pdf ?: Pdfium.openFile(file.toString())?.also { pdf = it }
    }

    fun pageText(index: Int): PageText? {
        val page = displayPages.getOrNull(index) ?: return null
        val pdfIndex = page.pdfPage ?: return null
        val turn = PageTurn.normalize(page.pdfTurn)
        val key = pdfIndex to turn
        if (textCache.containsKey(key)) return textCache[key]
        val loaded = openPdf()?.pageText(pdfIndex, turn)?.let { PageText(it.codepoints, it.boxes, it.flags, it.angles) }
        if (textCache.size >= 8) textCache.keys.firstOrNull()?.let(textCache::remove)
        textCache[key] = loaded
        return loaded
    }

    fun pageLinks(index: Int): List<PdfiumLink> {
        val page = displayPages.getOrNull(index) ?: return emptyList()
        val pdfIndex = page.pdfPage ?: return emptyList()
        val turn = PageTurn.normalize(page.pdfTurn)
        val key = pdfIndex to turn
        linkCache[key]?.let { return it }
        val loaded = openPdf()?.pageLinks(pdfIndex, turn).orEmpty()
        if (linkCache.size >= 8) linkCache.keys.firstOrNull()?.let(linkCache::remove)
        linkCache[key] = loaded
        return loaded
    }

    fun page(index: Int, edge: Int, upper: Boolean? = null): UIImage {
        val page = displayPages[index]
        val cover = page.paperRect(doc)
        val scale = edge / maxOf(cover.w, cover.h)
        val surface = CgSurfaceFactory.create((cover.w * scale).roundToInt().coerceAtLeast(1), (cover.h * scale).roundToInt().coerceAtLeast(1))
        return try {
            val paper = page.resolvedPageColor(doc, if (dark && page.pdfPage == null) black else white) ?: white
            surface.fill(if (upper == true) Rgba(0, 0, 0, 0) else paper)
            val raw = surface.renderer()
            val night = NightInk.enabled(dark, paper, page.pdfPage != null)
            val renderer = if (night) NightInkRenderer(raw) else raw
            renderer.scale(scale, scale)
            renderer.translate(-cover.x, -cover.y)
            val items = if (upper == null) page.visibleItems else {
                val topIds = page.layers.entries.dropWhile { it.id != page.layers.activeId }.drop(1).map { it.id }.toSet()
                page.visibleItems.filter { ((it.layerId ?: DrawingLayers.DEFAULT) in topIds) == upper }
            }
            if (upper == true) {
                items.forEach { it.paint(renderer) }; return surface.image()
            }
            paintPaperStrips(raw, page.paperStrips(doc, paper))
            drawing.paintTemplate(page, renderer, cover)
            val pdfIndex = page.pdfPage
            if (pdfIndex != null) {
                val source = checkNotNull(openPdf())
                val turn = PageTurn.normalize(page.pdfTurn)
                val wide = (page.sourceWidth * scale).roundToInt().coerceAtLeast(1)
                val high = (page.sourceHeight * scale).roundToInt().coerceAtLeast(1)
                val original = CgSurfaceFactory.opaqueArgb(source.renderRegion(pdfIndex, turn, wide, high, 0, 0, wide, high), wide, high)
                try {
                    for (tile in Rooms.tiles(page.rooms, page.sourceWidth, page.sourceHeight)) renderer.withSave {
                        renderer.clipRect(tile.display); renderer.translate(tile.dx, tile.dy)
                        renderer.drawRaster(original, Rect(0.0, 0.0, page.sourceWidth, page.sourceHeight))
                        MarkupPainter.paint(renderer, page.markups, doc.dpi / 72.0)
                    }
                } finally { original.recycle() }
            } else MarkupPainter.paint(renderer, page.markups, doc.dpi / 72.0)
            PageLayers.paint(items, {
                if (doc.flow.isEmpty) return@paint
                val text = flow(night)
                val flowRenderer = if (!night) renderer else object : Renderer by renderer {
                    override fun drawTextRun(text: String, x: Double, baseline: Double, font: FontSpec, color: Rgba) =
                        renderer.drawTextRun(text, x, baseline, font, NightInk.color(color))
                }
                FlowPainter.paintPage(flowRenderer, text, index, cover)
            }) { it.paint(renderer) }
            surface.image()
        } finally { surface.recycle() }
    }

    override fun close() { pdf?.close(); pdf = null; textCache.clear(); linkCache.clear(); drawing.close() }
}
