package com.xnotes.edit

import com.xnotes.core.history.Command
import com.xnotes.core.history.CompositeCommand
import com.xnotes.core.model.Rgba
import com.xnotes.core.text.*

/** Puts whole paragraphs into a note's text: pasted markdown and pasted code. Each edit is already applied. */
object FlowPaste {
    data class Result(val command: Command, val caret: FlowPos)

    /** [text] read as markdown; words the markdown leaves unsized take [size], and tables fit [width]. */
    fun markdown(flow: TextFlow, text: String, size: Double?, table: TableStyle, ink: Rgba, layout: FlowLayout, width: Double?): List<Paragraph> {
        val paras = MarkdownParser.parse(text, table, ink)
        if (size != null) {
            for (p in paras) {
                if (p.headingLevel > 0) continue // its level sizes it
                for (run in p.runs) if (run.style.sizePt == null) run.style = run.style.copy(sizePt = size)
            }
        }
        // Pasted tables arrive with their text, so their columns can be fitted up front.
        if (width != null) {
            val cells = CellIndex(paras)
            for (b in cells.tables) b.table.widths = layout.fitColumns(flow, b.grid(paras), b.table.style, width)
        }
        return paras
    }

    /** [text] as a code block in [language], empty for plain. */
    fun code(text: String, language: String, size: Double?): List<Paragraph> {
        val style = CharStyle(sizePt = size)
        return text.replace("\r\n", "\n").split('\n').map { line ->
            Paragraph(if (line.isEmpty()) mutableListOf() else mutableListOf(Run(line, style)), codeLang = language)
        }
    }

    /** Replaces [selection] with [input]; in a table the paragraphs join the cell and lose what a cell cannot hold. */
    fun insert(flow: TextFlow, selection: FlowRange, input: List<Paragraph>): Result? {
        if (input.isEmpty()) return null
        val ed = FlowEditor(flow)
        val cmds = mutableListOf<Command>()
        val sel = selection.normalized()
        var p = sel.start
        if (!sel.collapsed) {
            val (c, np) = ed.replaceRange(sel, "")
            c?.let(cmds::add)
            p = np
        }
        val caretPara = flow.paragraphs.getOrNull(p.para)
        val cellTable = caretPara?.table
        var paras: List<Paragraph> = if (cellTable == null) input else input.onEach {
            it.table = cellTable
            it.cellStart = false
            it.list = ListKind.NONE
            it.checked = false
            it.codeLang = null
            it.indent = 0
            it.rule = false
            it.breakBefore = false
            it.listStart = null
            it.quote = null
        }
        val lastIndex: Int
        when {
            caretPara == null -> {
                paras = withTableSeparators(paras, null, null)
                cmds.add(ed.insertParagraphs(0, paras))
                lastIndex = paras.size - 1
            }
            cellTable != null && caretPara.length == 0 -> {
                paras.first().cellStart = caretPara.cellStart
                cmds.add(ed.replaceParagraphs(p.para, 1, paras))
                lastIndex = p.para + paras.size - 1
            }
            caretPara.length == 0 && caretPara.isDefaultStyle() -> {
                // Pasting on an empty plain line replaces it, so no stray blank stays above.
                paras = withTableSeparators(paras, flow.paragraphs.getOrNull(p.para - 1), flow.paragraphs.getOrNull(p.para + 1))
                cmds.add(ed.replaceParagraphs(p.para, 1, paras))
                lastIndex = p.para + paras.size - 1
            }
            else -> {
                val (c2, _) = ed.replaceRange(FlowRange.caret(p), "\n")
                c2?.let(cmds::add)
                paras = withTableSeparators(paras, flow.paragraphs.getOrNull(p.para), flow.paragraphs.getOrNull(p.para + 1))
                cmds.add(ed.insertParagraphs(p.para + 1, paras))
                lastIndex = p.para + paras.size
            }
        }
        return Result(cmds.singleOrNull() ?: CompositeCommand(cmds), FlowPos(lastIndex, flow.paragraphs.getOrNull(lastIndex)?.length ?: 0))
    }
}
