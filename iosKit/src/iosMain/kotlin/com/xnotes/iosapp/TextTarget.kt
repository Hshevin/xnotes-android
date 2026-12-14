package com.xnotes.iosapp

import com.xnotes.core.geometry.*
import com.xnotes.core.history.*
import com.xnotes.core.infinite.*
import com.xnotes.core.model.*
import com.xnotes.core.pal.FontSpec
import com.xnotes.core.shapes.ShapeKind
import com.xnotes.core.text.*
import com.xnotes.edit.FlowTextInput
import com.xnotes.platform.ios.CgTextMeasurer
import kotlin.math.abs
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

internal data class TextMark(val page: Int, val rect: Rect, val turn: Double = 0.0)

internal abstract class TextTarget(val flow: TextFlow) {
    open val rich = true
    open val page = false
    private val relay = History(0).apply { onPush = { typed(it) } }
    protected open fun typed(command: Command) = committed(command)
    open fun breakTyping() {}
    open fun selectionChanged() {}
    open fun finish() {}
    val input = FlowTextInput(flow, relay)
    abstract fun committed(command: Command)
    abstract fun hit(page: Int, point: Pt): FlowPos
    open fun tap(page: Int, point: Pt): FlowPos = hit(page, point)
    abstract fun caret(pos: FlowPos): TextMark?
    abstract fun rects(range: FlowRange): List<TextMark>
    open fun reflectPreview() {}
    open fun writable() = true
    open fun border(): TextMark? = null
}

internal class PageText(private val editor: InkEditor, private val images: PageImages) : TextTarget(editor.session.note!!.flow) {
    override val page = true
    override fun writable() = !editor.effectiveReadOnly
    private val frame get() = images.flow(false)
    override fun committed(command: Command) {
        val doc = checkNotNull(editor.session.note)
        val pages = images.overflowPages(false).map { AddPageAuto(doc, it, doc.pages.size).also { add -> add.redo() } }
        editor.recordText(if (pages.isEmpty()) command else CompositeCommand(listOf(command) + pages))
    }
    fun layoutPreview() {
        if (input.marked != null) images.overflowPages(true) else images.clearPreviewPages()
    }
    fun beyondEnd(page: Int, point: Pt) = frame.hitTest(page, point) == FlowHit.BeyondEnd
    override fun tap(page: Int, point: Pt): FlowPos {
        if (!beyondEnd(page, point)) return hit(page, point)
        val slots = frame.emptyLinesToReach(page, point.y, images.slotHeight)
        if (slots <= 0 && flow.paragraphs.isNotEmpty()) return flow.endPos()
        val (command, pos) = FlowEditor(flow).appendEmptyLines(maxOf(1, slots))
        committed(command); editor.invalidate?.invoke()
        return pos
    }
    override fun hit(page: Int, point: Pt): FlowPos = when (val hit = frame.hitTest(page, point)) {
        is FlowHit.Caret -> hit.pos
        is FlowHit.Checkbox -> FlowPos(hit.paraIndex, 0)
        FlowHit.BeyondEnd -> flow.endPos()
    }
    override fun caret(pos: FlowPos): TextMark? {
        frame.caretRect(pos)?.let { return TextMark(it.first, it.second) }
        if (flow.paragraphs.isNotEmpty()) return null
        val page = frame.firstPage
        val bounds = frame.pages.getOrNull(page)?.contentRect ?: return null
        return TextMark(page, Rect(bounds.x, bounds.y, 1.0, CgTextMeasurer.lineHeight(FontSpec(flow.defaultSizePt, flow.defaultFace))))
    }
    /** The room for words on the page [pos] is on. */
    fun width(pos: FlowPos): Double? = frame.pages.getOrNull(frame.caretRect(pos)?.first ?: frame.firstPage)?.contentRect?.w
    fun slices(table: FlowTable) = frame.fragsOf(table)
    override fun rects(range: FlowRange) = frame.selectionRects(range).map { TextMark(it.first, it.second) }
}

internal abstract class ObjectText(
    protected val editor: InkEditor,
    val pageIndex: Int?,
    flow: TextFlow,
) : TextTarget(flow) {
    protected val canvas = editor.session.canvas
    protected val sheet = pageIndex?.let { editor.session.note?.pages?.getOrNull(it) }
    protected val items get() = canvas?.items ?: sheet?.items.orEmpty()
    protected val layers get() = canvas?.layers ?: sheet?.layers
    abstract val item: CanvasItem
    protected fun present() = canvas?.holds(item) ?: items.any { it === item }
    override fun writable() = !editor.effectiveReadOnly && layers?.editable(item) == true &&
        (canvas != null || sheet != null && editor.session.note?.pages?.getOrNull(pageIndex!!) === sheet)
    protected fun indexed(edit: Command, touched: List<CanvasItem> = listOf(item)): Command {
        val doc = canvas ?: return edit
        doc.itemsChanged(touched)
        return OnCanvas(doc, edit, touched)
    }
}

