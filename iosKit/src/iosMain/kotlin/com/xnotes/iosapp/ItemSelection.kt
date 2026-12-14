package com.xnotes.iosapp

import androidx.compose.runtime.*
import com.xnotes.canvas.*
import com.xnotes.core.geometry.*
import com.xnotes.core.history.*
import com.xnotes.core.infinite.*
import com.xnotes.core.model.*
import com.xnotes.core.tools.Tool
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.map.ui.MapPasteboard
import com.xnotes.platform.ios.CgTextMeasurer
import kotlin.math.atan2

internal val Tool.selectsItems get() = this == Tool.SELECT || this == Tool.LASSO

internal val InkEditor.selecting: Boolean
    get() = tool.selectsItems || (tool == Tool.SHAPE && (!tools.shapeConfig.placesCorners || !selection?.members.isNullOrEmpty()))

internal class ItemSelection(private val editor: InkEditor, internal val space: InkSpace, private val redraw: () -> Unit) {
    val edits = SelectionEdits(this, editor)
    private val note = editor.session.note
    private val canvas = editor.session.canvas
    private val canvasSelection = canvas?.let(::CanvasSelection)
    var members by mutableStateOf(emptyList<Selected>()); private set
    internal var box: Obb? = null
    internal val single get() = members.singleOrNull()
    internal val connector get() = single?.item as? ConnectorItem
    private val shape get() = single?.item as? ShapeItem
    private val margin get() = OverlayTessellator.FRAME_MARGIN_PX / space.zoom +
        (shape?.takeIf { it.frameObb() != null }?.framePad ?: 0.0)
    val frame get() = if (connector == null) box?.grow(margin) else null
    internal val handles: List<ResizeHandle> get() {
        val chrome = frame ?: return emptyList()
        val item = shape
        if (item?.shape?.isEndpointShape == true) return ResizeMath.handles(item, offset(single!!.pageIndex))
        val all = ResizeMath.obbHandles(chrome)
        return if (item?.shape?.keepsAspect == true) all.filter { it.id in corners } else all
    }
    internal val grip get() = frame?.takeUnless { shape?.shape?.isEndpointShape == true }?.let {
        ResizeMath.obbRotateGrip(it, OverlayTessellator.GRIP_ARM_PX / (space.zoom * space.density))
    }
    internal var control: SelectionControl? = null
        private set
    private var lastTap: ControlTap? = null
    val ring = mutableListOf<Pt>()
    private var down: Pt? = null
    private var startBox: Obb? = null
    private var handle: ResizeHandle? = null
    private var rotating = false
    private var moved = false
    private var transforms = emptyList<SelectionTransform>()
    val tracking get() = down != null
    private var destination by mutableStateOf<Pt?>(null)
    /** Where blank paper or a locked item was last tapped. */
    val spot get() = destination.takeIf { members.isEmpty() }
    private var clipboard by editor.selectionClipboard::items
    val canPaste get() = (clipboard.isNotEmpty() || (canvas != null && MapPasteboard.fragment != null)) &&
        destination?.let(space::pageAt)?.let(space::writable) == true
    /** Where the floating bar points, in view points: the frame and its grip, or the paste spot; null while a drag is under way. */
    var anchor by mutableStateOf<Rect?>(null); private set

    fun place() {
        val chrome = frame ?: box
        val content = when {
            tracking -> null
            chrome != null -> Rect.bounding(chrome.corners() + listOfNotNull(grip))
            else -> destination?.let { Rect(it.x, it.y, 0.0, 0.0) }
        }
        val next = content?.let { space.onScreen(Rect((it.x - space.origin.x) * space.zoom, (it.y - space.origin.y) * space.zoom, it.w * space.zoom, it.h * space.zoom)) }
        if (next != anchor) anchor = next
    }

    internal fun items(page: Int) = canvas?.items ?: note!!.pages[page].items
    internal fun editable(page: Int) = canvas?.editableItems ?: note!!.pages[page].editableItems
    internal fun offset(page: Int) = space.fromPage(page, Pt.ZERO)

    internal fun select(picked: List<Selected>) {
        lastTap = null
        members = if (canvasSelection != null) {
            canvasSelection.select(picked.map { it.item }); canvasSelection.items.map { Selected(0, it) }
        } else picked.groupBy { it.pageIndex }.flatMap { (page, group) ->
            Groups.withMembers(group, editable(page).map { Selected(page, it) }, Selected::item)
        }
        refreshBox()
        redraw()
    }

