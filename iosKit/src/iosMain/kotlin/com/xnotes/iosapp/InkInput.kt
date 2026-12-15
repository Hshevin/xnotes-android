@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.xnotes.iosapp

import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.Rgba
import com.xnotes.core.model.Stroke
import com.xnotes.core.tools.Tool
import com.xnotes.edit.PageSpace
import com.xnotes.pen.pencil.*
import com.xnotes.platform.ios.CgSurfaceFactory
import kotlinx.cinterop.*
import platform.CoreGraphics.*
import platform.Foundation.NSSelectorFromString
import platform.Foundation.NSTimer
import platform.UIKit.*
import kotlin.math.roundToInt

internal interface InkSpace : PageSpace {
    val origin: Pt
    val density get() = 1.0
    fun stopMomentum() {}
    fun paper(page: Int): Rect?
    fun night(page: Int): Boolean
    fun scrollForCaret(delta: Pt, bottomInset: Double) {}
    fun overlayInk(page: Int) = if (night(page)) white else black
    /** Degrees clockwise the view is turned on screen. */
    val rotation get() = 0
    /** A rect of the view, in points, where it lies on screen. */
    fun onScreen(view: Rect): Rect = view
}

internal val fingerTypes = listOf(UITouchTypeDirect)

internal class InkInput(
    private val editor: InkEditor,
    private val space: InkSpace,
    private val paneTouches: PaneTouches,
    private val panByViewDelta: ((Pt) -> Unit)? = null,
    private val navigate: (Boolean) -> Unit,
) : UIView(frame = CGRectZero.readValue()), UIPencilInteractionDelegateProtocol {
    private var owner: UITouch? = null
    private var rulerFirst: UITouch? = null
    private var rulerSecond: UITouch? = null
    private fun UITouch.viewPoint() = locationInView(this@InkInput).useContents { Pt(x, y) }
    private fun UITouch.millis() = (timestamp * 1000).toLong()

    private fun startRuler(touches: Set<*>): Boolean {
        val guide = editor.ruler
        if (!guide.visible || detached || editor.effectiveReadOnly || owner != null) return false
        val added = touches.filterIsInstance<UITouch>().filter { it.type == UITouchTypeDirect || it.type == UITouchTypePencil }
        val first = rulerFirst ?: run {
            if (editor.active) return false
            val touch = added.firstOrNull { it.type == UITouchTypePencil } ?: run {
                if (!guide.canStartFingers(added.map { it.viewPoint() }, paneTouches.hasPriorFinger(added))) return false
                added.minWith(compareBy<UITouch>({ it.timestamp }, { it.viewPoint().x }, { it.viewPoint().y }))
            }
            if (!guide.begin(touch.viewPoint(), touch.type == UITouchTypePencil, touch.millis())) return false
            paneTouches.rulerStarted()
            rulerFirst = touch
            hover = null
            editor.begin { finishRuler(true) }
            navigate(false)
            touch
        }
        if (first.type == UITouchTypeDirect && rulerSecond == null) {
            added.firstOrNull { it != first && it.type == UITouchTypeDirect }?.let {
                if (guide.pair(first.viewPoint(), it.viewPoint(), it.millis())) rulerSecond = it
            }
        }
        return true
    }

    private fun finishRuler(cancelled: Boolean) {
        if (rulerFirst == null) return
        rulerFirst = null
        rulerSecond = null
        editor.ruler.finish(cancelled)
        editor.end(null, cancelled)
        if (!detached) navigate(true)
    }
    private var ink: InkGesture? = null
    var layered: LayeredInk? = null
    var pdf: PdfPageController? = null
    var insertSpace: InsertSpaceController? = null
    private fun refreshInk() { layered?.update(ink); setNeedsDisplay() }
    private var hover: Pt? = null
    private var detached = false
    private val fading = FadingInk({ ink != null }, ::setNeedsDisplay)
    private val selection = ItemSelection(editor, space, ::setNeedsDisplay)
    val shapeDraw = ShapeDrawController(editor, space, ::setNeedsDisplay)
    val tapeDraw = TapeDrawController(editor, space, ::setNeedsDisplay)
    val screenshotCtrl = ScreenshotController(editor, space, { superview }, ::setNeedsDisplay)
    private var selecting = false
    private var markingPdf = false
    private var spacingPage = false
    private var shaping = false
    private var taping = false
    private var screenshotting = false
    private var mapOperating = false
    private var mapBlankStartView: Pt? = null
    private var mapBlankLastView: Pt? = null
    private var mapBlankPanned = false
    private var snapTimer: NSTimer? = null
    private var snapAnchorView: Pt? = null
    // UIKit holds its delegate weakly. Keep the interaction tied to this input view.
    private val pencil = UIPencilInteraction(this)

    private fun shortcut(event: PencilGesture, action: UIPencilPreferredAction) {
        if (detached || editor.dropSpace !== space || window?.isKeyWindow() != true) return
        editor.gesture(event, preferred(action))
        setNeedsDisplay()
    }

    override fun pencilInteractionDidTap(interaction: UIPencilInteraction) {
        shortcut(PencilGesture.DOUBLE_TAP, UIPencilInteraction.preferredTapAction)
    }

    override fun pencilInteraction(interaction: UIPencilInteraction, didReceiveTap: UIPencilInteractionTap) {
        shortcut(PencilGesture.DOUBLE_TAP, UIPencilInteraction.preferredTapAction)
    }

    override fun pencilInteraction(interaction: UIPencilInteraction, didReceiveSqueeze: UIPencilInteractionSqueeze) {
        if (didReceiveSqueeze.phase == UIPencilInteractionPhase.UIPencilInteractionPhaseEnded)
            shortcut(PencilGesture.SQUEEZE, UIPencilInteraction.preferredSqueezeAction)
    }

    init {
        editor.shapeDraw?.finishPolygonDraft()
        editor.dropSpace = space
        editor.fading = fading
        editor.selection = selection
        editor.shapeDraw = shapeDraw
        editor.tapeDraw = tapeDraw
        editor.screenshot = screenshotCtrl
        editor.search.onHighlightChanged = ::setNeedsDisplay
        opaque = false; backgroundColor = UIColor.clearColor; multipleTouchEnabled = true
        addInteraction(pencil)
        addGestureRecognizer(UIHoverGestureRecognizer(this, NSSelectorFromString("hovering:")).apply {
            allowedTouchTypes = listOf(UITouchTypePencil); cancelsTouchesInView = false
        })
    }

    @ObjCAction fun hovering(sender: UIHoverGestureRecognizer) {
        hover = if (owner == null && (sender.state == UIGestureRecognizerStateBegan || sender.state == UIGestureRecognizerStateChanged))
            sender.locationInView(this).useContents { Pt(x, y) } else null
        setNeedsDisplay()
    }

    private fun sample(touch: UITouch) = touch.toPencilSample(this) { space.origin + it / space.zoom }
    private fun actual(touch: UITouch, event: UIEvent?) = event?.coalescedTouchesForTouch(touch)?.filterIsInstance<UITouch>()
        .orEmpty().ifEmpty { listOf(touch) }.map(::sample)
    private fun predicted(touch: UITouch, event: UIEvent?) = event?.predictedTouchesForTouch(touch)?.filterIsInstance<UITouch>().orEmpty().map(::sample)

    private val specialTracking: Boolean
        get() = selecting || markingPdf || spacingPage || shaping || taping || screenshotting || mapOperating || mapBlankStartView != null

    override fun touchesBegan(touches: Set<*>, withEvent: UIEvent?) {
        editor.onFocus?.invoke()
        claimKeyboard()
        if (startRuler(touches)) return
        if (detached || editor.effectiveReadOnly || editor.tool == Tool.TEXT || editor.tool == Tool.TEXT_BOX || editor.tool == Tool.PAN || editor.tool == Tool.IMAGE ||
            (owner?.type == UITouchTypePencil && !specialTracking)) return
        val candidates = touches.filterIsInstance<UITouch>()
        val pencil = candidates.firstOrNull { it.type == UITouchTypePencil }
        val fingers = withEvent?.touchesForView(this)?.filterIsInstance<UITouch>().orEmpty().count { it.type == UITouchTypeDirect }
        if (fingers >= 2 && (editor.selecting || editor.tool == Tool.MARKUP || editor.tool == Tool.INSERT_SPACE ||
                editor.tool == Tool.SHAPE || editor.tool == Tool.TAPE || editor.tool == Tool.SCREENSHOT || mapOperating || mapBlankStartView != null)) {
            if (specialTracking) finish(emptyList(), true)
            return
        }
        if (specialTracking && owner?.type == UITouchTypePencil) return
        if (owner != null && (pencil != null || fingers > 1)) finish(emptyList(), true)

        val singleFinger = candidates.singleOrNull { it.type == UITouchTypeDirect && fingers == 1 }
        val map = editor.mapSession
        if (owner == null && !editor.active && map != null) {
            val probe = pencil ?: singleFinger
            if (probe != null) {
                val firstPoint = actual(probe, withEvent).first().point
                if (map.pressFromInput(firstPoint, finger = pencil == null)) {
                    shapeDraw.finishPolygonDraft()
                    selection.clear()
                    owner = probe; hover = null; mapOperating = true
                    editor.begin(::cancelPointer)
                    navigate(false)
                    setNeedsDisplay()
                    return
                }
            }
        }

        if (editor.tool == Tool.SCREENSHOT) {
            val probe = pencil ?: singleFinger ?: return
            if (owner != null || editor.active) return
            owner = probe; hover = null; screenshotting = true
            navigate(false)
            val viewPt = probe.locationInView(this).useContents { Pt(x, y) }
            screenshotCtrl.begin(viewPt, ::cancelPointer)
            setNeedsDisplay()
            return
        }
        val probe = pencil ?: singleFinger
        if (owner == null && probe != null && editor.selecting && (editor.tool == Tool.SHAPE || !editor.finger && pencil == null) &&
            selection.beginGrab(sample(probe).point, pencil == null, ::cancelPointer)) {
            owner = probe; hover = null; selecting = true
            navigate(true)
            setNeedsDisplay()
            return
        }
        val next = pencil ?: singleFinger?.takeIf { editor.finger } ?: return
        if (owner != null || editor.active) return
        val batch = actual(next, withEvent)

        if (editor.tool == Tool.MAP) {
            val viewPt = next.locationInView(this).useContents { Pt(x, y) }
            owner = next; hover = null
            mapBlankStartView = viewPt
            mapBlankLastView = viewPt
            mapBlankPanned = false
            editor.begin(::cancelPointer)
            if (pencil != null) navigate(false)
            return
        }
        if (editor.tool == Tool.MARKUP) {
            val ctrl = pdf ?: return
            owner = next; hover = null; markingPdf = true
            if (pencil != null) navigate(false)
            ctrl.begin(batch.first().point, ::cancelPointer)
            if (!ctrl.tracking) {
                markingPdf = false; owner = null; if (pencil != null) navigate(true)
            }
            setNeedsDisplay()
            return
        }
        if (editor.tool == Tool.INSERT_SPACE) {
            val ctrl = insertSpace ?: return
            owner = next; hover = null; spacingPage = true
            if (pencil != null) navigate(false)
            ctrl.begin(batch.first().point, ::cancelPointer)
            if (!ctrl.tracking) {
                spacingPage = false; owner = null; if (pencil != null) navigate(true)
            }
            setNeedsDisplay()
            return
        }
        if (editor.tool == Tool.SHAPE) {
            owner = next; hover = null; shaping = true
            if (pencil != null) navigate(false)
            if (!shapeDraw.begin(batch.first().point, ::cancelPointer)) {
                shaping = false; owner = null; if (pencil != null) navigate(true)
            }
            setNeedsDisplay()
            return
        }
        if (editor.tool == Tool.TAPE) {
            owner = next; hover = null; taping = true
            if (pencil != null) navigate(false)
            if (!tapeDraw.begin(batch.first().point, ::cancelPointer)) {
                taping = false; owner = null; if (pencil != null) navigate(true)
            }
            setNeedsDisplay()
            return
        }
        owner = next; hover = null
        if (editor.selecting) {
            selecting = true; selection.begin(batch.first().point, ::cancelPointer); navigate(true); setNeedsDisplay(); return
        }
        if (pencil != null) navigate(false)
        val gesture = InkGesture(editor, space, pencil != null && (next.maximumPossibleForce > 0 || traitCollection.forceTouchCapability == UIForceTouchCapabilityAvailable))
        ink = gesture; gesture.begin(batch.first(), ::cancelPointer); gesture.move(batch.drop(1), predicted(next, withEvent)); refreshInk()
        scheduleHoldSnap(next.locationInView(this).useContents { Pt(x, y) })
    }

    override fun touchesMoved(touches: Set<*>, withEvent: UIEvent?) {
        rulerFirst?.let { first ->
            val other = rulerSecond
            editor.ruler.move(first.viewPoint(), other?.viewPoint(), maxOf(first.millis(), other?.millis() ?: 0L))
            return
        }
        val touch = owner?.takeIf { it in touches } ?: return
        if (mapOperating) {
            editor.mapSession?.moveFromInput(actual(touch, withEvent).last().point)
            return
        }
        val blankStart = mapBlankStartView
        if (blankStart != null) {
            val nowView = touch.locationInView(this).useContents { Pt(x, y) }
            if (!mapBlankPanned && blankStart.distanceTo(nowView) >= 6.0) mapBlankPanned = true
            if (mapBlankPanned) {
                val prev = mapBlankLastView ?: nowView
                panByViewDelta?.invoke(Pt(nowView.x - prev.x, nowView.y - prev.y))
            }
            mapBlankLastView = nowView
            return
        }
        if (markingPdf) {
            pdf?.move(actual(touch, withEvent).last().point)
            return
        }
        if (spacingPage) {
            insertSpace?.move(actual(touch, withEvent).last().point)
            return
        }
        if (shaping) {
            shapeDraw.move(actual(touch, withEvent).last().point)
            return
        }
        if (taping) {
            tapeDraw.move(actual(touch, withEvent).last().point)
            return
        }
        if (screenshotting) {
            screenshotCtrl.move(touch.locationInView(this).useContents { Pt(x, y) })
            return
        }
        if (selecting) {
            val batch = actual(touch, withEvent)
            if (editor.tool == Tool.LASSO && selection.ring.isNotEmpty()) batch.forEach { selection.move(it.point) }
            else selection.move(batch.last().point)
            return
        }
        val nowView = touch.locationInView(this).useContents { Pt(x, y) }
        val anchor = snapAnchorView
        if (ink?.snappedShape != null) {
            if (ink?.adjustSnappedEnd(actual(touch, withEvent).last().point) == true) {
                if (editor.tool == Tool.HIGHLIGHTER) refreshInk() else setNeedsDisplay()
            }
            return
        }
        if (anchor == null || anchor.distanceTo(nowView) > 4.0) {
            scheduleHoldSnap(nowView)
        }
        ink?.move(actual(touch, withEvent), predicted(touch, withEvent)); refreshInk()
    }

    override fun touchesEstimatedPropertiesUpdated(touches: Set<*>) {
        if (owner?.type != UITouchTypePencil || specialTracking) return
        touches.filterIsInstance<UITouch>().filter { it.type == UITouchTypePencil && it.estimatedPropertiesExpectingUpdates and UITouchPropertyForce == 0L }.forEach {
            it.estimationUpdateIndex?.let { index -> ink?.update(index.longLongValue, it.force, it.maximumPossibleForce) }
        }
        refreshInk()
    }

    override fun touchesEnded(touches: Set<*>, withEvent: UIEvent?) {
        rulerFirst?.let { first ->
            val other = rulerSecond
            if (first !in touches && other !in touches) return
            val remaining = if (first !in touches) first else other?.takeUnless { it in touches }
            if (remaining == null) finishRuler(false)
            else {
                rulerFirst = remaining
                rulerSecond = null
                editor.ruler.resumeSingle(remaining.viewPoint())
            }
            return
        }
        val touch = owner?.takeIf { it in touches } ?: return
        finish(actual(touch, withEvent), false)
    }

    override fun touchesCancelled(touches: Set<*>, withEvent: UIEvent?) {
        if (rulerFirst in touches || rulerSecond in touches) finishRuler(true)
        if (owner in touches) finish(emptyList(), true)
    }

    private fun cancelHoldSnap() {
        snapTimer?.invalidate()
        snapTimer = null
        snapAnchorView = null
    }

    private fun scheduleHoldSnap(viewPt: Pt) {
        cancelHoldSnap()
        if (!editor.tools.canSnap(editor.tool)) return
        snapAnchorView = viewPt
        snapTimer = NSTimer.scheduledTimerWithTimeInterval(0.50, repeats = false) {
            snapTimer = null
            if (ink?.trySnapShape() == true) {
                UIImpactFeedbackGenerator(UIImpactFeedbackStyle.UIImpactFeedbackStyleLight).impactOccurred()
                layered?.update(ink.takeIf { editor.tool == Tool.HIGHLIGHTER })
                setNeedsDisplay()
            }
        }
    }

    private fun finish(last: List<PencilSample>, cancelled: Boolean) {
        cancelHoldSnap()
        val wasOwned = owner != null
        val gesture = ink; ink = null; owner = null
        if (mapOperating) {
            mapOperating = false
            if (cancelled || last.isEmpty()) editor.mapSession?.cancelFromInput()
            else editor.mapSession?.releaseFromInput(last.last().point)
            editor.end(null, cancelled)
        }
        if (mapBlankStartView != null) {
            val panned = mapBlankPanned
            mapBlankStartView = null; mapBlankLastView = null; mapBlankPanned = false
            if (!cancelled && !panned && last.isNotEmpty()) {
                editor.mapSession?.controller?.tapBlank(last.last().point, mapTool = true)
            }
            editor.end(null, cancelled)
        }
        if (markingPdf) {
            markingPdf = false
            if (cancelled || last.isEmpty()) pdf?.cancel() else pdf?.finish(last.last().point)
        }
        if (spacingPage) {
            spacingPage = false
            if (cancelled || last.isEmpty()) insertSpace?.cancel() else insertSpace?.finish(last.last().point)
        }
        if (shaping) {
            shaping = false
            val up = last.lastOrNull()
            if (cancelled || up == null) shapeDraw.cancel() else {
                shapeDraw.move(up.point)
                shapeDraw.finish(false, (up.timeSec * 1000).toLong())
            }
        }
        if (taping) {
            taping = false
            tapeDraw.finish(cancelled)
        }
        if (screenshotting) {
            screenshotting = false
            screenshotCtrl.finish(cancelled)
        }
        if (selecting) {
            selecting = false
            if (cancelled || last.isEmpty()) selection.cancel() else {
                if (editor.tool == Tool.LASSO && selection.ring.isNotEmpty()) last.dropLast(1).forEach { selection.move(it.point) }
                selection.finish(last.last().point, (last.last().timeSec * 1000).toLong())
            }
        }
        layered?.update(null)
        gesture?.finish(last, cancelled)
        if (wasOwned && !detached) navigate(true)
        setNeedsDisplay()
    }

    private val PencilSample.point get() = Pt(x, y)
    private fun cancelPointer() = finish(emptyList(), true)

    fun close() {
        removeInteraction(pencil)
        detached = true; finishRuler(true); finish(emptyList(), true)
        fading.clear()
        if (editor.fading === fading) editor.fading = null
        if (editor.dropSpace === space) {
            editor.dropSpace = null
            editor.search.onHighlightChanged = null
        }
        if (editor.selection === selection) editor.selection = null
        if (editor.shapeDraw === shapeDraw) {
            shapeDraw.finishPolygonDraft()
            editor.shapeDraw = null
        }
        if (editor.tapeDraw === tapeDraw) editor.tapeDraw = null
        if (editor.screenshot === screenshotCtrl) editor.screenshot = null
    }

    override fun canBecomeFirstResponder(): Boolean = !detached

    /** Hardware keys reach the page unless a text box or a field has the keyboard. */
    private fun claimKeyboard() {
        if (!isFirstResponder() && editor.textSurface?.target == null) becomeFirstResponder()
    }

    override fun didMoveToWindow() {
        super.didMoveToWindow()
        if (window != null) claimKeyboard()
    }

    override fun pressesBegan(presses: Set<*>, withEvent: UIPressesEvent?) {
        val key = presses.filterIsInstance<UIPress>().singleOrNull()?.key
        if (key != null) {
            val shift = key.modifierFlags and UIKeyModifierShift != 0L
            val command = key.modifierFlags and (UIKeyModifierControl or UIKeyModifierCommand) != 0L
            val alternate = key.modifierFlags and UIKeyModifierAlternate != 0L
            val input = key.charactersIgnoringModifiers
            if (!alternate && editor.pressOnMap(input, command)) return
            if (EditorKey.of(input, command, shift, alternate, editor.session.canvas != null)?.let(editor::press) == true) return
        }
        super.pressesBegan(presses, withEvent)
    }

    override fun drawRect(rect: CValue<CGRect>) {
        val context = UIGraphicsGetCurrentContext() ?: return
        editor.search.drawHighlights(context, space)
        editor.session.note?.bookmarks?.distinctBy { it.page }?.forEach { mark ->
            val page = space.paper(mark.page) ?: return@forEach
            val points = com.xnotes.canvas.BookmarkCorner.ribbon(page, 1.0 / space.zoom)
            CGContextBeginPath(context)
            points.forEachIndexed { i, p ->
                val v = (p - space.origin) * space.zoom
                if (i == 0) CGContextMoveToPoint(context, v.x, v.y) else CGContextAddLineToPoint(context, v.x, v.y)
            }
            CGContextClosePath(context)
            CGContextSetFillColorWithColor(context, (if (space.overlayInk(mark.page) == white) UIColor.whiteColor else UIColor.blackColor).CGColor)
            CGContextFillPath(context)
        }
        val contact = ink?.eraserPoint
        val cursor = contact?.let { (it - space.origin) * space.zoom } ?: hover
        cursor?.let { point ->
            val radius = when {
                contact != null -> checkNotNull(ink).eraserRadius * space.zoom
                editor.tool == Tool.ERASER -> editor.tools.config(Tool.ERASER, editor.dark).eraserRadius(space.zoom) * space.zoom
                else -> 5.0
            }
            val ring = CGRectMake(point.x - radius, point.y - radius, radius * 2, radius * 2)
            CGContextSetLineWidth(context, 3.0); CGContextSetStrokeColorWithColor(context, UIColor.whiteColor.CGColor); CGContextStrokeEllipseInRect(context, ring)
            CGContextSetLineWidth(context, 1.0); CGContextSetStrokeColorWithColor(context, UIColor.blackColor.CGColor); CGContextStrokeEllipseInRect(context, ring)
        }
        if (editor.selecting) selection.place()
        val hasPdfChrome = pdf?.hasVisibleChrome == true
        val hasInsertSpace = editor.tool == Tool.INSERT_SPACE && insertSpace != null
        val hasShape = shapeDraw.hasOverlay
        val hasTape = tapeDraw.tracking
        val hasScreenshot = screenshotCtrl.selectionRect != null
        if (ink == null && fading.strokes.isEmpty() && !editor.selecting && !hasPdfChrome && !hasInsertSpace && !hasShape && !hasTape && !hasScreenshot) {
            pdf?.place()
            return
        }
        val viewport = bounds.useContents { Rect(space.origin.x, space.origin.y, size.width / space.zoom, size.height / space.zoom) }
        val item = ink?.snappedShapeItem()
        val snappedPage = ink?.snappedPage
        if (item != null && snappedPage != null) {
            val rawBox = item.bounds().outset(item.strokeWidth + 8.0)
            if (rawBox.w > 0.0 && rawBox.h > 0.0) {
                val tl = (space.fromPage(snappedPage, rawBox.topLeft) - space.origin) * space.zoom
                val sw = (rawBox.w * space.zoom).coerceAtLeast(1.0)
                val sh = (rawBox.h * space.zoom).coerceAtLeast(1.0)
                val scale = space.density.coerceAtLeast(1.0)
                val pxW = (sw * scale).roundToInt().coerceIn(1, 2048)
                val pxH = (sh * scale).roundToInt().coerceIn(1, 2048)
                val surface = CgSurfaceFactory.create(pxW, pxH, scale)
                try {
                    surface.fill(Rgba(0, 0, 0, 0))
                    surface.withRenderer(space.night(snappedPage)) { r ->
                        r.scale(pxW / rawBox.w, pxH / rawBox.h)
                        r.translate(-rawBox.x, -rawBox.y)
                        item.paint(r)
                    }
                    val img = surface.image()
                    img.CGImage?.let { cgImg ->
                        CGContextSaveGState(context)
                        CGContextTranslateCTM(context, tl.x, tl.y + sh)
                        CGContextScaleCTM(context, 1.0, -1.0)
                        CGContextDrawImage(context, CGRectMake(0.0, 0.0, sw, sh), cgImg)
                        CGContextRestoreGState(context)
                    }
                } finally { surface.recycle() }
            }
        } else if (ink != null || editor.selecting || fading.strokes.isNotEmpty()) {
            CGContextSaveGState(context)
            CGContextScaleCTM(context, space.zoom, space.zoom); CGContextTranslateCTM(context, -space.origin.x, -space.origin.y)
            if (editor.selecting) {
                selection.paint(context, space, editor.tool, viewport, editor.session.note?.pages?.size ?: 0)
            }
            if (fading.strokes.isNotEmpty()) {
                CGContextSaveGState(context)
                CGContextSetAlpha(context, fading.alpha)
                CGContextBeginTransparencyLayer(context, null)
                fading.strokes.forEach { ribbon(context, it.page, it.stroke) }
                CGContextEndTransparencyLayer(context)
                CGContextRestoreGState(context)
            }
            ink?.preview { page, stroke -> ribbon(context, page, stroke) }
            CGContextRestoreGState(context)
        }
        if (hasShape) shapeDraw.drawOverlay(context)
        if (shapeDraw.marking) shapeDraw.paintMarks(context, space, viewport, hover?.let { space.origin + it / space.zoom },
            editor.session.note?.pages?.size ?: 1)
        if (hasTape) tapeDraw.drawOverlay(context)
        if (hasScreenshot) screenshotCtrl.drawOverlay(context, bounds)
        if (hasInsertSpace) insertSpace?.paint(context, viewport)
        if (hasPdfChrome) pdf?.paint(context, viewport) else pdf?.place()
    }

    private fun ribbon(context: CGContextRef, page: Int, stroke: Stroke) {
        if (!space.writable(page) || !editor.wand && layered?.handles?.invoke(page) == true) return
        CGContextSaveGState(context)
        space.paper(page)?.let { CGContextClipToRect(context, CGRectMake(it.x, it.y, it.w, it.h)) }
        val offset = space.fromPage(page, Pt.ZERO)
        CGContextTranslateCTM(context, offset.x, offset.y)
        drawWetStroke(context, stroke, space.night(page)); CGContextRestoreGState(context)
    }
}

private fun preferred(action: UIPencilPreferredAction) = when (action) {
    UIPencilPreferredActionSwitchEraser -> PencilPreferredAction.SWITCH_ERASER
    UIPencilPreferredActionSwitchPrevious -> PencilPreferredAction.SWITCH_PREVIOUS
    UIPencilPreferredActionShowColorPalette -> PencilPreferredAction.SHOW_COLOR_PALETTE
    UIPencilPreferredActionShowInkAttributes -> PencilPreferredAction.SHOW_INK_ATTRIBUTES
    UIPencilPreferredActionShowContextualPalette -> PencilPreferredAction.SHOW_CONTEXTUAL_PALETTE
    UIPencilPreferredActionRunSystemShortcut -> PencilPreferredAction.RUN_SYSTEM_SHORTCUT
    else -> PencilPreferredAction.IGNORE
}