internal class ItemText(editor: InkEditor, override val item: TextItem, pageIndex: Int?) :
    ObjectText(editor, pageIndex, item.flow) {
    private val created = !present()
    private var draft = created
    private val session = Any()
    private val frame get() = item.content.frame
    private var preview = false
    private var revealed: Paragraph? = null
    private var held: FlowPos? = null
    private var burst: Burst? = null

    private class Step(val session: Any, edit: Command) : Command by edit

    // A paragraph edit swaps complete snapshots. Retaining just the first and last keeps typing bounded.
    private class Typing(private val first: FlowEditParagraph) : Command {
        var last = first
        override fun undo() = first.undo()
        override fun redo() = last.redo()
    }

    private class Burst(val para: Paragraph, first: FlowEditParagraph, val add: Command?, val follow: GlueFollow) {
        val edit = Typing(first)
        var time = TimeSource.Monotonic.markNow()
        var step: Step? = null
    }

    private class Remove(private val insert: InsertItem) : Command {
        override fun undo() = insert.redo()
        override fun redo() = insert.undo()
    }

    override fun writable() = super.writable() && (draft || present())
    override fun breakTyping() { burst = null }

    private fun attach(): Command {
        editor.audio.stamp(item)
        return (canvas?.let { AddCanvasItem(it, item) } ?: AddItem(checkNotNull(sheet), item)).also { it.redo() }
    }

    override fun reflectPreview() {
        if (!preview && input.marked == null) return
        preview = input.marked != null
        item.retype()
        when {
            draft && item.text.isEmpty() -> if (canvas != null) canvas.remove(item) else sheet?.items?.remove(item)
            draft && !present() -> attach()
            present() -> canvas?.itemChanged(item)
        }
    }

    override fun typed(command: Command) = record(command, command as? FlowEditParagraph)
    override fun committed(command: Command) = record(command, null)

    private fun record(command: Command, typing: FlowEditParagraph?) {
        if (!writable()) { command.undo(); return }
        preview = false
        val para = flow.paragraphs.getOrNull(input.selection.end.para)
        val previous = burst?.takeIf {
            typing != null && editor.session.dirty && it.para === para && it.time.elapsedNow() < 2.seconds &&
                editor.history.nextUndo === it.step && !editor.history.canRedo
        }
        val add = if (draft) attach() else previous?.add
        draft = false
        val follow = previous?.follow ?: GlueFollow.of(listOf(item), items.filter(checkNotNull(layers)::editable),
            { it in items }, rigid = false, pin = false)
        val next = if (typing != null && para != null) {
            if (previous != null) editor.history.takeLastWhile { it === previous.step }
            (previous ?: Burst(para, typing, add, follow)).also {
                it.edit.last = typing
                it.time = TimeSource.Monotonic.markNow()
            }
        } else null
        burst = next
        item.retype()
        val edit = BoxEdit(item, next?.edit ?: command)
        val combined = if (follow.isEmpty) edit else {
            follow.follow(Affine.IDENTITY)
            CompositeCommand(listOf(edit, TransformItems(follow.items, follow.startSnapshots, follow.items.map { it.snapshotGeometry() })))
        }
        val change = indexed(combined, listOf(item) + follow.items)
        val step = Step(session, if (add == null) change else CompositeCommand(listOf(add, change)))
        next?.step = step
        editor.recordText(step)
    }

    override fun finish() {
        breakTyping()
        val open = revealed != null
        item.revealedMath = { -1 }
        if (open) item.reflow()
        if (!present()) return
        if (item.text.isBlank() && writable()) {
            val steps = editor.history.takeLastWhile { it is Step && it.session === session }
            val remove = canvas?.let { EraseCanvasItems.capture(it, listOf(item)) }
                ?: Remove(InsertItem(checkNotNull(sheet), item, items.indexOf(item)))
            remove.redo()
            if (!created) editor.recordText(CompositeCommand(steps + remove))
            else if (steps.isNotEmpty()) editor.syncHistoryFromMap()
        } else if (open) canvas?.itemChanged(item)
        if (open || item.text.isBlank()) editor.invalidate?.invoke()
    }

    override fun selectionChanged() {
        val pos = input.selection.end
        val para = flow.paragraphs.getOrNull(pos.para)?.takeIf { input.selection.collapsed }
        val edge = held?.takeIf { it.para == pos.para && para != null && MathCaret.holds(para, pos.offset, it.offset) }
        if (held != null) input.typingStyle = edge?.let { MathCaret.heldStyle(checkNotNull(para), pos.offset, it.offset) }
        held = edge
        val start = para?.let { MathCaret.revealed(it, pos.offset, edge?.offset ?: -1) } ?: -1
        val next = para?.takeIf { start >= 0 }
        if (next === revealed && (next == null || item.revealedMath(next) == start)) return
        revealed = next
        item.revealedMath = { if (it === next) start else -1 }
        item.reflow()
        if (present()) canvas?.itemChanged(item)
        editor.invalidate?.invoke()
    }

    fun stepMath(delta: Int): Boolean {
        if (!input.selection.collapsed) return false
        val pos = input.selection.end
        val para = flow.paragraphs.getOrNull(pos.para) ?: return false
        val start = held?.takeIf { it.para == pos.para }?.offset ?: -1
        if (MathCaret.exitAt(para, pos.offset, delta, start) >= 0) {
            held = null; input.typingStyle = null
        } else {
            val edge = MathCaret.edgeAt(para, pos.offset, delta)
            if (edge < 0 || edge == start) return false
            held = FlowPos(pos.para, edge)
        }
        breakTyping()
        return true
    }

    private fun mark(rect: Rect) = TextMark(pageIndex ?: 0, rect.translate(item.pos.x, item.pos.y))
    override fun border() = TextMark(pageIndex ?: 0, item.bounds())
    override fun caret(pos: FlowPos) = frame.caretRect(pos)?.second?.let(::mark)
    override fun rects(range: FlowRange) = frame.selectionRects(range).map { mark(it.second) }
    override fun hit(page: Int, point: Pt): FlowPos = when (val hit = frame.hitTest(0, point - item.pos)) {
        is FlowHit.Caret -> hit.pos
        is FlowHit.Checkbox -> FlowPos(hit.paraIndex, 0)
        FlowHit.BeyondEnd -> flow.endPos()
    }
    override fun tap(page: Int, point: Pt): FlowPos {
        val hit = frame.hitTest(0, point - item.pos)
        if (hit is FlowHit.Checkbox) {
            FlowEditor(flow).toggleChecked(hit.paraIndex)?.let(::committed)
            editor.invalidate?.invoke()
        }
        return hit(page, point)
    }

    companion object {
        fun create(at: Pt, end: Pt, zoom: Double, defaults: BoxDefaults): TextItem {
            val rect = Rect.fromPoints(at, end)
            val d = defaults
            val item = if (rect.w * zoom < 14.0) {
                val h = CgTextMeasurer.lineHeight(FontSpec(d.sizePt, d.face))
                TextItem(Pt(at.x, at.y - h / 2), rgba = d.color, pointSize = d.sizePt, face = d.face,
                    measurer = CgTextMeasurer, autoWidth = true)
            } else {
                TextItem(Pt(rect.left + TextItem.PAD_X, rect.top + TextItem.PAD_Y),
                    (rect.w - 2 * TextItem.PAD_X).coerceAtLeast(40.0), "", d.color, d.sizePt, d.face, CgTextMeasurer)
            }
            item.box = d.box
            return item
        }
    }
}

