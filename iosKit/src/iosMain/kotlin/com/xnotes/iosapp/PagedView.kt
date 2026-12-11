@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.xnotes.iosapp

import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.Page
import com.xnotes.core.model.Stroke
import com.xnotes.core.model.resolvedPageColor
import com.xnotes.core.pal.NightInk
import com.xnotes.core.tools.Tool
import com.xnotes.platform.ios.SharpTileSpec
import com.xnotes.platform.ios.computeSharpTile
import com.xnotes.platform.ios.paperRect
import kotlinx.cinterop.*
import platform.CoreGraphics.*
import platform.Foundation.NSSelectorFromString
import platform.UIKit.*
import platform.darwin.NSObject
import kotlin.math.roundToInt

internal class PagedView(
    private val editor: InkEditor,
    private val dark: Boolean,
    private val initialPage: Int = 0,
    private val fail: () -> Unit,
) : UIScrollView(frame = CGRectZero.readValue()) {
    private val doc = checkNotNull(editor.session.note)
    private val painter = PageImages(doc, dark)
    private val paper = UIView()
    private var placement = PagePlacement(doc)
    private val places get() = placement.places
    private val frames get() = placement.frames
    private val spaceRef: InkSpace
    private val input: InkInput
    private val pdfController: PdfPageController
    private val spaceController: InsertSpaceController
    private val textInput: TextSurface
    private val passiveTap: UITapGestureRecognizer
    private var wet = emptyMap<Int, List<Stroke>>()
    private var panelFocus: Page? = null
    private val wetViews = mutableMapOf<Int, PageWetImage>()
    private val sharpViews = mutableMapOf<Int, Pair<SharpTileSpec, UIImageView>>()
    private var sharpDirty = false

    private val invalidatePages: () -> Unit = {
        val nextPages = painter.displayPages.toList()
        val nextFrames = nextPages.map { it.paperRect(doc) }
        if (placement.pages != nextPages || placement.frames != nextFrames) {
            val oldWidth = placement.width
            placement = PagePlacement(doc, nextPages); sizePaper()
            if (oldWidth != placement.width) {
                if (editor.textSurface?.target is PageText && fittedWidth > 0.0) {
                    val fit = fittedWidth / placement.width
                    minimumZoomScale = minOf(fit, zoomScale); maximumZoomScale = maxOf(fit * 8, zoomScale)
                } else fittedWidth = 0.0
            }
            if (panelFocus !in doc.pages) panelFocus = null
            if (editor.panels.page !in doc.pages) editor.panels.page = doc.pages.first()
        }
        painter.invalidateFlow()
        visible.values.forEach { it.removeFromSuperview() }; visible.clear(); wetViews.clear()
        clearSharpTiles()
        sharpDirty = true
        setNeedsLayout()
        input.setNeedsDisplay()
    }

    private val invalidateSinglePage: (Int) -> Unit = { pageIndex ->
        if (pageIndex in places.indices) {
            visible.remove(pageIndex)?.removeFromSuperview()
            wetViews.remove(pageIndex)
            sharpViews.remove(pageIndex)?.second?.removeFromSuperview()
            sharpDirty = true
            setNeedsLayout()
            input.setNeedsDisplay()
        } else {
            invalidatePages()
        }
    }

    private val visible = mutableMapOf<Int, UIImageView>()
    private fun clearSharpTiles() {
        sharpViews.values.forEach { it.second.removeFromSuperview() }
        sharpViews.clear()
    }
    private fun sizePaper() {
        val width = placement.width; val height = placement.height
        paper.setBounds(CGRectMake(0.0, 0.0, width, height))
        paper.center = CGPointMake(width * zoomScale / 2, height * zoomScale / 2)
        setContentSize(CGSizeMake(width * zoomScale, height * zoomScale))
    }
    private val jump: (Page) -> Unit = { page ->
        panelFocus = page
        layoutIfNeeded()
        places.getOrNull(doc.pages.indexOf(page))?.let { rect ->
            val maxY = contentSize.useContents { height } - bounds.useContents { size.height }
            setContentOffset(CGPointMake(contentOffset.useContents { x }, ((rect.y - placement.gap) * zoomScale).coerceIn(0.0, maxY.coerceAtLeast(0.0))))
            sharpDirty = true
            refreshSharpTiles()
        }
    }
    private var fittedWidth = 0.0
    private var closed = false
    private val zoomDelegate = object : NSObject(), UIScrollViewDelegateProtocol {
        override fun viewForZoomingInScrollView(scrollView: UIScrollView): UIView = paper
        override fun scrollViewWillBeginDragging(scrollView: UIScrollView) { panelFocus = null }
        override fun scrollViewWillBeginZooming(scrollView: UIScrollView, withView: UIView?) {
            panelFocus = null
            clearSharpTiles()
        }
        override fun scrollViewDidEndZooming(scrollView: UIScrollView, withView: UIView?, atScale: Double) {
            sharpDirty = true
            refreshSharpTiles()
        }
        override fun scrollViewDidEndDecelerating(scrollView: UIScrollView) {
            sharpDirty = true
            refreshSharpTiles()
        }
        override fun scrollViewDidEndDragging(scrollView: UIScrollView, willDecelerate: Boolean) {
            if (!willDecelerate) {
                sharpDirty = true
                refreshSharpTiles()
            }
        }
    }

    init {
        backgroundColor = if (dark) UIColor.darkGrayColor else UIColor.lightGrayColor
        sizePaper(); addSubview(paper); editor.panels.scrollTo = jump
        delegate = zoomDelegate
        delaysContentTouches = false
        panGestureRecognizer.allowedTouchTypes = fingerTypes; pinchGestureRecognizer?.allowedTouchTypes = fingerTypes
        spaceRef = object : InkSpace {
            override val origin get() = if (fittedWidth == 0.0) Pt.ZERO else
                convertRect(bounds, toView = paper).useContents { Pt(origin.x, origin.y) }
            override val density get() = window?.screen?.scale ?: contentScaleFactor
            override val zoom get() = zoomScale
            override fun scrollForCaret(delta: Pt, bottomInset: Double) {
                if (contentInset.useContents { bottom } != bottomInset) contentInset = UIEdgeInsetsMake(0.0, 0.0, bottomInset, 0.0)
                if (delta == Pt.ZERO) return
                val maxX = (contentSize.useContents { width } - bounds.useContents { size.width }).coerceAtLeast(0.0)
                val maxY = (contentSize.useContents { height } - bounds.useContents { size.height } + bottomInset).coerceAtLeast(0.0)
                panelFocus = null
                setContentOffset(contentOffset.useContents { CGPointMake((x + delta.x).coerceIn(0.0, maxX), (y + delta.y).coerceIn(0.0, maxY)) })
            }
            override fun paper(page: Int) = places.getOrNull(page)
            override fun hasPage(page: Int) = page in places.indices
            override fun writable(page: Int) = doc.pages.getOrNull(page)?.layers?.writable == true
            override fun pageAt(content: Pt) = places.indexOfFirst { it.contains(content) }.takeIf { it >= 0 }
            private fun offset(page: Int) = Pt(places[page].x - frames[page].x, places[page].y - frames[page].y)
            override fun toPage(page: Int, content: Pt) = content - offset(page)
            override fun fromPage(page: Int, local: Pt) = local + offset(page)
            override fun night(page: Int): Boolean {
                val model = placement.pages[page]
                val filter = resolvedPdfColorFilter()
                return NightInk.enabled(dark, model.resolvedPageColor(doc, if (dark) black else white) ?: white, model.pdfPage != null) ||
                    (model.pdfPage != null && filter.lightensBlack)
            }
            override fun overlayInk(page: Int) = placement.pages[page].let { model ->
                val color = model.resolvedPageColor(doc, if (dark) black else white) ?: white
                val filter = resolvedPdfColorFilter()
                if (model.pdfPage != null) {
                    if (filter.lightensBlack) white else black
                } else if (color.luminance() > 0.5) black else white
            }
        }
        input = InkInput(editor, spaceRef) { enabled -> configure(editor.finger); panGestureRecognizer.enabled = enabled; pinchGestureRecognizer?.enabled = enabled }
        pdfController = PdfPageController(editor, spaceRef, painter, input::setNeedsDisplay)
        spaceController = InsertSpaceController(editor, spaceRef, input::setNeedsDisplay)
        input.pdf = pdfController
        input.insertSpace = spaceController
        editor.pdfInteraction = pdfController
        editor.insertSpace = spaceController
        editor.search.attachProviders(painter::pageText) { painter.flow(dark) }
        textInput = TextSurface(editor, spaceRef, painter) { index -> placement.pages[index].let { page ->
            page.pdfPage == null && (page.resolvedPageColor(doc, if (dark) black else white) ?: white).luminance() < 0.5
        } }
        passiveTap = UITapGestureRecognizer(this, NSSelectorFromString("tapped:")).apply {
            cancelsTouchesInView = false
            delaysTouchesBegan = false
            delaysTouchesEnded = false
            allowedTouchTypes = if (editor.effectiveReadOnly) listOf(UITouchTypeDirect, UITouchTypePencil) else fingerTypes
        }
        addSubview(input); addSubview(textInput.view); addGestureRecognizer(passiveTap)
        configure(editor.finger)
        editor.invalidate = invalidatePages
        editor.invalidatePage = invalidateSinglePage
        input.layered = LayeredInk({ index -> doc.pages[index].layers.let { it.entries.size > 1 && it.writable } }) { next ->
            wet = next; setNeedsLayout()
        }
    }

    @ObjCAction fun tapped(sender: UITapGestureRecognizer) {
        if (closed || sender.state != UIGestureRecognizerStateEnded) return
        if (!editor.effectiveReadOnly && editor.tool != Tool.PAN && (editor.finger || editor.tool == Tool.TEXT || editor.active)) return
        val v = sender.locationInView(input).useContents { Pt(x, y) }
        val contentPt = spaceRef.origin + v / spaceRef.zoom
        if (input.tapeDraw.toggleTapeAt(contentPt)) return
        pdfController.handlePassiveTap(contentPt)
    }

    private fun refreshSharpTiles() {
        if (closed || fittedWidth == 0.0 || wet.isNotEmpty()) return
        if (zoomScale <= minimumZoomScale * 1.25) {
            if (sharpViews.isNotEmpty()) clearSharpTiles()
            sharpDirty = false
            return
        }
        val screenScale = window?.screen?.scale ?: contentScaleFactor
        val viewport = convertRect(bounds, toView = paper).useContents { Rect(origin.x, origin.y, size.width, size.height) }
        val visibleIndices = places.indices.filter { places[it].intersects(viewport) }.toSet()
        for (stale in sharpViews.keys - visibleIndices) {
            sharpViews.remove(stale)?.second?.removeFromSuperview()
        }
        try {
            for (index in visibleIndices) {
                val baseView = visible[index] ?: continue
                val pageRect = places[index]
                val cover = frames[index]
                val visibleInPage = Rect(
                    viewport.left - (pageRect.x - cover.x),
                    viewport.top - (pageRect.y - cover.y),
                    viewport.w,
                    viewport.h,
                )
                val spec = computeSharpTile(cover, visibleInPage, zoomScale, screenScale) ?: continue
                val existing = sharpViews[index]
                if (!sharpDirty && existing != null && existing.first == spec) continue
                existing?.second?.removeFromSuperview()
                val tileImage = painter.pageRegion(index, spec)
                val tileView = UIImageView(image = tileImage)
                val localX = spec.clipRect.x - cover.x
                val localY = spec.clipRect.y - cover.y
                tileView.setFrame(CGRectMake(localX, localY, spec.clipRect.w, spec.clipRect.h))
                baseView.addSubview(tileView)
                sharpViews[index] = spec to tileView
            }
            sharpDirty = false
        } catch (_: Exception) {
            clearSharpTiles()
        }
    }

    override fun layoutSubviews() {
        super.layoutSubviews()
        if (closed) return
        val width = bounds.useContents { size.width }
        if (width <= 0) return
        if (fittedWidth != width) {
            val previous = fittedWidth; fittedWidth = width
            val fit = width / placement.width
            minimumZoomScale = fit; maximumZoomScale = fit * 8
            zoomScale = if (previous == 0.0) fit else (zoomScale * width / previous).coerceIn(fit, maximumZoomScale)
            if (previous == 0.0 && initialPage in places.indices && initialPage > 0) {
                val rect = places[initialPage]
                val maxY = (contentSize.useContents { height } - bounds.useContents { size.height }).coerceAtLeast(0.0)
                setContentOffset(CGPointMake(0.0, ((rect.y - placement.gap) * zoomScale).coerceIn(0.0, maxY)))
            }
        }
        val viewport = convertRect(bounds, toView = paper).useContents { Rect(origin.x, origin.y, size.width, size.height) }
        input.setFrame(bounds)
        if (editor.tool.selectsItems || editor.tool == Tool.INSERT_SPACE || editor.search.open || pdfController.hasVisibleChrome) input.setNeedsDisplay()
        textInput.view.setFrame(bounds); textInput.view.setNeedsDisplay()
        if (!editor.active) editor.panels.page = panelFocus ?: doc.pages[places.indexOfFirst { it.bottom >= viewport.centerY }.let { if (it in doc.pages.indices) it else doc.pages.lastIndex }]
        val indices = places.indices.filter { places[it].intersects(viewport) }.toSet()
        for (index in (visible.keys - indices) + (wetViews.keys - wet.keys)) {
            visible.remove(index)?.removeFromSuperview(); wetViews.remove(index)
            sharpViews.remove(index)?.second?.removeFromSuperview()
        }
        try {
            for (index in indices) {
                val strokes = wet[index]; val overlay = wetViews[index]
                if (index in visible && (strokes == null || overlay != null)) {
                    if (strokes != null && overlay != null) { overlay.strokes = strokes; overlay.setNeedsDisplay() }; continue
                }
                val page = places[index]
                val edge = (maxOf(page.w, page.h) * minimumZoomScale * (window?.screen?.scale ?: 1.0)).roundToInt().coerceIn(1, 2560)
                visible.remove(index)?.removeFromSuperview()
                sharpViews.remove(index)?.second?.removeFromSuperview()
                val image = UIImageView(image = painter.page(index, edge, if (strokes != null) false else null))
                image.setFrame(CGRectMake(page.x, page.y, page.w, page.h))
                if (strokes != null) {
                    val model = doc.pages[index]; val paperColor = model.resolvedPageColor(doc, if (dark) black else white) ?: white
                    val layer = PageWetImage(image.bounds, frames[index], NightInk.enabled(dark, paperColor, model.pdfPage != null), painter.page(index, edge, true))
                    layer.contentScaleFactor = edge / maxOf(page.w, page.h); layer.strokes = strokes
                    image.addSubview(layer); wetViews[index] = layer
                }
                paper.addSubview(image); visible[index] = image
            }
            if (sharpDirty && !dragging && !decelerating && !zooming) refreshSharpTiles()
        } catch (_: Exception) { close(); fail() }
    }

    fun configure(finger: Boolean) {
        textInput.configure()
        passiveTap.allowedTouchTypes = if (editor.effectiveReadOnly || editor.tool == Tool.PAN) listOf(UITouchTypeDirect, UITouchTypePencil) else fingerTypes
        val freePan = editor.effectiveReadOnly || editor.tool == Tool.PAN || editor.tool == Tool.IMAGE
        val toolHoldsTouch = editor.selection?.tracking == true || pdfController.tracking || spaceController.tracking ||
            input.shapeDraw.tracking || input.tapeDraw.tracking
        panGestureRecognizer.minimumNumberOfTouches = if (!freePan && (finger || toolHoldsTouch || !textInput.view.hidden)) 2u else 1u
    }
    fun close() {
        if (closed) return
        closed = true; delegate = null; clearSharpTiles()
        editor.search.attachProviders(null, null)
        textInput.close(); input.close(); painter.close()
        if (editor.pdfInteraction === pdfController) editor.pdfInteraction = null
        if (editor.insertSpace === spaceController) editor.insertSpace = null
        if (editor.panels.scrollTo === jump) editor.panels.scrollTo = null
        if (editor.invalidate === invalidatePages) editor.invalidate = null
        if (editor.invalidatePage === invalidateSinglePage) editor.invalidatePage = null
    }
}
