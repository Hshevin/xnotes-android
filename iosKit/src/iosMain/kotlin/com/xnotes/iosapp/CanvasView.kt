@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.xnotes.iosapp

import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.infinite.*
import com.xnotes.core.model.*
import com.xnotes.core.pal.NightInk
import com.xnotes.core.tools.Tool
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.map.NodeId
import com.xnotes.map.SourceRef
import com.xnotes.map.source.MapReturn
import com.xnotes.map.ui.*
import com.xnotes.platform.ios.*
import kotlinx.cinterop.*
import platform.CoreGraphics.*
import platform.Foundation.NSSelectorFromString
import platform.QuartzCore.*
import platform.UIKit.*
import platform.darwin.NSObject
import kotlin.math.ceil
import kotlin.math.roundToInt

internal class CanvasView(
    private val editor: InkEditor,
    private val dark: Boolean,
    private val restoreMap: MapReturn? = null,
    private val onFollowMapSource: ((NodeId, SourceRef, MapReturn) -> Unit)? = null,
    private val fail: () -> Unit,
) : UIView(frame = CGRectZero.readValue()) {
    private val doc = checkNotNull(editor.session.canvas)
    private val metal = CAMetalLayer()
    private val ink = checkNotNull(MetalInk.createOrNull())
    private val view = CanvasViewport()
    private val paper get() = doc.background.paperColor ?: if (dark) black else white
    private val paneTouches = PaneTouches(editor).also { it.observe(this) }
    private val night get() = NightInk.enabled(dark, paper)
    private var lastNight = NightInk.enabled(dark, doc.background.paperColor ?: if (dark) black else white)
    private var meshedAudioLook = AudioLook.current
    private val cache = mutableMapOf<CanvasItem, List<MetalPart>>()
    private val mapSession = CanvasMapSession(editor, doc, { night }) { cache.remove(it) }
    private val geometry = object : InfiniteDocument.Listener {
        override fun onItemChanged(item: CanvasItem) { cache.remove(item) }
        override fun onItemRemoved(item: CanvasItem) { cache.remove(item) }
    }
    private var items = emptyList<CanvasItem>()
    private var wet = emptyList<Stroke>()
    private var focus = Pt(0.0, 0.0)
    private val panGesture = UIPanGestureRecognizer(this, NSSelectorFromString("pan:"))
    private val pinchGesture = UIPinchGestureRecognizer(this, NSSelectorFromString("pinch:"))
    private val blankTapGesture = UITapGestureRecognizer(this, NSSelectorFromString("blankTap:"))
    private val navigationDelegate = object : NSObject(), UIGestureRecognizerDelegateProtocol {
        override fun gestureRecognizer(gestureRecognizer: UIGestureRecognizer, shouldRecognizeSimultaneouslyWithGestureRecognizer: UIGestureRecognizer): Boolean =
            setOf(gestureRecognizer, shouldRecognizeSimultaneouslyWithGestureRecognizer) == setOf(panGesture, pinchGesture)
    }
    private val space = object : InkSpace {
        override val origin get() = Pt(view.scrollX, view.scrollY)
        override val density get() = window?.screen?.scale ?: contentScaleFactor
        override val zoom get() = view.zoom / (window?.screen?.scale ?: contentScaleFactor)
        override fun scrollForCaret(delta: Pt, bottomInset: Double) {
            if (delta == Pt.ZERO) return
            view.panByContent(delta.x / zoom, delta.y / zoom); redraw()
        }
        override fun paper(page: Int): Rect? = null
        override fun night(page: Int) = night
        override fun overlayInk(page: Int) = if (this@CanvasView.paper.luminance() > 0.5) black else white
        override fun hasPage(page: Int) = page == 0
        override fun stopMomentum() = stopCoasting()
        override fun writable(page: Int) = doc.layers.writable
        override fun pageAt(content: Pt) = 0
        override fun toPage(page: Int, content: Pt) = content
        override fun fromPage(page: Int, local: Pt) = local
    }
    private val input = InkInput(
        editor = editor,
        space = space,
        paneTouches = paneTouches,
        panByViewDelta = { dv ->
            val density = window?.screen?.scale ?: contentScaleFactor
            view.panByViewport(dv.x * density, dv.y * density)
            redraw()
        },
    ) { enabled -> configure(editor.finger); panGesture.enabled = enabled; pinchGesture.enabled = enabled }
    private val textInput = TextSurface(editor, space) { paper.luminance() < 0.5 }
    private val invalidateItems: () -> Unit = ::refreshItems

    init {
        editor.mapSession = mapSession
        mapSession.onFollowSource = { node, ref ->
            onFollowMapSource?.invoke(
                node,
                ref,
                MapReturn(
                    canvasDocumentId = doc.identity.documentId,
                    canvasLocation = editor.session.path.toString(),
                    node = node,
                    viewX = view.scrollX,
                    viewY = view.scrollY,
                    zoom = view.zoom,
                ),
            )
        }
        ink.attach(metal); layer.addSublayer(metal)
        doc.listener = geometry; refreshItems()
        addSubview(input); addSubview(textInput.view)
        addGestureRecognizer(panGesture.apply { allowedTouchTypes = fingerTypes; delegate = navigationDelegate })
        addGestureRecognizer(pinchGesture.apply { allowedTouchTypes = fingerTypes; delegate = navigationDelegate })
        addGestureRecognizer(blankTapGesture.apply {
            allowedTouchTypes = fingerTypes
            cancelsTouchesInView = false
            delaysTouchesBegan = false
            delaysTouchesEnded = false
        })
        paneTouches.deferTo(panGesture, pinchGesture)
        paneTouches.onTouch = ::stopCoasting
        editor.centerCanvas = { point -> stopCoasting(); view.centerOn(point.x, point.y); redraw() }
        editor.audio.onCanvasItemChanged = { item -> cache.remove(item); redraw() }
        editor.audio.followCanvasItem = { item ->
            val b = item.paintBounds()
            val v = view.visibleContentRect()
            if (!v.contains(b.topLeft) || !v.contains(Pt(b.right, b.bottom))) {
                stopCoasting()
                view.centerOn(b.centerX, b.centerY)
                redraw()
            }
        }
        configure(editor.finger); editor.invalidate = invalidateItems
        editor.captureCurrentPageForAi = { captureViewAsPng(this)?.second }
        input.layered = LayeredInk({ doc.layers.writable && (doc.layers.entries.size > 1 || doc.map.state.nodes.isNotEmpty()) }) { next ->
            wet = next[0].orEmpty().onEach { it.layerId = doc.layers.activeId }; redraw()
        }
    }

    @ObjCAction fun blankTap(sender: UITapGestureRecognizer) {
        if (editor.active || sender.state != UIGestureRecognizerStateEnded) return
        val v = sender.locationInView(input).useContents { Pt(x, y) }
        if (!editor.effectiveReadOnly && editor.ruler.contains(v)) return
        val content = space.origin + v / space.zoom
        if (editor.effectiveReadOnly || editor.tool == Tool.PAN || !editor.finger) {
            if (input.tapeDraw.toggleTapeAt(content)) return
            if (editor.audio.tapCanvas(content, space.zoom)) return
        }
        if (editor.effectiveReadOnly || editor.finger || editor.tool == Tool.TEXT || editor.tool == Tool.PAN || editor.tool == Tool.SCREENSHOT) return
        if (!mapSession.controller.tapBlank(content, mapTool = editor.tool == Tool.MAP)) editor.selection?.dismissOutside(content)
    }

    private var coast: platform.QuartzCore.CADisplayLink? = null
    private var velocity = Pt.ZERO
    private var tickTime = 0.0
    private var pinchedDuringPan = false
    private var pansWhileLocked = true

    private fun stopCoasting() {
        coast?.invalidate()
        coast = null
        tickTime = 0.0
    }

    @ObjCAction fun glide(link: platform.QuartzCore.CADisplayLink) {
        if (link != coast || window == null || editor.active || !AppPreferences.momentum) return stopCoasting()
        val dt = if (tickTime == 0.0) link.duration else link.timestamp - tickTime
        tickTime = link.timestamp
        if (dt > 0.1 || dt <= 0.0) return stopCoasting()
        val delta = coastStep(velocity, dt)
        velocity = delta.remaining
        view.panByViewport(delta.offset.x, delta.offset.y)
        redraw()
        if (velocity.length() < 12.0 * contentScaleFactor) stopCoasting()
    }

    private fun refreshItems() {
        val currentNight = night
        if (currentNight != lastNight) {
            lastNight = currentNight
            cache.clear()
        }
        val look = AudioLook.current
        if (look != meshedAudioLook) {
            meshedAudioLook = look
            cache.keys.removeAll { it is AudioItem }
        }
        items = doc.layers.stacked(doc.items + mapSession.parts); setNeedsLayout()
    }
    fun configure(finger: Boolean) {
        input.shapeDraw.syncTool()
        if (editor.ruler.visible) editor.ruler.zoom = space.zoom
        if (!AppPreferences.momentum) stopCoasting()
        if (AppPreferences.minimap && view.widthPx > 0) editor.visibleCanvas = view.visibleContentRect()
        textInput.configure()
        val busy = editor.selection?.tracking == true || input.shapeDraw.tracking || input.tapeDraw.tracking || input.screenshotCtrl.tracking || editor.tool == Tool.SCREENSHOT || mapSession.controller.gestureActive
        val freePan = editor.effectiveReadOnly || editor.tool == Tool.PAN || editor.tool == Tool.IMAGE
        val lockedPan = if (editor.zoomLocked) AppPreferences.zoomLockPan else "single"
        pansWhileLocked = lockedPan != "none"
        panGesture.minimumNumberOfTouches = if (!freePan && (finger || !textInput.view.hidden || busy) || lockedPan == "double") 2u else 1u
        panGesture.maximumNumberOfTouches = 2u
        updateSidebarCover()
    }
    private fun updateSidebarCover() {
        val density = window?.screen?.scale ?: contentScaleFactor
        view.insetLeft = editor.sidebarCover(view.widthPx / density) * density
    }
    private fun showEverything(density: Double) {
        val extent = items.map { it.paintBounds() }.reduceOrNull(Rect::union)
        if (extent == null) view.centerOn(0.0, 0.0) else {
            view.fit(extent, minOf(view.widthPx, view.heightPx) * 0.08)
            view.zoom = minOf(view.zoom, 4.0 * density); view.centerOn(extent.centerX, extent.centerY)
        }
    }

    /** Runs a zoom or jump asked for by the settings panel. */
    private fun moveView(change: (Double) -> Unit) {
        if (view.widthPx == 0 || editor.active) return
        stopCoasting()
        val density = window?.screen?.scale ?: contentScaleFactor
        change(density)
        editor.noteZoom(view.zoom / density)
        redraw()
    }
    private val port = object : EditorViewport {
        override fun zoomBy(factor: Double) { if (!editor.zoomLocked) moveView { view.zoomAroundCenter(view.zoom * factor) } }
        override val middle get() = if (view.widthPx == 0) null else view.visibleContentRect().center
        override fun nudge(dx: Int, dy: Int) = moveView { view.panByViewport(-dx * view.widthPx / 8.0, -dy * view.heightPx / 8.0) }
        override fun fitAll() { if (!editor.zoomLocked) moveView(::showEverything) }
        override fun showCanvasView(place: com.xnotes.core.infinite.Waypoint) = moveView { view.apply(place) }
    }

    fun close() {
        stopCoasting()
        paneTouches.close()
        textInput.close(); input.close(); mapSession.close()
        if (editor.viewport === port) editor.viewport = null
        if (editor.mapSession === mapSession) editor.mapSession = null
        if (doc.listener === geometry) doc.listener = null
        if (editor.invalidate === invalidateItems) {
            editor.invalidate = null
            editor.visibleCanvas = null
            editor.centerCanvas = null
            editor.audio.onCanvasItemChanged = null
            editor.audio.followCanvasItem = null
            editor.captureCurrentPageForAi = null
        }
    }

    override fun layoutSubviews() {
        super.layoutSubviews()
        if (editor.invalidate !== invalidateItems) return
        val width = bounds.useContents { size.width }; val height = bounds.useContents { size.height }
        if (width <= 0 || height <= 0) return
        input.setFrame(bounds)
        textInput.view.setFrame(bounds)
        val density = window?.screen?.scale ?: contentScaleFactor
        val first = view.widthPx == 0
        val nextWidth = (width * density).roundToInt(); val nextHeight = (height * density).roundToInt()
        if (view.widthPx != nextWidth || view.heightPx != nextHeight) {
            view.widthPx = nextWidth; view.heightPx = nextHeight
            CATransaction.begin(); CATransaction.setDisableActions(true)
            metal.frame = bounds; metal.drawableSize = CGSizeMake(nextWidth.toDouble(), nextHeight.toDouble())
            CATransaction.commit()
        }
        updateSidebarCover()
        if (first) {
            editor.viewport = port
            val live = editor.liveCanvasView
            val saved = doc.lastView
            when {
                restoreMap != null -> {
                    view.scrollX = restoreMap.viewX; view.scrollY = restoreMap.viewY; view.zoom = restoreMap.zoom
                    if (mapSession.controller.shown.rectOf(restoreMap.node) != null) mapSession.controller.select(restoreMap.node)
                }
                live != null -> {
                    view.scrollX = live.originX; view.scrollY = live.originY; view.zoom = live.scale
                }
                saved != null -> view.apply(saved)
                else -> showEverything(density)
            }
            editor.noteZoom(view.zoom / density)
        }
        redraw()
    }

    @ObjCAction fun pan(sender: UIPanGestureRecognizer) {
        if (!pansWhileLocked) return
        val density = window?.screen?.scale ?: return
        if (sender.state == UIGestureRecognizerStateBegan) {
            pinchedDuringPan = false
            com.xnotes.iosapp.audio.Playback.userMoved(editor.audio)
        }
        if (pinchGesture.state == UIGestureRecognizerStateBegan || pinchGesture.state == UIGestureRecognizerStateChanged)
            pinchedDuringPan = true
        else sender.translationInView(this).useContents { view.panByViewport(x * density, y * density) }
        sender.setTranslation(CGPointZero.readValue(), this); redraw()
        if (sender.state == UIGestureRecognizerStateEnded && AppPreferences.momentum &&
            !pinchedDuringPan && !editor.active) {
            val speed = sender.velocityInView(this).useContents { Pt(x * density, y * density) }
            if (speed.length() > 80.0 * density) {
                stopCoasting()
                velocity = speed
                coast = platform.QuartzCore.CADisplayLink.displayLinkWithTarget(this, NSSelectorFromString("glide:")).also {
                    it.addToRunLoop(platform.Foundation.NSRunLoop.mainRunLoop, platform.Foundation.NSRunLoopCommonModes)
                }
            }
        }
    }

    @ObjCAction fun pinch(sender: UIPinchGestureRecognizer) {
        val density = window?.screen?.scale ?: return
        val center = sender.locationInView(this).useContents { Pt(x * density, y * density) }
        if (sender.state == UIGestureRecognizerStateBegan) { pinchedDuringPan = true; stopCoasting(); focus = center }
        if (!editor.zoomLocked) view.zoomAround(focus.x, focus.y, view.zoom * sender.scale)
        editor.showZoom(view.zoom / density)
        if (pansWhileLocked) view.panByViewport(center.x - focus.x, center.y - focus.y)
        focus = center; sender.scale = 1.0; redraw()
    }

    private fun redraw() {
        textInput.view.setNeedsDisplay()
        if (view.widthPx == 0 || editor.invalidate !== invalidateItems) return
        val density = window?.screen?.scale ?: contentScaleFactor
        mapSession.viewportZoomPx = view.zoom
        mapSession.viewportDensity = density
        val viewport = MetalViewport(view.scrollX, view.scrollY, view.zoom)
        editor.liveCanvasView = viewport
        editor.liveCanvasWaypoint = view.toWaypoint()
        if (window == null) return
        if (editor.ruler.visible) editor.ruler.zoom = space.zoom
        if (editor.selecting || input.shapeDraw.hasOverlay) input.setNeedsDisplay()
        try {
            val area = view.visibleContentRect()
            if (AppPreferences.minimap) editor.visibleCanvas = area
            val parts = mutableListOf<MetalPart>()
            grid(area)?.let(parts::add)
            val visible = items.filter { it.paintBounds().intersects(area) }
            cache.keys.retainAll(visible.toSet())
            val stack = when {
                wet.isEmpty() -> visible
                editor.writingIntoMapNode -> doc.layers.stacked(visible + wet)
                else -> doc.layers.stacked(visible.filterNot { it is MapPart } + wet + visible.filterIsInstance<MapPart>())
            }
            val fade = editor.audio.fade
            for (item in stack) if (doc.layers.visible(item)) {
                val baked = if (item in wet) prepare(item, bake = false) else cache.getOrPut(item) { prepare(item, bake = true) }
                val origin = (item as? MapPart)?.origin ?: Pt.ZERO
                val alpha = if (fade?.fades(item) == true) com.xnotes.core.audio.InkFade.ALPHA.toFloat() else 1f
                if (origin != Pt.ZERO || alpha != 1f) {
                    for (p in baked) parts.add(MetalPlaced(p, origin, alpha))
                } else {
                    parts.addAll(baked)
                }
            }
            val accent = if (paper.luminance() > 0.5) black else white
            for (chromePart in mapSession.chromeMeshes(accent)) {
                parts.add(MetalMesh(chromePart.mesh, chromePart.color, false))
            }
            ink.present(metal, paper, viewport, parts)
        } catch (_: Exception) { fail() }
    }

    private fun prepare(item: CanvasItem, bake: Boolean): List<MetalPart> {
        val parts = mapSession.meshes[item] ?: ItemMesher.mesh(item)?.parts
        if (parts != null && (item as? Labelled)?.label == null && parts.all { it.pass == InkPass.OPAQUE }) {
            return parts.map { part ->
                if (bake) ink.bake(part.mesh, part.color, night) else MetalMesh(part.mesh, part.color, night)
            }
        }
        val box = item.paintBounds().outset(1.0)
        val scale = minOf(maxOf(view.zoom, 1.0), 2048.0 / maxOf(box.w, box.h))
        val surface = CgSurfaceFactory.create(ceil(box.w * scale).toInt(), ceil(box.h * scale).toInt())
        return try {
            surface.fill(Rgba(0, 0, 0, 0))
            val renderer = surface.renderer(nightInk = night)
            renderer.scale(surface.width / box.w, surface.height / box.h); renderer.translate(-box.x, -box.y)
            item.paint(renderer)
            val local = (item as? MapPart)?.localBounds?.outset(1.0) ?: box
            listOf(ink.picture(surface, local))
        } finally { surface.recycle() }
    }

    private fun grid(area: Rect): MetalMesh? {
        val background = doc.background
        if (background.pattern == PagePattern.NONE) return null
        val spacing = background.clampedSpacing * BackgroundPattern.levelMultiplier(background.clampedSpacing, view.zoom)
        val startX = area.x - BackgroundPattern.phase(area.x, spacing)
        val startY = area.y - BackgroundPattern.phase(area.y, spacing)
        val columns = ceil(area.w / spacing).toInt() + 1; val rows = ceil(area.h / spacing).toInt() + 1
        val thickness = BackgroundPattern.LINE_WIDTH_PX / view.zoom
        val builder = MeshBuilder()
        if (background.pattern == PagePattern.DOTS) {
            for (row in 0..rows) for (column in 0..columns)
                builder.circle(startX + column * spacing, startY + row * spacing, BackgroundPattern.DOT_RADIUS_PX / view.zoom, thickness / 4)
        } else {
            for (row in 0..rows) builder.rect(area.x, startY + row * spacing, area.w, thickness)
            if (background.pattern == PagePattern.GRID) for (column in 0..columns)
                builder.rect(startX + column * spacing, area.y, thickness, area.h)
        }
        return MetalMesh(builder.build(), background.patternColor)
    }
}
