package com.xnotes.iosapp

import com.xnotes.core.geometry.Rect
import com.xnotes.core.infinite.*
import com.xnotes.core.model.*
import com.xnotes.map.ui.MapPart
import com.xnotes.platform.ios.*
import kotlin.math.ceil

internal class CanvasRenderCache(private val ink: MetalInk) {
    private val cached = mutableMapOf<CanvasItem, List<MetalPart>>()
    private var lastNight = false
    private var audioLook = AudioLook.current
    var needsFrame = false
        private set

    fun remove(item: CanvasItem) { cached.remove(item) }

    fun prepare(
        visible: List<CanvasItem>, zoom: Double, night: Boolean,
        projected: Map<CanvasItem, List<MeshPart>>,
    ): Map<CanvasItem, List<MetalPart>> {
        if (night != lastNight) {
            cached.clear()
            lastNight = night
        }
        if (audioLook != AudioLook.current) {
            cached.keys.removeAll { it is AudioItem }
            audioLook = AudioLook.current
        }
        cached.keys.retainAll(visible.toSet())
        val targets = mutableMapOf<CanvasItem, Int>()
        for (item in visible) {
            val parts = cached[item] ?: meshes(item, projected[item], night, bake = true)?.also { cached[item] = it }
            val picture = parts?.singleOrNull() as? MetalPicture
            if (parts == null || picture != null) targets[item] = edge(item, zoom)
        }
        fun cachedEdge(item: CanvasItem) = (cached[item]?.singleOrNull() as? MetalPicture)?.edge ?: 0
        CanvasRaster.fit(targets, cached = ::cachedEdge)
        // A resize can span several frames. Charge the old pictures until they are replaced.
        fun pixels(edge: Int) = edge.toLong() * edge
        var spare = CanvasRaster.BUDGET_BYTES / 4 - targets.keys.sumOf { pixels(cachedEdge(it)) }
        needsFrame = false
        var images = 0
        for ((item, edge) in targets) {
            val change = pixels(edge) - pixels(cachedEdge(item))
            if (change == 0L) continue
            if (change > spare || (item is ImageItem && images++ >= 2)) {
                needsFrame = true
                continue
            }
            cached[item] = listOf(picture(item, edge, night))
            spare -= change
        }
        return cached
    }

    fun live(item: CanvasItem, zoom: Double, night: Boolean): List<MetalPart> =
        meshes(item, null, night, bake = false) ?: listOf(picture(item, edge(item, zoom), night))

    private fun meshes(item: CanvasItem, projected: List<MeshPart>?, night: Boolean, bake: Boolean): List<MetalPart>? {
        val parts = projected ?: ItemMesher.mesh(item)?.parts ?: return null
        if ((item as? Labelled)?.label != null || parts.any { it.pass != InkPass.OPAQUE }) return null
        return parts.map { part ->
            if (bake) ink.bake(part.mesh, part.color, night) else MetalMesh(part.mesh, part.color, night)
        }
    }

    private fun edge(item: CanvasItem, zoom: Double): Int {
        val box = item.paintBounds().outset(1.0)
        return CanvasRaster.edge(maxOf(box.w, box.h) * zoom).coerceIn(16, 2048)
    }

    private fun picture(item: CanvasItem, edge: Int, night: Boolean): MetalPicture {
        val box = item.paintBounds().outset(1.0)
        val size = maxOf(box.w, box.h)
        fun pixels(length: Double) = ceil(length / size * edge).toInt().coerceIn(1, edge)
        val surface = CgSurfaceFactory.create(pixels(box.w), pixels(box.h))
        return try {
            surface.fill(Rgba(0, 0, 0, 0))
            surface.withRenderer(night) { renderer ->
                renderer.scale(surface.width / box.w, surface.height / box.h)
                renderer.translate(-box.x, -box.y)
                item.paint(renderer)
            }
            ink.picture(surface, (item as? MapPart)?.localBounds?.outset(1.0) ?: box)
        } finally { surface.recycle() }
    }
}
