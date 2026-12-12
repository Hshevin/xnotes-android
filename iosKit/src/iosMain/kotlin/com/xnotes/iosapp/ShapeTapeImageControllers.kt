@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.xnotes.iosapp

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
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
import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.history.AddItem
import com.xnotes.core.history.Command
import com.xnotes.core.history.TransformItems
import com.xnotes.core.infinite.AddCanvasItem
import com.xnotes.core.infinite.OnCanvas
import com.xnotes.core.model.*
import com.xnotes.core.shapes.ShapeKind
import com.xnotes.core.tools.Tool
import com.xnotes.iosapp.ui.theme.MenuSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.iosapp.ui.theme.ToolbarPalette
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.platform.ios.CgImageCodec
import com.xnotes.platform.ios.CgSurfaceFactory
import com.xnotes.storage.ios.IosStorageLocations
import kotlinx.cinterop.*
import platform.CoreGraphics.*
import platform.Foundation.NSData
import platform.Foundation.NSOperationQueue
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
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * Interactive controller for drawing geometric shapes (`Tool.SHAPE`) on both paged notes and
 * infinite canvases. Shows a live preview while dragging and commits a single undoable item.
 */
internal class ShapeDrawController(
    private val editor: InkEditor,
    private val space: InkSpace,
    private val redraw: () -> Unit,
) {
    private var pageIndex: Int? = null
    private var startLocal: Pt? = null
    private var currentLocal: Pt? = null
    val tracking: Boolean get() = startLocal != null

    fun begin(contentPt: Pt, cancel: () -> Unit): Boolean {
        if (editor.effectiveReadOnly || editor.active) return false
        val page = space.pageAt(contentPt) ?: return false
        if (!space.writable(page)) return false
        val local = space.toPage(page, contentPt)
        pageIndex = page
        startLocal = local
        currentLocal = local
        editor.begin(cancel)
        redraw()
        return true
    }

    fun move(contentPt: Pt) {
        val page = pageIndex ?: return
        currentLocal = space.toPage(page, contentPt)
        redraw()
    }

    fun finish(cancelled: Boolean) {
        val page = pageIndex
        val s = startLocal
        val e = currentLocal
        pageIndex = null
        startLocal = null
        currentLocal = null
        redraw()
        if (page == null || s == null || e == null) return
        val cmd: Command? = if (cancelled || s.distanceTo(e) * space.zoom < 4.0) null else {
            val item = buildPreviewShape(s, e)
            val note = editor.session.note
            val canvas = editor.session.canvas
            when {
                note != null -> {
                    val targetPage = note.pages.getOrNull(page)
                    if (targetPage != null && targetPage.layers.writable) {
                        targetPage.layers.adopt(item)
                        AddItem(targetPage, item).also { it.redo() }
                    } else null
                }
                canvas != null && canvas.layers.writable -> {
                    canvas.layers.adopt(item)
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

    private fun buildPreviewShape(start: Pt, end: Pt): ShapeItem {
        val kind = editor.tools.shapeKind
        val adjustedEnd = if (kind == ShapeKind.CIRCLE) {
            val dx = end.x - start.x
            val dy = end.y - start.y
            val side = max(abs(dx), abs(dy))
            Pt(start.x + (if (dx == 0.0) 1.0 else sign(dx)) * side, start.y + (if (dy == 0.0) 1.0 else sign(dy)) * side)
        } else end
        val ink = editor.tools.ink(editor.dark)
        val fill = if (editor.tools.shapeFilled && kind != ShapeKind.LINE && kind != ShapeKind.ARROW) ink.withAlpha(64) else null
        return ShapeItem(
            shape = kind,
            start = start,
            end = adjustedEnd,
            strokeRgba = ink,
            strokeWidth = editor.tools.shapeWidth,
            fillRgba = fill,
            neon = editor.tools.neon,
            dashed = editor.tools.shapeDashed,
        )
    }

    fun drawOverlay(context: CGContextRef) {
        val page = pageIndex ?: return
        val s = startLocal ?: return
        val e = currentLocal ?: return
        val item = buildPreviewShape(s, e)
        val rawBox = item.bounds().outset(item.strokeWidth + 8.0)
        val screenTopLeft = (space.fromPage(page, rawBox.topLeft) - space.origin) * space.zoom
        val screenW = (rawBox.w * space.zoom).coerceAtLeast(1.0)
        val screenH = (rawBox.h * space.zoom).coerceAtLeast(1.0)
        val scale = space.density.coerceAtLeast(1.0)
        val pxW = (screenW * scale).roundToInt().coerceIn(1, 2048)
        val pxH = (screenH * scale).roundToInt().coerceIn(1, 2048)
        val surface = CgSurfaceFactory.create(pxW, pxH, scale)
        try {
            surface.fill(Rgba(0, 0, 0, 0))
            val r = surface.renderer(nightInk = space.night(page))
            val sx = pxW / rawBox.w
            val sy = pxH / rawBox.h
            r.scale(sx, sy)
            r.translate(-rawBox.x, -rawBox.y)
            item.paint(r)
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
                        AddItem(targetPage, item).also { it.redo() }
                    } else null
                }
                canvas != null && canvas.layers.writable -> {
                    canvas.layers.adopt(item)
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
        val mode = editor.tools.tapeMode
        val width = editor.tools.width(Tool.TAPE)
        val shape = when (mode) {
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
        return TapeItem(shape, editor.tools.ink(editor.dark), editor.tools.tapePattern)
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
            val r = surface.renderer(nightInk = false)
            r.scale(pxW / rawBox.w, pxH / rawBox.h)
            r.translate(-rawBox.x, -rawBox.y)
            item.paint(r)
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

    fun presentPhotoPicker(presenter: UIViewController, onPicked: (ByteArray?) -> Unit) {
        val config = PHPickerConfiguration().apply {
            selectionLimit = 1
            filter = PHPickerFilter.imagesFilter
        }
        val picker = PHPickerViewController(configuration = config)
        val delegate = PickerDelegate { bytes ->
            activeDelegate = null
            onPicked(bytes)
        }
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
    fun insert(editor: InkEditor, bytes: ByteArray): Boolean {
        if (editor.effectiveReadOnly || editor.active) return false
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
                val page = editor.panels.page?.takeIf(note.pages::contains) ?: note.pages.firstOrNull() ?: return false
                if (!page.layers.writable) {
                    editor.notice = text("layer_locked_notice")
                    return false
                }
                val maxW = page.width * 0.52
                val maxH = page.height * 0.45
                var w = min(probed.width.toDouble(), maxW)
                var h = w / aspect
                if (h > maxH) { h = maxH; w = h * aspect }
                val rect = Rect((page.width - w) / 2.0, (page.height - h) / 2.0, w, h)
                val item = ImageItem(data, rect)
                page.layers.adopt(item)
                editor.editPanel { AddItem(page, item).also { it.redo() } }
            }
            canvas != null -> {
                if (!canvas.layers.writable) {
                    editor.notice = text("layer_locked_notice")
                    return false
                }
                val maxSide = 420.0
                var w = min(probed.width.toDouble(), maxSide)
                var h = w / aspect
                if (h > maxSide) { h = maxSide; w = h * aspect }
                val vp = editor.liveCanvasView
                val cx = if (vp != null) vp.originX + 260.0 / vp.scale.coerceAtLeast(0.1) else 0.0
                val cy = if (vp != null) vp.originY + 220.0 / vp.scale.coerceAtLeast(0.1) else 0.0
                val rect = Rect(cx - w / 2.0, cy - h / 2.0, w, h)
                val item = ImageItem(data, rect)
                canvas.layers.adopt(item)
                editor.editPanel { AddCanvasItem(canvas, item).also { it.redo() } }
            }
            else -> false
        }
    }

    private class PickerDelegate(private val onResult: (ByteArray?) -> Unit) : NSObject(), PHPickerViewControllerDelegateProtocol {
        override fun picker(picker: PHPickerViewController, didFinishPicking: List<*>) {
            picker.dismissViewControllerAnimated(true, completion = null)
            val result = didFinishPicking.firstOrNull() as? PHPickerResult
            val provider = result?.itemProvider
            if (provider == null || !provider.hasItemConformingToTypeIdentifier(UTTypeImage.identifier)) {
                onResult(null)
                return
            }
            provider.loadDataRepresentationForTypeIdentifier(UTTypeImage.identifier) { data, _ ->
                val bytes = data?.let { raw ->
                    val img = UIImage.imageWithData(raw)
                    val normalized = img?.let { UIImagePNGRepresentation(it) } ?: raw
                    normalized.toByteArray()
                }
                NSOperationQueue.mainQueue.addOperationWithBlock { onResult(bytes) }
            }
        }
    }
}

private fun NSData.toByteArray(): ByteArray {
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
    val shape = RoundedCornerShape(MenuSize.corner)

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
    val shape = RoundedCornerShape(Space.s8)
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
