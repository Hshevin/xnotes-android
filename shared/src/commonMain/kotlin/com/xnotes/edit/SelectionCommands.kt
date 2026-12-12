package com.xnotes.edit

import com.xnotes.canvas.Selected
import com.xnotes.core.geometry.Affine
import com.xnotes.core.geometry.Pt
import com.xnotes.core.history.*
import com.xnotes.core.infinite.InfiniteDocument
import com.xnotes.core.infinite.ReplaceCanvasItems
import com.xnotes.core.infinite.sameOrder
import com.xnotes.core.model.*

/** Build the same selection edits for either host. Arrange and group return unapplied commands. */
object SelectionCommands {
    private fun List<Command>.together(): Command? = when (size) {
        0 -> null
        1 -> first()
        else -> CompositeCommand(this)
    }

    private fun reorder(items: List<CanvasItem>, selected: List<CanvasItem>, how: Arrange,
                        command: (List<CanvasItem>, List<CanvasItem>) -> Command): Command? {
        val before = items.toList()
        val picked = selected.toHashSet()
        val after = arrangeOrder(before, picked::contains, how, CanvasItem::paintBounds)
        return if (sameOrder(before, after)) null else command(before, after)
    }

    fun arrange(pages: List<Page>, selection: List<Selected>, how: Arrange): Command? =
        selection.groupBy(Selected::pageIndex).mapNotNull { (index, group) ->
            val page = pages.getOrNull(index) ?: return@mapNotNull null
            reorder(page.items, group.map(Selected::item), how) { before, after -> ReorderItems(page, before, after) }
        }.together()

    fun arrange(canvas: InfiniteDocument, selection: List<CanvasItem>, how: Arrange): Command? =
        reorder(canvas.items, selection, how) { before, after -> ReplaceCanvasItems(canvas, before, after) }

    /** IDs are document-wide, but a group never spans two pages. */
    fun group(pages: List<Page>, selection: List<Selected>): Command? {
        var next = Groups.nextId(pages.flatMap(Page::items))
        return selection.groupBy(Selected::pageIndex).values.filter { it.size >= 2 }
            .map { Regroup(it.map(Selected::item), next++) }.together()
    }

    fun mirror(center: Pt, upsideDown: Boolean): Affine =
        if (upsideDown) Affine.scaleAbout(center, 1.0, -1.0) else Affine.scaleAbout(center, -1.0, 1.0)

    fun restyle(item: CanvasItem, color: Rgba?, width: Double?) {
        val current = DrawStyle.of(item) ?: return
        DrawStyle(color ?: current.color, width ?: current.width).applyTo(item)
    }

    /** The width a tape accepts may differ from the one requested. Record what it actually took. */
    fun restyled(baseline: Map<CanvasItem, DrawStyle>): List<RestyleItems.Entry> =
        baseline.mapNotNull { (item, before) ->
            DrawStyle.of(item)?.takeIf { it != before }?.let { RestyleItems.Entry(item, before, it) }
        }
}
