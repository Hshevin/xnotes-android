@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.xnotes.iosapp

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.uikit.LocalUIViewController
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.xnotes.core.model.Rgba
import com.xnotes.iosapp.ui.theme.*
import kotlinx.cinterop.*
import platform.CoreGraphics.*
import platform.UIKit.UIGraphicsImageRenderer
import platform.UIKit.UIGraphicsImageRendererFormat
import platform.UIKit.UIView
import kotlin.math.roundToInt

/** Takes a colour from anywhere in the window: the page, a picture on it, or the bars. */
internal object Eyedropper {
    /** Where the picked colour goes; null while it is not armed. */
    var target by mutableStateOf<((Rgba) -> Unit)?>(null); private set

    fun arm(onPick: (Rgba) -> Unit) { target = onPick }
    fun end(picked: Rgba? = null) {
        val to = target ?: return
        target = null
        if (picked != null) to(picked)
    }
}

/** The window as it stood when the eyedropper was armed, one pixel a point, in plain RGBA. */
internal class WindowPixels(view: UIView) {
    private val width: Int
    private val height: Int
    private val bytes: ByteArray

    init {
        val (w, h) = view.bounds.useContents { size.width.roundToInt().coerceAtLeast(1) to size.height.roundToInt().coerceAtLeast(1) }
        width = w; height = h
        bytes = ByteArray(w * h * 4)
        val format = UIGraphicsImageRendererFormat.defaultFormat().apply { scale = 1.0; opaque = true }
        val shot = UIGraphicsImageRenderer(CGSizeMake(w.toDouble(), h.toDouble()), format)
            .imageWithActions { view.drawViewHierarchyInRect(view.bounds, afterScreenUpdates = true) }
        val space = CGColorSpaceCreateWithName(kCGColorSpaceSRGB)
        bytes.usePinned { pin ->
            val context = CGBitmapContextCreate(pin.addressOf(0), w.toULong(), h.toULong(), 8u, (w * 4).toULong(), space, CGImageAlphaInfo.kCGImageAlphaPremultipliedLast.value)
            CGContextDrawImage(context, CGRectMake(0.0, 0.0, w.toDouble(), h.toDouble()), shot.CGImage)
            CGContextRelease(context)
        }
        CGColorSpaceRelease(space)
    }

    fun at(x: Double, y: Double): Rgba {
        val i = (y.toInt().coerceIn(0, height - 1) * width + x.toInt().coerceIn(0, width - 1)) * 4
        fun channel(k: Int) = bytes[i + k].toInt() and 0xFF
        return Rgba(channel(0), channel(1), channel(2))
    }
}

/** A hint until a finger lands, then the colour under it; lifting takes it. */
@Composable
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
internal fun EyedropperOverlay(palette: ToolbarPalette) {
    if (Eyedropper.target == null) return
    val controller = LocalUIViewController.current
    val density = LocalDensity.current.density
    var pixels by remember { mutableStateOf<WindowPixels?>(null) }
    var finger by remember { mutableStateOf<Offset?>(null) }
    // The menu that armed it has to be gone before the window is read.
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(120)
        pixels = controller.view.window?.let(::WindowPixels)
        if (pixels == null) Eyedropper.end()
    }
    DisposableEffect(Unit) { onDispose { Eyedropper.end() } }
    val shot = pixels ?: return
    fun color(at: Offset) = shot.at(at.x / density.toDouble(), at.y / density.toDouble())
    Popup(onDismissRequest = { Eyedropper.end() }, properties = PopupProperties(focusable = true, usePlatformInsets = false)) {
        BoxWithConstraints(Modifier.fillMaxSize().pointerInput(shot) {
            awaitEachGesture {
                val down = awaitFirstDown()
                down.consume()
                finger = down.position
                while (true) {
                    val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                    change.consume()
                    if (!change.pressed) { Eyedropper.end(color(change.position)); break }
                    finger = change.position
                }
                finger = null
            }
        }) {
            val at = finger
            if (at == null) BasicText(
                text("eyedropper_hint"),
                Modifier.align(Alignment.TopCenter).padding(top = MinTouchTarget + Space.s24).background(palette.menu, CircleShape)
                    .border(MenuSize.hairline, palette.border, CircleShape).padding(horizontal = Space.s16, vertical = Space.s8),
                style = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge),
            ) else {
                val shown = color(at)
                val loupe = LOUPE.value * density
                val lift = LIFT.value * density
                val width = constraints.maxWidth
                Box(
                    Modifier.offset {
                        // Near the top edge the loupe drops below the finger instead.
                        val y = if (at.y - lift - loupe / 2 >= 0f) at.y - lift - loupe / 2 else at.y + lift - loupe / 2
                        IntOffset((at.x - loupe / 2).coerceIn(0f, (width - loupe).coerceAtLeast(0f)).roundToInt(), y.roundToInt())
                    }.size(LOUPE).border(3.dp, Color.White, CircleShape).padding(Space.s4).border(1.dp, Color.Black, CircleShape)
                        .background(Color(shown.r, shown.g, shown.b), CircleShape),
                )
            }
        }
    }
}

private val LOUPE = 56.dp
private val LIFT = 88.dp
