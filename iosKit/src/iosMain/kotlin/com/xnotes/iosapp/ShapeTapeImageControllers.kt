@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.xnotes.iosapp

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.xnotes.canvas.ResizeMath
import com.xnotes.canvas.Selected
import com.xnotes.canvas.ShapeInteraction
import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.history.AddItem
import com.xnotes.core.history.Command
import com.xnotes.core.history.TransformItems
import com.xnotes.core.infinite.AddCanvasItem
import com.xnotes.core.infinite.OnCanvas
import com.xnotes.core.model.*
import com.xnotes.core.shapes.PolygonDraft
import com.xnotes.core.tools.ShapeConfig
import com.xnotes.core.tools.Tool
import com.xnotes.iosapp.ui.theme.MenuSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.iosapp.ui.theme.ToolbarPalette
import com.xnotes.iosapp.ui.theme.uiShape
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.platform.ios.CgImageCodec
import com.xnotes.platform.ios.CgSurfaceFactory
import com.xnotes.storage.ios.IosStorageLocations
import kotlinx.cinterop.*
import platform.CoreGraphics.*
import platform.Foundation.NSData
import platform.Foundation.NSOperationQueue
import platform.Foundation.create
import platform.PhotosUI.PHPickerConfiguration
import platform.PhotosUI.PHPickerFilter
import platform.PhotosUI.PHPickerResult
import platform.PhotosUI.PHPickerViewController
import platform.PhotosUI.PHPickerViewControllerDelegateProtocol
import platform.UIKit.UIImage
import platform.UIKit.UIImagePNGRepresentation
import platform.UIKit.UIPasteboard
import platform.UIKit.UIViewController
import platform.UniformTypeIdentifiers.UTTypeImage
import platform.darwin.NSObject
import platform.posix.memcpy
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal fun InkEditor.shapeCandidates(page: Int, area: Rect): List<CanvasItem> {
    val canvas = session.canvas
    return canvas?.itemsIn(area)?.filter(canvas.layers::editable) ?: session.note?.pages?.getOrNull(page)?.editableItems.orEmpty()
}

