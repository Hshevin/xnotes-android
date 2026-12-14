package com.xnotes.iosapp

import com.xnotes.core.audio.InkFade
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
import platform.Foundation.NSRecursiveLock
import platform.UIKit.UIImage
import kotlin.math.floor
import kotlin.math.ceil
import kotlin.math.roundToInt

internal val black = Rgba(0, 0, 0)
internal val white = Rgba(255, 255, 255)

internal fun pageNightInk(dark: Boolean, paper: Rgba, pdf: Boolean, filter: IosPdfColorFilter): Boolean =
    if (pdf) filter.lightensBlack else NightInk.enabled(dark, paper)

// FlowPainter passes literal run colors. Apply the same inversion to prose and equations in
// the page flow and in text boxes, including thumbnails and zoom tiles.
private fun Renderer.pageInk(night: Boolean): Renderer = if (!night) this else object : Renderer by NightInkRenderer(this) {
    override fun drawTextRun(text: String, x: Double, baseline: Double, font: FontSpec, color: Rgba) =
        this@pageInk.drawTextRun(text, x, baseline, font, NightInk.color(color))

    override fun drawMath(latex: String, x: Double, baseline: Double, sizePt: Double, color: Rgba, display: Boolean) =
        this@pageInk.drawMath(latex, x, baseline, sizePt, NightInk.color(color), display)
}

/** Render the new-note form's selected sheet with the same paper and templates as an opened note. */
fun previewNotePage(setup: LiteNoteSetup, catalog: TemplateCatalog, cover: Boolean, edge: Int, dark: Boolean): UIImage {
    val doc = setup.newDocument { _, _ -> }
    val index = if (!cover && setup.cover != null) 1 else 0
    return PageImages(doc, dark, catalog, thumbnail = true).use { it.page(index, edge) }
}