    private fun refreshBox() {
        val lone = single
        val obb = (lone?.item as? ShapeItem)?.frameObb()
        box = if (obb != null) {
            val origin = offset(lone.pageIndex)
            obb.translate(origin.x, origin.y)
        } else if (canvasSelection != null) {
            canvasSelection.refreshBox()
            canvasSelection.box
        } else members.map { (page, item) ->
            val shift = offset(page); item.bounds().translate(shift.x, shift.y)
        }.reduceOrNull(Rect::union)?.let(Obb::fromAabb)
    }

    fun clear() { cancel(); destination = null; select(emptyList()) }

    fun begin(at: Pt, abort: () -> Unit = ::cancel) {
        if (editor.active || editor.effectiveReadOnly || tracking || beginGrab(at, false, abort)) return
        if (editor.tool == Tool.SHAPE) return
        lastTap = null
        editor.begin(abort)
        down = at
        moved = false
        ring.add(at)
    }

    private data class Grab(
        val rotate: Boolean, val resize: ResizeHandle?, val dot: ShapeDot?, val joint: ConnectorEdit?,
        val endpoint: HandleId?, val slide: Boolean,
    ) {
        val specific get() = dot != null || joint != null || endpoint != null || slide
    }

    private fun hit(at: Pt, finger: Boolean): Grab? {
        val row = single
        val item = row?.item
        val local = row?.let { space.toPage(it.pageIndex, at) } ?: at
        val target = space.controlReach
        val chrome = frame
        val inCore = chrome?.let { it.contains(at) && it.center.distanceTo(at) <= target / 2 } == true
        val nearest = handles.minByOrNull { it.content.distanceTo(at) }
        val handleDistance = nearest?.content?.distanceTo(at) ?: Double.MAX_VALUE
        val gripDistance = grip?.distanceTo(at) ?: Double.MAX_VALUE
        val dot = (item as? ShapeItem)?.let { ShapeDot.grab(it, local, target, space.minEdge) }
            ?.takeIf { it.at.distanceTo(local) <= minOf(handleDistance, gripDistance) }
        val joint = (item as? ConnectorItem)?.let { ConnectorEdit.grab(it, local, target) }
        val rotate = !inCore && gripDistance <= target && gripDistance < handleDistance
        val resize = nearest?.takeIf { !inCore && !rotate && handleDistance <= target }
        val endpoint = resize?.id?.takeIf { it == HandleId.START || it == HandleId.END }
        val slide = item is Labelled && item.labelSlides && item.labelContains(local) && !rotate && resize == null
        val grab = Grab(rotate, resize, dot, joint, endpoint, slide)
        if (!grab.specific && !rotate && resize == null) {
            val hit = when {
                item is ConnectorItem -> item.touches(local, target)
                item is ShapeItem && editor.tool == Tool.SHAPE && !finger -> item.touches(local, ShapeInteraction.OUTLINE_GRAB / space.zoom)
                else -> chrome?.contains(at) == true
            }
            if (!hit) return null
        }
        return grab
    }

    fun dismissOutside(at: Pt) {
        if (!editor.active && editor.selecting && members.isNotEmpty() && (!validMembers() || hit(at, finger = true) == null)) clear()
    }

    /** A finger may grab an existing selection even with finger drawing disabled. */
    fun beginGrab(at: Pt, finger: Boolean, abort: () -> Unit): Boolean {
        if (editor.active || editor.effectiveReadOnly || tracking || members.isEmpty()) return false
        if (!validMembers()) { clear(); return false }
        val grab = hit(at, finger) ?: return false
        space.stopMomentum()
        editor.begin(abort)
        down = at
        moved = false
        startBox = box
        if (grab.specific) {
            control = SelectionControl(checkNotNull(single), this, editor, grab.dot, grab.joint, grab.endpoint)
        } else {
            lastTap = null
            rotating = grab.rotate
            handle = grab.resize
            transforms = members.groupBy { it.pageIndex }.map { (page, group) ->
                SelectionTransform(group.map { it.item }, editable(page), items(page), offset(page), canvas,
                    releaseConnector = connector != null)
            }
        }
        redraw()
        return true
    }

