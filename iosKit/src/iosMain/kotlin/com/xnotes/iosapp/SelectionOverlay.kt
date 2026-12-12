@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.xnotes.iosapp

import com.xnotes.canvas.ShapeInteraction
import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.infinite.*
import com.xnotes.core.model.Rgba
import com.xnotes.core.model.ShapeItem
import com.xnotes.core.tools.Tool
import platform.CoreGraphics.*

internal fun ItemSelection.paint(context: CGContextRef, space: InkSpace, tool: Tool, viewport: Rect, pages: Int) {
    val box = frame
    val line = connector
    val row = single
    val shape = row?.item as? ShapeItem
    if (box == null && line == null && ring.size < 2) return
    fun at(local: Pt) = space.fromPage(checkNotNull(row).pageIndex, local)
    val zoom = space.zoom * space.density
    val tolerance = StrokeTessellator.DEFAULT_TOLERANCE / zoom
    fun parts(accent: Rgba) = when {
        ring.size > 1 && tool == Tool.LASSO -> OverlayTessellator.lasso(ring, zoom, accent, tolerance, space.density)
        ring.size > 1 -> OverlayTessellator.band(Rect.fromPoints(ring.first(), ring.last()), zoom, accent, tolerance, space.density)
        line != null -> OverlayTessellator.connectorChrome(
            listOf(at(line.start.at) to line.start.glued, at(line.end.at) to line.end.glued),
            line.segmentHandles().map(::at), line.waypoints.map(::at), line.midpointDots().map(::at), zoom, accent, tolerance)
        box != null -> OverlayTessellator.selection(box, zoom, accent, tolerance, space.density,
            handles = handles.map { it.content },
            vertexDots = shape?.vertexDots().orEmpty().map { at(it.at) },
            edgeDots = shape?.edgeDots(space.minEdge).orEmpty().map { at(it.at) },
            knobs = shape?.knobDots().orEmpty().map(::at), grip = grip != null)
        else -> emptyList()
    }
    val primary = space.overlayInk(row?.pageIndex ?: space.pageAt(box?.center ?: ring.first()) ?: 0)
    val base = parts(primary)
    base.forEach { fillMesh(context, it) }
    val inverse by lazy { parts(if (primary == white) black else white) }
    for (page in 0 until pages) {
        val paper = space.paper(page) ?: continue
        if (!paper.intersects(viewport) || space.overlayInk(page) == primary) continue
        CGContextSaveGState(context)
        CGContextClipToRect(context, CGRectMake(paper.x, paper.y, paper.w, paper.h))
        inverse.forEach { fillMesh(context, it) }
        CGContextRestoreGState(context)
    }
}

internal fun ShapeDrawController.paintMarks(context: CGContextRef, space: InkSpace, viewport: Rect, hover: Pt?, pages: Int) {
    val zoom = space.zoom * space.density
    val lit = hot(hover)
    var remaining = ShapeInteraction.MAX_MARKS
    CGContextSaveGState(context)
    CGContextScaleCTM(context, space.zoom, space.zoom)
    CGContextTranslateCTM(context, -space.origin.x, -space.origin.y)
    for (page in 0 until pages) {
        val paper = space.paper(page)
        if (paper != null && !paper.intersects(viewport)) continue
        val points = marks(page, viewport, remaining)
        remaining -= points.size
        val active = if (paper == null) lit else lit.filter(paper::contains)
        if (points.isEmpty() && active.isEmpty()) continue
        OverlayTessellator.connectionMarks(points, active, zoom, space.overlayInk(page), StrokeTessellator.DEFAULT_TOLERANCE / zoom)
            .forEach { fillMesh(context, it) }
    }
    CGContextRestoreGState(context)
}

private fun fillMesh(context: CGContextRef, part: MeshPart) {
    val positions = part.mesh.positions
    val indices = part.mesh.indices
    val color = part.color
    CGContextSetRGBFillColor(context, color.r / 255.0, color.g / 255.0, color.b / 255.0, color.a / 255.0)
    CGContextBeginPath(context)
    for (index in indices.indices step 3) {
        val first = indices[index] * 2; val second = indices[index + 1] * 2; val third = indices[index + 2] * 2
        CGContextMoveToPoint(context, positions[first], positions[first + 1])
        CGContextAddLineToPoint(context, positions[second], positions[second + 1])
        CGContextAddLineToPoint(context, positions[third], positions[third + 1]); CGContextClosePath(context)
    }
    CGContextFillPath(context)
}
