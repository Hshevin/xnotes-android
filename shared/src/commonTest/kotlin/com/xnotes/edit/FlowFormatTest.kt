package com.xnotes.edit

import com.xnotes.core.FakeTextMeasurer
import com.xnotes.core.history.Command
import com.xnotes.core.model.Rgba
import com.xnotes.core.pal.FontFace
import com.xnotes.core.text.*
import kotlin.test.*

class FlowFormatTest {
    private val ink = Rgba(40, 75, 90)
    private val flow = TextFlow()
    private val first = FlowRange.caret(FlowPos.START)
    private fun text(value: String, style: CharStyle = CharStyle.DEFAULT) =
        Paragraph(mutableListOf(Run(value, style))).also(flow.paragraphs::add)
    private fun all() = FlowFormat(flow, FlowRange(flow.endPos(), FlowPos.START))

    @Test fun caretArmsTheNextRunAndMathNeedsASelection() {
        val para = text("a", CharStyle(italic = true))
        para.runs += Run("b", CharStyle(bold = true))
        val bar = FlowFormat(flow, FlowRange.caret(FlowPos(0, 1)))
        assertNull(bar.setColor(ink))
        assertNull(bar.setHighlight(ink))
        assertNull(bar.setFace(FontFace.SERIF))
        assertNull(bar.adjustSize(150.0))
        assertNull(bar.toggleMath())
        assertEquals(CharStyle(italic = true, color = ink, highlight = ink, face = FontFace.SERIF, sizePt = 96.0), bar.typingStyle)
        assertEquals(96.0, bar.shownSize())
        assertNull(bar.adjustSize(-100.0))
        assertEquals(6.0, bar.shownSize())
        assertEquals(listOf(CharStyle(italic = true), CharStyle(bold = true)), para.runs.map { it.style })
    }

    @Test fun selectionUnifiesSizesAndRestoresIndependentRunStyles() {
        val a = text("A", CharStyle(sizePt = 9.0))
        val b = text("B", CharStyle(sizePt = 14.0, strike = true))
        val bar = all()
        val size = assertNotNull(bar.adjustSize(3.0))
        assertEquals(12.0, bar.shownSize())
        assertEquals(12.0, b.runs.single().style.sizePt)
        size.undo()
        assertEquals(9.0, a.runs.single().style.sizePt)
        assertEquals(14.0, b.runs.single().style.sizePt)
        size.redo()
        assertNull(bar.adjustSize(0.0))
        assertNotNull(bar.setColor(ink))
        assertNotNull(bar.setHighlight(ink))
        assertNotNull(bar.setFace(FontFace.MONO))
        assertNotNull(bar.toggleMath())
        assertEquals(CharStyle(sizePt = 12.0, strike = true, color = ink, highlight = ink, face = FontFace.MONO, math = true), b.runs.single().style)
        assertNotNull(bar.toggleMath())
        assertNotNull(bar.setColor(null))
        assertNotNull(bar.setFace(null))
        assertNotNull(bar.setHighlight(null))
        assertEquals(CharStyle(sizePt = 12.0), a.runs.single().style)
        assertNull(bar.setColor(null))
    }

    @Test fun headingRestoresBodyEmphasisAndUndoesFlagAndRunsTogether() {
        val title = text("Title", CharStyle(sizePt = 13.0, color = ink))
        val manual = CharStyle(bold = true, sizePt = 15.0)
        val body = text("Body", manual)
        val bar = FlowFormat(flow, first)
        val command = assertNotNull(bar.setHeading(2))
        assertEquals(Paragraph.HEADING_STYLE, bar.typingStyle)
        assertEquals(title.textSizePt(flow), bar.shownSize())
        assertEquals(CharStyle(bold = true, color = ink), title.runs.single().style)
        command.undo()
        assertEquals(0, title.headingLevel)
        assertEquals(CharStyle(sizePt = 13.0, color = ink), title.runs.single().style)
        command.redo()
        assertEquals(2, title.headingLevel)
        val revert = assertNotNull(all().setHeading(0))
        assertEquals(CharStyle(color = ink), title.runs.single().style)
        assertEquals(manual, body.runs.single().style)
        assertNull(all().setHeading(0))
        revert.undo()
        assertEquals(2, title.headingLevel)
        assertTrue(title.runs.single().style.bold)
    }

    @Test fun firstParagraphAndFormatAreOneEdit() {
        val command = assertNotNull(FlowFormat(flow, first).setHeading(1))
        assertEquals(1, flow.paragraphs.single().headingLevel)
        command.undo()
        assertTrue(flow.paragraphs.isEmpty())
        command.redo()
        val para = flow.paragraphs.single()
        for (align in listOf(ParaAlign.CENTER, ParaAlign.RIGHT, ParaAlign.JUSTIFY, ParaAlign.LEFT)) {
            assertNotNull(all().cycleAlign())
            assertEquals(align, para.align)
        }
        assertNull(all().indent(-1))
        assertNotNull(all().indent(100))
        assertEquals(Paragraph.MAX_INDENT, para.indent)
    }

