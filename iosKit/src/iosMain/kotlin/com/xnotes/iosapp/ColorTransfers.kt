package com.xnotes.iosapp

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect as Screen
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.xnotes.core.fill.DropAction
import com.xnotes.core.fill.Probe
import com.xnotes.core.fill.FillGrid
import com.xnotes.core.pal.NightInk
import kotlin.concurrent.Volatile
import kotlin.math.ceil
import kotlin.math.sqrt
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ColorAlphaType
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.CanvasItem
import com.xnotes.core.model.Rgba
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.ToolbarSize
import com.xnotes.platform.ios.CgSurfaceFactory
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class DropPosition(
    val frame: Int,
    val area: Rect,
    val at: Pt,
    val screenOrigin: Offset,
    val scale: Double,
    val clip: Screen,
    val night: Boolean,
)

/** The shell works in window pixels, UIKit in points, and each page in its own drawing coordinates. */
internal fun InkSpace.dropPosition(point: Offset, bounds: Screen, sidebar: Float): DropPosition? {
    val clip = bounds.copy(left = bounds.left + sidebar)
    if (rotation != 0 || !clip.contains(point) || !zoom.isFinite() || zoom <= 0 || density <= 0) return null
    val scale = zoom * density
    val relative = point - bounds.topLeft
    val content = origin + Pt(relative.x.toDouble(), relative.y.toDouble()) / scale
    val frame = pageAt(content) ?: return null
    val paper = paper(frame)
    val area = if (paper == null) {
        val view = Rect(origin.x, origin.y, bounds.width / scale, bounds.height / scale)
        view.outset(maxOf(view.w, view.h) * 0.25)
    } else {
        val start = toPage(frame, paper.topLeft)
        Rect(start.x, start.y, paper.w, paper.h)
    }
    val zero = (fromPage(frame, Pt.ZERO) - origin) * scale
    return DropPosition(frame, area, toPage(frame, content),
        bounds.topLeft + Offset(zero.x.toFloat(), zero.y.toFloat()), scale, clip, night(frame))
}

internal class ColorPreview(val image: ImageBitmap, val screen: Screen, val clip: Screen)

private fun DropPosition.screen(rect: Rect) = Screen(
    screenOrigin.x + (rect.x * scale).toFloat(), screenOrigin.y + (rect.y * scale).toFloat(),
    screenOrigin.x + (rect.right * scale).toFloat(), screenOrigin.y + (rect.bottom * scale).toFloat(),
)

private fun DropPosition.picture(box: Rect, w: Int, h: Int, rgba: ByteArray): ColorPreview {
    val info = ImageInfo(w, h, ColorType.RGBA_8888, ColorAlphaType.PREMUL)
    val image = Image.makeRaster(info, rgba, w * 4).toComposeImageBitmap()
    return ColorPreview(image, screen(box), clip.intersect(screen(area)))
}

internal fun DropPosition.mask(grid: FillGrid, probe: Probe.Enclosed, color: Rgba): ColorPreview {
    val step = ceil(sqrt(probe.w.toDouble() * probe.h / 600_000.0)).toInt().coerceAtLeast(1)
    val w = (probe.w + step - 1) / step
    val h = (probe.h + step - 1) / step
    val pixels = ByteArray(w * h * 4)
    val c = NightInk.displayColor(color, night)
    for (y in 0 until h) {
        val cy = probe.y0 + minOf(probe.h - 1, y * step + step / 2)
        for (x in 0 until w) {
            val cx = probe.x0 + minOf(probe.w - 1, x * step + step / 2)
            if (!probe.holds(cx, cy)) continue
            val i = (y * w + x) * 4
            pixels[i] = c.r.toByte()
            pixels[i + 1] = c.g.toByte()
            pixels[i + 2] = c.b.toByte()
            pixels[i + 3] = -1
        }
    }
    val start = grid.toContent(probe.x0.toDouble(), probe.y0.toDouble())
    val end = grid.toContent((probe.x0 + probe.w).toDouble(), (probe.y0 + probe.h).toDouble())
    return picture(Rect.fromPoints(start, end), w, h, pixels)
}