internal class ShapeDrawController(
    private val editor: InkEditor,
    private val space: InkSpace,
    private val redraw: () -> Unit,
) {
    private val note = editor.session.note
    private val canvas = editor.session.canvas
    private class Draft(
        val page: Int, val layers: DrawingLayers, val config: ShapeConfig, val ink: Rgba,
        val polygon: PolygonDraft? = null,
    ) {
        val layer = layers.activeId
        val width = config.strokeWidth
    }

    private var draft: Draft? = null
    private var connector: ConnectorDraft? = null
    private var start: Pt? = null
    private var current: Pt? = null
    private var dismiss = false
    private var moved = false
    private var preset: String? = null
    val tracking get() = start != null
    var corners by mutableIntStateOf(0)
        private set
    private val control get() = editor.selection?.control
    val marking get() = !editor.effectiveReadOnly && (control?.marking == true ||
        (editor.tool == Tool.SHAPE && editor.tools.shapeConfig.connector != null))
    val hasOverlay get() = draft != null || marking

    private fun ownerLayers(page: Int) = canvas?.layers ?: note?.pages?.getOrNull(page)?.layers
    private fun Draft.writable() = !editor.effectiveReadOnly && space.hasPage(page) && space.writable(page) &&
        ownerLayers(page) === layers && layers.writable && layers.activeId == layer

    private fun near(page: Int, at: Pt) = editor.shapeCandidates(page, Rect(at.x, at.y, 0.0, 0.0).outset(space.controlReach))

    fun syncTool() {
        val next = editor.tools.shapeConfig.preset.takeIf { editor.tool == Tool.SHAPE }
        if (next == preset) return
        preset = next
        if (!editor.active && !editor.tools.shapeConfig.placesCorners) finishPolygonDraft()
        redraw()
    }

    fun begin(contentPt: Pt, cancel: () -> Unit): Boolean {
        if (editor.effectiveReadOnly || editor.active) return false
        space.stopMomentum()
        val config = editor.tools.shapeConfig
        val page = space.pageAt(contentPt)
        if (draft != null && (page != draft?.page || !config.placesCorners)) finishPolygonDraft()
        val selection = editor.selection
        dismiss = !selection?.members.isNullOrEmpty()
        if (dismiss) selection?.clear()
        if (page == null) return false
        val owner = ownerLayers(page) ?: return false
        if (!owner.writable || !space.writable(page)) return false
        val local = space.toPage(page, contentPt)
        val d = draft ?: Draft(page, owner, config, editor.tools.ink(editor.dark),
            if (!dismiss && config.placesCorners) PolygonDraft() else null)
        if (!d.writable()) { clearDraft(); return false }
        if (!dismiss && config.connector != null) {
            connector = ConnectorDraft.startAt(local, near(page, local), space.controlReach) {
                config.startConnector(it, d.ink, d.width)
            } ?: return false
        }
        draft = d
        start = local
        current = local
        moved = false
        editor.begin {
            cancel()
            if (tracking) this.cancel()
        }
        redraw()
        return true
    }

    fun move(contentPt: Pt) {
        val d = draft ?: return
        val first = start ?: return
        if (!d.writable()) return
        val at = space.toPage(d.page, contentPt)
        if (at == current) return
        current = at
        if (first.distanceTo(at) * space.zoom >= ShapeInteraction.DRAG_SLOP) moved = true
        connector?.let { line ->
            val area = Glue.routeArea(line.connector.start.at, at, space.routeMargin)
            line.drag(at, editor.shapeCandidates(d.page, area), space.controlReach, space.routeMargin)
        }
        redraw()
    }

    fun finish(cancelled: Boolean, time: Long = (platform.Foundation.NSProcessInfo.processInfo.systemUptime * 1000).toLong()) {
        val d = draft ?: return
        val first = start ?: return
        val last = current ?: first
        val line = connector
        val polygon = d.polygon
        val abort = cancelled || !d.writable()
        val item = when {
            abort -> null
            dismiss -> {
                if (!moved && !d.config.placesCorners) tap(d.page, first)
                null
            }
            polygon != null -> when (polygon.tap(last, time, space.controlReach, ShapeInteraction.DOUBLE_TAP_MS)) {
                PolygonDraft.Outcome.CONTINUE -> null
                PolygonDraft.Outcome.OPEN -> d.polygonShape(false)
                PolygonDraft.Outcome.CLOSED -> d.polygonShape(true)
            }
            line != null -> if (moved && line.worthKeeping(ShapeInteraction.MIN_DRAG)) line.connector else {
                tap(d.page, first)
                null
            }
            else -> d.shape(first, last).takeIf { it.start.distanceTo(it.end) > ShapeInteraction.MIN_DRAG }
                ?: run { tap(d.page, first); null }
        }
        start = null
        current = null
        if (polygon == null || item != null || polygon.points.isEmpty() || !d.writable()) clearDraft()
        else corners = polygon.points.size
        val command = item?.let { add(d, it, select = true) }
        editor.end(command, abort)
        redraw()
    }

    fun cancel() = finish(cancelled = true)

    private fun clearDraft() {
        draft = null
        connector = null
        corners = 0
    }

    /** Between taps there is no live pointer. Settle only the corners already released. */
    fun finishPolygonDraft() {
        val d = draft ?: return
        if (tracking || d.polygon == null) return
        clearDraft()
        if (d.writable() && d.polygon.points.size >= 2) {
            editor.recordPolygon(add(d, d.polygonShape(false), select = false))
        }
        redraw()
    }

    private fun add(d: Draft, item: CanvasItem, select: Boolean): Command {
        d.layers.adopt(item)
        editor.audio.stamp(item)
        val cmd = canvas?.let { AddCanvasItem(it, item) } ?: AddItem(note!!.pages[d.page], item)
        cmd.redo()
        if (select) selectItem(d.page, item)
        return cmd
    }

    private fun selectItem(page: Int, item: CanvasItem) {
        editor.mapSession?.controller?.clearSelection()
        editor.selection?.select(listOf(Selected(page, item)))
    }

    private fun tap(page: Int, at: Pt) {
        val hit = ShapeInteraction.pick(near(page, at), at, ShapeInteraction.OUTLINE_GRAB / space.zoom,
            ShapeInteraction.TAPE_TAP_REACH / space.zoom) ?: return
        if (hit is TapeItem) {
            hit.peeled = !hit.peeled
            canvas?.itemChanged(hit)
            editor.invalidate?.invoke()
        } else selectItem(page, hit)
    }

    private fun Draft.shape(first: Pt, last: Pt): ShapeItem {
        val item = config.startShape(first, ink, width)
        val (a, b) = ResizeMath.drawnFrame(item, first, last, config.perfect, config.fromCentre)
        item.start = a
        item.end = b
        config.followDrag(item)
        return item
    }

    private fun Draft.polygonShape(closed: Boolean) = config.placedShape(checkNotNull(polygon).points, closed, ink, width)

    internal fun preview(): CanvasItem? {
        val d = draft ?: return null
        if (dismiss || !d.writable()) return null
        connector?.let { return it.connector }
        d.polygon?.let {
            val points = it.preview(current)
            return if (points.size < 2) null else d.config.placedShape(points, false, d.ink, d.width)
        }
        return d.shape(start ?: return null, current ?: return null)
    }

    internal fun hot(hover: Pt?): List<Pt> {
        if (!marking) return emptyList()
        control?.let { return listOfNotNull(it.hot) }
        val page = draft?.page
        if (page != null) {
            val line = connector ?: return emptyList()
            return listOfNotNull(line.connector.start.takeIf { it.glued }?.at, line.hot?.point?.at)
                .map { space.fromPage(page, it) }
        }
        if (hover == null || editor.active) return emptyList()
        val index = space.pageAt(hover) ?: return emptyList()
        val local = space.toPage(index, hover)
        val hit = Glue.nearest(near(index, local), local, space.controlReach) ?: return emptyList()
        return listOf(space.fromPage(index, hit.point.at))
    }

    internal fun marks(page: Int, viewport: Rect, limit: Int): List<Pt> {
        if (!marking || limit <= 0) return emptyList()
        val drawing = connector?.connector ?: control?.joint?.connector
        val points = mutableListOf<Pt>()
        for (item in editor.shapeCandidates(page, viewport)) {
            if (item === drawing) continue
            for (cp in Glue.points(item)) {
                val p = space.fromPage(page, cp.at)
                if (viewport.contains(p)) points += p
                if (points.size >= limit) return points
            }
        }
        return points
    }

    fun drawOverlay(context: CGContextRef) {
        val page = draft?.page ?: return
        val item = preview() ?: return
        val rawBox = item.paintBounds().outset(8.0)
        val screenTopLeft = (space.fromPage(page, rawBox.topLeft) - space.origin) * space.zoom
        val screenW = (rawBox.w * space.zoom).coerceAtLeast(1.0)
        val screenH = (rawBox.h * space.zoom).coerceAtLeast(1.0)
        val scale = space.density.coerceAtLeast(1.0)
        val pxW = (screenW * scale).roundToInt().coerceIn(1, 2048)
        val pxH = (screenH * scale).roundToInt().coerceIn(1, 2048)
        val surface = CgSurfaceFactory.create(pxW, pxH, scale)
        try {
            surface.fill(Rgba(0, 0, 0, 0))
            surface.withRenderer(space.night(page)) { r ->
                val sx = pxW / rawBox.w
                val sy = pxH / rawBox.h
                r.scale(sx, sy)
                r.translate(-rawBox.x, -rawBox.y)
                item.paint(r)
            }
            val cgImg = surface.image().CGImage ?: return
            CGContextSaveGState(context)
            CGContextTranslateCTM(context, screenTopLeft.x, screenTopLeft.y + screenH)
            CGContextScaleCTM(context, 1.0, -1.0)
            CGContextDrawImage(context, CGRectMake(0.0, 0.0, screenW, screenH), cgImg)
            CGContextRestoreGState(context)
        } finally {
            surface.recycle()
        }
    }
}

