package com.xnotes.map.ui

import com.xnotes.core.geometry.Rect
import com.xnotes.core.infinite.InfiniteDocument
import com.xnotes.core.infinite.MeshPart
import com.xnotes.core.model.CanvasItem
import com.xnotes.core.model.DrawingLayers
import com.xnotes.core.pal.TextMeasurer
import com.xnotes.map.MapLayout
import com.xnotes.map.NodeMetrics

// Capture the immutable model on the UI thread. A worker can then project it once for all layers.
class MapPaint(doc: InfiniteDocument, measurer: TextMeasurer, night: Boolean = false) {
    private val state = doc.map.state
    private val collapsed = doc.map.collapsed
    private val layers = doc.layers.entries

    val parts: List<MapPart> by lazy {
        if (state.nodes.isEmpty()) return@lazy emptyList()
        val titles = MapTitles(measurer)
        val metrics = NodeMetrics(titles)
        val projection = MapProjection(titles, measurer, metrics)
        val ids = layers.mapTo(HashSet()) { it.id }
        projection.update(state, MapLayout.compute(state, collapsed, metrics), PaintOnly, night = night) { layer ->
            (layer ?: DrawingLayers.DEFAULT).takeIf { it in ids } ?: layers.first().id
        }
        projection.items
    }

    private object PaintOnly : MapSceneSink {
        override val wantsMeshes = false
        override fun upsert(item: CanvasItem, parts: List<MeshPart>, bounds: Rect) {}
        override fun remove(item: CanvasItem) {}
    }

    companion object {
        fun ordered(doc: InfiniteDocument, measurer: TextMeasurer, night: Boolean = false): List<CanvasItem> =
            doc.layers.ordered(doc.items + MapPaint(doc, measurer, night).parts)
    }
}
