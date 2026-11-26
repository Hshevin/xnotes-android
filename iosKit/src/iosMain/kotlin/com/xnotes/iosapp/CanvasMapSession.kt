package com.xnotes.iosapp

import androidx.compose.runtime.*
import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.infinite.InfiniteDocument
import com.xnotes.core.infinite.MeshPart
import com.xnotes.core.infinite.OverlayTessellator
import com.xnotes.core.infinite.StrokeTessellator
import com.xnotes.core.model.CanvasItem
import com.xnotes.core.model.CutEdges
import com.xnotes.core.model.DrawingLayers
import com.xnotes.core.model.Rgba
import com.xnotes.core.model.Stroke
import com.xnotes.core.tools.Tool
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.kio.KFiles
import com.xnotes.map.*
import com.xnotes.map.ui.*
import com.xnotes.platform.ios.CgTextMeasurer
import com.xnotes.storage.ios.IosDocumentIndex
import com.xnotes.storage.ios.IosStorageLocations

internal val documentIndex by lazy {
    IosDocumentIndex(KFiles.system, IosStorageLocations.documents, IosStorageLocations.`private` / "document-index.json")
}

/**
 * Bridges an open [InfiniteDocument]'s [MapModel] and [MapController] to [CanvasView], [InkInput],
 * shared [InkEditor.history], and Compose overlays.
 */
internal class CanvasMapSession(
    private val editor: InkEditor,
    val doc: InfiniteDocument,
    private val nightProvider: () -> Boolean = { false },
    private val invalidateMesh: (CanvasItem) -> Unit = {},
) {
    val titles = MapTitles(CgTextMeasurer)
    val metrics = NodeMetrics(titles)
    val projection = MapProjection(titles, CgTextMeasurer, metrics)
    val mapEditor = MapEditor(doc.map, editor.history, metrics)
    val meshes = mutableMapOf<CanvasItem, List<MeshPart>>()

    var mapVersion by mutableIntStateOf(0); private set
    var relatingMode by mutableStateOf(false)
    var openSourcesRequested by mutableStateOf(false)
    var onFollowSource: ((NodeId, SourceRef) -> Unit)? = null

    /** Device pixels per content unit (CanvasViewport.zoom) and screen scale (devicePxPerDp). */
    var viewportZoomPx: Double = 1.0
    var viewportDensity: Double = 1.0

    private var lastSyncedState: MapState = doc.map.state

    private val sink = object : MapSceneSink {
        override val wantsMeshes: Boolean = true
        override fun upsert(item: CanvasItem, parts: List<MeshPart>, bounds: Rect) {
            meshes[item] = parts
            invalidateMesh(item)
        }
        override fun remove(item: CanvasItem) {
            meshes.remove(item)
            invalidateMesh(item)
        }
    }

    private val host = object : MapController.Host {
        override fun layerVisible(layer: String?): Boolean {
            val id = (layer ?: DrawingLayers.DEFAULT).takeIf { target -> doc.layers.entries.any { it.id == target } }
                ?: doc.layers.entries.first().id
            return doc.layers.entries.firstOrNull { it.id == id }?.visible == true
        }

        override fun layerEditable(layer: String?): Boolean {
            val id = (layer ?: DrawingLayers.DEFAULT).takeIf { target -> doc.layers.entries.any { it.id == target } }
                ?: doc.layers.entries.first().id
            return doc.layers.activeId == id && doc.layers.writable
        }

        override fun activeLayer(): String? =
            doc.layers.activeId.takeUnless { it == DrawingLayers.DEFAULT }

        override fun night(): Boolean = nightProvider()

        override fun drawingLayer(layer: String?): String =
            (layer ?: DrawingLayers.DEFAULT).takeIf { target -> doc.layers.entries.any { it.id == target } }
                ?: doc.layers.entries.first().id

        override fun mapChanged() {
            mapVersion++
            editor.invalidate?.invoke()
        }

        override fun sourceTapped(node: NodeId, sourceId: String?) {
            if (sourceId == null) {
                openSourcesRequested = true
                mapVersion++
            } else {
                val ref = doc.map.state.nodes[node]?.sources?.firstOrNull { it.id == sourceId } ?: return
                onFollowSource?.invoke(node, ref)
            }
        }
    }

    val controller = MapController(mapEditor, projection, sink, host)

    val parts: List<MapPart> get() = controller.parts

    fun syncAfterUndoRedo() {
        lastSyncedState = doc.map.state
        controller.refresh(announce = false)
        mapVersion++
    }

    fun reprojectForLayersOrTheme() {
        controller.reproject()
    }

    fun pressFromInput(content: Pt, finger: Boolean): Boolean {
        if (editor.readOnly) return false
        val touchPx = MinTouchTarget.value * viewportDensity
        return controller.press(
            p = content,
            zoom = viewportZoomPx.coerceAtLeast(1e-4),
            touchPx = touchPx,
            finger = finger,
            eraser = editor.tool == Tool.ERASER,
            tool = editor.tool,
            connector = relatingMode,
            fingerDraws = editor.finger,
        )
    }

    fun moveFromInput(content: Pt) {
        controller.move(content, viewportZoomPx.coerceAtLeast(1e-4))
    }

    fun releaseFromInput(content: Pt) {
        val wasRelating = relatingMode
        if (wasRelating) relatingMode = false
        controller.release(content)
    }

    fun cancelFromInput() {
        relatingMode = false
        controller.cancel()
    }

    fun newInkEraser(): MapInkErase {
        controller.commitTitle()
        return MapInkErase(
            model = doc.map,
            metrics = metrics,
            layout = { mapEditor.layout() },
            editable = { id -> host.layerEditable(doc.map.state.layers[doc.map.state.rootOf(id)]) },
        )
    }

    fun clippedWetStroke(startContent: Pt, stroke: Stroke): Stroke {
        val cuts = controller.inkCuts(startContent)
        if (cuts.isEmpty()) return stroke
        return stroke.copyForWrite().also { copy ->
            copy.layerId = stroke.layerId
            var acc = copy.cuts
            for (edge in cuts) acc = CutEdges.with(acc, edge)
            copy.cuts = acc
        }
    }

    fun copySelection(cut: Boolean) {
        val frag = controller.copySelected() ?: return
        MapPasteboard.fragment = frag
        editor.selectionClipboard.items = emptyList()
        if (cut) controller.deleteSelected()
    }

    fun pasteAt(at: Pt): Boolean {
        val frag = MapPasteboard.fragment ?: return false
        return controller.paste(frag, at)
    }

    fun chromeMeshes(accent: Rgba): List<MeshPart> {
        val z = viewportZoomPx
        if (z <= 0.0) return emptyList()
        val touchPx = MinTouchTarget.value * viewportDensity
        val chrome = controller.chrome(z, touchPx) ?: return emptyList()
        val tolerance = StrokeTessellator.DEFAULT_TOLERANCE / z
        val plusHandles = chrome.handles.filter { it.kind != MapController.HandleKind.RESIZE }.map { it.center }
        val resize = chrome.handles.firstOrNull { it.kind == MapController.HandleKind.RESIZE }?.center
        return OverlayTessellator.mapChrome(
            outline = chrome.outline,
            handles = plusHandles,
            dropTarget = chrome.dropTarget,
            relationLine = chrome.relationLine,
            relation = chrome.relation,
            zoom = z,
            accent = accent,
            tolerance = tolerance,
            devicePxPerDp = viewportDensity,
            resize = resize,
        )
    }

    fun close() {
        controller.dispose()
        meshes.clear()
    }
}