    fun move(at: Pt) {
        val start = down ?: return
        val grabbedControl = control
        val slop = if (grabbedControl == null) Space.s4.value.toDouble() else ShapeInteraction.DRAG_SLOP
        if (!moved && start.distanceTo(at) * space.zoom < slop) return
        if (startBox != null && (editor.effectiveReadOnly || !validMembers())) { cancel(); return }
        moved = true
        val original = startBox
        if (grabbedControl != null) {
            grabbedControl.drag(at)
            refreshBox()
            editor.invalidate?.invoke()
        } else if (original == null) {
            if (editor.tool == Tool.LASSO) {
                if (ring.last() != at) ring.add(at)
            } else if (ring.size == 1) ring.add(at) else ring[1] = at
        } else {
            val delta = at - start
            val grabbed = handle
            val transform = when {
                rotating -> {
                    fun angle(point: Pt) = atan2(point.y - original.center.y, point.x - original.center.x)
                    val turn = angle(at) - angle(start)
                    box = original.copy(angle = original.angle + turn)
                    Affine.rotateAbout(original.center, turn)
                }
                grabbed != null -> ResizeMath.obbResize(original, grabbed.id, grabbed.content + delta, margin).also { box = it.obb }.transform
                else -> Affine.translateBy(delta.x, delta.y).also { box = original.translate(delta.x, delta.y) }
            }
            transforms.forEach { it.preview(transform) }; editor.invalidate?.invoke()
        }
        redraw()
    }

    private fun pick(at: Pt): List<Selected> {
        val page = space.pageAt(at) ?: return emptyList()
        val hit = SelectionMath.pick(editable(page), space.toPage(page, at), SelectionMath.PICK_REACH_DP / space.zoom)
        return listOfNotNull(hit?.let { Selected(page, it) })
    }

    private fun enclosed(): List<Selected> {
        val band = Rect.bounding(ring)
        val lasso = editor.tool == Tool.LASSO
        if (canvas != null) {
            val candidates = canvas.itemsIn(band).filter(canvas.layers::editable)
            val hits = if (lasso) SelectionMath.lassoMembers(candidates, ring) else SelectionMath.bandMembers(candidates, band)
            return hits.map { Selected(0, it) }
        }
        val pages = note!!.pages
        val paper = pages.indices.map { checkNotNull(space.paper(it)) }
        return if (lasso) SelectionMath.lassoMembers(pages, paper, ring, space::toPage)
        else SelectionMath.bandMembers(pages, paper, band, space::toPage)
    }

    fun finish(at: Pt, time: Long = (platform.Foundation.NSProcessInfo.processInfo.systemUptime * 1000).toLong()) {
        if (!tracking) return
        move(at)
        if (!tracking) return
        if (editor.effectiveReadOnly || (startBox != null && !validMembers())) { cancel(); return }
        val grabbed = control
        val command = if (grabbed != null) {
            lastTap = if (moved) null else grabbed.tap(time, lastTap)
            refreshBox()
            grabbed.commit()
        } else if (startBox != null) {
            if (note != null && moved && !edits.canTransfer()) { cancel(); return }
            val edits = transforms.mapNotNull { it.commit() }.toMutableList()
            if (edits.isNotEmpty()) transfer()?.let(edits::add)
            edits.oneEdit()
        } else {
            select(if (moved) enclosed() else pick(at))
            if (members.isNotEmpty()) editor.mapSession?.controller?.clearSelection()
            else if (!moved) editor.mapSession?.controller?.tapBlank(at, mapTool = false)
            null
        }
        destination = members.firstOrNull()?.let { space.fromPage(it.pageIndex, it.item.centroid()) } ?: at
        reset(); editor.end(command, false); redraw()
    }

    internal fun landing(row: Selected): Int? {
        val shift = offset(row.pageIndex); val bounds = row.item.bounds().translate(shift.x, shift.y)
        space.pageAt(bounds.center)?.let { return it }
        return note!!.pages.indices.filter { space.paper(it)?.intersects(bounds) == true }.minByOrNull { space.paper(it)!!.distanceTo(bounds.center) }
    }

    internal fun transfer(): Command? {
        val pages = note?.pages ?: return null
        val entries = mutableListOf<TransferItems.Transfer>()
        val next = members.map { row ->
            val target = landing(row)
            if (target == null || target == row.pageIndex || !space.writable(target)) row else {
                val shift = space.toPage(target, offset(row.pageIndex))
                entries += TransferItems.Transfer(pages[row.pageIndex], pages[target], row.item, shift.x, shift.y)
                Selected(target, row.item)
            }
        }
        if (entries.isEmpty()) return null
        val originalSlots = entries.groupBy { it.from }.mapValues { (owner, group) ->
            val departing = group.map { it.item }.toSet()
            owner.items.withIndex().filter { it.value in departing }
        }
        val transfer = TransferItems(entries)
        val moved = object : Command by transfer {
            override fun undo() {
                transfer.undo()
                for ((owner, slots) in originalSlots) {
                    for ((_, item) in slots) owner.items.remove(item)
                    for ((index, item) in slots) owner.items.add(index, item)
                }
            }
        }
        moved.redo(); members = next
        val crossed = entries.map { it.item }.toSet()
        return (listOf(moved) + entries.flatMap { listOf(it.from, it.to) }.distinct().mapNotNull { detachLost(it.items, crossed) }).oneEdit()
    }

