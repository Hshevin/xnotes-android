package com.xnotes.core.model

import com.xnotes.core.geometry.Rect
import com.xnotes.core.infinite.InfiniteDocument
import com.xnotes.core.pal.TextMeasurer
import com.xnotes.map.ui.MapPaint

enum class LayerPreviewMode { NONE, CONTENT, PAGE }

class LayerPreview(
    items: List<CanvasItem>,
    private val pageFrame: Rect? = null,
    private val map: MapPaint? = null,
) {
    constructor(doc: InfiniteDocument, measurer: TextMeasurer) : this(doc.items, map = MapPaint(doc, measurer))

    private val byLayer = items.groupBy { it.layerId ?: DrawingLayers.DEFAULT }
    private val trees by lazy { map?.parts.orEmpty().groupBy { it.layerId } }
    val modes = if (pageFrame != null) LayerPreviewMode.entries.toList()
        else listOf(LayerPreviewMode.NONE, LayerPreviewMode.CONTENT)
    // Lazy so disabling thumbnails performs no bounds work or rasterization.
    val frame: Rect by lazy { pageFrame?.let(::normalized) ?: bounds(byLayer.values.flatten() + map?.parts.orEmpty()) }

    fun itemsFor(id: String): List<CanvasItem> = withTrees(id, byLayer[id].orEmpty())

    private fun withTrees(id: String, members: List<CanvasItem>) =
        trees[id]?.let { members + it } ?: members

    // Copy mutable members now, defer projection and measurement until the worker needs this layer.
    fun snapshot(id: String, measurer: TextMeasurer): Snapshot {
        val members = byLayer[id].orEmpty().deepCopyAll(measurer)
        return Snapshot { withTrees(id, members) }
    }

    fun frameFor(id: String, mode: LayerPreviewMode): Rect? = Snapshot { itemsFor(id) }.frameFor(mode)

    inner class Snapshot internal constructor(load: () -> List<CanvasItem>) {
        val items by lazy(load)
        fun frameFor(mode: LayerPreviewMode): Rect? = when (mode) {
            LayerPreviewMode.NONE -> null
            LayerPreviewMode.CONTENT -> bounds(items)
            LayerPreviewMode.PAGE -> if (pageFrame != null) frame else null
        }
    }

    private fun bounds(items: List<CanvasItem>): Rect = normalized(items.map { it.paintBounds() }
        .filter { it.valid() }.reduceOrNull(Rect::union))

    private fun normalized(rect: Rect?): Rect = rect?.takeIf { it.valid() }
        ?.let { it.copy(w = it.w.coerceAtLeast(1.0), h = it.h.coerceAtLeast(1.0)) }
        ?: Rect(0.0, 0.0, 1.0, 1.0)

    private fun Rect.valid() = x.isFinite() && y.isFinite() && w.isFinite() && h.isFinite() &&
        right.isFinite() && bottom.isFinite() && w >= 0 && h >= 0
}
