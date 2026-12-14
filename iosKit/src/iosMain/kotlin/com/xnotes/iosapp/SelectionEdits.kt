package com.xnotes.iosapp

import com.xnotes.canvas.Selected
import com.xnotes.canvas.SelectionMath
import com.xnotes.canvas.ShapeInteraction
import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.history.*
import com.xnotes.core.infinite.OnCanvas
import com.xnotes.core.infinite.isFinite
import com.xnotes.core.model.*
import com.xnotes.core.shapes.CountKind
import com.xnotes.edit.SelectionCommands
import com.xnotes.platform.ios.CgSurfaceFactory
import platform.UIKit.UIImagePNGRepresentation
import kotlin.math.ceil

internal class SelectionEdits(private val selection: ItemSelection, private val editor: InkEditor) {
    private val canvas get() = editor.session.canvas
    private val pages get() = editor.session.note?.pages.orEmpty()
    private val members get() = selection.members
    private val items get() = members.map(Selected::item)
    private val idle get() = !editor.effectiveReadOnly && !editor.active
    private val editable get() = idle && validMembers()

    internal fun validMembers(): Boolean {
        if (members.isEmpty()) return false
        val model = canvas
        if (model != null) return members.all { model.holds(it.item) && model.layers.editable(it.item) }
        return members.groupBy(Selected::pageIndex).all { (index, group) ->
            val page = pages.getOrNull(index) ?: return@all false
            val present = page.items.toHashSet()
            selection.space.hasPage(index) && group.all { it.item in present && page.layers.editable(it.item) }
        }
    }

    data class Look(
        val color: Rgba?, val width: Double?, val fill: Rgba?,
        val canRestyle: Boolean, val canFill: Boolean, val canMirror: Boolean,
    )

    val look: Look get() {
        editor.revision // Item styles are mutable and do not replace the selection.
        val picked = items
        val styles = picked.map(DrawStyle::of)
        val fills = picked.map { (it as? ShapeItem)?.fillRgba }
        return Look(styles.map { it?.color }.distinct().singleOrNull(), styles.map { it?.width }.distinct().singleOrNull(),
            fills.distinct().singleOrNull(), styles.any { it != null }, fills.any { it != null },
            picked.isNotEmpty() && picked.all { it.mirrorable })
    }

    private fun apply(command: Command?, clear: Boolean = false) {
        if (command == null) return
        editor.begin()
        command.redo()
        if (clear) selection.clear()
        editor.end(command, false)
    }

    private val lone: CanvasItem? get() {
        editor.revision
        return selection.single?.item?.takeIf { editable }
    }

    val canLabel: Boolean get() = labelTarget != null
    val labelTarget: CanvasItem? get() = (lone as? Labelled)?.takeIf { it.takesLabel }

    val canReroute: Boolean get() = ShapeInteraction.canReroute(lone as? ConnectorItem)

    fun reroute() {
        val c = lone as? ConnectorItem ?: return
        if (!ShapeInteraction.canReroute(c)) return
        changeGeometry { page ->
            val margin = selection.space.routeMargin
            val nearby = editor.shapeCandidates(page, Glue.routeArea(c.start.at, c.end.at, margin))
            Glue.reroute(c, nearby, margin)
        }
    }

    data class Count(val kind: CountKind, val n: Int, val range: IntRange)

    val count: Count? get() {
        val item = lone as? ShapeItem ?: return null
        val range = item.shape.nRange ?: return null
        return Count(item.shape.countKind, item.n.coerceIn(range), range)
    }

    fun setCount(n: Int) {
        val item = lone as? ShapeItem ?: return
        val next = n.coerceIn(item.shape.nRange ?: return)
        if (next != item.n) changeGeometry { item.n = next }
    }

    private fun changeGeometry(edit: (Int) -> Unit) {
        val row = selection.single ?: return
        editor.begin()
        val geometry = SelectionGeometry(row, selection, canvas)
        edit(row.pageIndex)
        geometry.changed()
        selection.select(members)
        editor.end(geometry.command(), false)
    }