/**
 * Interactive controller for laying and peeling study-review tape (`Tool.TAPE`) on both paged
 * notes and infinite canvases.
 */
internal class TapeDrawController(
    private val editor: InkEditor,
    private val space: InkSpace,
    private val redraw: () -> Unit,
) {
    private var pageIndex: Int? = null
    private val points = mutableListOf<Pt>()
    val tracking: Boolean get() = pageIndex != null

    fun begin(contentPt: Pt, cancel: () -> Unit): Boolean {
        if (editor.effectiveReadOnly || editor.active) return false
        val page = space.pageAt(contentPt) ?: return false
        if (!space.writable(page)) return false
        val local = space.toPage(page, contentPt)
        pageIndex = page
        points.clear()
        points.add(local)
        points.add(local)
        editor.begin(cancel)
        redraw()
        return true
    }

    fun move(contentPt: Pt) {
        val page = pageIndex ?: return
        val local = space.toPage(page, contentPt)
        if (editor.tools.tapeMode == TapeMode.FREEHAND) {
            if (points.last().distanceTo(local) * space.zoom >= 3.0) points.add(local)
        } else {
            points[1] = local
        }
        redraw()
    }

    fun finish(cancelled: Boolean) {
        val page = pageIndex
        val captured = points.toList()
        pageIndex = null
        points.clear()
        redraw()
        if (page == null || captured.size < 2) return
        val span = captured.first().distanceTo(captured.last()) * space.zoom
        if (!cancelled && span < 6.0) {
            // Short tap in Tape tool toggles peeling on an existing tape underneath.
            val tapContent = space.fromPage(page, captured.first())
            editor.end(null, cancelled = false)
            toggleTapeAt(tapContent)
            return
        }
        val cmd: Command? = if (cancelled) null else {
            val item = buildPreviewTape(captured)
            val note = editor.session.note
            val canvas = editor.session.canvas
            when {
                note != null -> {
                    val targetPage = note.pages.getOrNull(page)
                    if (targetPage != null && targetPage.layers.writable) {
                        targetPage.layers.adopt(item)
                        editor.audio.stamp(item)
                        AddItem(targetPage, item).also { it.redo() }
                    } else null
                }
                canvas != null && canvas.layers.writable -> {
                    canvas.layers.adopt(item)
                    editor.audio.stamp(item)
                    AddCanvasItem(canvas, item).also { it.redo() }
                }
                else -> null
            }
        }
        editor.end(cmd, cancelled)
    }

    fun cancel() {
        if (!tracking) return
        finish(cancelled = true)
    }

    /** Toggles peeled/covered view state on the topmost tape at [contentPt]. Returns true if hit. */
    fun toggleTapeAt(contentPt: Pt): Boolean {
        val page = space.pageAt(contentPt) ?: return false
        val local = space.toPage(page, contentPt)
        val note = editor.session.note
        val canvas = editor.session.canvas
        val visibleItems: List<CanvasItem> = when {
            note != null -> note.pages.getOrNull(page)?.visibleItems.orEmpty()
            canvas != null -> canvas.layers.ordered(canvas.items).filter { canvas.layers.visible(it) }
            else -> emptyList()
        }
        val reach = 8.0 / space.zoom
        val hit = visibleItems.asReversed().firstOrNull { it is TapeItem && it.under(local, reach) } as? TapeItem ?: return false
        hit.peeled = !hit.peeled
        canvas?.itemChanged(hit)
        editor.invalidate?.invoke()
        return true
    }

    private fun buildPreviewTape(pts: List<Pt>): TapeItem {
        val cfg = editor.tools.config(Tool.TAPE, editor.dark)
        val width = if (cfg.scale) cfg.baseWidth else cfg.baseWidth / space.zoom.coerceAtLeast(1e-6)
        val shape = when (cfg.tapeMode) {
            TapeMode.RECTANGLE -> {
                val a = pts.first()
                val b = pts.last()
                val rect = Rect.fromPoints(a, b)
                val midY = rect.centerY
                val h = rect.h.coerceAtLeast(TapeItem.MIN_WIDTH)
                TapeShape(TapeMode.RECTANGLE, listOf(Pt(rect.left, midY), Pt(rect.right, midY)), h)
            }
            TapeMode.STRAIGHT -> TapeShape(TapeMode.STRAIGHT, listOf(pts.first(), pts.last()), width)
            TapeMode.FREEHAND -> TapeShape(TapeMode.FREEHAND, pts, width)
        }
        return TapeItem(shape, cfg.rgba, cfg.tapePattern)
    }

    fun drawOverlay(context: CGContextRef) {
        val page = pageIndex ?: return
        if (points.size < 2) return
        val item = buildPreviewTape(points)
        val rawBox = item.bounds().outset(8.0)
        if (rawBox.w <= 0.0 || rawBox.h <= 0.0) return
        val screenTopLeft = (space.fromPage(page, rawBox.topLeft) - space.origin) * space.zoom
        val screenW = (rawBox.w * space.zoom).coerceAtLeast(1.0)
        val screenH = (rawBox.h * space.zoom).coerceAtLeast(1.0)
        val scale = space.density.coerceAtLeast(1.0)
        val pxW = (screenW * scale).roundToInt().coerceIn(1, 2048)
        val pxH = (screenH * scale).roundToInt().coerceIn(1, 2048)
        val surface = CgSurfaceFactory.create(pxW, pxH, scale)
        try {
            surface.fill(Rgba(0, 0, 0, 0))
            surface.withRenderer(false) { r ->
                r.scale(pxW / rawBox.w, pxH / rawBox.h)
                r.translate(-rawBox.x, -rawBox.y)
                item.paint(r)
            }
            val cgImg = surface.image().CGImage ?: return
            CGContextSaveGState(context)
            CGContextTranslateCTM(context, screenTopLeft.x, screenTopLeft.y + screenH)
            CGContextScaleCTM(context, 1.0, -1.0)
            CGContextDrawImage(context, CGRectMake(0.0, 0.0, screenW, screenH), cgImg)
            CGContextRestoreGState(context)
        } finally {
            surface.recycle()
        }
    }
}

