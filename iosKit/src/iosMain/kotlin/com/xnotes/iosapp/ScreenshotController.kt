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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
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

/** Drag-to-capture region tool for notes, PDFs, and infinite canvases. */
internal class ScreenshotController(
    private val editor: InkEditor,
    private val hostView: () -> UIView?,
    private val onChanged: () -> Unit,
) {
    var tracking by mutableStateOf(false); private set
    var selectionRect by mutableStateOf<Rect?>(null); private set
    var capturedImage by mutableStateOf<UIImage?>(null); private set
    var capturedBase64 by mutableStateOf<String?>(null); private set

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
        // Hide overlay border momentarily before rasterising so the capture stays clean.
        selectionRect = null
        onChanged()
        val captured = captureViewAsPng(target, rect)
        if (captured != null) {
            selectionRect = rect
            capturedImage = captured.first
            capturedBase64 = captured.second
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
        selectionRect = null
        capturedImage = null
        capturedBase64 = null
        onChanged()
    }

    fun copyToClipboard() {
        val img = capturedImage ?: return
        UIPasteboard.generalPasteboard.image = img
        editor.notice = text("copied")
        clear()
    }

    fun sendToAi() {
        val b64 = capturedBase64 ?: return
        editor.pendingAiAttachment = "image/png" to b64
        editor.aiOpen = true
        clear()
    }

    fun drawOverlay(context: CGContextRef, viewBounds: CValue<CGRect>) {
        val rect = selectionRect ?: return
        if (rect.w < 2.0 && rect.h < 2.0) return
        CGContextSaveGState(context)
        // Dim everything outside the selection rectangle.
        CGContextAddRect(context, viewBounds)
        CGContextAddRect(context, CGRectMake(rect.x, rect.y, rect.w, rect.h))
        CGContextSetRGBFillColor(context, 0.0, 0.0, 0.0, 0.30)
        CGContextEOFillPath(context)
        // Crisp monochrome frame (white halo + black inner line) so it stays visible on light and dark pages.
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

/** Floating action bar shown after dragging a screenshot region, or drag hint while armed. */
@Composable
internal fun ScreenshotActionBar(
    editor: InkEditor,
    dark: Boolean,
    modifier: Modifier = Modifier,
) {
    val ctrl = editor.screenshot ?: return
    val palette = ToolbarPalette.forTheme(dark)
    val pill = RoundedCornerShape(Space.s12)
    val style = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge, fontWeight = FontWeight.Medium)
    if (ctrl.capturedBase64 == null) {
        if (editor.tool == com.xnotes.core.tools.Tool.SCREENSHOT && !ctrl.tracking && !editor.effectiveReadOnly) {
            Box(
                modifier
                    .clip(pill)
                    .background(palette.menu)
                    .border(MenuSize.hairline, palette.border, pill)
                    .padding(horizontal = Space.s16, vertical = Space.s8),
            ) {
                BasicText(text("screenshot_drag_hint"), style = style.copy(color = palette.secondary, fontSize = TextSize.body))
            }
        }
        return
    }
    Row(
        modifier
            .clip(pill)
            .background(palette.menu)
            .border(MenuSize.hairline, palette.border, pill)
            .padding(horizontal = Space.s8, vertical = Space.s4),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.s4),
    ) {
        Row(
            Modifier
                .heightIn(min = MinTouchTarget)
                .clip(RoundedCornerShape(Space.s8))
                .background(palette.selectionBackground)
                .clickable(role = Role.Button) { ctrl.sendToAi() }
                .padding(horizontal = Space.s16),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.s6),
        ) {
            Image(
                XnotesIcons.ai,
                contentDescription = null,
                modifier = Modifier.size(ToolbarSize.icon),
                colorFilter = ColorFilter.tint(palette.selectionForeground),
            )
            BasicText(text("ai_add_to_ai"), style = style.copy(color = palette.selectionForeground))
        }
        Row(
            Modifier
                .heightIn(min = MinTouchTarget)
                .clip(RoundedCornerShape(Space.s8))
                .border(MenuSize.hairline, palette.border, RoundedCornerShape(Space.s8))
                .clickable(role = Role.Button) { ctrl.copyToClipboard() }
                .padding(horizontal = Space.s16),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.s6),
        ) {
            Image(
                XnotesIcons.copy,
                contentDescription = null,
                modifier = Modifier.size(ToolbarSize.icon),
                colorFilter = ColorFilter.tint(palette.text),
            )
            BasicText(text("selection_copy"), style = style)
        }
        Box(
            Modifier
                .size(MinTouchTarget)
                .clip(RoundedCornerShape(Space.s8))
                .clickable(role = Role.Button) { ctrl.clear() },
            contentAlignment = Alignment.Center,
        ) {
            Image(
                XnotesIcons.close,
                contentDescription = text("cancel"),
                modifier = Modifier.size(ToolbarSize.icon),
                colorFilter = ColorFilter.tint(palette.text),
            )
        }
    }
}
