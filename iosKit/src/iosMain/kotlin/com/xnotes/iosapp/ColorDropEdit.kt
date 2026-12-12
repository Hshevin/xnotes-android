package com.xnotes.iosapp

import com.xnotes.core.fill.*
import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.history.*
import com.xnotes.core.infinite.*
import com.xnotes.core.model.*
import com.xnotes.platform.ios.CgTextMeasurer

/** A colour drag works on one immutable snapshot per page, layer and view transform. */
internal class ColorDropEdit(
    private val editor: InkEditor,
    val index: Int,
    val window: Rect,
    val zoom: Double,
    val density: Double,
) {
    private val page = editor.session.note?.pages?.get(index)
    private val canvas = editor.session.canvas
    private val layers = page?.layers ?: requireNotNull(canvas).layers
    private val layer = layers.activeId
    private val version = editor.revision
    private val originals = (page?.items ?: requireNotNull(canvas).itemsIn(window)).filter(layers::editable)
    private val snapshot = originals.deepCopyAll(CgTextMeasurer).also { items ->
        // General-purpose duplication covers a tape again. Colour drops have to see the current face.
        items.forEachIndexed { i, copy -> if (copy is TapeItem) copy.peeled = (originals[i] as TapeItem).peeled }
    }
    private val grid = FillGrid.fitting(window, if (page != null) 2.0 else zoom * density, 9_000_000L)
    private var map: FillMap? = null

    fun valid(): Boolean = editor.revision == version && !editor.active && !editor.effectiveReadOnly &&
        layers.activeId == layer && layers.writable && editor.session.note?.pages?.getOrNull(index) === page

    /** Called sequentially on a background dispatcher. No live item or mutable editor access here. */
    fun decide(at: Pt, color: Rgba, cancelled: () -> Boolean = { false }): DropAction {
        if (!window.contains(at)) return DropAction.None
        val reach = 4.0 / zoom
        ColorDrop.lineAt(snapshot, at, reach)?.let { return DropAction.Recolour(it) }
        val fill = map ?: ColorDrop.map(snapshot, grid, cancelled)?.also { map = it } ?: return DropAction.None
        if (cancelled()) return DropAction.None
        val smallHole = (6.0 / 25.4 * 132.0 / zoom * grid.scale).toInt()
        return ColorDrop.decide(snapshot, fill, at, color, reach, smallHole)
    }

    fun preview(action: DropAction, color: Rgba): CanvasItem? = when (action) {
        is DropAction.Recolour -> action.item.deepCopy(CgTextMeasurer).also { copy ->
            if (copy is TextItem) copy.rgba = color
            else DrawStyle.of(copy)?.copy(color = color)?.applyTo(copy)
        }
        is DropAction.AddFill -> action.fill
        is DropAction.FillShape, is DropAction.Refill -> {
            val shape = if (action is DropAction.FillShape) action.shape else (action as DropAction.Refill).fill
            (shape.deepCopy(CgTextMeasurer) as ShapeItem).also { it.fillRgba = color.copy(a = shape.fillRgba?.a ?: 255) }
        }
        else -> null
    }

    /** Resolve a probe only against its exact source items. One command covers any fills it replaces. */
    fun command(action: DropAction, color: Rgba): Command? {
        val items = page?.items ?: requireNotNull(canvas).items
        fun original(copy: CanvasItem): CanvasItem? = originals.getOrNull(snapshot.indexOfFirst { it === copy })?.takeIf { item ->
            layers.editable(item) && (canvas?.containsRef(item) ?: items.any { it === item })
        }
        fun changed(item: CanvasItem, command: Command) =
            if (canvas == null) command else OnCanvas(canvas, command, listOf(item))
        if (layers.activeId != layer || !layers.writable || editor.effectiveReadOnly ||
            editor.session.note?.pages?.getOrNull(index) !== page) return null
        return when (action) {
            is DropAction.Recolour -> {
                val item = original(action.item) ?: return null
                if (item is TextItem) {
                    val before = BoxBase.of(item)
                    changed(item, BoxEdit(item, RebaseBox(item, before, before.copy(color = color))))
                } else {
                    val before = DrawStyle.of(item) ?: return null
                    changed(item, RestyleItems(listOf(RestyleItems.Entry(item, before, before.copy(color = color)))))
                }
            }
            is DropAction.FillShape, is DropAction.Refill -> {
                val shape = if (action is DropAction.FillShape) action.shape else (action as DropAction.Refill).fill
                val target = original(shape) as? ShapeItem ?: return null
                changed(target, RefillShapes(listOf(ColorDrop.refill(target, color))))
            }
            is DropAction.AddFill -> {
                val gone = action.replaced.map { original(it) ?: return null }
                val after = items.filterNot { item -> gone.any { it === item } }
                val above = action.above?.let { original(it) ?: return null }
                val at = if (above == null) PageLayers.underText(after) else after.indexOfFirst { it === above } + 1
                layers.adopt(action.fill)
                if (canvas != null) {
                    val insert = InsertCanvasItem(canvas, action.fill, at)
                    if (gone.isEmpty()) insert else CompositeCommand(listOf(EraseCanvasItems.capture(canvas, gone), insert))
                } else {
                    val target = requireNotNull(page)
                    if (gone.isEmpty()) InsertItem(target, action.fill, at)
                    else ReplacePageItems(target, items.toList(), after.toMutableList().apply { add(at, action.fill) })
                }
            }
            DropAction.NotClosed, DropAction.None -> null
        }
    }
}