/**
 * Inserts photos from the system Photo Library (`PHPickerViewController`, no permission required)
 * or clipboard (`UIPasteboard`) into the active writable layer of a paged note or canvas.
 */
internal object IosImageInserter {
    private var activeDelegate: PickerDelegate? = null

    /** [several] lets more than one be picked; [onPicked] then runs for each. */
    fun presentPhotoPicker(presenter: UIViewController, several: Boolean = false, onPicked: (ByteArray?) -> Unit) {
        val config = PHPickerConfiguration().apply {
            selectionLimit = if (several) 0 else 1
            filter = PHPickerFilter.imagesFilter
        }
        val picker = PHPickerViewController(configuration = config)
        val delegate = PickerDelegate({ activeDelegate = null }, onPicked)
        activeDelegate = delegate
        picker.delegate = delegate
        presenter.presentViewController(picker, animated = true, completion = null)
    }

    fun clipboardImagePng(): ByteArray? {
        val image = UIPasteboard.generalPasteboard.image ?: return null
        val data = UIImagePNGRepresentation(image) ?: return null
        return data.toByteArray()
    }

    /** Inserts encoded image bytes onto the current page (or canvas center) as an undoable ImageItem. */
    fun insert(editor: InkEditor, bytes: ByteArray, placement: ScreenshotPlacement? = null): Boolean {
        if (editor.effectiveReadOnly || editor.active) return false
        val target = placement?.page ?: editor.panels.page
        if (editor.session.note != null && target !in editor.session.note!!.pages) return false
        if ((target?.layers ?: editor.session.canvas?.layers)?.writable != true) {
            editor.notice = text("layer_locked_notice")
            return false
        }
        val dir = IosStorageLocations.cache / "inserted-images"
        KFiles.system.createDirectories(dir)
        val file = dir / "${Uuids.random()}.png"
        KFiles.system.write(file) { write(bytes) }
        val probed = CgImageCodec.probeFile(file.toString())
        if (probed == null || probed.width <= 0 || probed.height <= 0) {
            runCatching { KFiles.system.delete(file) }
            return false
        }
        val data = ImageData(file, probed.width, probed.height)
        val aspect = probed.width.toDouble() / probed.height.toDouble()

        val note = editor.session.note
        val canvas = editor.session.canvas
        return when {
            note != null -> {
                val page = checkNotNull(target)
                val maxW = page.width * 0.52
                val maxH = page.height * 0.45
                var w = min(probed.width.toDouble(), maxW)
                var h = w / aspect
                if (h > maxH) { h = maxH; w = h * aspect }
                val rect = Rect((page.width - w) / 2.0, (page.height - h) / 2.0, w, h)
                val item = ImageItem(data, placement?.rect ?: rect)
                page.layers.adopt(item)
                editor.audio.stamp(item)
                editor.editPanel { AddItem(page, item).also { it.redo() } }
            }
            canvas != null -> {
                val maxSide = 420.0
                var w = min(probed.width.toDouble(), maxSide)
                var h = w / aspect
                if (h > maxSide) { h = maxSide; w = h * aspect }
                val vp = editor.liveCanvasView
                val cx = if (vp != null) vp.originX + 260.0 / vp.scale.coerceAtLeast(0.1) else 0.0
                val cy = if (vp != null) vp.originY + 220.0 / vp.scale.coerceAtLeast(0.1) else 0.0
                val rect = Rect(cx - w / 2.0, cy - h / 2.0, w, h)
                val item = ImageItem(data, placement?.rect ?: rect)
                canvas.layers.adopt(item)
                editor.audio.stamp(item)
                editor.editPanel { AddCanvasItem(canvas, item).also { it.redo() } }
            }
            else -> false
        }
    }