    val tapePattern: TapePattern? get() {
        editor.revision
        return if (editable) members.firstNotNullOfOrNull { (it.item as? TapeItem)?.pattern } else null
    }

    fun setTapePattern(p: TapePattern) {
        if (!editable) return
        val changes = RepatternTape.of(items.filterIsInstance<TapeItem>(), p)
        if (changes.isNotEmpty()) apply(onOwner(RepatternTape(changes), changes.map { it.tape }))
    }

    fun arrange(how: Arrange) {
        if (!editable) return
        val model = canvas
        if (model != null) apply(SelectionCommands.arrange(model, items, how))
        else apply(SelectionCommands.arrange(pages, members, how), clear = true)
    }

    val canGroup: Boolean get() {
        editor.revision
        return members.groupBy(Selected::pageIndex).values.any { Groups.canGroup(it.map(Selected::item)) }
    }
    val canUngroup: Boolean get() {
        editor.revision
        return Groups.hasGroup(items)
    }

    fun group() {
        if (!editable || !canGroup) return
        val model = canvas
        apply(if (model == null) SelectionCommands.group(pages, members) else Regroup(items, Groups.nextId(model.items)))
    }

    fun ungroup() {
        if (!editable || !canUngroup) return
        apply(Regroup(items.filter { it.group != null }, null))
    }

    fun lock() {
        if (editable) apply(LockItems(items, true), clear = true)
    }

    // DrawingLayers.editable deliberately excludes locked objects. An unlock still requires
    // a visible, writable active layer and an item that belongs to this document.
    private fun DrawingLayers.active(item: CanvasItem) = writable && (item.layerId ?: DrawingLayers.DEFAULT) == activeId

    fun lockedAt(content: Pt): CanvasItem? {
        if (!idle) return null
        val space = selection.space
        val page = space.pageAt(content) ?: return null
        val layers = canvas?.layers ?: pages.getOrNull(page)?.layers ?: return null
        return SelectionMath.pick(selection.items(page), space.toPage(page, content), SelectionMath.PICK_REACH_DP / space.zoom) {
            layers.active(it)
        }?.takeIf { it.locked }
    }

    fun unlock(item: CanvasItem) {
        if (!idle || !item.locked) return
        val model = canvas
        val owned = if (model != null) model.holds(item) && model.layers.active(item)
            else pages.any { it.layers.active(item) && item in it.items }
        if (owned) apply(LockItems(listOf(item), false))
    }

    private fun onOwner(command: Command, changed: List<CanvasItem>): Command =
        canvas?.let { OnCanvas(it, command, changed) } ?: command

    fun restyle(color: Rgba?, width: Double?) {
        if (!editable || (color == null && width == null)) return
        val before = items.mapNotNull { item -> DrawStyle.of(item)?.let { item to it } }.toMap()
        if (before.isEmpty()) return
        // DrawStyle lets a tint or label follow its matching outline. A previously independent
        // color that happens to match the new outline must not start following it on undo.
        val keep = mutableListOf<Command>()
        if (color != null) for (item in before.keys) {
            val fill = (item as? ShapeItem)?.fillRgba
            if (fill != null && fill == color.copy(a = fill.a)) {
                keep += RefillShapes(listOf(RefillShapes.Entry(item, fill, fill)))
            }
            val label = (item as? Labelled)?.label
            if (label != null && label.style.rgba == color.copy(a = label.style.rgba.a)) {
                keep += EditLabel(item, label, label)
            }
        }
        editor.begin()
        for (item in before.keys) SelectionCommands.restyle(item, color, width)
        val changes = SelectionCommands.restyled(before)
        val command = if (changes.isEmpty()) null else {
            val changed = changes.map { it.item }
            canvas?.itemsChanged(changed)
            selection.select(members)
            onOwner(checkNotNull((keep + RestyleItems(changes)).oneEdit()), changed)
        }
        editor.end(command, false)
    }

    /** The one text box selected, with a frame of its own to style. */
    val textBox: TextItem? get() = lone as? TextItem

    fun restyleBox(style: BoxStyle) {
        val box = textBox?.takeIf { it.box != style } ?: return
        apply(onOwner(RestyleBox(box, box.box, style), listOf(box)))
    }

