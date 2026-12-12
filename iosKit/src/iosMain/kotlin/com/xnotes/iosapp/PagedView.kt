@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.xnotes.iosapp

import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.Page
import com.xnotes.core.model.Stroke
import com.xnotes.core.model.resolvedPageColor
import com.xnotes.core.tools.Tool
import com.xnotes.platform.ios.SharpTileSpec
import com.xnotes.platform.ios.computeSharpTile
import com.xnotes.platform.ios.paperRect
import kotlinx.cinterop.*
import platform.CoreGraphics.*
import platform.Foundation.NSOperationQueue
import platform.Foundation.base64EncodedStringWithOptions
import platform.Foundation.NSSelectorFromString
import platform.UIKit.*
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_queue_create
import kotlin.math.roundToInt

/** Minimum zoom allowed on paged notes and PDFs, permitting shrinking well below screen width. */
internal fun computePagedMinZoom(fit: Double): Double = minOf(fit * 0.35, 0.25).coerceAtLeast(0.12)

internal class PagedView(
    private val editor: InkEditor,
    private val dark: Boolean,
    private val initialPage: Int = 0,
    private val fail: () -> Unit,
) : UIScrollView(frame = CGRectZero.readValue()) {
    private val doc = checkNotNull(editor.session.note)
    private val painter = PageImages(doc, dark, filterProvider = { editor.view.pdfFilter }, fadeProvider = { editor.audio.fade })
    private val renderQueue = dispatch_queue_create("com.xnotes.paged.render", null)
    private val paper = UIView()
    private var placement = PagePlacement(doc, mode = editor.view.mode)
    private val places get() = placement.places
    private val frames get() = placement.frames
    private val spaceRef: InkSpace
    private val touches = PaneTouches(editor).also { it.observe(this) }
    private val input: InkInput
    private val pdfController: PdfPageController
    private val spaceController: InsertSpaceController
    private val textInput: TextSurface
    private val passiveTap: UITapGestureRecognizer
    private var fingerTap = false
    private val tapDelegate = object : NSObject(), UIGestureRecognizerDelegateProtocol {
        override fun gestureRecognizer(gestureRecognizer: UIGestureRecognizer, shouldReceiveTouch: UITouch): Boolean {
            fingerTap = shouldReceiveTouch.type == UITouchTypeDirect
            return true
        }
    }
    private var wet = emptyMap<Int, List<Stroke>>()
    private var panelFocus: Page? = null
    private val wetViews = mutableMapOf<Int, PageWetImage>()
    private val sharpViews = mutableMapOf<Int, Pair<SharpTileSpec, UIImageView>>()
    private var sharpDirty = false
    private var renderGen = 0
    private var sharpGen = 0
    private var fitZoom = 1.0
    private var caretBottomInset = 0.0

    private fun refreshPageInPlace(pageIndex: Int, existing: UIImageView) {
        val page = places[pageIndex]
        val edge = baseEdge(page)
        val gen = renderGen
        val isPdf = placement.pages.getOrNull(pageIndex)?.pdfPage != null
        val sharpEntry = sharpViews[pageIndex]

        if (!isPdf || painter.isBaseCached(pageIndex, edge)) {
            existing.image = painter.page(pageIndex, edge, null)
        } else {
            // Keep existing.image visible until the async render finishes so the page never flashes blank.
            dispatch_async(renderQueue) {
                autoreleasepool {
                    if (closed || gen != renderGen) return@autoreleasepool
                    val rendered = runCatching { painter.page(pageIndex, edge, null) }.getOrNull() ?: return@autoreleasepool
                    NSOperationQueue.mainQueue.addOperationWithBlock {
                        if (!closed && gen == renderGen && visible[pageIndex] == existing) {
                            existing.image = rendered
                        }
                    }
                }
            }
        }

        if (sharpEntry != null) {
            val (spec, tileView) = sharpEntry
            if (!isPdf || painter.isRegionCached(pageIndex, spec)) {
                tileView.image = painter.pageRegion(pageIndex, spec)
                sharpDirty = false
            } else {
                sharpViews.remove(pageIndex)?.second?.removeFromSuperview()
                sharpGen++
                sharpDirty = true
                if (!dragging && !decelerating && !zooming) refreshSharpTiles()
            }
        } else if (zoomScale > fitZoom * 1.25) {
            sharpGen++
            sharpDirty = true
            if (!dragging && !decelerating && !zooming) refreshSharpTiles()
        }
    }

    private val invalidatePages: () -> Unit = {
        renderGen++
        sharpGen++
        val nextPages = painter.displayPages.toList()
        val nextFrames = nextPages.map { it.paperRect(doc) }
        val modeChanged = placement.mode != editor.view.mode
        val structureChanged = placement.pages != nextPages || placement.frames != nextFrames || modeChanged
        if (structureChanged) {
            val oldWidth = placement.width
            val reading = editor.panels.page
            placement = PagePlacement(doc, nextPages, editor.view.mode); sizePaper()
            if (oldWidth != placement.width) {
                if (editor.textSurface?.target is PageText && fittedWidth > 0.0) {
                    fitZoom = fittedWidth / placement.width
                    limitZoom()
                } else fittedWidth = 0.0
            }
            if (modeChanged && reading != null && reading in doc.pages) jump(reading)
            if (panelFocus !in doc.pages) panelFocus = null
            if (editor.panels.page !in doc.pages) editor.panels.page = doc.pages.first()
        }
        painter.invalidateFlow()
        if (structureChanged) {
            visible.values.forEach { it.removeFromSuperview() }; visible.clear(); wetViews.clear()
            clearSharpTiles()
            sharpDirty = true
            setNeedsLayout()
        } else {
            wetViews.values.forEach { it.removeFromSuperview() }; wetViews.clear()
            for ((index, existing) in visible.toList()) {
                if (index in places.indices) refreshPageInPlace(index, existing)
            }
        }
        input.setNeedsDisplay()
    }

    private val invalidateSinglePage: (Int) -> Unit = { pageIndex ->
        if (pageIndex in places.indices) {
            val existing = visible[pageIndex]
            wetViews.remove(pageIndex)?.removeFromSuperview()
            if (existing != null) {
                refreshPageInPlace(pageIndex, existing)
            } else {
                sharpViews.remove(pageIndex)?.second?.removeFromSuperview()
                sharpGen++
                sharpDirty = true
                setNeedsLayout()
            }
            input.setNeedsDisplay()
        } else {
            invalidatePages()
        }
    }

    private val visible = mutableMapOf<Int, UIImageView>()
    private var bordered = !AppPreferences.hidePageBorders
    private fun clearSharpTiles() {
        sharpViews.values.forEach { it.second.removeFromSuperview() }
        sharpViews.clear()
    }
    /** The zoom range: the reader's own limits, else well below the width fit up to eight times it. */
    private fun zoomRange(): ClosedFloatingPointRange<Double> {
        val low = AppPreferences.minZoom?.let { fitZoom * it / 100 } ?: minOf(fitZoom, computePagedMinZoom(fitZoom))
        val high = AppPreferences.maxZoom?.let { fitZoom * it / 100 } ?: (fitZoom * 8)
        return minOf(low, high)..maxOf(low, high)
    }

    private fun limitZoom() {
        val range = zoomRange()
        minimumZoomScale = range.start; maximumZoomScale = range.endInclusive
        if (zoomScale !in range) zoomTo(zoomScale)
    }

    /** Zoom about the middle of the clear view, or bring [focus] (in paper space) there. */
    private fun zoomTo(target: Double, focus: Pt? = null) {
        if (closed || fittedWidth == 0.0) return
        val height = bounds.useContents { size.height }
        val middle = focus ?: contentOffset.useContents { Pt((x + sidebar + fittedWidth / 2) / zoomScale, (y + height / 2) / zoomScale) }
        val range = zoomRange()
        minimumZoomScale = range.start; maximumZoomScale = range.endInclusive
        panelFocus = null
        zoomScale = target.coerceIn(range)
        centerPaper()
        scrollClamped(middle.x * zoomScale - sidebar - fittedWidth / 2, middle.y * zoomScale - height / 2)
        editor.noteZoom(zoomScale / fitZoom)
        sharpGen++; clearSharpTiles(); sharpDirty = true
        refreshSharpTiles()
    }

    private fun scrollClamped(x: Double, y: Double) {
        val left = -contentInset.useContents { left }
        val right = maxOf(left, contentSize.useContents { width } - bounds.useContents { size.width } + contentInset.useContents { right })
        val bottom = maxOf(0.0, contentSize.useContents { height } - bounds.useContents { size.height } + caretBottomInset)
        setContentOffset(CGPointMake(x.coerceIn(left, right), y.coerceIn(0.0, bottom)))
    }

    private val port = object : EditorViewport {
        override fun zoomBy(factor: Double) { if (!editor.zoomLocked) zoomTo(zoomScale * factor) }
        override fun fitWidth() = fitRow { fitZoom }
        override fun fitHeight() = fitRow(::tall)
        override fun fitAll() = fitRow { row -> minOf(fitZoom, tall(row)) }
        private fun tall(row: Rect) = bounds.useContents { size.height } / (row.h + 2 * placement.gap)
    }

    private fun fitRow(scale: (Rect) -> Double) {
        val index = doc.pages.indexOf(editor.panels.page)
        if (editor.zoomLocked || editor.active || index !in places.indices) return
        val row = placement.row(index)
        zoomTo(scale(row), row.center)
    }

    private var scroller: platform.QuartzCore.CADisplayLink? = null
    private var scrolledAt = 0.0
    /** Travel still owed: the system rounds an offset to whole pixels, and a slow frame moves less than one. */
    private var owed = 0.0

    private fun followAutoScroll() {
        if (editor.autoScroll && !closed) {
            if (scroller != null) return
            scrolledAt = 0.0; owed = 0.0
            scroller = platform.QuartzCore.CADisplayLink.displayLinkWithTarget(this, NSSelectorFromString("drift:")).also {
                it.addToRunLoop(platform.Foundation.NSRunLoop.mainRunLoop, platform.Foundation.NSRunLoopCommonModes)
            }
        } else { scroller?.invalidate(); scroller = null }
    }

    /** Drifts down the note at a paper speed, so zoom never changes the reading pace; a touch holds it still. */
    @ObjCAction fun drift(link: platform.QuartzCore.CADisplayLink) {
        if (link != scroller || closed) return
        val seconds = if (scrolledAt == 0.0) 0.0 else (link.timestamp - scrolledAt).coerceIn(0.0, 0.05)
        scrolledAt = link.timestamp
        if (window == null || editor.active || tracking || dragging || decelerating || zooming) return
        val bottom = contentSize.useContents { height } - bounds.useContents { size.height } + caretBottomInset
        val y = contentOffset.useContents { y }
        if (y >= bottom) { editor.autoScroll = false; followAutoScroll(); return }
        owed += AppPreferences.autoScrollSpeed / 10.0 * doc.dpi / 25.4 * zoomScale * seconds
        val pixel = 1.0 / (window?.screen?.scale ?: contentScaleFactor)
        val step = kotlin.math.floor(owed / pixel) * pixel
        if (step <= 0.0) return
        owed -= step
        panelFocus = null
        setContentOffset(CGPointMake(contentOffset.useContents { x }, minOf(y + step, bottom)))
    }

    /** One hairline round each sheet at any zoom: white paper lies on a white desk in light. */
    private fun outline(image: UIImageView) {
        image.layer.borderColor = (if (dark) UIColor.colorWithWhite(0.30, 1.0) else UIColor.colorWithWhite(0.86, 1.0)).CGColor
        image.layer.borderWidth = if (AppPreferences.hidePageBorders) 0.0 else 1.0 / zoomScale.coerceAtLeast(0.01)
    }
    private fun baseEdge(page: Rect): Int =
        (maxOf(page.w, page.h) * fitZoom * (window?.screen?.scale ?: contentScaleFactor)).roundToInt().coerceIn(1, 2560)

    private fun sizePaper() {
        val width = placement.width; val height = placement.height
        paper.setBounds(CGRectMake(0.0, 0.0, width, height))
        paper.center = CGPointMake(width * zoomScale / 2, height * zoomScale / 2)
        setContentSize(CGSizeMake(width * zoomScale, height * zoomScale))
        centerPaper()
    }

    private fun centerPaper() {
        val viewW = bounds.useContents { size.width }
        if (viewW <= 0.0) return
        val contentW = placement.width * zoomScale
        val horiz = ((viewW - sidebar - contentW) / 2.0).coerceAtLeast(0.0)
        val cur = contentInset
        val same = cur.useContents { left == horiz + sidebar && right == horiz && bottom == caretBottomInset && top == 0.0 }
        if (!same) contentInset = UIEdgeInsetsMake(0.0, horiz + sidebar, caretBottomInset, horiz)
    }

    private val jump: (Page) -> Unit = { page ->
        editor.shapeDraw?.finishPolygonDraft()
        panelFocus = page
        layoutIfNeeded()
        places.getOrNull(doc.pages.indexOf(page))?.let { rect ->
            val maxY = contentSize.useContents { height } - bounds.useContents { size.height }
            setContentOffset(CGPointMake(contentOffset.useContents { x }, ((rect.y - placement.gap) * zoomScale).coerceIn(0.0, maxY.coerceAtLeast(0.0))))
            sharpDirty = true
            refreshSharpTiles()
        }
    }
    private var sidebar = 0.0
    private var fittedWidth = 0.0
    private var closed = false
    private val zoomDelegate = object : NSObject(), UIScrollViewDelegateProtocol {
        override fun viewForZoomingInScrollView(scrollView: UIScrollView): UIView = paper
        override fun scrollViewDidZoom(scrollView: UIScrollView) {
            centerPaper()
            visible.values.forEach(::outline)
            if (zooming) editor.showZoom(zoomScale / fitZoom)
        }
        override fun scrollViewWillBeginDragging(scrollView: UIScrollView) {
            panelFocus = null
            com.xnotes.iosapp.audio.Playback.userMoved(editor.audio)
        }
        override fun scrollViewWillBeginZooming(scrollView: UIScrollView, withView: UIView?) {
            panelFocus = null
            sharpGen++
            clearSharpTiles()
        }
        override fun scrollViewDidEndZooming(scrollView: UIScrollView, withView: UIView?, atScale: Double) {
            editor.showZoom(atScale / fitZoom)
            centerPaper()
            sharpDirty = true
            refreshSharpTiles()
        }
        override fun scrollViewWillEndDragging(
            scrollView: UIScrollView, withVelocity: CValue<CGPoint>, targetContentOffset: CPointer<CGPoint>?,
        ) {
            if (targetContentOffset != null && !AppPreferences.momentum) {
                contentOffset.useContents {
                    targetContentOffset.pointed.x = x
                    targetContentOffset.pointed.y = y
                }
            }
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
        backgroundColor = if (dark) UIColor.colorWithWhite(31 / 255.0, 1.0) else UIColor.whiteColor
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
                caretBottomInset = bottomInset
                centerPaper()
                if (delta == Pt.ZERO) return
                val minX = -contentInset.useContents { left }
                val maxX = (contentSize.useContents { width } - bounds.useContents { size.width } + contentInset.useContents { right }).coerceAtLeast(minX)
                val maxY = (contentSize.useContents { height } - bounds.useContents { size.height } + bottomInset).coerceAtLeast(0.0)
                panelFocus = null
                setContentOffset(contentOffset.useContents { CGPointMake((x + delta.x).coerceIn(minX, maxX), (y + delta.y).coerceIn(0.0, maxY)) })
            }
            override fun paper(page: Int) = places.getOrNull(page)
            override fun hasPage(page: Int) = page in places.indices
            override fun stopMomentum() {
                if (!decelerating) return
                val minX = -contentInset.useContents { left }
                val minY = -contentInset.useContents { top }
                val maxX = (contentSize.useContents { width } - bounds.useContents { size.width } +
                    contentInset.useContents { right }).coerceAtLeast(minX)
                val maxY = (contentSize.useContents { height } - bounds.useContents { size.height } +
                    contentInset.useContents { bottom }).coerceAtLeast(minY)
                setContentOffset(contentOffset.useContents { CGPointMake(x.coerceIn(minX, maxX), y.coerceIn(minY, maxY)) }, animated = false)
            }
            override fun writable(page: Int) = doc.pages.getOrNull(page)?.layers?.writable == true
            override fun pageAt(content: Pt) = places.indexOfFirst { it.contains(content) }.takeIf { it >= 0 }
            private fun offset(page: Int) = Pt(places[page].x - frames[page].x, places[page].y - frames[page].y)
            override fun toPage(page: Int, content: Pt) = content - offset(page)
            override fun fromPage(page: Int, local: Pt) = local + offset(page)
            override fun night(page: Int): Boolean {
                val model = placement.pages[page]
                val filter = editor.view.pdfFilter
                val paper = model.resolvedPageColor(doc, if (dark) black else white) ?: white
                return pageNightInk(dark, paper, model.pdfPage != null, filter)
            }
            override fun overlayInk(page: Int) = placement.pages[page].let { model ->
                val color = model.resolvedPageColor(doc, if (dark) black else white) ?: white
                val filter = editor.view.pdfFilter
                if (model.pdfPage != null) {
                    if (filter.lightensBlack) white else black
                } else if (color.luminance() > 0.5) black else white
            }
        }
        input = InkInput(editor, spaceRef, touches) { enabled -> configure(editor.finger); panGestureRecognizer.enabled = enabled && scrollEnabled; pinchGestureRecognizer?.enabled = enabled && !editor.zoomLocked }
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
            delegate = tapDelegate
            cancelsTouchesInView = false
            delaysTouchesBegan = false
            delaysTouchesEnded = false
            allowedTouchTypes = if (editor.effectiveReadOnly) listOf(UITouchTypeDirect, UITouchTypePencil) else fingerTypes
        }
        addSubview(input); addSubview(textInput.view); addGestureRecognizer(passiveTap)
        touches.deferTo(panGestureRecognizer, pinchGestureRecognizer)
        configure(editor.finger)
        editor.viewport = port
        editor.invalidate = invalidatePages
        editor.invalidatePage = invalidateSinglePage
        editor.audio.visiblePageCenter = { idx ->
            val rect = places.getOrNull(idx)
            if (rect == null || fittedWidth == 0.0) null else {
                val vp = convertRect(bounds, toView = paper).useContents { Rect(origin.x, origin.y, size.width, size.height) }
                val vis = Rect(
                    maxOf(rect.left, vp.left), maxOf(rect.top, vp.top),
                    (minOf(rect.right, vp.right) - maxOf(rect.left, vp.left)).coerceAtLeast(0.0),
                    (minOf(rect.bottom, vp.bottom) - maxOf(rect.top, vp.top)).coerceAtLeast(0.0),
                )
                spaceRef.toPage(idx, if (vis.w > 1.0 && vis.h > 1.0) vis.center else rect.center)
            }
        }
        editor.audio.followPageItem = { idx, item ->
            val rect = places.getOrNull(idx)
            if (rect != null && fittedWidth > 0.0) {
                val b = item.paintBounds()
                val tl = spaceRef.fromPage(idx, b.topLeft)
                val br = spaceRef.fromPage(idx, Pt(b.right, b.bottom))
                val vp = convertRect(bounds, toView = paper).useContents { Rect(origin.x, origin.y, size.width, size.height) }
                if (!vp.contains(tl) || !vp.contains(br)) {
                    val center = Pt((tl.x + br.x) / 2.0, (tl.y + br.y) / 2.0)
                    val viewH = bounds.useContents { size.height }
                    val viewW = bounds.useContents { size.width }
                    scrollClamped(center.x * zoomScale - sidebar - (viewW - sidebar) / 2.0, center.y * zoomScale - viewH / 2.0)
                }
            }
        }
        editor.captureCurrentPageForAi = {
            val index = doc.pages.indexOf(editor.panels.page)
            if (index < 0) null else runCatching {
                UIImagePNGRepresentation(painter.page(index, 1568))?.base64EncodedStringWithOptions(0u)
            }.getOrNull()
        }
        input.layered = LayeredInk({ index -> doc.pages[index].layers.let { it.entries.size > 1 && it.writable } }) { next ->
            wet = next; setNeedsLayout()
        }
    }

    @ObjCAction fun tapped(sender: UITapGestureRecognizer) {
        if (closed || sender.state != UIGestureRecognizerStateEnded) return
        if (!editor.effectiveReadOnly && editor.tool != Tool.PAN && (editor.finger || editor.tool == Tool.TEXT || editor.tool == Tool.TEXT_BOX || editor.tool == Tool.SCREENSHOT || editor.active)) return
        val v = sender.locationInView(input).useContents { Pt(x, y) }
        if (!editor.effectiveReadOnly && editor.ruler.contains(v)) return
        val contentPt = spaceRef.origin + v / spaceRef.zoom
        if (fingerTap && !editor.effectiveReadOnly && !editor.active) {
            val index = spaceRef.pageAt(contentPt)
            if (index != null && com.xnotes.canvas.BookmarkCorner.zone(places[index], 1.0 / spaceRef.zoom).contains(contentPt)) {
                doc.pages.getOrNull(index)?.let(editor.panels::toggleBookmark)
                return
            }
        }
        if (input.tapeDraw.toggleTapeAt(contentPt)) return
        val tapPage = spaceRef.pageAt(contentPt)
        if (tapPage != null && editor.audio.tapPage(tapPage, spaceRef.toPage(tapPage, contentPt), spaceRef.zoom)) return
        if (!pdfController.handlePassiveTap(contentPt) && !editor.effectiveReadOnly) editor.selection?.dismissOutside(contentPt)
    }

    private fun refreshSharpTiles() {
        if (closed || fittedWidth == 0.0 || wet.isNotEmpty()) return
        if (zoomScale <= fitZoom * 1.25) {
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
        val gen = ++sharpGen
        val requests = mutableListOf<Triple<Int, SharpTileSpec, UIImageView>>()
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
            requests.add(Triple(index, spec, baseView))
        }
        sharpDirty = false
        if (requests.isEmpty()) return
        dispatch_async(renderQueue) {
            autoreleasepool {
                for ((index, spec, baseView) in requests) {
                    if (closed || gen != sharpGen) return@autoreleasepool
                    val tileImage = runCatching { painter.pageRegion(index, spec) }.getOrNull() ?: continue
                    NSOperationQueue.mainQueue.addOperationWithBlock {
                        if (closed || gen != sharpGen || visible[index] != baseView) return@addOperationWithBlock
                        val cover = frames.getOrNull(index) ?: return@addOperationWithBlock
                        sharpViews.remove(index)?.second?.removeFromSuperview()
                        val tileView = UIImageView(image = tileImage)
                        tileView.setFrame(CGRectMake(spec.clipRect.x - cover.x, spec.clipRect.y - cover.y, spec.clipRect.w, spec.clipRect.h))
                        baseView.addSubview(tileView)
                        sharpViews[index] = spec to tileView
                    }
                }
            }
        }
    }

    override fun layoutSubviews() {
        super.layoutSubviews()
        if (closed) return
        val total = bounds.useContents { size.width }
        sidebar = editor.sidebarCover(total)
        val width = total - sidebar
        if (width <= 0) return
        if (fittedWidth != width) {
            val previous = fittedWidth
            val before = contentOffset.useContents { Pt(x, y) } / zoomScale
            fittedWidth = width
            fitZoom = width / placement.width
            val range = zoomRange()
            minimumZoomScale = range.start; maximumZoomScale = range.endInclusive
            zoomScale = (if (previous == 0.0) fitZoom else zoomScale * width / previous).coerceIn(range)
            centerPaper()
            editor.noteZoom(zoomScale / fitZoom)
            if (previous == 0.0) setContentOffset(CGPointMake(-contentInset.useContents { left }, 0.0))
            if (previous > 0.0) {
                val left = -contentInset.useContents { left }
                val right = maxOf(left, placement.width * zoomScale - total + contentInset.useContents { right })
                val bottom = maxOf(0.0, placement.height * zoomScale - bounds.useContents { size.height } + caretBottomInset)
                setContentOffset(CGPointMake((before.x * zoomScale).coerceIn(left, right), (before.y * zoomScale).coerceIn(0.0, bottom)))
            } else if (initialPage in places.indices && initialPage > 0) {
                val rect = places[initialPage]
                val maxY = (contentSize.useContents { height } - bounds.useContents { size.height }).coerceAtLeast(0.0)
                setContentOffset(CGPointMake(-contentInset.useContents { left }, ((rect.y - placement.gap) * zoomScale).coerceIn(0.0, maxY)))
            }
        }
        val viewport = convertRect(bounds, toView = paper).useContents { Rect(origin.x, origin.y, size.width, size.height) }
        input.setFrame(bounds)
        if (editor.ruler.visible) editor.ruler.zoom = spaceRef.zoom
        if (doc.bookmarks.isNotEmpty() || editor.selecting || input.shapeDraw.hasOverlay || editor.tool == Tool.INSERT_SPACE || editor.search.open || pdfController.hasVisibleChrome) input.setNeedsDisplay()
        textInput.view.setFrame(bounds); textInput.view.setNeedsDisplay()
        if (!editor.active) editor.panels.page = panelFocus ?: doc.pages[places.indexOfFirst { it.bottom >= viewport.centerY }.let { if (it in doc.pages.indices) it else doc.pages.lastIndex }]
        val indices = places.indices.filter { places[it].intersects(viewport) }.toSet()
        for (index in visible.keys - indices) {
            visible.remove(index)?.removeFromSuperview(); wetViews.remove(index)
            sharpViews.remove(index)?.second?.removeFromSuperview()
        }
        for (index in wetViews.keys - wet.keys) {
            wetViews.remove(index)?.removeFromSuperview()
            visible[index]?.let { existing -> if (index in places.indices) refreshPageInPlace(index, existing) }
        }
        try {
            val gen = renderGen
            val maxVisible = indices.maxOrNull()
            for (index in indices) {
                val strokes = wet[index]; val overlay = wetViews[index]
                if (index in visible && (strokes == null || overlay != null)) {
                    if (strokes != null && overlay != null) { overlay.strokes = strokes; overlay.setNeedsDisplay() }; continue
                }
                val page = places[index]
                val edge = baseEdge(page)
                visible.remove(index)?.removeFromSuperview()
                sharpViews.remove(index)?.second?.removeFromSuperview()
                val model = placement.pages[index]
                val isPdf = model.pdfPage != null
                val image = UIImageView()
                val paperColor = model.resolvedPageColor(doc, if (dark && !isPdf) black else white) ?: white
                image.backgroundColor = if (isPdf && editor.view.pdfFilter.lightensBlack) {
                    UIColor.colorWithRed(0.08, 0.08, 0.08, 1.0)
                } else {
                    UIColor.colorWithRed(paperColor.r / 255.0, paperColor.g / 255.0, paperColor.b / 255.0, 1.0)
                }
                image.setFrame(CGRectMake(page.x, page.y, page.w, page.h))
                outline(image)
                if (strokes != null) {
                    image.image = painter.page(index, edge, false)
                    val layer = PageWetImage(image.bounds, frames[index], spaceRef.night(index), painter.page(index, edge, true))
                    layer.contentScaleFactor = edge / maxOf(page.w, page.h); layer.strokes = strokes
                    image.addSubview(layer); wetViews[index] = layer
                } else if (isPdf && !painter.isBaseCached(index, edge)) {
                    dispatch_async(renderQueue) {
                        autoreleasepool {
                            if (closed || gen != renderGen) return@autoreleasepool
                            val rendered = runCatching { painter.page(index, edge, null) }.getOrNull() ?: return@autoreleasepool
                            NSOperationQueue.mainQueue.addOperationWithBlock {
                                if (!closed && gen == renderGen && visible[index] == image) {
                                    image.image = rendered
                                    if (zoomScale > fitZoom * 1.25 && !dragging && !decelerating && !zooming) {
                                        sharpDirty = true
                                        refreshSharpTiles()
                                    }
                                }
                            }
                        }
                    }
                } else {
                    image.image = painter.page(index, edge, null)
                }
                paper.addSubview(image); visible[index] = image
            }
            // Pre-warm the next page's PDF base bitmap off the main thread for instant scrolling.
            if (maxVisible != null && maxVisible + 1 in places.indices && placement.pages[maxVisible + 1].pdfPage != null) {
                val nextIndex = maxVisible + 1
                val nextEdge = baseEdge(places[nextIndex])
                dispatch_async(renderQueue) {
                    autoreleasepool {
                        if (!closed && gen == renderGen) runCatching { painter.warmPage(nextIndex, nextEdge) }
                    }
                }
            }
            if (sharpDirty && !dragging && !decelerating && !zooming) refreshSharpTiles()
        } catch (_: Exception) { close(); fail() }
    }

    fun configure(finger: Boolean) {
        input.shapeDraw.syncTool()
        showsVerticalScrollIndicator = editor.view.scrollbar
        showsHorizontalScrollIndicator = editor.view.scrollbar
        if (fittedWidth > 0.0 && !zooming) zoomRange().let { if (minimumZoomScale != it.start || maximumZoomScale != it.endInclusive) limitZoom() }
        followAutoScroll()
        if (sidebar != editor.sidebarCover(bounds.useContents { size.width })) setNeedsLayout()
        if (editor.ruler.visible) editor.ruler.zoom = spaceRef.zoom
        textInput.configure()
        val lockedPan = if (editor.zoomLocked) AppPreferences.zoomLockPan else "single"
        if (scrollEnabled != (lockedPan != "none")) scrollEnabled = lockedPan != "none"
        pinchGestureRecognizer?.enabled = panGestureRecognizer.enabled && !editor.zoomLocked
        passiveTap.allowedTouchTypes = if (editor.effectiveReadOnly || editor.tool == Tool.PAN) listOf(UITouchTypeDirect, UITouchTypePencil) else fingerTypes
        val freePan = editor.effectiveReadOnly || editor.tool == Tool.PAN || editor.tool == Tool.IMAGE
        val toolHoldsTouch = editor.selection?.tracking == true || pdfController.tracking || spaceController.tracking ||
            input.shapeDraw.tracking || input.tapeDraw.tracking || input.screenshotCtrl.tracking || editor.tool == Tool.SCREENSHOT
        if (bordered == AppPreferences.hidePageBorders) {
            bordered = !bordered
            visible.values.forEach(::outline)
        }
        panGestureRecognizer.minimumNumberOfTouches = if (!freePan && (finger || toolHoldsTouch || !textInput.view.hidden) || lockedPan == "double") 2u else 1u
    }
    fun close() {
        if (closed) return
        editor.autoScroll = false
        closed = true; followAutoScroll(); renderGen++; sharpGen++; delegate = null; clearSharpTiles()
        touches.close()
        editor.search.attachProviders(null, null)
        textInput.close(); input.close(); painter.close()
        if (editor.pdfInteraction === pdfController) editor.pdfInteraction = null
        if (editor.insertSpace === spaceController) editor.insertSpace = null
        if (editor.panels.scrollTo === jump) editor.panels.scrollTo = null
        if (editor.viewport === port) editor.viewport = null
        if (editor.invalidate === invalidatePages) editor.invalidate = null
        if (editor.invalidatePage === invalidateSinglePage) editor.invalidatePage = null
        editor.audio.visiblePageCenter = null
        editor.audio.followPageItem = null
        editor.captureCurrentPageForAi = null
    }
}