    fun cancel() {
        if (!tracking) return
        lastTap = null
        control?.cancel()
        transforms.forEach { it.cancel() }
        startBox?.let { box = it; editor.invalidate?.invoke() }
        reset(); editor.end(null, true); redraw()
    }

    private fun reset() { down = null; startBox = null; control = null; ring.clear(); handle = null; rotating = false; transforms = emptyList() }

    private fun validMembers() = edits.validMembers()

    fun delete() {
        if (editor.effectiveReadOnly || editor.active || !validMembers()) return
        val gone = members.map(Selected::item).toSet()
        val owners = members.map(Selected::pageIndex).distinct()
        if (owners.any { !edits.canDetach(it, gone) }) return
        val command = canvas?.let { EraseCanvasItems.capture(it, members.map(Selected::item)) } ?: owners.map { page ->
            val owner = note!!.pages[page]; val before = owner.items.toList()
            ReplacePageItems(owner, before, before.filterNot { it in gone })
        }.oneEdit() ?: return
        editor.begin(); command.redo()
        val result = (listOf(command) + owners.mapNotNull { detachLost(items(it), gone) }).oneEdit()
        select(emptyList()); editor.end(result, false)
    }

    private fun detachLost(items: List<CanvasItem>, changed: Set<CanvasItem>): Command? {
        val present = items.toHashSet()
        val commands = items.filterIsInstance<ConnectorItem>().mapNotNull { connector ->
            fun detached(end: ConnectorEnd) = if (end.target != null && end.target !in present && (end.target in changed || connector in changed)) end.loose() else end
            val start = detached(connector.start); val end = detached(connector.end)
            if (start === connector.start && end === connector.end) return@mapNotNull null
            val before = connector.snapshotGeometry(); connector.start = start; connector.end = end
            TransformItems(listOf(connector), listOf(before), listOf(connector.snapshotGeometry()))
        }
        return commands.oneEdit()
    }

    fun cut() { copy(); delete() }

    fun copy() {
        if (editor.active || !validMembers()) return
        MapPasteboard.fragment = null
        clipboard = members.map(Selected::item).deepCopyAll(CgTextMeasurer).onEachIndexed { index, clone ->
            val origin = offset(members[index].pageIndex); clone.translate(origin.x, origin.y)
        }
    }

    fun insert(duplicate: Boolean) {
        if (editor.effectiveReadOnly || editor.active) return
        if (!duplicate && canvas != null && clipboard.isEmpty() && MapPasteboard.fragment != null) {
            val at = destination ?: return
            if (space.writable(0)) editor.mapSession?.pasteAt(at)
            destination = null; place(); redraw()
            return
        }
        val copies = if (duplicate) {
            if (!validMembers()) return
            val clones = members.map(Selected::item).deepCopyAll(CgTextMeasurer)
            members.mapIndexed { index, row -> Selected(row.pageIndex, clones[index].also { it.translate(NUDGE, NUDGE) }) }
        } else {
            val at = destination ?: return
            val page = space.pageAt(at) ?: return
            if (!space.writable(page) || clipboard.isEmpty()) return
            val source = clipboard.map(CanvasItem::bounds).reduce(Rect::union)
            val target = space.toPage(page, box?.let { Rect.bounding(it.corners()).topLeft + Pt(NUDGE, NUDGE) } ?: at)
            clipboard.deepCopyAll(CgTextMeasurer).map { clone ->
                clone.translate(target.x - source.left, target.y - source.top); Selected(page, clone)
            }
        }
        Groups.refresh(copies.map(Selected::item), canvas?.items ?: note!!.pages.flatMap(Page::items))
        val commands = copies.groupBy(Selected::pageIndex).map { (page, group) ->
            val additions = group.map { it.item.also { clone -> clone.layerId = null } }
            editor.audio.stamp(additions)
            canvas?.let { AddCanvasItems(it, additions) } ?: AddItems(note!!.pages[page], additions)
        }.oneEdit() ?: return
        editor.begin(); commands.redo(); select(copies); editor.end(commands, false)
    }

    /** Pastes as if [at] had been tapped. */
    fun pasteAt(at: Pt) {
        if (editor.effectiveReadOnly || editor.active) return
        clear()
        destination = at
        insert(false)
    }

    /** Everything unlocked on the canvas, or on page [page]. */
    fun selectAll(page: Int) = select(editable(page).map { Selected(page, it) })

    companion object {
        private const val NUDGE = 24.0
        private val corners = setOf(HandleId.TL, HandleId.TR, HandleId.BL, HandleId.BR)
    }
}