    @Test fun codeRetargetsTheWholeBlockAndStopsAtProse() {
        val lines = List(3) { text("x").apply { list = ListKind.CHECK; checked = true } }
        val start = assertNotNull(all().setCodeLanguage("plain"))
        assertTrue(lines.all { it.codeLang == "" && it.list == ListKind.NONE && !it.checked })
        start.undo()
        assertTrue(lines.all { it.codeLang == null && it.checked })
        start.redo()
        val prose = text("prose")
        val other = text("y").apply { codeLang = "rust" }
        val bar = FlowFormat(flow, FlowRange.caret(FlowPos(1, 0)))
        val command = assertNotNull(bar.setCodeLanguage("python"))
        assertTrue(lines.all { it.codeLang == "python" })
        assertNull(bar.setCodeLanguage("python"))
        assertNull(prose.codeLang)
        assertEquals("rust", other.codeLang)
        command.undo()
        assertTrue(lines.all { it.codeLang == "" })
    }

    @Test fun tableInsertionSplitsAtSelectionEndAndClampsDefaults() {
        text("abcd")
        val bar = FlowFormat(flow, FlowRange(FlowPos(0, 2), FlowPos.START))
        val insert = assertNotNull(bar.insertTable(0, 99, TableStyle(paddingPt = 99.0)))
        val index = assertNotNull(bar.caret).para
        val table = assertNotNull(flow.paragraphs[index].table)
        assertEquals(TableDefaults.MAX_COLS, table.cols)
        assertEquals(1, table.minHeights.size)
        assertEquals(TableStyle.MAX_PADDING_PT, table.style.paddingPt)
        assertEquals("ab", flow.paragraphs.first().plainText())
        assertEquals("cd", flow.paragraphs.last().plainText())
        val cell = FlowFormat(flow, FlowRange.caret(FlowPos(index, 0)))
        assertNull(cell.insertTable(1, 1, TableStyle()))
        assertNull(cell.setHeading(2))
        assertNull(cell.indent(1))
        assertNull(cell.setCodeLanguage("plain"))
        insert.undo()
        assertEquals("abcd", flow.plainText())
        insert.redo()
        assertSame(table, flow.paragraphs[index].table)
    }

    @Test fun rowAndColumnChangesRestoreTheGridAndReturnACell() {
        val bar = FlowFormat(flow, first)
        assertNotNull(bar.insertTable(2, 2, TableStyle()))
        val table = assertNotNull(flow.paragraphs[1].table)
        fun check(rows: Int, cols: Int) {
            assertEquals(rows, table.minHeights.size)
            assertEquals(cols, table.cols)
            assertEquals(rows * cols, flow.paragraphs.count { it.table === table })
            assertEquals(1.0, table.widths.sum(), 1e-9)
        }
        fun step(rows: Int, cols: Int, action: (FlowFormat) -> Command?) {
            val oldRows = table.minHeights.size
            val oldCols = table.cols
            val next = FlowFormat(flow, first)
            val command = assertNotNull(action(next))
            check(rows, cols)
            assertSame(table, flow.paragraphs[assertNotNull(next.caret).para].table)
            command.undo()
            check(oldRows, oldCols)
            command.redo()
            check(rows, cols)
        }
        step(3, 2) { it.insertRow(table, 1) }
        step(3, 3) { it.insertCol(table, 0) }
        step(2, 3) { it.deleteRow(table, 2) }
        step(2, 2) { it.deleteCol(table, 1) }
    }

    @Test fun tableStyleAndFitUndoAndDetachedTableIsUntouched() {
        val bar = FlowFormat(flow, first)
        assertNotNull(bar.insertTable(1, 2, TableStyle()))
        val table = assertNotNull(flow.paragraphs[1].table)
        val style = TableStyle(banded = true, headerRow = true)
        val restyle = assertNotNull(bar.restyleTable(table, style))
        assertNull(bar.restyleTable(table, style))
        restyle.undo()
        assertEquals(TableStyle(), table.style)
        restyle.redo()
        FlowEditor(flow).insertText(FlowPos(1, 0), "very long line in column one")
        val layout = FlowLayout(FakeTextMeasurer())
        val fit = assertNotNull(bar.fitColumns(table, layout, 500.0))
        assertTrue(table.widths.first() > table.widths.last())
        fit.undo()
        assertEquals(FlowTable.even(2), table.widths)
        fit.redo()
        val remove = assertNotNull(bar.deleteTable(table))
        assertNull(flow.paragraphs[assertNotNull(bar.caret).para].table)
        assertNull(bar.restyleTable(table, TableStyle()))
        assertNull(bar.fitColumns(table, layout, 500.0))
        assertEquals(style, table.style)
        remove.undo()
        assertSame(table, flow.paragraphs[1].table)
        remove.redo()
        assertTrue(flow.paragraphs.none { it.table != null })
    }
}