    private class PickerDelegate(private val closed: () -> Unit, private val onResult: (ByteArray?) -> Unit) : NSObject(), PHPickerViewControllerDelegateProtocol {
        override fun picker(picker: PHPickerViewController, didFinishPicking: List<*>) {
            picker.dismissViewControllerAnimated(true, completion = null)
            closed()
            didFinishPicking.forEach { receive((it as? PHPickerResult)?.itemProvider) }
        }

        private fun receive(provider: platform.Foundation.NSItemProvider?) {
            if (provider == null || !provider.hasItemConformingToTypeIdentifier(UTTypeImage.identifier)) {
                onResult(null)
                return
            }
            provider.loadDataRepresentationForTypeIdentifier(UTTypeImage.identifier) { data, _ ->
                val bytes = data?.let { raw -> (UIImage.imageWithData(raw)?.let(::stored) ?: raw).toByteArray() }
                NSOperationQueue.mainQueue.addOperationWithBlock { onResult(bytes) }
            }
        }
    }
}

/** A picture as a note keeps it: upright, and as JPEG unless it has see-through parts to keep. */
internal fun stored(image: UIImage): NSData? {
    val upright = image.upright()
    val solid = platform.CoreGraphics.CGImageGetAlphaInfo(upright.CGImage).let {
        it == platform.CoreGraphics.CGImageAlphaInfo.kCGImageAlphaNone || it == platform.CoreGraphics.CGImageAlphaInfo.kCGImageAlphaNoneSkipLast ||
            it == platform.CoreGraphics.CGImageAlphaInfo.kCGImageAlphaNoneSkipFirst
    }
    return if (solid) platform.UIKit.UIImageJPEGRepresentation(upright, 0.92) else UIImagePNGRepresentation(upright)
}

