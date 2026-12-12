package com.xnotes.edit

import com.xnotes.core.model.Rgba
import com.xnotes.core.text.*
import com.xnotes.core.text.SlashCommands.Kind
import kotlin.test.*

class SlashEditTest {
    private val defaults = TableDefaults(4, 2, TableStyle(banded = true))
    private fun flow(text: String) = TextFlow().also { FlowEditor(it).insertText(FlowPos.START, text) }
    private fun run(flow: TextFlow, page: Boolean = true): SlashEdit.Result? {
        val query = assertNotNull(SlashCommands.queryAt(flow, flow.endPos()))
        val entry = SlashCommands.candidates(query).first { it.keys.contains(query.word) }
        return SlashEdit.run(flow, query, entry, page, defaults, "json", { listOf("plain", "kotlin", "json") }) {
            if (it) "08:23" else "May 4"
        }
    }

    @Test fun everyEntryAppliesAndItsSingleUndoRestoresTheQuery() {
        for (entry in SlashCommands.entries()) {
            val arg = when (entry.kind) {
                Kind.TABLE -> " 2×3"
                Kind.SIZE -> " 100"
                Kind.COLOR -> " #abc"
                Kind.CODE -> " KOTLIN"
                Kind.MATH -> " x^2"
                else -> ""
            }
            val text = "/" + entry.id + arg
            val flow = flow(text)
            val result = assertNotNull(run(flow), text)
            val para = flow.paragraphs[result.caret.para]
            when (entry.kind) {
                Kind.HEADING, Kind.BODY -> assertEquals(entry.level, para.headingLevel)
                Kind.BULLET -> assertEquals(ListKind.BULLET, para.list)
                Kind.ORDERED -> assertEquals(ListKind.ORDERED, para.list)
                Kind.TODO -> assertEquals(ListKind.CHECK, para.list)
                Kind.QUOTE -> assertNull(assertNotNull(para.quote).kind)
                Kind.CALLOUT -> assertEquals(entry.id, para.quote?.kind?.id)
                Kind.CODE -> { assertEquals("kotlin", result.language); assertEquals("kotlin", para.codeLang) }
                Kind.TABLE -> {
                    assertEquals(6, flow.paragraphs.count { it.table != null })
                    assertEquals(3, para.table?.widths?.size)
                    assertEquals(defaults.style, para.table?.style)
                }
                Kind.PAGE_BREAK -> { assertEquals(2, flow.paragraphs.size); assertTrue(para.breakBefore) }
                Kind.COLOR -> assertEquals(Rgba(170, 187, 204), result.typingStyle?.color)
                Kind.SIZE -> assertEquals(96.0, result.typingStyle?.sizePt)
                Kind.MATH -> { assertTrue(para.runs.single().style.math); assertEquals("x^2", flow.plainText()) }
                Kind.DATE -> assertEquals("May 4", flow.plainText())
                Kind.TIME -> assertEquals("08:23", flow.plainText())
            }
            val after = flow.plainText()
            result.command.undo()
            assertEquals(text, flow.plainText())
            assertTrue(flow.paragraphs.single().isDefaultStyle())
            result.command.redo()
            assertEquals(after, flow.plainText())
        }
    }

    @Test fun invalidArgumentsStaleQueriesAndUnsupportedStructuresAreNonDestructive() {
        for (text in listOf("/color no-such-color", "/size NaN", "/size Infinity", "/size xx", "/table abc", "/table 1x0", "/equation")) {
            val flow = flow(text)
            assertNull(run(flow), text)
            assertEquals(text, flow.plainText())
        }
        for (text in listOf("/quote", "/warning", "/code", "/table", "/pagebreak")) {
            val flow = flow(text)
            assertNull(run(flow, page = false))
            assertEquals(text, flow.plainText())
        }
        val flow = flow("/h1")
        val query = assertNotNull(SlashCommands.queryAt(flow, flow.endPos()))
        FlowEditor(flow).replaceRange(query.range, "/h2")
        assertNull(SlashEdit.run(flow, query, SlashCommands.candidates(query).single(), true, defaults, "plain", { emptyList() }) { "" })
        assertEquals("/h2", flow.plainText())
    }

    @Test fun cellsRejectBlockCommandsBeforeRemovingTheQuery() {
        val flow = flow("/table 1x1")
        val cell = assertNotNull(run(flow)).caret
        val editor = FlowEditor(flow)
        for (text in listOf("/h1", "/body", "/bullet", "/quote", "/code", "/table", "/pagebreak")) {
            val (edit, end) = editor.insertText(cell, text)
            val query = assertNotNull(SlashCommands.queryAt(flow, end))
            val entry = SlashCommands.candidates(query).first()
            assertNull(SlashEdit.run(flow, query, entry, true, defaults, "plain", { emptyList() }) { "" })
            assertEquals(text, flow.paragraphs[cell.para].plainText())
            edit!!.undo()
        }
    }

    @Test fun defaultsAndArmingMatchTheKeyboard() {
        val flow = flow("/table")
        assertNotNull(run(flow))
        assertEquals(8, flow.paragraphs.count { it.table != null })
        assertEquals("json", run(flow("/code"))?.language)
        assertEquals("json", run(flow("/code unknown"))?.language)
        val query = SlashCommands.Query(0, 0, "")
        val entries = SlashCommands.candidates(query)
        assertNull(SlashEdit.armed(query, entries, -1))
        assertSame(entries.last(), SlashEdit.armed(query, entries, entries.lastIndex))
        val size = SlashCommands.Query(0, 0, "size")
        assertNull(SlashEdit.armed(size, SlashCommands.candidates(size), -1))
    }
}