internal class LabelText(editor: InkEditor, override val item: Labelled, pageIndex: Int?) :
    ObjectText(editor, pageIndex, TextFlow().apply {
        for (line in item.label?.text.orEmpty().split('\n'))
            paragraphs.add(Paragraph(if (line.isEmpty()) mutableListOf() else mutableListOf(Run(line))))
    }) {
    override val rich = false
    private var saved = item.label
    private val base = saved ?: ShapeLabel("", ShapeLabel.styleFor(item, editor.tools.boxDefaults.sizePt,
        editor.tools.boxDefaults.face), CgTextMeasurer)
    private var cached: ShapeLabel? = null
    private var cachedWidth = 0.0
    private var lines = emptyList<Pair<Int, DoubleArray>>()
    private val height get() = base.lineHeight

    /** A box that shows only its words comes and goes with them; any other shape outlives its label. */
    private val wordsOnly = (item as? ShapeItem)?.let { it.strokeRgba.a == 0 && it.fillRgba == null } == true
    private var draft = wordsOnly && !present()

    init { if (saved == null && writable()) item.label = base }
    override fun writable() = super.writable() && item.takesLabel && (draft || present())
    private fun add(): Command {
        editor.audio.stamp(item)
        return canvas?.let { AddCanvasItem(it, item) } ?: AddItem(checkNotNull(sheet), item)
    }
    override fun finish() {
        if (present() && item.label?.text?.isBlank() == true) {
            item.label = null
            canvas?.itemChanged(item)
            editor.invalidate?.invoke()
        }
    }
    override fun reflectPreview() {
        val text = flow.plainText()
        if (!draft && !present() || item.label?.text == text) return
        item.label = base.withText(text)
        when {
            draft && text.isBlank() -> if (canvas != null) canvas.remove(item) else sheet?.items?.remove(item)
            draft && !present() -> add().redo()
            else -> canvas?.itemChanged(item)
        }
    }
    override fun committed(command: Command) {
        if (!writable()) { command.undo(); return }
        reflectPreview()
        val after = item.label?.takeUnless { it.text.isBlank() }
        if (after === saved || after?.sameAs(saved) == true) return
        val edit = if (draft) add() else indexed(EditLabel(item, saved, after))
        if (wordsOnly && after == null) {
            val erase = canvas?.let { EraseCanvasItems.capture(it, listOf(item)) } ?: EraseItems(listOf(checkNotNull(sheet) to item))
            erase.redo()
            editor.recordText(CompositeCommand(listOf(edit, erase)))
        } else editor.recordText(edit)
        draft = wordsOnly && after == null
        saved = after
    }
    private fun rows(): List<Pair<Int, DoubleArray>> {
        val label = item.label ?: base
        val width = checkNotNull(item.labelFrame()).w
        if (cached !== label || width != cachedWidth) {
            lines = CgTextMeasurer.labelCaretLines(label.text, label.font, width)
            cached = label; cachedWidth = width
        }
        return lines
    }
    private fun mark(rect: Rect): TextMark {
        val center = item.labelToPage(rect.center)
        return TextMark(pageIndex ?: 0, Rect(center.x - rect.w/2, center.y - rect.h/2, rect.w, rect.h), item.labelTurn)
    }
    override fun border() = item.labelFrame()?.let(::mark)
    override fun hit(page: Int, point: Pt): FlowPos {
        val origin = item.labelFrame()?.topLeft ?: return FlowPos.START
        val local = (if (item is ShapeItem) item.toLocal(point) else point) - origin
        val rows = rows()
        val line = rows[(local.y / height).toInt().coerceIn(rows.indices)]
        val offset = line.second.indices.minBy { abs(line.second[it] - local.x) }
        return input.positionAt(line.first + offset)
    }
    override fun caret(pos: FlowPos): TextMark? {
        val origin = item.labelFrame()?.topLeft ?: return null
        val offset = input.offsetOf(pos)
        val rows = rows()
        val row = rows.indexOfLast { it.first <= offset }.coerceAtLeast(0)
        val (start, xs) = rows[row]
        return mark(Rect(origin.x + xs[(offset - start).coerceIn(xs.indices)], origin.y + row * height, 1.0, height))
    }
    override fun rects(range: FlowRange): List<TextMark> = buildList {
        val origin = item.labelFrame()?.topLeft ?: return@buildList
        val sorted = range.normalized(); val from = input.offsetOf(sorted.start); val to = input.offsetOf(sorted.end)
        for ((row, line) in rows().withIndex()) {
            val (start, xs) = line
            val first = maxOf(start, from); val last = minOf(start + xs.lastIndex, to)
            if (first >= last) continue
            val left = xs[first - start]; val right = xs[last - start]
            add(mark(Rect(origin.x + minOf(left, right), origin.y + row * height, abs(right - left), height)))
        }
    }

    companion object {
        /** A canvas's text box as Android keeps it: words on a rectangle with no outline. Its file holds no [TextItem]. */
        fun canvasBox(at: Pt, end: Pt, zoom: Double, defaults: BoxDefaults, ink: Rgba): ShapeItem {
            val drawn = Rect.fromPoints(at, end)
            val box = if (minOf(drawn.w, drawn.h) * zoom < 12.0) Rect(at.x, at.y, 220.0 / zoom, 90.0 / zoom) else drawn
            return ShapeItem(ShapeKind.RECTANGLE, box.topLeft, Pt(box.right, box.bottom), Rgba(0, 0, 0, 0), 0.0).also {
                it.label = ShapeLabel("", TextStyle(defaults.color ?: ink, defaults.sizePt, defaults.face), CgTextMeasurer)
            }
        }
    }
}