    fun refill(color: Rgba?) {
        if (!editable) return
        val changes = RefillShapes.of(items.filterIsInstance<ShapeItem>(), color)
        if (changes.isNotEmpty()) apply(onOwner(RefillShapes(changes), changes.map { it.shape }))
    }

    fun mirror(upsideDown: Boolean) {
        if (!editable || items.any { !it.mirrorable }) return
        val box = selection.box ?: return
        val transform = SelectionCommands.mirror(box.center, upsideDown)
        val edits = members.groupBy(Selected::pageIndex).map { (page, rows) ->
            SelectionTransform(rows.map(Selected::item), selection.editable(page), selection.items(page), selection.offset(page), canvas)
        }
        editor.begin()
        edits.forEach { it.preview(transform) }
        if (canvas == null && !canTransfer()) {
            edits.forEach { it.cancel() }
            editor.end(null, true)
            return
        }
        val commands = edits.mapNotNull { it.commit() }.toMutableList()
        if (commands.isNotEmpty()) selection.transfer()?.let(commands::add)
        if (members.size == 1 && members.single().item is ShapeItem) selection.select(members)
        else selection.box = box.copy(angle = -box.angle)
        editor.end(commands.oneEdit(), false)
    }

    /** Moving an endpoint off its page would also detach its connector. Keep a protected
     * connector and its binding intact by cancelling the whole preview before that transfer. */
    internal fun canTransfer(): Boolean {
        val leaving = mutableMapOf<Int, MutableSet<CanvasItem>>()
        for (row in members) {
            val target = selection.landing(row) ?: return false
            if (!pages[target].layers.writable || !selection.space.writable(target)) return false
            if (target != row.pageIndex) leaving.getOrPut(row.pageIndex) { mutableSetOf() }.add(row.item)
        }
        return leaving.all { (index, departing) -> canDetach(index, departing) }
    }

    internal fun canDetach(index: Int, departing: Set<CanvasItem>): Boolean {
        val layers = canvas?.layers ?: pages[index].layers
        return selection.items(index).none { item ->
            item is ConnectorItem && !layers.editable(item) &&
                (item.start.target in departing || item.end.target in departing)
        }
    }

    fun moveToLayer(id: String) {
        if (!editable) return
        val panels = editor.panels
        if (panels.layers.entries.none { it.id == id && it.visible && !it.locked }) return
        // Layer IDs are page-local. A page's layer menu only acts on its own part of a selection.
        val picked = members.filter { (page, item) ->
            (canvas != null || pages[page] === panels.page) && (item.layerId ?: DrawingLayers.DEFAULT) != id
        }
        if (picked.isNotEmpty()) panels.edit { picked.forEach { it.item.layerId = id } }
    }

    fun copyAsImage(): ByteArray? {
        if (editor.active || !validMembers()) return null
        val layers = members.groupBy(Selected::pageIndex).map { (page, rows) ->
            val picked = rows.mapTo(HashSet(), Selected::item)
            selection.offset(page) to selection.items(page).filter { it in picked }.forExport()
        }
        val bounds = layers.flatMap { (origin, group) ->
            group.map { it.paintBounds().translate(origin.x, origin.y) }
        }.reduceOrNull(Rect::union) ?: return null
        if (!bounds.isFinite() || bounds.w <= 0 || bounds.h <= 0) return null
        val width = ceil(bounds.w * 2).toInt()
        val height = ceil(bounds.h * 2).toInt()
        // Stay within Android's 4096² pixel budget even for distant items on an infinite canvas.
        if (width.toLong() * height > 4096L * 4096L) return null
        val surface = CgSurfaceFactory.create(width, height)
        return try {
            surface.fill(Rgba(0, 0, 0, 0))
            surface.withRenderer { renderer ->
                renderer.scale(2.0, 2.0)
                for ((origin, group) in layers) renderer.withSave {
                    renderer.translate(origin.x - bounds.x, origin.y - bounds.y)
                    group.forEach { it.paint(renderer) }
                }
            }
            UIImagePNGRepresentation(surface.image())?.toByteArray()
        } finally { surface.recycle() }
    }
}
