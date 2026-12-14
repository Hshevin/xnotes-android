@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.xnotes.iosapp

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.xnotes.core.geometry.*
import com.xnotes.core.history.Command
import com.xnotes.core.model.*
import com.xnotes.core.text.*
import com.xnotes.edit.FlowFormat
import com.xnotes.edit.FlowPaste
import com.xnotes.core.tools.Tool
import com.xnotes.iosapp.ui.theme.MenuSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.iosapp.ui.theme.ToolbarPalette
import com.xnotes.platform.ios.CgTextMeasurer
import kotlinx.cinterop.*
import platform.CoreGraphics.*
import platform.UIKit.*
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.dispatch_after
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_time
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

internal class TextSurface(val editor: InkEditor, private val space: InkSpace,
                           private val images: PageImages? = null, private val darkPaper: (Int) -> Boolean) {
    val commands = TextCommands(this)
    val view = TextKeyboard(this)
    var target by mutableStateOf<TextTarget?>(null); private set
    private var anchor: FlowPos? = null
    /** The text at the caret as it is set; null while nothing is being typed in. */
    var look by mutableStateOf<TextLook?>(null); private set
    val paged get() = images != null
    val selected get() = target?.input?.selection?.collapsed == false
    var stylingTable by mutableStateOf<FlowTable?>(null)
    var editingTable by mutableStateOf<FlowTable?>(null)
    /** Where [editingTable]'s slices are on screen, kept up by each redraw. */
    var placedTable by mutableStateOf(emptyList<PlacedTable>()); private set
    /** The caret on screen, kept up by each redraw, for the menus that hang from it. */
    var caretBox by mutableStateOf<Rect?>(null); private set
    private var keyboardCover: Rect? = null

    fun configure() {
        val enabled = !editor.effectiveReadOnly && (editor.tool == Tool.TEXT || editor.tool == Tool.TEXT_BOX)
        view.hidden = !enabled
        if (!enabled) finishEditing()
        editor.textSurface = this
    }
    fun close() {
        finishEditing(); view.hidden = true
        if (editor.textSurface === this) editor.textSurface = null
    }
    fun finishEditing() {
        view.cancelTracking(); anchor = null; editingTable = null; stylingTable = null
        if (target != null) {
            settle(); target?.finish(); target = null; commands.refresh(); look = null; space.scrollForCaret(Pt.ZERO, 0.0)
            view.resignFirstResponder(); view.setNeedsDisplay()
        }
    }
    fun settle() {
        if (target?.input?.marked != null) { target?.input?.unmarkText(); changed() }
    }
    fun withCommittedText(read: () -> Unit) {
        val current = target ?: return read()
        try { current.input.withCommittedText { current.reflectPreview(); read() } }
        finally { current.reflectPreview() }
    }
    fun replayed() {
        val current = target ?: return
        view.externalChange(true) {
            current.breakTyping()
            if (!current.writable()) { finishEditing(); return@externalChange }
            if (current is LabelText) {
                val pos = current.input.selection.start
                target = LabelText(editor, current.item, current.pageIndex).also { it.input.selection = FlowRange.caret(pos) }
            }
            target?.input?.typingStyle = null
            selectionChanged()
        }
    }
    var composing by mutableStateOf(false)
        private set

    fun changed() {
        composing = target?.input?.marked != null
        val current = target
        if (current is PageText) current.layoutPreview() else current?.reflectPreview()
        editor.invalidate?.invoke()
        selectionChanged()
    }
    fun selectionChanged() {
        target?.selectionChanged()
        commands.refresh()
        val input = target?.input ?: return
        val format = FlowFormat(input.flow, input.selection, input.typingStyle)
        val style = input.typingStyle ?: FlowEditor(input.flow).styleAtRangeStart(input.selection)
        val para = input.flow.paragraphs.getOrNull(input.selection.normalized().start.para)
        look = TextLook(style, format.shownSize(), input.flow.defaultFace, input.flow.defaultColor, para?.headingLevel ?: 0, para?.list ?: ListKind.NONE,
            para?.codeLang, para?.align ?: ParaAlign.LEFT, para?.indent ?: 0, para?.table)
        editingTable?.let { if (CellIndex(input.flow.paragraphs).blockOf(it) == null) editingTable = null }
        view.setNeedsDisplay()
        ensureCaretVisible()
    }

    fun viewportChanged(cover: Rect?) { keyboardCover = cover; ensureCaretVisible() }

    private fun ensureCaretVisible() {
        val current = target ?: return
        val mark = current.caret(current.input.selection.end)?.takeIf { space.hasPage(it.page) } ?: return
        val bounds = view.bounds.useContents { Rect(0.0, 0.0, size.width, size.height) }
        val margin = Space.s24.value.toDouble()
        if (bounds.w <= 0.0 || bounds.h <= 0.0) return
        val caret = screen(mark)
        fun delta(start: Double, end: Double, low: Double, high: Double): Double {
            if (high <= low) return 0.0
            val pad = margin.coerceAtMost(((high - low - (end - start)) / 2).coerceAtLeast(0.0))
            return when {
                end - start >= high - low || end > high - pad -> end - high + pad
                start < low + pad -> start - low - pad
                else -> 0.0
            }
        }
        val dx = delta(caret.left, caret.right, editor.sidebarCover(bounds.w), bounds.w)
        val unoccluded = caret.translate(-dx, -delta(caret.top, caret.bottom, 0.0, bounds.h))
        var top = 0.0; var bottom = bounds.h
        val cover = keyboardCover
        val padded = unoccluded.outset(margin)
        if (cover != null && cover.w > 0 && cover.h > 0 && cover.intersects(bounds) && padded.right >= cover.left &&
            padded.left <= cover.right && (cover.bottom >= bounds.h || padded.intersects(cover))) {
            if (cover.top >= caret.h + margin * 2 || cover.bottom >= bounds.h) bottom = cover.top.coerceIn(0.0, bounds.h)
            else top = cover.bottom.coerceIn(0.0, bounds.h)
        }
        val dy = delta(caret.top, caret.bottom, top, bottom)
        space.scrollForCaret(Pt(dx, dy), bounds.h - bottom)
    }

    private fun location(screen: Pt): Pair<Int, Pt>? {
        val content = space.origin + screen / space.zoom
        val page = space.pageAt(content) ?: return null
        return page to space.toPage(page, content)
    }
    fun hit(screen: Pt): FlowPos? {
        val (page, point) = location(screen) ?: return null
        return target?.hit(page, point)
    }
    fun editBox(item: TextItem, page: Int?) = editObject(item, page)
    fun editLabel(item: Labelled, page: Int?) = editObject(item, page)

    private fun editObject(item: CanvasItem, page: Int?): Boolean {
        if (editor.active || editor.effectiveReadOnly || item is Labelled && !item.takesLabel) return false
        val index = if (editor.session.canvas == null) page ?: return false else null
        val sheet = index?.let { editor.session.note?.pages?.getOrNull(it) }
        val canvas = editor.session.canvas
        if ((canvas?.layers ?: sheet?.layers)?.editable(item) != true ||
            (canvas?.holds(item) ?: sheet?.items?.contains(item)) != true) return false
        editor.select(if (canvas == null) Tool.TEXT_BOX else Tool.TEXT)
        configure()
        val next = (target as? ObjectText)?.takeIf { it.item === item } ?: when (item) {
            is TextItem -> ItemText(editor, item, index)
            is Labelled -> LabelText(editor, item, index)
            else -> return false
        }
        // Asked for from a menu, which takes the keyboard with it as it goes.
        return focus(next) { next.flow.endPos() }.also { refocus() }
    }

    private fun focus(next: TextTarget, textChanged: Boolean = false, position: () -> FlowPos): Boolean {
        view.externalChange(target !== next || textChanged) {
            settle()
            if (target !== next) target?.finish()
            target = next
            next.breakTyping()
            val pos = position()
            next.input.selection = FlowRange.caret(pos); next.input.typingStyle = null
            anchor = pos; selectionChanged()
        }
        view.becomeFirstResponder()
        return true
    }

    fun start(screen: Pt, tap: Boolean, end: Pt = screen): Boolean {
        if (editingTable != null) { editingTable = null; return false }
        val (page, point) = location(screen) ?: return false
        if (editor.textSurface !== this || (editor.tool != Tool.TEXT && editor.tool != Tool.TEXT_BOX) ||
            editor.active || editor.effectiveReadOnly) return false
        val canvas = editor.session.canvas
        val next = if (images != null && editor.tool == Tool.TEXT) {
            target as? PageText ?: PageText(editor, images)
        } else {
            val sheet = editor.session.note?.pages?.getOrNull(page)
            val layers = canvas?.layers ?: sheet?.layers ?: return false
            val index = page.takeIf { canvas == null }
            if (!layers.writable) return false
            val existing = layers.ordered(canvas?.items ?: sheet!!.items).lastOrNull {
                when (it) {
                    is TextItem -> it.contains(point)
                    is Labelled -> it.takesLabel && it.label != null &&
                        (it.labelContains(point) || it is ShapeItem && !it.shape.isOpen && it.box.contains(it.toLocal(point)))
                    else -> false
                }
            }
            if (existing != null && !layers.editable(existing)) return false
            val current = target as? ObjectText
            when {
                existing != null && existing === current?.item -> current
                existing is TextItem -> ItemText(editor, existing, index)
                existing is Labelled -> LabelText(editor, existing, index)
                !tap -> return false
                else -> {
                    val to = space.toPage(page, space.origin + end / space.zoom)
                    val defaults = editor.tools.boxDefaults
                    if (canvas == null) ItemText(editor, ItemText.create(point, to, space.zoom, defaults).also(layers::adopt), index)
                    else LabelText(editor, LabelText.canvasBox(point, to, space.zoom, defaults, editor.tools.ink(editor.dark)).also(layers::adopt), index)
                }
            }
        }
        return focus(next, tap && next is PageText && next.beyondEnd(page, point)) {
            if (tap) next.tap(page, point) else next.hit(page, point)
        }
    }
    fun drag(screen: Pt) {
        val start = anchor ?: return
        val end = hit(screen) ?: return
        view.externalChange(false) { target?.input?.selection = FlowRange(start, end); selectionChanged() }
    }
    private fun screenFrame(mark: TextMark): Rect {
        val pos = (space.fromPage(mark.page, mark.rect.topLeft) - space.origin) * space.zoom
        return Rect(pos.x, pos.y, mark.rect.w * space.zoom, mark.rect.h * space.zoom)
    }
    fun screen(mark: TextMark): Rect {
        val rect = screenFrame(mark)
        if (mark.turn == 0.0) return rect
        val width = abs(cos(mark.turn)) * rect.w + abs(sin(mark.turn)) * rect.h
        val height = abs(sin(mark.turn)) * rect.w + abs(cos(mark.turn)) * rect.h
        return Rect(rect.centerX - width/2, rect.centerY - height/2, width, height)
    }
    private fun placeTable() {
        val page = target as? PageText
        val table = editingTable
        val next = if (page == null || table == null) emptyList() else page.slices(table).filter { space.hasPage(it.first) }
            .map { (index, frag) -> PlacedTable(frag, screenFrame(TextMark(index, frag.rect))) }
        if (next.isNotEmpty() || placedTable.isNotEmpty()) placedTable = next
    }

    /** One formatting step on the selection, or what is typed next. */
    fun edit(change: FlowFormat.() -> Command?) {
        val current = target?.takeIf { it.rich && it.writable() } ?: return
        settle()
        current.breakTyping()
        val input = current.input
        val format = FlowFormat(current.flow, input.selection, input.typingStyle)
        view.externalChange(true) {
            format.change()?.let(current::committed)
            input.typingStyle = format.typingStyle
            format.caret?.let { input.selection = FlowRange.caret(it) }
            changed()
        }
    }

    /** Pastes the clipboard's words read as markdown, or as a code block in the language last used. */
    fun pasteRich(markdown: Boolean) {
        val words = UIPasteboard.generalPasteboard.string?.takeIf(String::isNotEmpty) ?: return
        val current = target as? PageText ?: return
        if (!current.writable()) return
        settle()
        current.breakTyping()
        view.externalChange(true) {
            val size = look?.style?.sizePt
            val selection = current.input.selection
            val paras = if (markdown) FlowPaste.markdown(current.flow, words, size, editor.tools.tableDefaults.style, editor.tools.ink(editor.dark),
                FlowLayout(CgTextMeasurer, CgTextMeasurer.math), current.width(selection.end))
            else FlowPaste.code(words, editor.tools.codeLanguage.takeIf { it != "plain" }.orEmpty(), size)
            val done = FlowPaste.insert(current.flow, selection, paras) ?: return@externalChange
            current.input.selection = FlowRange.caret(done.caret)
            current.input.typingStyle = null
            current.committed(done.command)
            changed()
        }
    }

    fun pickCodeLanguage(token: String) {
        edit { setCodeLanguage(token) }
        editor.tools.setCodeLanguage(token)
    }

    fun toggleCodeBlock() {
        val current = target ?: return
        if (look?.code != true) edit { setCodeLanguage(editor.tools.codeLanguage) }
        else edit { FlowEditor(current.flow).setParaStyle(current.input.selection) { it.codeLang = null } }
    }

    fun fitColumns(table: FlowTable) {
        val frag = (target as? PageText)?.slices(table)?.firstOrNull()?.second ?: return
        edit { fitColumns(table, FlowLayout(CgTextMeasurer, CgTextMeasurer.math), frag.right - frag.left) }
    }

    /** The keyboard gives way to the handles; a tap off the table brings typing back. */
    fun editTable(table: FlowTable) { settle(); view.resignFirstResponder(); editingTable = table; view.setNeedsDisplay() }

    fun reorderTable(table: FlowTable, column: Boolean, from: Int, to: Int) {
        val tables = TableEditor((target ?: return).flow)
        edit { if (column) tables.moveCol(table, from, to) else tables.moveRow(table, from, to) }
    }

    fun dragTable(table: FlowTable): TableDrag? {
        val current = target ?: return null
        return if (editor.active) null else TableDrag(this, current, table)
    }

    /** Brings the keyboard back once the menu or sheet that took it has left the screen. */
    fun refocus() = dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 300_000_000), dispatch_get_main_queue()) {
        if (target != null && editingTable == null && editor.textSurface === this) view.becomeFirstResponder()
    }

    fun draw(context: CGContextRef) {
        placeTable()
        val caret = target?.takeIf { commands.slash != null || commands.emoji != null }?.let { it.caret(it.input.selection.end) }?.let(::screen)?.let(space::onScreen)
        if (caret != caretBox) caretBox = caret
        val current = target?.takeIf { it.writable() } ?: return
        val scale = view.window?.screen?.scale ?: 1.0
        val pixel = 1.0 / scale
        fun paint(mark: TextMark, kind: Int) {
            val area = screenFrame(mark)
            CGContextSaveGState(context)
            CGContextTranslateCTM(context, area.centerX, area.centerY)
            CGContextRotateCTM(context, mark.turn)
            CGContextTranslateCTM(context, -area.centerX, -area.centerY)
            val rect = when (kind) {
                1 -> CGRectMake(area.x, area.y, maxOf(1.5, area.w), area.h)
                2 -> CGRectMake(area.x, area.bottom - 2, maxOf(pixel, area.w), 2.0)
                else -> area.cg()
            }
            val light = darkPaper(mark.page)
            val main = if (light) 1.0 else if (current is ObjectText) 1.0 / 255 else 0.0
            val alpha = if (kind == 0) 0.26 else 1.0
            if (current is ObjectText) {
                CGContextSetGrayStrokeColor(context, if (light) 0.0 else 1.0, 1.0)
                CGContextStrokeRectWithWidth(context, rect, if (kind == 3) pixel * 3 else pixel * 2)
            }
            if (kind == 3) {
                CGContextSetGrayStrokeColor(context, main, 1.0); CGContextStrokeRectWithWidth(context, rect, pixel)
            } else {
                CGContextSetGrayFillColor(context, main, alpha); CGContextFillRect(context, rect)
            }
            CGContextRestoreGState(context)
        }
        current.border()?.let { paint(it, 3) }
        val range = current.input.selection
        if (range.collapsed) current.caret(range.end)?.let { paint(it, 1) } else current.rects(range).forEach { paint(it, 0) }
        current.input.marked?.let { current.rects(it).forEach { mark -> paint(mark, 2) } }
    }

    internal fun format(kind: String) {
        val current = target?.takeIf { it.rich && it.writable() } ?: return
        if (!current.page && (kind == "table" || kind == "quote" || kind == "page_break")) return
        settle()
        current.breakTyping()
        val input = current.input; val flow = current.flow; val flowEd = FlowEditor(flow)
        val range = input.selection
        val now = look ?: return
        when (kind) {
            "heading", "h1", "h2", "h3", "body" -> {
                val create = if (flow.paragraphs.isEmpty()) flowEd.appendEmptyLines(1).first else null
                val nextLevel = when (kind) {
                    "h1" -> 1; "h2" -> 2; "h3" -> 3; "body" -> 0
                    else -> if (now.heading in 1..2) now.heading + 1 else if (now.heading >= 3) 0 else 1
                }
                val style = flowEd.setParaStyle(range) { it.headingLevel = nextLevel }
                flowEd.combined(listOfNotNull(create, style))?.let(current::committed)
            }
            "list", "ordered", "check" -> {
                val create = if (flow.paragraphs.isEmpty()) flowEd.appendEmptyLines(1).first else null
                val targetKind = when (kind) {
                    "ordered" -> ListKind.ORDERED
                    "check" -> ListKind.CHECK
                    else -> ListKind.BULLET
                }
                val next = if (now.list == targetKind) ListKind.NONE else targetKind
                val style = flowEd.setParaStyle(range) { it.list = next }
                flowEd.combined(listOfNotNull(create, style))?.let(current::committed)
            }
            "quote" -> {
                val create = if (flow.paragraphs.isEmpty()) flowEd.appendEmptyLines(1).first else null
                val quote = FlowQuote(null)
                val style = flowEd.setParaStyle(range) { it.quote = if (it.quote == null) quote else null }
                flowEd.combined(listOfNotNull(create, style))?.let(current::committed)
            }
            "table" -> {
                val pos = range.normalized().end
                val inserted = TableEditor(flow).insertTable(pos, rows = 3, cols = 3, style = TableStyle())
                if (inserted != null) {
                    current.committed(inserted.first)
                    input.selection = FlowRange.caret(inserted.second)
                }
            }
            "page_break" -> {
                val create = if (flow.paragraphs.isEmpty()) flowEd.appendEmptyLines(1).first else null
                val nextPage = (editor.panels.page?.let(editor.session.note?.pages.orEmpty()::indexOf) ?: 0) + 1
                val style = flowEd.setParaStyle(range) { it.breakToPage = if (it.breakToPage == null) nextPage else null }
                flowEd.combined(listOfNotNull(create, style))?.let(current::committed)
            }
            else -> {
                val transform: (CharStyle) -> CharStyle = when (kind) {
                    "bold" -> { s -> s.copy(bold = !now.style.bold) }
                    "italic" -> { s -> s.copy(italic = !now.style.italic) }
                    "underline" -> { s -> s.copy(underline = !now.style.underline) }
                    "strike" -> { s -> s.copy(strike = !now.style.strike) }
                    "code" -> { s -> s.copy(code = !now.style.code) }
                    else -> return
                }
                if (range.collapsed) input.typingStyle = transform(input.typingStyle ?: flowEd.styleAtRangeStart(range))
                else flowEd.setCharStyle(range, transform)?.let(current::committed)
            }
        }
        changed()
    }
}

/** A table's size being dragged: shown live, then landed as one undo step or put back. Nothing saves in between. */
internal class TableDrag(private val surface: TextSurface, private val target: TextTarget, private val table: FlowTable) {
    val before = table.snapshot()
    private var open = true
    init { surface.editor.begin { finish(false) } }

    fun show(next: TableSnapshot) {
        if (!open) return
        next.applyTo(table); target.flow.touch()
        surface.editor.invalidate?.invoke(); surface.view.setNeedsDisplay()
    }

    fun finish(keep: Boolean) {
        if (!open) return
        val after = table.snapshot()
        show(before)
        open = false
        surface.editor.end(null, !keep)
        if (keep && after != before) surface.edit { TableEditor(target.flow).setSnapshot(table, after) }
    }
}

internal fun Rect.cg() = CGRectMake(x, y, w, h)