internal fun DropPosition.render(item: CanvasItem): ColorPreview? {
    val box = item.paintBounds().outset(1.0)
    val ratio = minOf(scale, 896.0 / maxOf(box.w, box.h))
    if (!ratio.isFinite() || ratio <= 0) return null
    val w = (box.w * ratio).roundToInt().coerceAtLeast(1)
    val h = (box.h * ratio).roundToInt().coerceAtLeast(1)
    val surface = CgSurfaceFactory.create(w, h)
    return try {
        surface.fill(Rgba(0, 0, 0, 0))
        surface.withRenderer(night) { renderer ->
            renderer.scale(w / box.w, h / box.h)
            renderer.translate(-box.left, -box.top)
            item.paint(renderer)
        }
        picture(box, w, h, surface.premultipliedRgba())
    } finally { surface.recycle() }
}

/** One serial worker per drag. Preview requests coalesce, and only the final drop may edit the note. */
internal class ColorTransfers(private val scope: CoroutineScope, private val workspace: WindowWorkspace) {
    private class Request(val editor: InkEditor, val edit: ColorDropEdit, val pos: DropPosition, val final: Boolean)
    @Volatile private var latest: Request? = null
    private var queue: Channel<Request>? = null
    private var job: Job? = null
    private var held: InkEditor? = null
    var pointer by mutableStateOf<Offset?>(null)
        private set
    var color by mutableStateOf(black)
        private set
    var preview by mutableStateOf<ColorPreview?>(null)
        private set

    private var activeDrag: Drag? = null

    /** Pointer callbacks from an old swatch cannot move or cancel another drag. */
    inner class Drag internal constructor() {
        fun move(point: Offset, final: Boolean = false) {
            if (activeDrag === this && held == null) submit(point, final)
        }
        fun cancel() {
            if (activeDrag === this) cancelPreview()
        }
    }

