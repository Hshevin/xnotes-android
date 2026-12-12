package com.xnotes.iosapp

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.*
import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.infinite.Minimap
import com.xnotes.core.model.*
import com.xnotes.core.pal.NightInk
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.ToolbarPalette
import com.xnotes.platform.ios.CgSurfaceFactory
import com.xnotes.platform.ios.CgTextMeasurer
import kotlinx.coroutines.*
import kotlin.math.roundToInt

internal fun InkEditor.canvasPaper() = session.canvas?.background?.paperColor ?: if (dark) black else white

private class MapImage(val bounds: Rect, val bitmap: ImageBitmap)

/** Render a snapshot of the visible drawing layers, independent of pans and zooms. */
@Composable
private fun minimapImage(editor: InkEditor, paper: Rgba): MapImage? {
    val doc = editor.session.canvas ?: return null
    val night = NightInk.enabled(editor.dark, paper)
    val image by produceState<MapImage?>(null, editor, editor.revision, editor.mapSession?.mapVersion, editor.active, paper, night) {
        if (editor.active) return@produceState
        delay(120)
        if (!editor.tryAttachSurface()) return@produceState
        try {
            val layers = doc.layers.copy()
            val objects = doc.items.filter(layers::visible).deepCopyAll(CgTextMeasurer)
            val map = doc.map.state
            val folded = doc.map.collapsed.toSet()
            value = withContext(Dispatchers.Default) {
                val parts = if (map.nodes.isEmpty()) emptyList()
                    else PanelMapScene(wantsMeshes = false).update(map, folded, layers.entries.map { it.id }, night)
                val items = layers.ordered(objects + parts)
                val frame = items.map { it.paintBounds() }.reduceOrNull(Rect::union)?.outset(1.0)
                    ?: return@withContext null
                val scale = minOf(512.0 / frame.w, 384.0 / frame.h)
                if (!scale.isFinite() || scale <= 0.0) return@withContext null
                val surface = CgSurfaceFactory.create((frame.w * scale).roundToInt().coerceAtLeast(1),
                    (frame.h * scale).roundToInt().coerceAtLeast(1))
                try {
                    surface.fill(paper)
                    val renderer = surface.renderer(nightInk = night)
                    renderer.scale(scale, scale)
                    renderer.translate(-frame.x, -frame.y)
                    for (item in items) { ensureActive(); item.paint(renderer) }
                    MapImage(frame, surface.image().bitmap())
                } finally { surface.recycle() }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { value = null }
        finally { editor.releaseSurface() }
    }
    return image
}

@Composable
internal fun CanvasMinimap(editor: InkEditor, palette: ToolbarPalette, modifier: Modifier) {
    if (!AppPreferences.minimap || editor.session.canvas == null || editor.panels.shown != null) return
    val visible = editor.visibleCanvas ?: return
    editor.revision
    val paper = editor.canvasPaper()
    val image = key(editor, paper, editor.dark) { minimapImage(editor, paper) }
    val extent = Minimap.mappedExtent(image?.bounds, visible)
    val current by rememberUpdatedState(extent)
    Canvas(
        modifier.padding(Space.s12).size(Minimap.WIDTH_PX.dp, Minimap.HEIGHT_PX.dp)
            .background(Color(paper.toArgb())).border(Dp.Hairline, palette.secondary)
            .semantics { contentDescription = text("minimap_go") }
            .pointerInput(editor) {
                awaitEachGesture {
                    val initial = awaitFirstDown()
                    val frame = current
                    val panel = Rect(0.0, 0.0, size.width.toDouble(), size.height.toDouble())
                    fun move(p: Offset) {
                        if (!editor.active) editor.centerCanvas?.invoke(Minimap.toContent(
                            Pt(p.x.toDouble().coerceIn(0.0, panel.w), p.y.toDouble().coerceIn(0.0, panel.h)), frame, panel))
                    }
                    initial.consume()
                    move(initial.position)
                    do {
                        val point = awaitPointerEvent().changes.firstOrNull { it.id == initial.id } ?: break
                        if (point.pressed) { move(point.position); point.consume() }
                    } while (point.pressed)
                }
            },
    ) {
        val panel = Rect(0.0, 0.0, size.width.toDouble(), size.height.toDouble())
        if (image != null) {
            val at = Minimap.toPanel(image.bounds, extent, panel)
            drawImage(image.bitmap, dstOffset = IntOffset(at.x.roundToInt(), at.y.roundToInt()),
                dstSize = IntSize(at.w.roundToInt().coerceAtLeast(1), at.h.roundToInt().coerceAtLeast(1)))
        }
        val mark = Minimap.toPanel(visible, extent, panel)
        val origin = Offset(mark.left.toFloat(), mark.top.toFloat())
        val region = Size(mark.w.toFloat().coerceAtLeast(2f), mark.h.toFloat().coerceAtLeast(2f))
        val dark = paper.luminance() < 0.5
        val ink = if (dark) Color.White else Color.Black
        drawRect(ink.copy(alpha = 0.08f), origin, region)
        drawRect(if (dark) Color.Black else Color.White, origin, region, style = Stroke(4f))
        drawRect(ink, origin, region, style = Stroke(2f))
    }
}