internal fun ByteArray.toNSData(): NSData = usePinned {
    NSData.create(bytes = if (isEmpty()) null else it.addressOf(0), length = size.convert())
}

internal fun NSData.toByteArray(): ByteArray {
    val size = length.toInt()
    if (size <= 0) return ByteArray(0)
    val out = ByteArray(size)
    out.usePinned { pinned ->
        memcpy(pinned.addressOf(0), bytes, length)
    }
    return out
}

/**
 * Monochrome crop dialog for a selected [ImageItem]. Adjusts the normalized [ImageItem.part]
 * rectangle and resizes [ImageItem.rect] proportionally in one undo step.
 */
@Composable
internal fun ImageCropDialog(
    editor: InkEditor,
    item: ImageItem,
    palette: ToolbarPalette,
    onDismiss: () -> Unit,
) {
    val initial = item.part ?: Rect(0.0, 0.0, 1.0, 1.0)
    var left by remember(item) { mutableDoubleStateOf(initial.left) }
    var top by remember(item) { mutableDoubleStateOf(initial.top) }
    var right by remember(item) { mutableDoubleStateOf(1.0 - initial.right) }
    var bottom by remember(item) { mutableDoubleStateOf(1.0 - initial.bottom) }

    val style = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge)
    val shape = uiShape(MenuSize.corner)

    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.widthIn(min = 280.dp, max = 360.dp)
                .clip(shape).background(palette.menu).border(MenuSize.hairline, palette.border, shape)
                .padding(Space.s16),
            verticalArrangement = Arrangement.spacedBy(Space.s8),
        ) {
            BasicText(text("crop_image"), style = style.copy(fontSize = TextSize.title, fontWeight = FontWeight.SemiBold))
            BasicText(text("crop_image_hint"), style = style.copy(color = palette.secondary, fontSize = TextSize.body))
            PercentSlider(text("edge_left"), (left * 100.0).roundToInt().toDouble(), 0, 45, palette, style) {
                left = (it / 100.0).coerceIn(0.0, (0.9 - right).coerceAtLeast(0.0))
            }
            PercentSlider(text("edge_top"), (top * 100.0).roundToInt().toDouble(), 0, 45, palette, style) {
                top = (it / 100.0).coerceIn(0.0, (0.9 - bottom).coerceAtLeast(0.0))
            }
            PercentSlider(text("edge_right"), (right * 100.0).roundToInt().toDouble(), 0, 45, palette, style) {
                right = (it / 100.0).coerceIn(0.0, (0.9 - left).coerceAtLeast(0.0))
            }
            PercentSlider(text("edge_bottom"), (bottom * 100.0).roundToInt().toDouble(), 0, 45, palette, style) {
                bottom = (it / 100.0).coerceIn(0.0, (0.9 - top).coerceAtLeast(0.0))
            }
            Row(Modifier.fillMaxWidth().padding(top = Space.s8), horizontalArrangement = Arrangement.spacedBy(Space.s8, Alignment.End)) {
                CropButton(text("reset_crop"), false, palette, style) {
                    left = 0.0; top = 0.0; right = 0.0; bottom = 0.0
                }
                CropButton(text("cancel"), false, palette, style, onDismiss)
                CropButton(text("apply"), true, palette, style) {
                    applyImageCrop(editor, item, left, top, 1.0 - right, 1.0 - bottom)
                    onDismiss()
                }
            }
        }
    }
}

