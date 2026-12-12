package com.xnotes.edit

import com.xnotes.core.history.Command
import com.xnotes.core.model.Rgba
import com.xnotes.core.pal.FontFace
import com.xnotes.core.text.*

/**
 * One formatting action on the current selection. Like [FlowEditor], returns an already applied
 * command to push, or null for no document change. Copy [typingStyle] back even on a null result.
 * A structural table edit also supplies a new [caret].
 */
class FlowFormat(private val flow: TextFlow, selection: FlowRange, typingStyle: CharStyle? = null) {
    private val range = selection.normalized()
    private val editor = FlowEditor(flow)
    private val tables = TableEditor(flow)
    private val paragraph get() = flow.paragraphs.getOrNull(range.start.para)
    var typingStyle: CharStyle? = typingStyle.takeIf { range.collapsed }
        private set
    var caret: FlowPos? = null
        private set

    private fun style() = if (range.collapsed) typingStyle ?: editor.charStyleAt(range.start)
        else editor.styleAtRangeStart(range)

    private fun characters(change: (CharStyle) -> CharStyle): Command? {
        if (!range.collapsed) return editor.setCharStyle(range, change)
        typingStyle = change(style())
        return null
    }

    fun setColor(color: Rgba?) = characters { it.copy(color = color) }
    fun setHighlight(color: Rgba?) = characters { it.copy(highlight = color) }
    fun setFace(face: FontFace?) = characters { it.copy(face = face) }
    fun shownSize(): Double = style().sizePt ?: paragraph?.textSizePt(flow) ?: flow.defaultSizePt

    fun adjustSize(delta: Double): Command? {
        val target = (shownSize() + delta).coerceIn(6.0, 96.0)
        return characters { it.copy(sizePt = target) }
    }

    fun toggleMath(): Command? {
        if (range.collapsed) return null
        val on = !style().math
        return characters { it.copy(math = on) }
    }

    private fun paragraphs(change: (Paragraph) -> Unit): Command? {
        val first = if (flow.paragraphs.isEmpty()) editor.appendEmptyLines(1).first else null
        val edit = editor.setParaStyle(range, change)
        if (edit == null) {
            first?.undo()
            return null
        }
        return editor.combined(listOfNotNull(first, edit))
    }

    fun setHeading(level: Int): Command? {
        val target = level.coerceIn(0, Paragraph.MAX_HEADING)
        val indices = range.start.para..minOf(range.end.para, flow.paragraphs.lastIndex)
        // Choosing Body must leave hand-applied bold and sizes in existing body paragraphs alone.
        val affected = indices.filter { target > 0 || flow.paragraphs[it].headingLevel > 0 }
        if (target == 0 && affected.isEmpty()) return null
        val commands = mutableListOf<Command>()
        paragraphs { it.headingLevel = target }?.let(commands::add)
        for (index in affected) {
            val para = flow.paragraphs[index]
            if (para.table != null || para.length == 0) continue
            val whole = FlowRange(FlowPos(index, 0), FlowPos(index, para.length))
            editor.setCharStyle(whole) { it.copy(bold = target > 0, sizePt = null) }?.let(commands::add)
        }
        if (range.collapsed && paragraph?.table == null) {
            typingStyle = if (target > 0) Paragraph.HEADING_STYLE else CharStyle.DEFAULT
        }
        return editor.combined(commands)
    }

    fun cycleAlign(): Command? {
        val next = when (paragraph?.align ?: ParaAlign.LEFT) {
            ParaAlign.LEFT -> ParaAlign.CENTER
            ParaAlign.CENTER -> ParaAlign.RIGHT
            ParaAlign.RIGHT -> ParaAlign.JUSTIFY
            ParaAlign.JUSTIFY -> ParaAlign.LEFT
        }
        return paragraphs { it.align = next }
    }

    fun indent(delta: Int) = paragraphs { it.indent += delta }

    fun setCodeLanguage(token: String): Command? {
        val language = if (token == "plain") "" else token
        if (paragraph?.codeLang == null) return paragraphs {
            it.codeLang = language
            it.list = ListKind.NONE
            it.checked = false
        }
        var first = range.start.para
        var last = minOf(range.end.para, flow.paragraphs.lastIndex)
        while (flow.paragraphs.getOrNull(first - 1)?.codeLang != null) first--
        while (flow.paragraphs.getOrNull(last + 1)?.codeLang != null) last++
        return editor.setParaStyle(FlowRange(FlowPos(first, 0), FlowPos(last, 0))) {
            if (it.codeLang != null) it.codeLang = language
        }
    }

    private fun structural(edit: Pair<Command, FlowPos>?): Command? {
        val (command, position) = edit ?: return null
        caret = position
        typingStyle = null
        return command
    }

    fun insertTable(rows: Int, cols: Int, style: TableStyle) = structural(tables.insertTable(
        range.end, rows.coerceIn(1, TableDefaults.MAX_ROWS), cols.coerceIn(1, TableDefaults.MAX_COLS), style.clamped(),
    ))

    fun insertRow(table: FlowTable, at: Int) = structural(tables.insertRow(table, at))
    fun insertCol(table: FlowTable, at: Int) = structural(tables.insertCol(table, at))
    fun deleteRow(table: FlowTable, row: Int) = structural(tables.deleteRow(table, row))
    fun deleteCol(table: FlowTable, col: Int) = structural(tables.deleteCol(table, col))
    fun deleteTable(table: FlowTable) = structural(tables.deleteTable(table))

    fun restyleTable(table: FlowTable, style: TableStyle): Command? {
        if (CellIndex(flow.paragraphs).blockOf(table) == null) return null
        return tables.setSnapshot(table, table.snapshot().copy(style = style.clamped()))
    }

    fun fitColumns(table: FlowTable, layout: FlowLayout, width: Double): Command? {
        if (width <= 0.0 || !width.isFinite()) return null
        val widths = layout.fitColumns(flow, table, width)
        return tables.setSnapshot(table, table.snapshot().copy(widths = widths))
    }
}
