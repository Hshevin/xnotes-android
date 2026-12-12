package com.xnotes.iosapp

import androidx.compose.ui.unit.IntSize
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.*
import com.xnotes.canvas.RulerButton
import com.xnotes.canvas.RulerMath
import com.xnotes.core.geometry.Pt
import com.xnotes.iosapp.home.fmt
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.*
import kotlin.math.*

@Composable
internal fun RulerOverlay(editor: InkEditor, palette: ToolbarPalette, cover: Dp) {
    val guide = editor.ruler
    if (!guide.visible || editor.effectiveReadOnly) return
    val ruler = guide.band
    val density = LocalDensity.current.density
    val dpi = (editor.session.note?.dpi ?: editor.session.canvas?.dpi ?: return).coerceAtLeast(1)
    fun Pt.pixels() = Offset((x * density).toFloat(), (y * density).toFloat())
    val measurer = rememberTextMeasurer()
    val label = TextStyle(color = palette.text, fontSize = TextSize.label)
    var area by remember { mutableStateOf(IntSize.Zero) }
    LaunchedEffect(guide, area, cover) {
        guide.layout((area.width / density - cover.value).toDouble(), (area.height / density).toDouble(), cover.value.toDouble())
    }
    Box(Modifier.fillMaxSize().onSizeChanged { area = it }) {
        guide.revision
        if (!ruler.initialized) return@Box
        val center = ruler.center.pixels()
        val degrees = (ruler.angleRad * 180 / PI).toFloat()
        val cm = RulerMath.contentPxPerCm(dpi) * guide.zoom * density
        Canvas(Modifier.fillMaxSize()) {
            val span = hypot(size.width, size.height)
            val half = (ruler.thicknessPx / 2 * density).toFloat()
            val line = density.coerceAtLeast(1f)
            rotate(degrees, center) {
                drawRect(palette.fill.copy(alpha = 0.76f), Offset(center.x - span, center.y - half), Size(span * 2, half * 2))
                for (sign in listOf(-1f, 1f)) {
                    val edge = center.y + half * sign
                    drawLine(palette.text, Offset(center.x - span, edge), Offset(center.x + span, edge), line)
                    if (!cm.isFinite() || cm <= 0) continue
                    val stride = ceil(Space.s32.toPx() / cm).coerceAtLeast(1.0)
                    val step = cm * stride
                    val minor = if (stride > 1) 1 else if (step / 10 >= Space.s4.toPx()) 10 else 5
                    val end = ceil(span / step).toInt() * minor
                    for (i in -end..end) {
                        val x = center.x + (i * step / minor).toFloat()
                        val major = i % minor == 0
                        val tick = when {
                            major -> Space.s12
                            minor == 10 && i % 5 == 0 -> Space.s8
                            else -> Space.s4
                        }
                        drawLine(palette.text, Offset(x, edge), Offset(x, edge - sign * tick.toPx()), line)
                        if (major) {
                            val mark = measurer.measure((abs(i / minor) * stride).roundToInt().toString(), label)
                            drawText(mark, topLeft = Offset(x - mark.size.width / 2f, edge - sign * Space.s20.toPx() - mark.size.height / 2f))
                        }
                    }
                }
            }
            val angle = degrees.mod(180f).roundToInt() % 180
            for ((index, p) in ruler.handleCenters(guide.handleDistance).withIndex()) {
                val at = p.pixels()
                val radius = (ruler.handleRadiusPx() * density).toFloat()
                drawCircle(palette.fill, radius, at)
                drawCircle(if (ruler.lockAngle) palette.secondary else palette.text, radius, at, style = Stroke(line))
                val value = if (index == 0) angle else (180 - angle) % 180
                val text = measurer.measure("$value°", label)
                drawText(text, topLeft = at - Offset(text.size.width / 2f, text.size.height / 2f))
            }
        }
        for ((button, p) in ruler.buttonCenters()) key(button) {
            val position = button == RulerButton.LOCK_POS
            val locked = if (position) ruler.lockPosition else ruler.lockAngle
            val tint = if (locked) palette.selectionForeground else palette.text
            Box(Modifier.offset(p.x.toFloat().dp - MinTouchTarget / 2, p.y.toFloat().dp - MinTouchTarget / 2)
                .size(MinTouchTarget).clip(CircleShape).background(if (locked) palette.selectionBackground else palette.fill)
                .semantics { selected = locked }
                .clickable(enabled = !editor.active, role = Role.Button) { guide.toggleLock(button) },
                contentAlignment = Alignment.Center) {
                Image(if (position) XnotesIcons.pin else XnotesIcons.rotateRight,
                    text(if (position) "ruler_position" else "ruler_angle"), Modifier.size(ToolbarSize.icon),
                    colorFilter = ColorFilter.tint(tint))
            }
        }
        guide.measured?.let { mark ->
            val tenths = (RulerMath.viewportLenToCm(mark.length, guide.zoom, dpi) * 10).roundToInt()
            val value = (tenths / 10).toString() + "." + tenths % 10
            BasicText(fmt("ruler_centimeters", value),
                Modifier.offset(mark.tip.x.toFloat().dp + Space.s20, mark.tip.y.toFloat().dp - Space.s40)
                    .background(palette.selectionBackground, CircleShape).padding(horizontal = Space.s12, vertical = Space.s6),
                style = label.copy(color = palette.selectionForeground, fontSize = TextSize.body))
        }
    }
}
