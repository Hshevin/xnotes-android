package com.xnotes.iosapp

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.xnotes.core.model.Rgba
import com.xnotes.iosapp.home.SwatchGrid
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.*
import kotlin.math.abs
import kotlin.math.roundToInt

/** Hue in degrees, saturation and value from 0 to 1. A grey has no hue of its own, so it keeps [was]. */
internal data class Hsv(val h: Double, val s: Double, val v: Double) {
    fun rgba(): Rgba {
        val c = v * s
        val x = c * (1 - abs((h / 60.0) % 2 - 1))
        val m = v - c
        val (r, g, b) = when {
            h < 60 -> Triple(c, x, 0.0); h < 120 -> Triple(x, c, 0.0); h < 180 -> Triple(0.0, c, x)
            h < 240 -> Triple(0.0, x, c); h < 300 -> Triple(x, 0.0, c); else -> Triple(c, 0.0, x)
        }
        fun channel(k: Double) = ((k + m) * 255).roundToInt().coerceIn(0, 255)
        return Rgba(channel(r), channel(g), channel(b))
    }

    companion object {
        fun of(color: Rgba, was: Hsv? = null): Hsv {
            val r = color.r / 255.0; val g = color.g / 255.0; val b = color.b / 255.0
            val high = maxOf(r, g, b); val span = high - minOf(r, g, b)
            if (high <= 0.0) return Hsv(was?.h ?: 0.0, was?.s ?: 0.0, 0.0)
            if (span <= 0.0) return Hsv(was?.h ?: 0.0, 0.0, high)
            val h = when (high) {
                r -> 60 * (((g - b) / span).mod(6.0))
                g -> 60 * ((b - r) / span + 2)
                else -> 60 * ((r - g) / span + 4)
            }
            return Hsv(h.coerceIn(0.0, 359.999), span / high, high)
        }
    }
}

/**
 * The toolbar's swatches, then the swatch matrix, a spectrum or the three channels, and the colour's hex.
 * [onPick] runs through a drag and once more, settled, at its end. [hide] clears the screen for the
 * eyedropper; without it the picker has none.
 */
@Composable
internal fun ColorPicker(
    shown: Rgba, dark: Boolean, palette: ToolbarPalette, style: TextStyle, hide: (() -> Unit)? = null, onPick: (Rgba, settled: Boolean) -> Unit,
) {
    var dragged by remember(shown) { mutableStateOf<Rgba?>(null) }
    val current = dragged ?: shown
    var spot by remember { mutableStateOf(Hsv.of(shown)) }
    if (spot.rgba() != current) spot = Hsv.of(current, spot)
    var tab by remember { mutableStateOf(0) }
    fun change(color: Rgba, settled: Boolean) { dragged = if (settled) null else color; onPick(color, settled) }
    Row(Modifier.fillMaxWidth().padding(vertical = Space.s4), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s12)) {
        Box(Modifier.size(36.dp).clip(CircleShape).background(Color(current.r, current.g, current.b)).border(MenuSize.hairline, palette.border, CircleShape))
        HexField(current, palette, style, Modifier.weight(1f)) { change(it, true) }
        if (hide != null) Box(
            Modifier.size(MinTouchTarget).clickable(role = Role.Button) { hide(); Eyedropper.arm { onPick(it, true) } }
                .semantics { contentDescription = text("eyedropper") },
            contentAlignment = Alignment.Center,
        ) { Image(XnotesIcons.eyedropper, null, Modifier.size(ToolbarSize.icon), colorFilter = ColorFilter.tint(palette.text)) }
    }
    for (row in ToolSettings.swatches(dark).chunked(6)) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s4)) {
        for (ink in row) {
            val chosen = current.r == ink.r && current.g == ink.g && current.b == ink.b
            Box(Modifier.size(MinTouchTarget).clickable(role = Role.Button) { change(ink, true) }, contentAlignment = Alignment.Center) {
                Box(
                    Modifier.size(ToolbarSize.swatch)
                        .then(if (chosen) Modifier.border(ToolbarSize.swatchRing, palette.text, CircleShape) else Modifier)
                        .padding(Space.s4).clip(CircleShape).background(Color(ink.r, ink.g, ink.b))
                        .border(MenuSize.hairline, palette.border, CircleShape),
                )
            }
        }
    }
    CompositionLocalProvider(LocalPanelPalette provides palette) {
        PanelSegmented(listOf(text("swatches"), text("spectrum"), "RGB"), tab) { tab = it }
    }
    Spacer(Modifier.height(Space.s8))
    when (tab) {
        0 -> Column(Modifier.clip(RoundedCornerShape(Space.s8)).border(MenuSize.hairline, palette.border, RoundedCornerShape(Space.s8))) {
            SwatchGrid.rows.forEach { row ->
                Row {
                    row.forEach { ink ->
                        val chosen = ink == current.withAlpha(255)
                        Box(Modifier.weight(1f).height(18.dp).background(Color(ink.r, ink.g, ink.b))
                            .then(if (chosen) Modifier.border(2.dp, if (ink.luminance() > 0.5) Color.Black else Color.White) else Modifier)
                            .clickable(role = Role.Button) { change(ink, true) })
                    }
                }
            }
        }
        1 -> Spectrum(spot, palette) { next, settled -> spot = next; change(next.rgba(), settled) }
        else -> {
            ChannelSlider("R", current.r, palette, style) { r, settled -> change(Rgba(r, current.g, current.b), settled) }
            ChannelSlider("G", current.g, palette, style) { g, settled -> change(Rgba(current.r, g, current.b), settled) }
            ChannelSlider("B", current.b, palette, style) { b, settled -> change(Rgba(current.r, current.g, b), settled) }
        }
    }
    Spacer(Modifier.height(Space.s8))
}

