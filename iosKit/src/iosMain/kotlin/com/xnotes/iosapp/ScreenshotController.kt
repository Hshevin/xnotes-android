@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.xnotes.iosapp

import androidx.compose.foundation.Image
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
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.uikit.LocalUIViewController
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.MenuSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.iosapp.ui.theme.ToolbarPalette
import com.xnotes.iosapp.ui.theme.ToolbarSize
import kotlinx.cinterop.*
import platform.CoreGraphics.*
import platform.Foundation.NSData
import platform.Foundation.base64EncodedStringWithOptions
import platform.UIKit.*
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Captures [view] (optionally cropped to [cropRect] in [view]'s bounds) as a PNG UIImage + base64 string. */
internal fun captureViewAsPng(
    view: UIView,
    cropRect: Rect? = null,
    maxEdgePx: Int = 1568,
): Pair<UIImage, String>? {
    val fullW = view.bounds.useContents { size.width }
    val fullH = view.bounds.useContents { size.height }
    if (fullW <= 1.0 || fullH <= 1.0) return null
    val crop = cropRect?.let { r ->
        val left = r.left.coerceIn(0.0, fullW)
        val top = r.top.coerceIn(0.0, fullH)
        val right = r.right.coerceIn(left, fullW)
        val bottom = r.bottom.coerceIn(top, fullH)
        Rect(left, top, right - left, bottom - top)
    } ?: Rect(0.0, 0.0, fullW, fullH)
    if (crop.w < 4.0 || crop.h < 4.0) return null

    val screenScale = (view.window?.screen?.scale ?: 2.0).coerceIn(1.0, 3.0)
    val maxPt = max(crop.w, crop.h)
    val renderScale = min(screenScale, maxEdgePx.toDouble() / maxPt).coerceAtLeast(0.5)
    val format = UIGraphicsImageRendererFormat.defaultFormat().apply {
        scale = renderScale
        opaque = true
    }
    val renderer = UIGraphicsImageRenderer(size = CGSizeMake(crop.w, crop.h), format = format)
    val image = renderer.imageWithActions {
        view.drawViewHierarchyInRect(
            CGRectMake(-crop.x, -crop.y, fullW, fullH),
            afterScreenUpdates = false,
        )
    }
    val data: NSData = UIImagePNGRepresentation(image) ?: return null
    val base64 = data.base64EncodedStringWithOptions(0u)
    if (base64.isEmpty()) return null
    return image to base64
}

internal data class ScreenshotPlacement(val page: com.xnotes.core.model.Page?, val rect: Rect)

internal fun besideCapture(rect: Rect, paper: Rect?): Rect {
    val gap = Space.s24.value.toDouble()
    if (paper == null) return rect.copy(x = rect.right + gap)
    val scale = minOf(1.0, paper.w * 0.9 / rect.w, paper.h * 0.9 / rect.h)
    val w = rect.w * scale
    val h = rect.h * scale
    val x = when {
        rect.right + gap + w <= paper.right -> rect.right + gap
        rect.left - gap - w >= paper.left -> rect.left - gap - w
        else -> rect.left
    }
    val y = when {
        x != rect.left -> rect.top
        rect.bottom + gap + h <= paper.bottom -> rect.bottom + gap
        else -> rect.top - gap - h
    }
    return Rect(x.coerceIn(paper.left, paper.right - w), y.coerceIn(paper.top, paper.bottom - h), w, h)
}

/** Drag-to-capture region tool for notes, PDFs, and infinite canvases, aligned with Android's scissors flow. */
internal class ScreenshotController(
    private val editor: InkEditor,
    private val space: InkSpace,
    private val hostView: () -> UIView?,
    private val onChanged: () -> Unit,
) {
    var tracking by mutableStateOf(false); private set
    var selectionRect by mutableStateOf<Rect?>(null); private set
    var capturedImage by mutableStateOf<UIImage?>(null); private set
    var capturedBase64 by mutableStateOf<String?>(null); private set

    private var placement: ScreenshotPlacement? = null
    private var startPt: Pt? = null
    private var endPt: Pt? = null

    fun begin(viewPt: Pt, cancelPointer: () -> Unit) {
        clear()
        startPt = viewPt
        endPt = viewPt
        tracking = true
        selectionRect = Rect(viewPt.x, viewPt.y, 0.0, 0.0)
        editor.begin(cancelPointer)
        onChanged()
    }

    fun move(viewPt: Pt) {
        if (!tracking) return
        val a = startPt ?: return
        endPt = viewPt
        selectionRect = Rect(min(a.x, viewPt.x), min(a.y, viewPt.y), abs(viewPt.x - a.x), abs(viewPt.y - a.y))
        onChanged()
    }

    fun finish(cancelled: Boolean) {
        if (!tracking) return
        tracking = false
        val rect = selectionRect
        startPt = null
        endPt = null
        editor.end(null, cancelled)
        if (cancelled || rect == null || rect.w < 16.0 || rect.h < 16.0) {
            selectionRect = null
            capturedImage = null
            capturedBase64 = null
            onChanged()
            return
        }
        val target = hostView()
        if (target == null) {
            selectionRect = null
            onChanged()
            return
        }
        selectionRect = null
        onChanged()
        val captured = captureViewAsPng(target, rect)
        if (captured != null) {
            selectionRect = rect
            val origin = space.origin + rect.topLeft / space.zoom
            val source = Rect(origin.x, origin.y, rect.w / space.zoom, rect.h / space.zoom)
            val note = editor.session.note
            val index = space.pageAt(source.center) ?: note?.pages?.indexOf(editor.panels.page) ?: 0
            if (space.hasPage(index)) {
                val beside = besideCapture(source, space.paper(index))
                val local = space.toPage(index, beside.topLeft)
                placement = ScreenshotPlacement(note?.pages?.getOrNull(index), beside.copy(x = local.x, y = local.y))
            }
            capturedImage = captured.first
            capturedBase64 = captured.second
            if (editor.screenshotSession != null) {
                sendToAi()
                return
            }
        }
        onChanged()
    }

    fun cancel() {
        if (tracking) {
            tracking = false
            startPt = null
            endPt = null
            editor.end(null, true)
        }
        clear()
    }

    fun clear() {
        placement = null
        selectionRect = null
        capturedImage = null
        capturedBase64 = null
        onChanged()
    }

    fun duplicate() {
        val target = placement ?: return
        val image = capturedImage ?: return
        val bytes = UIImagePNGRepresentation(image)?.toByteArray() ?: return
        val inserted = runCatching { IosImageInserter.insert(editor, bytes, target) }.getOrElse {
            editor.notice = text("screenshot_insert_failed")
            false
        }
        if (inserted) {
            clear()
            editor.returnToPreviousTool()
        }
    }

    fun copyToClipboard() {
        val img = capturedImage ?: return
        UIPasteboard.generalPasteboard.image = img
        editor.notice = text("copied")
        clear()
        editor.returnToPreviousTool()
    }

    fun shareImage(presenter: UIViewController) {
        val img = capturedImage ?: return
        val rect = selectionRect
        val sheet = UIActivityViewController(activityItems = listOf(img), applicationActivities = null)
        sheet.popoverPresentationController?.apply {
            sourceView = presenter.view
            sourceRect = if (rect != null) {
                CGRectMake(rect.centerX, rect.top, 1.0, 1.0)
            } else {
                CGRectMake(presenter.view.bounds.useContents { size.width / 2.0 }, 100.0, 1.0, 1.0)
            }
        }
        presenter.presentViewController(sheet, animated = true, completion = null)
        clear()
        editor.returnToPreviousTool()
    }

    fun sendToAi() {
        val b64 = capturedBase64 ?: return
        val controller = sharedAiController
        val id = editor.screenshotSession ?: controller.activeSessionId
        controller.attach(id, com.xnotes.ai.AiAttachment(base64Data = b64, label = text("ai_screenshot_tag")))
        editor.aiOpen = true
        editor.aiCollapsed = false
        editor.screenshotSession = null
        clear()
        editor.returnToPreviousTool()
    }

    fun drawOverlay(context: CGContextRef, viewBounds: CValue<CGRect>) {
        val rect = selectionRect ?: return
        if (rect.w < 2.0 && rect.h < 2.0) return
        CGContextSaveGState(context)
        CGContextAddRect(context, viewBounds)
        CGContextAddRect(context, CGRectMake(rect.x, rect.y, rect.w, rect.h))
        CGContextSetRGBFillColor(context, 0.0, 0.0, 0.0, 0.30)
        CGContextEOFillPath(context)
        val cgRect = CGRectMake(rect.x, rect.y, rect.w, rect.h)
        CGContextSetLineWidth(context, 3.0)
        CGContextSetRGBStrokeColor(context, 1.0, 1.0, 1.0, 0.9)
        CGContextStrokeRect(context, cgRect)
        CGContextSetLineWidth(context, 1.25)
        CGContextSetRGBStrokeColor(context, 0.0, 0.0, 0.0, 1.0)
        CGContextStrokeRect(context, cgRect)
        CGContextRestoreGState(context)
    }
}

/**
 * Android-aligned floating action bar anchored directly above (or below) the screenshot selection:
 * [Copy as image] | [Share] | [AI / Add to AI].
 */
@Composable
internal fun ScreenshotActionBar(
    editor: InkEditor,
    dark: Boolean,
    modifier: Modifier = Modifier,
) {
    val ctrl = editor.screenshot ?: return
    val rect = ctrl.selectionRect
    if (ctrl.capturedBase64 == null || rect == null) return
    val palette = ToolbarPalette.forTheme(dark)
    val controller = LocalUIViewController.current
    val density = LocalDensity.current
    val pill = RoundedCornerShape(Space.s12)
    val style = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge, fontWeight = FontWeight.Medium)

    BoxWithConstraints(modifier.fillMaxSize()) {
        val maxW = with(density) { maxWidth.toPx() }
        val maxH = with(density) { maxHeight.toPx() }
        val barEstW = with(density) { (Space.sidebar + MinTouchTarget).toPx() }
        val barH = with(density) { MinTouchTarget.toPx() }
        val gap = with(density) { Space.s12.toPx() }
        val pad = with(density) { Space.s12.toPx() }

        val selLeftPx = with(density) { rect.left.dp.toPx() }
        val selCenterXPx = with(density) { rect.centerX.dp.toPx() }
        val selTopPx = with(density) { rect.top.dp.toPx() }
        val selBottomPx = with(density) { rect.bottom.dp.toPx() }

        val xPx = (selCenterXPx - barEstW / 2f).coerceIn(pad, (maxW - barEstW - pad).coerceAtLeast(pad))
        val aboveY = selTopPx - barH - gap
        val belowY = selBottomPx + gap
        val yPx = when {
            aboveY >= pad -> aboveY
            belowY + barH <= maxH - pad -> belowY
            else -> (selLeftPx * 0f + pad).coerceAtMost((maxH - barH - pad).coerceAtLeast(pad))
        }

        Row(
            Modifier
                .offset { IntOffset(xPx.roundToInt(), yPx.roundToInt()) }
                .height(MinTouchTarget)
                .clip(pill)
                .background(palette.menu)
                .border(MenuSize.hairline, palette.border, pill)
                .padding(horizontal = Space.s4),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(Space.s8))
                    .clickable(role = Role.Button) { ctrl.copyToClipboard() }
                    .padding(horizontal = Space.s12),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s6),
            ) {
                Image(
                    XnotesIcons.copy,
                    contentDescription = null,
                    modifier = Modifier.size(ToolbarSize.icon),
                    colorFilter = ColorFilter.tint(palette.text),
                )
                BasicText(text("copy_as_image"), style = style)
            }
            PanelIconAction(text("screenshot_duplicate"), XnotesIcons.duplicate, !editor.effectiveReadOnly && !editor.active, palette, ctrl::duplicate)
            Box(Modifier.width(MenuSize.hairline).height(ToolbarSize.rule).background(palette.border))
            Box(
                Modifier
                    .size(MinTouchTarget)
                    .clip(RoundedCornerShape(Space.s8))
                    .clickable(role = Role.Button) { ctrl.shareImage(controller) },
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    XnotesIcons.share,
                    contentDescription = text("share"),
                    modifier = Modifier.size(ToolbarSize.icon),
                    colorFilter = ColorFilter.tint(palette.text),
                )
            }
            Box(Modifier.width(MenuSize.hairline).height(ToolbarSize.rule).background(palette.border))
            Row(
                Modifier
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(Space.s8))
                    .clickable(role = Role.Button) { ctrl.sendToAi() }
                    .padding(horizontal = Space.s12),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s6),
            ) {
                Image(
                    XnotesIcons.ai,
                    contentDescription = null,
                    modifier = Modifier.size(ToolbarSize.icon),
                    colorFilter = ColorFilter.tint(palette.text),
                )
                BasicText(text(if (editor.aiOpen) "ai_add_to_ai" else "ai_label"), style = style)
            }
        }
    }
}
