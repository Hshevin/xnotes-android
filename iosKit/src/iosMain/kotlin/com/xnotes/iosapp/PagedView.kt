@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.xnotes.iosapp

import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.Page
import com.xnotes.core.model.Stroke
import com.xnotes.core.model.resolvedPageColor
import com.xnotes.core.tools.Tool
import com.xnotes.platform.ios.FlowCodeProvider
import com.xnotes.platform.ios.SharpTileSpec
import com.xnotes.platform.ios.computeSharpTile
import com.xnotes.platform.ios.paperRect
import kotlinx.cinterop.*
import kotlinx.coroutines.*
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

/** Points past the end at which letting go adds a page. */
private const val PULL_TO_ADD = 96.0

internal class PagedView(
    private val editor: InkEditor,
    private val dark: Boolean,
    private val initialPage: Int = 0,
    private val fail: () -> Unit,
) : UIScrollView(frame = CGRectZero.readValue()) {
    private val doc = checkNotNull(editor.session.note)
    private val highlightScope = MainScope()
    private var highlightJob: Job? = null
    private var codeTheme = CodeColors.active(dark)
    private val painter = PageImages(doc, dark, filterProvider = { editor.view.pdfFilter }, fadeProvider = { editor.audio.fade },
        code = FlowCodeProvider { layout, _ -> editor.codeHighlights.apply(layout, codeTheme) })
    private val renderQueue = dispatch_queue_create("com.xnotes.paged.render", null)
    private val paper = UIView()
    private var placement = place(doc.pages.toList())
    private fun place(pages: List<Page>, aspect: Double = 0.0) =
        editor.view.let { PagePlacement(doc, pages, it.mode, it.rotation, it.verticalScroll, aspect) }
    private val turned get() = placement.rotation % 180 != 0
    val rotation get() = placement.rotation
    private var freed = editor.view.freeMovement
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

    private fun scheduleHighlight() {
        highlightJob?.cancel()
        if (closed || codeTheme == null) return
        highlightJob = highlightScope.launch {
            delay(150)
            val next = editor.codeHighlights.update(doc.flow) ?: return@launch
            editor.codeHighlights = next
            repaintCode()
        }
    }

    private fun repaintCode() {
        painter.invalidateFlow()
        renderGen++
        sharpGen++
        // A page under the pen gets a fresh base when its wet overlay is removed.
        for ((index, view) in visible.toList()) {
            if (index !in wet && index in places.indices) refreshPageInPlace(index, view)
        }
    }

    private val invalidatePages: () -> Unit = {
        scheduleHighlight()
        renderGen++
        sharpGen++
        val nextPages = painter.displayPages.toList()
        val nextFrames = nextPages.map { it.paperRect(doc) }
        val modeChanged = editor.view.let { placement.mode != it.mode || placement.rotation != it.rotation || placement.vertical != it.verticalScroll }
        val structureChanged = placement.pages != nextPages || placement.frames != nextFrames || modeChanged
        if (structureChanged) {
            val oldWidth = placement.fitWidth
            val reading = editor.panels.page
            placement = place(nextPages, placement.aspect); sizePaper()
            if (modeChanged) (superview as? PageStage)?.turn()
            if (oldWidth != placement.fitWidth || modeChanged) {
                if (editor.textSurface?.target is PageText && fittedWidth > 0.0 && !modeChanged) {
                    fitZoom = fittedWidth / placement.fitWidth
                    limitZoom()
                } else fittedWidth = 0.0
            }
            if (modeChanged && reading != null && reading in doc.pages) jump(reading)
            if (panelFocus !in doc.pages) panelFocus = null
            if (editor.panels.page !in doc.pages) editor.panels.page = doc.pages.first()
            // A row taken away, by undo say, leaves the window over a gap.
            if (!modeChanged && !dragging && fittedWidth > 0.0) settleRow(placement.readAt(shownWindow().center))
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
        val (width, height) = bounds.useContents { (size.width - sidebar) to size.height }
        val middle = focus ?: contentOffset.useContents { Pt((x + sidebar + width / 2) / zoomScale, (y + height / 2) / zoomScale) }
        val range = zoomRange()
        minimumZoomScale = range.start; maximumZoomScale = range.endInclusive
        panelFocus = null
        zoomScale = target.coerceIn(range)
        centerPaper()
        scrollClamped(middle.x * zoomScale - sidebar - width / 2, middle.y * zoomScale - height / 2)
        settleRow()
        editor.noteZoom(zoomScale / fitZoom)
        sharpGen++; clearSharpTiles(); sharpDirty = true
        refreshSharpTiles()
    }

    private fun clamped(x: Double, y: Double): Pt {
        val (w, h) = bounds.useContents { size.width to size.height }
        val (cw, ch) = contentSize.useContents { width to height }
        return contentInset.useContents {
            Pt(x.coerceIn(-left, maxOf(-left, cw - w + right)), y.coerceIn(-top, maxOf(-top, ch - h + bottom)))
        }
    }

    private fun scrollClamped(x: Double, y: Double) = clamped(x, y).let { setContentOffset(CGPointMake(it.x, it.y)) }

    /** The clear part of the window over the paper as read, were the scroll at [at]. */
    private fun shownWindow(at: Pt = contentOffset.useContents { Pt(x, y) }): Rect = bounds.useContents {
        placement.toShown(Rect((at.x + sidebar) / zoomScale, at.y / zoomScale, (size.width - sidebar) / zoomScale, size.height / zoomScale))
    }

    /** The scroll that puts the window's top left, as read, at [x], [y]. */
    private fun offsetFor(x: Double, y: Double): Pt {
        val window = shownWindow()
        val to = placement.toView(Rect(x, y, window.w, window.h))
        return clamped(to.x * zoomScale - sidebar, to.y * zoomScale)
    }

    private fun moveTo(x: Double, y: Double) = offsetFor(x, y).let { setContentOffset(CGPointMake(it.x, it.y)) }

    /** A scroll distance as it looks on screen. */
    private fun asShown(v: Pt) = when (placement.rotation) {
        90 -> Pt(-v.y, v.x)
        180 -> Pt(-v.x, -v.y)
        270 -> Pt(v.y, -v.x)
        else -> v
    }

    /** Side by side, the window never rests between two rows. */
    private fun settleRow(index: Int = doc.pages.indexOf(editor.panels.page)) {
        if (placement.vertical || index !in places.indices) return
        val window = shownWindow()
        moveTo(placement.restX(placement.rowOf(index), window.x, window.w), window.y)
    }

    private val port = object : EditorViewport {
        override fun zoomBy(factor: Double) { if (!editor.zoomLocked) zoomTo(zoomScale * factor) }
        override fun fitWidth() = fitRow { fitZoom }
        override fun fitHeight() = fitRow(::tall)
        override fun fitAll() = fitRow { row -> minOf(fitZoom, tall(row)) }
        override val middle: Pt? get() = if (fittedWidth == 0.0) null else placement.toView(shownWindow()).center
        override fun turnPage(delta: Int) {
            val index = doc.pages.indexOf(editor.panels.page)
            if (index < 0 || editor.active) return
            val row = (placement.rowOf(index) + delta).coerceIn(placement.rows.indices)
            editor.panels.showPage(doc.pages[placement.rows[row].first])
        }
    }

    private fun tall(row: Rect) = bounds.useContents { if (turned) size.width else size.height } / (row.h + 2 * placement.gap)

    private fun fitRow(scale: (Rect) -> Double) {
        val index = doc.pages.indexOf(editor.panels.page)
        if (editor.zoomLocked || editor.active || index !in places.indices) return
        val row = placement.shownRow(index)
        zoomTo(scale(row), placement.toView(row).center)
    }

    private var dragRow = 0
    private var pullHint: UILabel? = null
    private var pullReady = false
    private var adding = false
    private val canAddByPull get() = !editor.effectiveReadOnly && !editor.active && caretBottomInset == 0.0 && textInput.target == null

    /** How far the window hangs past the end of the note, in points as read. */
    private fun pulledPastEnd(): Double {
        val at = contentOffset.useContents { Pt(x, y) }
        if (!placement.vertical) {
            val last = placement.rows.lastIndex
            if (dragRow != last) return 0.0
            val window = shownWindow()
            return (window.x - placement.restX(last, window.x, window.w)) * zoomScale
        }
        return asShown(at - clamped(at.x, at.y)).y
    }

    private val pullNeeded get() = if (placement.vertical) PULL_TO_ADD else maxOf(PULL_TO_ADD, fittedWidth * 0.16)

    private fun followPull() {
        val pull = if (dragging && canAddByPull && !zooming) pulledPastEnd() else 0.0
        if (pull < 12.0) {
            pullHint?.removeFromSuperview(); pullHint = null; pullReady = false
            return
        }
        val ready = pull >= pullNeeded
        val hint = pullHint ?: UILabel().also {
            it.font = UIFont.systemFontOfSize(com.xnotes.iosapp.ui.theme.TextSize.body.value.toDouble())
            it.textColor = UIColor.secondaryLabelColor
            it.textAlignment = NSTextAlignmentCenter
            it.transform = CGAffineTransformMakeRotation(-placement.rotation * kotlin.math.PI / 180)
            addSubview(it); pullHint = it
        }
        hint.text = text(if (ready) "release_to_add_page" else "pull_to_add_page")
        hint.sizeToFit()
        if (ready != pullReady) {
            pullReady = ready
            if (ready) UIImpactFeedbackGenerator(UIImpactFeedbackStyle.UIImpactFeedbackStyleLight).impactOccurred()
        }
        val window = shownWindow()
        val end = placement.shownRow(doc.pages.lastIndex)
        val at = if (placement.vertical) Rect(window.centerX, end.bottom + (placement.gap + pull / zoomScale) / 2, 0.0, 0.0)
            else Rect(end.right + placement.gap + pull / zoomScale / 2, window.centerY, 0.0, 0.0)
        hint.center = placement.toView(at).let { CGPointMake(it.x * zoomScale, it.y * zoomScale) }
    }

    /** A pull past the end that was long enough asks for a page. */
    private fun releasePull() {
        if (!canAddByPull || pulledPastEnd() < pullNeeded) return
        pullHint?.removeFromSuperview(); pullHint = null; pullReady = false
        adding = true
    }

    /** Where a side-by-side drag comes to rest: on its own row, or the next once it was pulled clear. */
    private fun rowTarget(velocity: Pt, target: Pt): Pt {
        val window = shownWindow()
        val pull = (window.x - placement.restX(dragRow, window.x, window.w)) * zoomScale
        val finger = asShown(velocity) * -1000.0
        val turns = com.xnotes.canvas.PaginatedFlipPolicy.shouldCommitOnRelease(
            pull, fittedWidth.roundToInt(), 1.0, finger.x, finger.y, zoomScale / fitZoom,
        )
        val next = dragRow + if (!turns) 0 else if (pull > 0) 1 else -1
        if (next == dragRow || next !in placement.rows.indices) {
            val rest = shownWindow(target)
            return offsetFor(placement.restX(dragRow, rest.x, rest.w), rest.y)
        }
        val edge = if (next > dragRow) -1e9 else 1e9
        return offsetFor(placement.restX(next, edge, window.w), placement.shownRow(placement.rows[next].first).y - placement.gap)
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
        owed += AppPreferences.autoScrollSpeed / 10.0 * doc.dpi / 25.4 * zoomScale * seconds
        val pixel = 1.0 / (window?.screen?.scale ?: contentScaleFactor)
        val step = kotlin.math.floor(owed / pixel) * pixel
        if (step <= 0.0) return
        owed -= step
        panelFocus = null
        val before = shownWindow()
        moveTo(before.x, before.y + step / zoomScale)
        if (shownWindow().y <= before.y) { editor.autoScroll = false; followAutoScroll() }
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

    /** Centres paper smaller than the window, and lets it travel further where the reader asked for that. */
    private fun centerPaper() {
        val (viewW, viewH) = bounds.useContents { (size.width - sidebar) to size.height }
        if (viewW <= 0.0 || viewH <= 0.0) return
        val spareX = (viewW - placement.width * zoomScale).coerceAtLeast(0.0)
        val spareY = (viewH - placement.height * zoomScale).coerceAtLeast(0.0)
        var left = spareX / 2; var right = left; var top = spareY / 2; var bottom = top
        // A note shorter than the window starts at its top, wherever that lies in a turned view.
        if (placement.vertical) when (placement.rotation) {
            90 -> { left = 0.0; right = spareX }
            180 -> { top = spareY; bottom = 0.0 }
            270 -> { left = spareX; right = 0.0 }
            else -> { top = 0.0; bottom = 0.0 }
        } else if (turned) { top = viewH / 2; bottom = top } else { left = viewW / 2; right = left }
        if (editor.view.freeMovement) {
            // Any edge of the paper may reach the middle of the window.
            val reachX = (viewW / 2 - placement.gap * zoomScale).coerceAtLeast(0.0)
            val reachY = (viewH / 2 - placement.gap * zoomScale).coerceAtLeast(0.0)
            if (placement.vertical || turned) { left = maxOf(left, reachX); right = maxOf(right, reachX) }
            if (placement.vertical || !turned) { top = maxOf(top, reachY); bottom = maxOf(bottom, reachY) }
        }
        left += sidebar
        bottom = maxOf(bottom, caretBottomInset)
        val same = contentInset.useContents { this.left == left && this.right == right && this.bottom == bottom && this.top == top }
        if (!same) contentInset = UIEdgeInsetsMake(top, left, bottom, right)
    }

    private val jump: (Page) -> Unit = { page ->
        editor.shapeDraw?.finishPolygonDraft()
        panelFocus = page
        layoutIfNeeded()
        val index = doc.pages.indexOf(page)
        placement.shown.getOrNull(index)?.let { rect ->
            val window = shownWindow()
            val x = if (placement.vertical) window.x else placement.restX(placement.rowOf(index), -1e9, window.w)
            moveTo(x, rect.y - placement.gap)
            sharpDirty = true
            refreshSharpTiles()
        }
    }
    private var sidebar = 0.0
    private var fittedWidth = 0.0
    private var started = false
    private var closed = false
    private val zoomDelegate = object : NSObject(), UIScrollViewDelegateProtocol {
        override fun viewForZoomingInScrollView(scrollView: UIScrollView): UIView = paper
        override fun scrollViewDidZoom(scrollView: UIScrollView) {
            centerPaper()
            visible.values.forEach(::outline)
            if (zooming) editor.showZoom(zoomScale / fitZoom)
        }
        override fun scrollViewDidScroll(scrollView: UIScrollView) { if (dragging || pullHint != null) followPull() }
        override fun scrollViewWillBeginDragging(scrollView: UIScrollView) {
            panelFocus = null
            dragRow = placement.rowOf(doc.pages.indexOf(editor.panels.page).coerceAtLeast(0))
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
            settleRow()
            sharpDirty = true
            refreshSharpTiles()
        }
        override fun scrollViewWillEndDragging(
            scrollView: UIScrollView, withVelocity: CValue<CGPoint>, targetContentOffset: CPointer<CGPoint>?,
        ) {
            if (targetContentOffset == null) return
            releasePull()
            if (!placement.vertical) {
                val at = rowTarget(withVelocity.useContents { Pt(x, y) }, Pt(targetContentOffset.pointed.x, targetContentOffset.pointed.y))
                targetContentOffset.pointed.x = at.x
                targetContentOffset.pointed.y = at.y
            } else if (!AppPreferences.momentum && !adding) {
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
            if (adding) {
                adding = false
                // The bounce has to be under way before it can be stopped, or it would carry the new page off again.
                NSOperationQueue.mainQueue.addOperationWithBlock {
                    if (closed || !canAddByPull) return@addOperationWithBlock
                    setContentOffset(contentOffset, animated = false)
                    editor.panels.add(doc.pages.last())
                }
            }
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
                // The keyboard covers the foot of the window, which is not the foot of a turned view.
                caretBottomInset = if (placement.rotation == 0) bottomInset else 0.0
                centerPaper()
                if (delta == Pt.ZERO) return
                panelFocus = null
                contentOffset.useContents { Pt(x, y) }.let { scrollClamped(it.x + delta.x, it.y + delta.y) }
            }
            override fun paper(page: Int) = places.getOrNull(page)
            override fun hasPage(page: Int) = page in places.indices
            override fun stopMomentum() {
                if (!decelerating) return
                contentOffset.useContents { Pt(x, y) }.let { scrollClamped(it.x, it.y) }
                settleRow()
            }
            override val rotation get() = placement.rotation
            override fun onScreen(view: Rect): Rect {
                val stage = superview ?: return view
                val at = bounds.useContents { CGRectMake(origin.x + view.x, origin.y + view.y, view.w, view.h) }
                return convertRect(at, toView = stage).useContents { Rect(origin.x, origin.y, size.width, size.height) }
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
        scheduleHighlight()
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
                    settleRow(idx)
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
        val (total, tall) = bounds.useContents { size.width to size.height }
        sidebar = if (placement.rotation == 0) editor.sidebarCover(total) else 0.0
        val clear = total - sidebar
        if (clear <= 0 || tall <= 0) return
        val width = if (turned) tall else clear
        val aspect = width / if (turned) clear else tall
        if (!placement.vertical && placement.aspect != aspect) {
            placement = place(placement.pages, aspect); sizePaper()
            visible.values.forEach { it.removeFromSuperview() }; visible.clear(); wetViews.clear(); clearSharpTiles()
            fittedWidth = 0.0
        }
        if (fittedWidth != width) {
            val first = fittedWidth == 0.0
            val before = shownWindow()
            val previous = fittedWidth
            fittedWidth = width
            fitZoom = width / placement.fitWidth
            val reading = doc.pages.indexOf(editor.panels.page).takeIf { started && it >= 0 } ?: initialPage.coerceIn(places.indices)
            started = true
            val range = zoomRange()
            minimumZoomScale = range.start; maximumZoomScale = range.endInclusive
            val opening = if (placement.vertical) fitZoom else minOf(fitZoom, tall(placement.shownRow(reading)))
            zoomScale = (if (first) opening else zoomScale * width / previous).coerceIn(range)
            centerPaper()
            editor.noteZoom(zoomScale / fitZoom)
            val window = shownWindow()
            when {
                !first -> { moveTo(before.x, before.y); settleRow(reading) }
                placement.vertical -> moveTo((placement.fitWidth - window.w) / 2, if (reading == 0) 0.0 else placement.shown[reading].y - placement.gap)
                else -> moveTo(placement.restX(placement.rowOf(reading), -1e9, window.w), placement.shown[reading].y - placement.gap)
            }
        } else centerPaper()
        val viewport = convertRect(bounds, toView = paper).useContents { Rect(origin.x, origin.y, size.width, size.height) }
        input.setFrame(bounds)
        if (editor.ruler.visible) editor.ruler.zoom = spaceRef.zoom
        if (doc.bookmarks.isNotEmpty() || editor.selecting || input.shapeDraw.hasOverlay || editor.tool == Tool.INSERT_SPACE || editor.search.open || pdfController.hasVisibleChrome) input.setNeedsDisplay()
        textInput.view.setFrame(bounds); textInput.view.setNeedsDisplay()
        if (!editor.active) editor.panels.page = panelFocus ?: doc.pages[placement.readAt(shownWindow().center).coerceAtMost(doc.pages.lastIndex)]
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
        val theme = CodeColors.active(dark)
        if (theme != codeTheme) {
            codeTheme = theme
            scheduleHighlight()
            repaintCode()
        }
        input.shapeDraw.syncTool()
        showsVerticalScrollIndicator = editor.view.scrollbar
        showsHorizontalScrollIndicator = editor.view.scrollbar
        if (fittedWidth > 0.0 && !zooming) zoomRange().let { if (minimumZoomScale != it.start || maximumZoomScale != it.endInclusive) limitZoom() }
        if (editor.autoScroll && !placement.vertical) editor.autoScroll = false
        followAutoScroll()
        decelerationRate = if (placement.vertical) UIScrollViewDecelerationRateNormal else UIScrollViewDecelerationRateFast
        directionalLockEnabled = !placement.vertical
        // The end of the note can always be pulled, even when the whole of it fits.
        alwaysBounceVertical = placement.vertical != turned && !editor.effectiveReadOnly
        alwaysBounceHorizontal = placement.vertical == turned && !editor.effectiveReadOnly
        if (freed != editor.view.freeMovement) {
            freed = editor.view.freeMovement
            centerPaper()
            contentOffset.useContents { Pt(x, y) }.let { scrollClamped(it.x, it.y) }
            settleRow()
        }
        if (placement.rotation == 0 && sidebar != editor.sidebarCover(bounds.useContents { size.width })) setNeedsLayout()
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
        highlightScope.cancel()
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

/** Holds the pages at the angle they are read at; a turned page leaves the side panel its own room. */
internal class PageStage(private val editor: InkEditor, val pages: PagedView) : UIView(frame = CGRectZero.readValue()) {
    init { clipsToBounds = true; backgroundColor = pages.backgroundColor; addSubview(pages) }

    fun turn() { setNeedsLayout(); layoutIfNeeded() }

    fun configure(finger: Boolean) { pages.configure(finger); if (pages.rotation != 0) setNeedsLayout() }

    override fun layoutSubviews() {
        super.layoutSubviews()
        val (width, height) = bounds.useContents { size.width to size.height }
        if (width <= 0 || height <= 0) return
        val cover = if (pages.rotation == 0) 0.0 else editor.sidebarCover(width)
        val odd = pages.rotation % 180 != 0
        val w = if (odd) height else width - cover
        val h = if (odd) width - cover else height
        pages.transform = if (pages.rotation == 0) CGAffineTransformIdentity.readValue() else CGAffineTransformMakeRotation(pages.rotation * kotlin.math.PI / 180)
        // A scroll view's bounds start at its scroll offset.
        if (pages.bounds.useContents { size.width != w || size.height != h })
            pages.setBounds(pages.contentOffset.useContents { CGRectMake(x, y, w, h) })
        pages.center = CGPointMake(cover + (width - cover) / 2, height / 2)
    }
}