    fun begin(ink: Rgba): Drag? {
        if (held != null || workspace.busy || queue != null) return null
        activeDrag = Drag()
        val requests = Channel<Request>(Channel.CONFLATED)
        queue = requests
        color = ink
        job = scope.launch {
            try {
                for (request in requests) {
                    val (action, picture) = withContext(Dispatchers.Default) {
                        val cancelled = { !isActive || latest?.edit !== request.edit }
                        if (request.final) request.edit.decide(request.pos.at, ink, cancelled) to null
                        else DropAction.None to request.edit.hint(request.pos, ink, { latest !== request || !isActive }, cancelled)
                    }
                    if (request !== latest) continue
                    if (!request.final) {
                        preview = picture.takeIf { request.edit.valid() && workspace.panes.any { it.editor === request.editor } }
                        continue
                    }
                    val editor = request.editor
                    if (editor === held && workspace.panes.any { it.editor === editor }) {
                        val command = request.edit.command(action, ink)
                        if (action == DropAction.NotClosed) editor.notice = text("colour_drop_not_closed")
                        command?.redo()
                        held = null
                        editor.end(command, cancelled = command == null, touchedPages = setOf(request.pos.frame))
                        if (command != null) editor.onFocus?.invoke()
                    }
                    break
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (requests === queue) held?.notice = text("color_drop_failed")
            } finally {
                if (requests === queue) clear()
            }
        }
        return activeDrag
    }

    private fun submit(point: Offset, final: Boolean) {
        val current = queue ?: return
        pointer = point.takeUnless { final }
        val editor = workspace.panes.firstNotNullOfOrNull { it.editor?.takeIf { model -> model.dropBounds.contains(point) } }
        val space = editor?.dropSpace
        val covered = if (space != null) (editor.sidebarCover(editor.dropBounds.width / space.density) * space.density).toFloat() else 0f
        val initial = space?.dropPosition(point, editor.dropBounds, covered)
        if (editor == null || initial == null || editor.active || editor.effectiveReadOnly || workspace.busy ||
            editor.textSurface?.composing == true || !space.writable(initial.frame)) {
            latest = null
            preview = null
            if (final) {
                if (editor != null && initial != null && !editor.active && !editor.effectiveReadOnly && !workspace.busy &&
                    (editor.session.canvas != null || editor.session.note?.pages?.getOrNull(initial.frame) != null) &&
                    !space.writable(initial.frame)) editor.notice = text("layer_locked_notice")
                cancel()
            }
            return
        }
        space.stopMomentum()
        val pos = space.dropPosition(point, editor.dropBounds, covered)
        if (pos == null || !space.writable(pos.frame)) {
            latest = null
            preview = null
            if (final) cancel()
            return
        }
        if (final && !editor.preparePanelChange()) { cancel(); return }
        val prior = latest
        val edit = if (prior != null && prior.editor === editor && prior.pos.frame == pos.frame &&
            prior.pos.copy(at = pos.at) == pos && prior.edit.valid()) prior.edit
        else {
            preview = null
            ColorDropEdit(editor, pos.frame, pos.area, space.zoom, space.density)
        }
        if (final) {
            held = editor
            editor.begin(::cancel)
            preview = null
        }
        val request = Request(editor, edit, pos, final)
        latest = request
        current.trySend(request)
    }

    fun cancelPreview() { if (held == null) cancel() }

    private fun clear() {
        activeDrag = null
        pointer = null
        preview = null
        latest = null
        queue?.close()
        queue = null
        job = null
        val editor = held
        held = null
        editor?.end(null, cancelled = true)
    }

    fun cancel() {
        val running = job
        clear()
        running?.cancel()
    }
}

/** Sliding along the bar still scrolls the tools. A drag across it carries the swatch. */
internal fun Modifier.colorSource(host: ColorTransfers?, ink: Rgba): Modifier = composed {
    if (host == null) return@composed this
    val place = remember { arrayOfNulls<LayoutCoordinates>(1) }
    onGloballyPositioned { place[0] = it }.pointerInput(host, ink) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            var drag: ColorTransfers.Drag? = null
            var dropped = false
            try {
                while (true) {
                    val event = awaitPointerEvent()
                    if (event.changes.size != 1) break
                    val change = event.changes.single().takeIf { it.id == down.id } ?: break
                    val position = place[0]?.takeIf { it.isAttached }?.localToWindow(change.position) ?: break
                    if (!change.pressed) {
                        if (drag != null && !change.isConsumed) {
                            change.consume()
                            drag.move(position, final = true)
                            dropped = true
                        }
                        break
                    }
                    if (drag == null) {
                        val delta = change.position - down.position
                        val slop = viewConfiguration.touchSlop
                        if (change.isConsumed || abs(delta.x) >= maxOf(slop, abs(delta.y))) break
                        if (abs(delta.y) <= slop) continue
                        drag = host.begin(ink) ?: break
                    }
                    change.consume()
                    drag.move(position)
                }
            } finally {
                if (!dropped) drag?.cancel()
            }
        }
    }
}

@Composable
internal fun ColorTransferOverlay(host: ColorTransfers) {
    var origin by remember { mutableStateOf(Offset.Zero) }
    Canvas(Modifier.fillMaxSize().onGloballyPositioned { origin = it.positionInWindow() }) {
        val p = host.pointer?.minus(origin) ?: return@Canvas
        host.preview?.let { preview ->
            val b = preview.screen.translate(-origin)
            val c = preview.clip.translate(-origin)
            clipRect(c.left, c.top, c.right, c.bottom) {
                drawImage(preview.image, dstOffset = IntOffset(b.left.roundToInt(), b.top.roundToInt()),
                    dstSize = IntSize(b.width.roundToInt().coerceAtLeast(1), b.height.roundToInt().coerceAtLeast(1)), alpha = 0.72f)
            }
        }
        val radius = ToolbarSize.swatch.toPx() / 2
        val center = p - Offset(0f, radius * 2)
        drawCircle(Color.Black, radius + Space.s4.toPx(), center)
        drawCircle(Color.White, radius + Space.s2.toPx(), center)
        drawCircle(Color(host.color.toArgb()), radius, center)
    }
}