@Composable
private fun HexField(color: Rgba, palette: ToolbarPalette, style: TextStyle, modifier: Modifier, onPick: (Rgba) -> Unit) {
    val hex = "#" + listOf(color.r, color.g, color.b).joinToString("") { it.toString(16).padStart(2, '0').uppercase() }
    var typed by remember(hex) { mutableStateOf(hex) }
    val shape = RoundedCornerShape(Space.s8)
    fun settle() { Rgba.fromHex("#" + typed.trim().removePrefix("#"))?.withAlpha(255)?.let(onPick) ?: run { typed = hex } }
    BasicTextField(
        typed, { typed = it.take(7) }, modifier.height(40.dp).clip(shape).background(palette.strip).border(MenuSize.hairline, palette.border, shape)
            .padding(horizontal = Space.s12).wrapContentHeight().semantics { contentDescription = text("hex") },
        singleLine = true, textStyle = style.copy(fontWeight = FontWeight.Medium), cursorBrush = SolidColor(palette.text),
        keyboardOptions = KeyboardOptions(KeyboardCapitalization.Characters, autoCorrectEnabled = false, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { settle() }),
    )
}

/** Saturation across and value up the field, with the hue in a bar under it. */
@Composable
private fun Spectrum(at: Hsv, palette: ToolbarPalette, onChange: (Hsv, settled: Boolean) -> Unit) {
    val now by rememberUpdatedState(at)
    val change by rememberUpdatedState(onChange)
    val shape = RoundedCornerShape(Space.s8)
    val hue = Hsv(at.h, 1.0, 1.0).rgba()
    Canvas(Modifier.fillMaxWidth().height(160.dp).clip(shape).border(MenuSize.hairline, palette.border, shape).dragged { x, y, up ->
        change(now.copy(s = x, v = 1 - y), up)
    }) {
        drawRect(Brush.horizontalGradient(listOf(Color.White, Color(hue.r, hue.g, hue.b))))
        drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black)))
        marker(Offset((at.s * size.width).toFloat(), ((1 - at.v) * size.height).toFloat()))
    }
    Spacer(Modifier.height(Space.s8))
    Canvas(Modifier.fillMaxWidth().height(32.dp).clip(shape).border(MenuSize.hairline, palette.border, shape).dragged { x, _, up ->
        change(now.copy(h = (x * 360).coerceAtMost(359.999)), up)
    }) {
        drawRect(Brush.horizontalGradient((0..6).map { i -> Hsv((i * 60.0) % 360, 1.0, 1.0).rgba().let { Color(it.r, it.g, it.b) } }))
        marker(Offset((at.h / 360 * size.width).toFloat(), size.height / 2))
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.marker(at: Offset) {
    drawCircle(Color.Black, 9.dp.toPx(), at, style = Stroke(1.dp.toPx()))
    drawCircle(Color.White, 7.5.dp.toPx(), at, style = Stroke(2.dp.toPx()))
}

/** Runs [onMove] with the finger's place across and down the box, from 0 to 1. */
private fun Modifier.dragged(onMove: (x: Double, y: Double, up: Boolean) -> Unit) = pointerInput(Unit) {
    awaitEachGesture {
        val down = awaitFirstDown()
        var last = down.position
        fun send(up: Boolean) = onMove((last.x / size.width.toDouble()).coerceIn(0.0, 1.0), (last.y / size.height.toDouble()).coerceIn(0.0, 1.0), up)
        down.consume(); send(false)
        while (true) {
            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
            change.consume()
            last = change.position
            if (!change.pressed) break
            send(false)
        }
        send(true)
    }
}