@Composable
private fun CropButton(label: String, primary: Boolean, palette: ToolbarPalette, style: TextStyle, onClick: () -> Unit) {
    val shape = uiShape(Space.s8)
    Box(
        Modifier.heightIn(min = MinTouchTarget).clip(shape)
            .background(if (primary) palette.selectionBackground else palette.fill)
            .border(MenuSize.hairline, if (primary) palette.selectionBackground else palette.border, shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = Space.s12),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(label, style = style.copy(color = if (primary) palette.selectionForeground else palette.text, fontWeight = FontWeight.Medium))
    }
}

internal fun applyImageCrop(
    editor: InkEditor,
    item: ImageItem,
    left: Double,
    top: Double,
    right: Double,
    bottom: Double,
) {
    val cleanLeft = left.coerceIn(0.0, 0.9)
    val cleanTop = top.coerceIn(0.0, 0.9)
    val cleanRight = right.coerceIn(cleanLeft + 0.1, 1.0)
    val cleanBottom = bottom.coerceIn(cleanTop + 0.1, 1.0)
    val nextPart = if (cleanLeft <= 0.001 && cleanTop <= 0.001 && cleanRight >= 0.999 && cleanBottom >= 0.999) null
    else Rect(cleanLeft, cleanTop, cleanRight - cleanLeft, cleanBottom - cleanTop)
    val oldPart = item.part ?: Rect(0.0, 0.0, 1.0, 1.0)
    val newPart = nextPart ?: Rect(0.0, 0.0, 1.0, 1.0)
    val fullW = if (oldPart.w > 1e-6) item.rect.w / oldPart.w else item.rect.w
    val fullH = if (oldPart.h > 1e-6) item.rect.h / oldPart.h else item.rect.h
    val fullLeft = item.rect.x - oldPart.left * fullW
    val fullTop = item.rect.y - oldPart.top * fullH
    val nextRect = Rect(
        fullLeft + newPart.left * fullW,
        fullTop + newPart.top * fullH,
        newPart.w * fullW,
        newPart.h * fullH,
    )
    val before = item.snapshotGeometry()
    editor.editPanel {
        item.part = nextPart
        item.rect = nextRect
        editor.session.canvas?.itemChanged(item)
        val after = item.snapshotGeometry()
        val change = TransformItems(listOf(item), listOf(before), listOf(after))
        editor.session.canvas?.let { OnCanvas(it, change, listOf(item)) } ?: change
    }
}