internal class PageImages(
    private val doc: Document,
    private val dark: Boolean,
    catalog: TemplateCatalog? = null,
    private val filterProvider: () -> IosPdfColorFilter = { IosPdfColorFilter.NONE },
    private val fadeProvider: () -> InkFade? = { null },
    /** Small pictures keep their ruling at least one pixel wide. */
    private val thumbnail: Boolean = false,
    private val forExport: Boolean = false,
    code: FlowCodeProvider? = CodeColors.provider(dark),
) : AutoCloseable {
    private val lock = NSRecursiveLock()
    private inline fun <R> NSRecursiveLock.locked(block: () -> R): R {
        MainWork.take(this)
        return try { block() } finally { unlock() }
    }
    private var closed = false
    private val drawing = CgPageDrawing(doc, catalog, code)
    private val pdfCache = PagedPdfRasterCache()
    private val frames = mutableMapOf<Boolean, FlowFrame>()
    val slotHeight get() = lock.locked { drawing.slotHeight }
    private var previewPages = emptyList<Page>()
    val displayPages get() = lock.locked { if (previewPages.isEmpty()) doc.pages else doc.pages + previewPages }
    private val textCache = LinkedHashMap<Pair<Int, Int>, PageText?>()
    private val linkCache = LinkedHashMap<Pair<Int, Int>, List<PdfiumLink>>()

    fun invalidateFlow() = lock.locked { frames.clear() }
    fun flow(night: Boolean) = lock.locked {
        frames.getOrPut(night) {
            drawing.layoutFlow(if (previewPages.isEmpty()) doc.pages else doc.pages + previewPages, if (night) white else black)
        }
    }
    fun clearPreviewPages() = lock.locked {
        if (previewPages.isNotEmpty()) { previewPages = emptyList(); frames.clear() }
    }
    fun overflowPages(preview: Boolean): List<Page> = lock.locked {
        previewPages = emptyList(); frames.clear()
        val (width, height) = doc.blankPageSize(doc.pages.last())
        var needed = flowLocked(false).extraPagesNeeded
        while (needed > 0) {
            previewPages = previewPages + List(needed) { Page(width, height) }; frames.clear()
            needed = flowLocked(false).extraPagesNeeded
        }
        previewPages.also { if (!preview) { previewPages = emptyList(); frames.clear() } }
    }
    private fun flowLocked(night: Boolean): FlowFrame = frames.getOrPut(night) {
        drawing.layoutFlow(if (previewPages.isEmpty()) doc.pages else doc.pages + previewPages, if (night) white else black)
    }
    private var pdf: PdfiumDocument? = null
    private var pdfFile = doc.pdfFile

    private fun syncPdfLocked() {
        if (pdfFile == doc.pdfFile) return
        pdf?.close()
        pdf = null
        pdfFile = doc.pdfFile
        pdfCache.clear()
        textCache.clear()
        linkCache.clear()
    }

    private fun openPdfLocked(): PdfiumDocument? {
        if (closed) return null
        syncPdfLocked()
        val file = pdfFile ?: return null
        return pdf ?: Pdfium.openFile(file.toString())?.also { pdf = it }
    }

    fun pageText(index: Int): PageText? = lock.locked {
        syncPdfLocked()
        if (closed) return@locked null
        val pages = if (previewPages.isEmpty()) doc.pages else doc.pages + previewPages
        val page = pages.getOrNull(index) ?: return@locked null
        val pdfIndex = page.pdfPage ?: return@locked null
        val turn = PageTurn.normalize(page.pdfTurn)
        val key = pdfIndex to turn
        if (textCache.containsKey(key)) return@locked textCache[key]
        val loaded = openPdfLocked()?.pageText(pdfIndex, turn)?.let { PageText(it.codepoints, it.boxes, it.flags, it.angles) }
        if (textCache.size >= 8) textCache.keys.firstOrNull()?.let(textCache::remove)
        textCache[key] = loaded
        loaded
    }

    fun pageLinks(index: Int): List<PdfiumLink> = lock.locked {
        syncPdfLocked()
        if (closed) return@locked emptyList()
        val pages = if (previewPages.isEmpty()) doc.pages else doc.pages + previewPages
        val page = pages.getOrNull(index) ?: return@locked emptyList()
        val pdfIndex = page.pdfPage ?: return@locked emptyList()
        val turn = PageTurn.normalize(page.pdfTurn)
        val key = pdfIndex to turn
        linkCache[key]?.let { return@locked it }
        val loaded = openPdfLocked()?.pageLinks(pdfIndex, turn).orEmpty()
        if (linkCache.size >= 8) linkCache.keys.firstOrNull()?.let(linkCache::remove)
        linkCache[key] = loaded
        loaded
    }

    fun page(index: Int, edge: Int, upper: Boolean? = null): UIImage = lock.locked {
        check(!closed) { "PageImages already closed" }
        val pages = if (previewPages.isEmpty()) doc.pages else doc.pages + previewPages
        val page = pages[index]
        val cover = page.paperRect(doc)
        val scale = edge / maxOf(cover.w, cover.h)
        val surface = CgSurfaceFactory.create((cover.w * scale).roundToInt().coerceAtLeast(1), (cover.h * scale).roundToInt().coerceAtLeast(1))
        try {
            val paper = page.resolvedPageColor(doc, if (dark && page.pdfPage == null) black else white) ?: white
            surface.fill(if (upper == true) Rgba(0, 0, 0, 0) else paper)
            val raw = surface.renderer()
            val filter = filterProvider()
            val night = pageNightInk(dark, paper, page.pdfPage != null, filter)
            val renderer = raw.pageInk(night)
            renderer.scale(scale, scale)
            renderer.translate(-cover.x, -cover.y)
            val items = if (forExport) page.visibleItems.forExport() else if (upper == null) page.visibleItems else {
                val topIds = page.layers.entries.dropWhile { it.id != page.layers.activeId }.drop(1).map { it.id }.toSet()
                page.visibleItems.filter { ((it.layerId ?: DrawingLayers.DEFAULT) in topIds) == upper }
            }
            val fade = if (forExport || thumbnail) null else fadeProvider()
            if (upper == true) {
                InkFade.paint(items, renderer, fade) { it.paint(renderer) }; return@locked surface.image()
            }
            paintPaperStrips(raw, page.paperStrips(doc, paper))
            drawing.paintTemplate(page, renderer, cover, if (thumbnail) 1.0 / scale else 0.0)
            val pdfIndex = page.pdfPage
            if (pdfIndex != null) {
                val source = checkNotNull(openPdfLocked())
                val turn = PageTurn.normalize(page.pdfTurn)
                val wide = (page.sourceWidth * scale).roundToInt().coerceAtLeast(1)
                val high = (page.sourceHeight * scale).roundToInt().coerceAtLeast(1)
                val original = pdfCache.baseSurface(source, pdfIndex, turn, wide, high, filter)
                for (tile in Rooms.tiles(page.rooms, page.sourceWidth, page.sourceHeight)) renderer.withSave {
                    renderer.clipRect(tile.display); renderer.translate(tile.dx, tile.dy)
                    renderer.drawRaster(original, Rect(0.0, 0.0, page.sourceWidth, page.sourceHeight))
                    MarkupPainter.paint(renderer, page.markups, doc.dpi / 72.0)
                }
            } else MarkupPainter.paint(renderer, page.markups, doc.dpi / 72.0)
            val under = PageLayers.underText(items)
            InkFade.paint(items.subList(0, under), renderer, fade) { it.paint(renderer) }
            if (!doc.flow.isEmpty) {
                val text = flowLocked(night)
                FlowPainter.paintPage(renderer, text, index, cover)
            }
            InkFade.paint(items.subList(under, items.size), renderer, fade) { it.paint(renderer) }
            surface.image()
        } finally { surface.recycle() }
    }

    /** Renders a high-resolution zoomed viewport tile for [index] so 2×–8× zoom stays sharp. */
    fun pageRegion(index: Int, spec: SharpTileSpec): UIImage = lock.locked {
        check(!closed) { "PageImages already closed" }
        val pages = if (previewPages.isEmpty()) doc.pages else doc.pages + previewPages
        val page = pages[index]
        val cover = page.paperRect(doc)
        val clip = spec.clipRect
        val scale = spec.scale
        val surface = CgSurfaceFactory.create(spec.pixelWidth, spec.pixelHeight)
        try {
            val paper = page.resolvedPageColor(doc, if (dark && page.pdfPage == null) black else white) ?: white
            surface.fill(paper)
            val raw = surface.renderer()
            val filter = filterProvider()
            val night = pageNightInk(dark, paper, page.pdfPage != null, filter)
            val renderer = raw.pageInk(night)
            renderer.scale(spec.pixelWidth / clip.w, spec.pixelHeight / clip.h)
            renderer.translate(-clip.x, -clip.y)
            paintPaperStrips(raw, page.paperStrips(doc, paper))
            drawing.paintTemplate(page, renderer, cover, if (thumbnail) 1.0 / scale else 0.0)
            val pdfIndex = page.pdfPage
            if (pdfIndex != null) {
                val source = checkNotNull(openPdfLocked())
                val turn = PageTurn.normalize(page.pdfTurn)
                val fullW = (page.sourceWidth * scale).roundToInt().coerceAtLeast(1)
                val fullH = (page.sourceHeight * scale).roundToInt().coerceAtLeast(1)
                for (tile in Rooms.tiles(page.rooms, page.sourceWidth, page.sourceHeight)) {
                    val visibleTile = intersectRect(tile.display, clip) ?: continue
                    val srcLeft = (visibleTile.left - tile.dx).coerceIn(0.0, page.sourceWidth)
                    val srcTop = (visibleTile.top - tile.dy).coerceIn(0.0, page.sourceHeight)
                    val srcRight = (visibleTile.right - tile.dx).coerceIn(srcLeft, page.sourceWidth)
                    val srcBottom = (visibleTile.bottom - tile.dy).coerceIn(srcTop, page.sourceHeight)
                    val cx = floor(srcLeft * scale).toInt().coerceIn(0, fullW - 1)
                    val cy = floor(srcTop * scale).toInt().coerceIn(0, fullH - 1)
                    val cr = ceil(srcRight * scale).toInt().coerceIn(cx + 1, fullW)
                    val cb = ceil(srcBottom * scale).toInt().coerceIn(cy + 1, fullH)
                    val cw = cr - cx
                    val ch = cb - cy
                    if (cw <= 0 || ch <= 0) continue
                    val regionSurf = pdfCache.regionSurface(source, pdfIndex, turn, fullW, fullH, cx, cy, cw, ch, filter)
                    val dstInSource = Rect(cx / scale, cy / scale, cw / scale, ch / scale)
                    renderer.withSave {
                        renderer.clipRect(tile.display); renderer.translate(tile.dx, tile.dy)
                        renderer.drawRaster(regionSurf, dstInSource)
                        MarkupPainter.paint(renderer, page.markups, doc.dpi / 72.0)
                    }
                }
            } else MarkupPainter.paint(renderer, page.markups, doc.dpi / 72.0)
            val fade = if (forExport || thumbnail) null else fadeProvider()
            val items = page.visibleItems.filter { it.bounds().outset(16.0).intersects(clip) }
            val under = PageLayers.underText(items)
            InkFade.paint(items.subList(0, under), renderer, fade) { it.paint(renderer) }
            if (!doc.flow.isEmpty) {
                val text = flowLocked(night)
                FlowPainter.paintPage(renderer, text, index, cover)
            }
            InkFade.paint(items.subList(under, items.size), renderer, fade) { it.paint(renderer) }
            surface.image()
        } finally { surface.recycle() }
    }

    /** Returns true when [index] can be composed immediately without calling PDFium. */
    fun isBaseCached(index: Int, edge: Int): Boolean = lock.locked {
        syncPdfLocked()
        if (closed) return@locked false
        val pages = if (previewPages.isEmpty()) doc.pages else doc.pages + previewPages
        val page = pages.getOrNull(index) ?: return@locked false
        val pdfIndex = page.pdfPage ?: return@locked true
        val cover = page.paperRect(doc)
        val scale = edge / maxOf(cover.w, cover.h)
        val wide = (page.sourceWidth * scale).roundToInt().coerceAtLeast(1)
        val high = (page.sourceHeight * scale).roundToInt().coerceAtLeast(1)
        pdfCache.hasBase(pdfIndex, PageTurn.normalize(page.pdfTurn), wide, high, filterProvider())
    }

    /** Returns true when all PDF region tiles intersecting [spec] are already cached in RAM. */
    fun isRegionCached(index: Int, spec: SharpTileSpec): Boolean = lock.locked {
        syncPdfLocked()
        if (closed) return@locked false
        val pages = if (previewPages.isEmpty()) doc.pages else doc.pages + previewPages
        val page = pages.getOrNull(index) ?: return@locked false
        val pdfIndex = page.pdfPage ?: return@locked true
        val turn = PageTurn.normalize(page.pdfTurn)
        val scale = spec.scale
        val clip = spec.clipRect
        val fullW = (page.sourceWidth * scale).roundToInt().coerceAtLeast(1)
        val fullH = (page.sourceHeight * scale).roundToInt().coerceAtLeast(1)
        val filter = filterProvider()
        for (tile in Rooms.tiles(page.rooms, page.sourceWidth, page.sourceHeight)) {
            val visibleTile = intersectRect(tile.display, clip) ?: continue
            val srcLeft = (visibleTile.left - tile.dx).coerceIn(0.0, page.sourceWidth)
            val srcTop = (visibleTile.top - tile.dy).coerceIn(0.0, page.sourceHeight)
            val srcRight = (visibleTile.right - tile.dx).coerceIn(srcLeft, page.sourceWidth)
            val srcBottom = (visibleTile.bottom - tile.dy).coerceIn(srcTop, page.sourceHeight)
            val cx = floor(srcLeft * scale).toInt().coerceIn(0, fullW - 1)
            val cy = floor(srcTop * scale).toInt().coerceIn(0, fullH - 1)
            val cr = ceil(srcRight * scale).toInt().coerceIn(cx + 1, fullW)
            val cb = ceil(srcBottom * scale).toInt().coerceIn(cy + 1, fullH)
            val cw = cr - cx
            val ch = cb - cy
            if (cw <= 0 || ch <= 0) continue
            if (!pdfCache.hasRegion(pdfIndex, turn, fullW, fullH, cx, cy, cw, ch, filter)) return@locked false
        }
        true
    }

    /** Pre-warms the cached PDF base surface on a background thread without allocating a UIImage. */
    fun warmPage(index: Int, edge: Int) = lock.locked {
        if (closed) return@locked
        val pages = if (previewPages.isEmpty()) doc.pages else doc.pages + previewPages
        val page = pages.getOrNull(index) ?: return@locked
        val pdfIndex = page.pdfPage ?: return@locked
        val source = openPdfLocked() ?: return@locked
        val cover = page.paperRect(doc)
        val scale = edge / maxOf(cover.w, cover.h)
        val wide = (page.sourceWidth * scale).roundToInt().coerceAtLeast(1)
        val high = (page.sourceHeight * scale).roundToInt().coerceAtLeast(1)
        pdfCache.baseSurface(source, pdfIndex, PageTurn.normalize(page.pdfTurn), wide, high, filterProvider())
    }

    override fun close() = lock.locked {
        if (closed) return@locked
        closed = true
        pdfCache.close()
        pdf?.close(); pdf = null
        textCache.clear(); linkCache.clear()
        drawing.close()
    }
}

private fun intersectRect(a: Rect, b: Rect): Rect? {
    val l = maxOf(a.left, b.left)
    val t = maxOf(a.top, b.top)
    val r = minOf(a.right, b.right)
    val bt = minOf(a.bottom, b.bottom)
    return if (r > l && bt > t) Rect(l, t, r - l, bt - t) else null
}
