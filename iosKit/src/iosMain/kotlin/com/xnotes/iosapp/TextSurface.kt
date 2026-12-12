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
import com.xnotes.core.model.*
import com.xnotes.core.text.*
import com.xnotes.core.tools.Tool
import com.xnotes.iosapp.ui.theme.MenuSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.iosapp.ui.theme.ToolbarPalette
import kotlinx.cinterop.*
import platform.CoreGraphics.*
import platform.UIKit.*
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

internal class TextSurface(val editor: InkEditor, private val space: InkSpace,
                           private val images: PageImages? = null, private val darkPaper: (Int) -> Boolean) {
    val commands = TextCommands(this)
    val view = TextKeyboard(this)
    var target by mutableStateOf<TextTarget?>(null); private set
    private var anchor: FlowPos? = null
    private var bold by mutableStateOf(false)
    private var italic by mutableStateOf(false)
    private var underline by mutableStateOf(false)
    private var strike by mutableStateOf(false)
    private var inlineCode by mutableStateOf(false)
    private var headingLevel by mutableIntStateOf(0)
    private var listKind by mutableStateOf(ListKind.NONE)
    private var editing by mutableStateOf(false)
    var slashMenuOpen by mutableStateOf(false)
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
        view.cancelTracking(); anchor = null; slashMenuOpen = false
        if (target != null) {
            settle(); target?.finish(); target = null; commands.refresh(); editing = false; space.scrollForCaret(Pt.ZERO, 0.0)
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
        val style = input.typingStyle ?: FlowEditor(input.flow).styleAtRangeStart(input.selection)
        bold = style.bold; italic = style.italic; underline = style.underline; strike = style.strike; inlineCode = style.code
        val para = input.flow.paragraphs.getOrNull(input.selection.normalized().start.para)
        listKind = para?.list ?: ListKind.NONE
        headingLevel = para?.headingLevel ?: 0
        editing = true; view.setNeedsDisplay()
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
        return focus(next) { next.flow.endPos() }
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
    fun draw(context: CGContextRef) {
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

    /** Android's strip of text controls along the foot of the page, in its order. */
    @Composable fun FormatBar(palette: ToolbarPalette) {
        if (images == null) return
        Column(Modifier.fillMaxWidth().background(palette.menu)) {
            Spacer(Modifier.fillMaxWidth().height(MenuSize.hairline).background(palette.border))
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) { FormatButtons(palette) }
            }
        }
    }

    @Composable private fun FormatButtons(palette: ToolbarPalette) {
        ToolbarIcon(ToolbarButton.LIST_CHECK, palette, chosen = listKind == ListKind.CHECK, enabled = editing) { format("check") }
        ToolbarSeparator(palette)
        ToolbarIcon(ToolbarButton.BOLD, palette, chosen = bold, enabled = editing) { format("bold") }
        ToolbarIcon(ToolbarButton.ITALIC, palette, chosen = italic, enabled = editing) { format("italic") }
        ToolbarIcon(ToolbarButton.UNDERLINE, palette, chosen = underline, enabled = editing) { format("underline") }
        ToolbarIcon(ToolbarButton.STRIKE, palette, chosen = strike, enabled = editing) { format("strike") }
        ToolbarSeparator(palette)
        ToolbarIcon(ToolbarButton.HEADING, palette, chosen = headingLevel > 0, enabled = editing) { format("heading") }
        ToolbarIcon(ToolbarButton.LIST_ORDERED, palette, chosen = listKind == ListKind.ORDERED, enabled = editing) { format("ordered") }
        ToolbarIcon(ToolbarButton.LIST, palette, chosen = listKind == ListKind.BULLET, enabled = editing) { format("list") }
        ToolbarIcon(ToolbarButton.CODE, palette, chosen = inlineCode, enabled = editing) { format("code") }
        ToolbarIcon(ToolbarButton.TABLE, palette, chosen = false, enabled = editing) { format("table") }
        ToolbarSeparator(palette)
        Box {
            ToolbarIcon(ToolbarButton.SLASH, palette, chosen = slashMenuOpen, enabled = editing) { slashMenuOpen = !slashMenuOpen }
            if (slashMenuOpen && editing) {
                SlashInsertPopup(palette, onDismiss = { slashMenuOpen = false }) { action ->
                    slashMenuOpen = false
                    format(action)
                }
            }
        }
    }
    internal fun format(kind: String) {
        val current = target?.takeIf { it.rich && it.writable() } ?: return
        if (!current.page && (kind == "table" || kind == "quote" || kind == "page_break")) return
        settle()
        current.breakTyping()
        val input = current.input; val flow = current.flow; val flowEd = FlowEditor(flow)
        val range = input.selection
        when (kind) {
            "heading", "h1", "h2", "h3", "body" -> {
                val create = if (flow.paragraphs.isEmpty()) flowEd.appendEmptyLines(1).first else null
                val nextLevel = when (kind) {
                    "h1" -> 1; "h2" -> 2; "h3" -> 3; "body" -> 0
                    else -> if (headingLevel in 1..2) headingLevel + 1 else if (headingLevel >= 3) 0 else 1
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
                val next = if (listKind == targetKind) ListKind.NONE else targetKind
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
                    "bold" -> { s -> s.copy(bold = !bold) }
                    "italic" -> { s -> s.copy(italic = !italic) }
                    "underline" -> { s -> s.copy(underline = !underline) }
                    "strike" -> { s -> s.copy(strike = !strike) }
                    "code" -> { s -> s.copy(code = !inlineCode) }
                    else -> return
                }
                if (range.collapsed) input.typingStyle = transform(input.typingStyle ?: flowEd.styleAtRangeStart(range))
                else flowEd.setCharStyle(range, transform)?.let(current::committed)
            }
        }
        changed()
    }
}

@Composable
private fun SlashInsertPopup(palette: ToolbarPalette, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    val items = listOf(
        "h1" to "slash_h1",
        "h2" to "slash_h2",
        "h3" to "slash_h3",
        "body" to "slash_body",
        "list" to "text_list",
        "ordered" to "text_ordered_list",
        "check" to "text_checklist",
        "quote" to "slash_quote",
        "code" to "text_code",
        "table" to "text_table",
    )
    val style = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge)
    val shape = RoundedCornerShape(MenuSize.corner)
    Popup(onDismissRequest = onDismiss, properties = PopupProperties(focusable = true)) {
        Column(
            Modifier.width(210.dp).clip(shape).background(palette.menu)
                .border(MenuSize.hairline, palette.border, shape).padding(vertical = Space.s4),
        ) {
            for ((action, key) in items) {
                Box(
                    Modifier.fillMaxWidth().heightIn(min = MinTouchTarget)
                        .clickable(role = Role.Button) { onPick(action) }
                        .padding(horizontal = Space.s16),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    BasicText(text(key), style = style.copy(fontWeight = FontWeight.Normal))
                }
            }
        }
    }
}

internal fun Rect.cg() = CGRectMake(x, y, w, h)
