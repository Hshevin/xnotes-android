package com.xnotes.iosapp

import com.xnotes.core.model.Document
import com.xnotes.core.model.Page
import com.xnotes.core.model.Rgba
import com.xnotes.core.text.*
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.nativelibs.Pdfium
import com.xnotes.nativelibs.TreeSitter
import com.xnotes.platform.ios.*
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class CodeHighlightsTest {
    private fun line(language: String?, text: String) = Paragraph(mutableListOf(Run(text)), codeLang = language)
    private fun note() = Document(mutableListOf(Page(1200.0, 1600.0)))

    @Test fun everyBundledGrammarLoadsItsOwnQueryAndReportsUtf16Offsets() {
        assertEquals(listOf("plain") + TreeSitter.languages().sorted(), codeLanguages)
        assertFalse(IosCodeHighlighter.supports("plain"))
        for (language in codeLanguages.drop(1)) {
            assertNotNull(IosCodeHighlighter.highlight("", language), language)
        }
        fun check(language: String, source: String, token: String, capture: String) {
            val start = source.indexOf(token)
            val spans = assertNotNull(IosCodeHighlighter.highlight(source, language))
            assertTrue(spans.any { it.start == start && it.end == start + token.length && it.capture == capture },
                "$language $token " + spans.joinToString { it.capture + "=" + source.substring(it.start, it.end) })
        }
        check("kotlin", """val x = "中文🚲"; val y = 123""", "123", "number")
        check("json", """{"中文🚲": "hi\n!"}""", "\\n", "escape")
        check("python", "def f(): return '中👩🏻‍💻'", "'中👩🏻‍💻'", "string")
        check("javascript", "/* 🚲 中文 */ const x = 42", "const", "keyword")
    }

    @Test fun snapshotsClipMultilineCapturesToEachParagraphAndPreferTheInnerEscape() {
        val doc = note()
        doc.flow.paragraphs.addAll(listOf(
            line("python", "s = '''中🚲"), line("python", "return"), line("python", "end'''"),
            line("javascript", "/* comment"), line("javascript", "const"), line("javascript", "end */"),
            line("json", """["中🚲\n!"]"""),
            line("", "plain"), line(null, "text"),
        ))
        val theme = HighlightTheme.DARK
        PageImages(doc, true, thumbnail = true, code = SnapshotCode(theme)).use { images ->
            val frame = images.flow(false)
            assertEquals(theme.background, frame.codeBg)
            fun color(para: Int, token: String) = frame.pages.flatMap { it.lines }
                .filter { it.paraIndex == para }.flatMap { it.segs }.single { it.text == token }.style.color
            assertEquals(theme.colorFor("string"), color(1, "return"))
            assertEquals(theme.colorFor("comment"), color(4, "const"))
            assertEquals(theme.colorFor("escape"), color(6, "\\n"))
            assertNull(color(7, "plain"))
            assertNull(color(8, "text"))
        }
        PageImages(doc, false, code = null).use { images ->
            val frame = images.flow(false)
            assertNull(frame.codeBg)
            assertTrue(frame.pages.flatMap { it.lines }.flatMap { it.segs }.all { it.style.color == null })
        }
    }

    @Test fun liveCapturesCheckRevisionReparseNeighboursAndRethemeWithoutEditing() = runBlocking {
        val flow = TextFlow()
        val first = line("javascript", "/*")
        val second = line("javascript", "const x = 123;")
        flow.paragraphs.addAll(listOf(first, second, line("javascript", "*/")))
        val layout = FlowLayout(CgTextMeasurer, CgTextMeasurer.math)
        val before = assertNotNull(CodeHighlights().update(flow))
        assertNull(before.update(flow))
        before.apply(layout, HighlightTheme.LIGHT)
        assertEquals(HighlightTheme.LIGHT.colorFor("comment"), layout.codeSpans(second)?.single()?.color)
        val unchanged = second.rev
        FlowEditor(flow).insertText(FlowPos(0, 2), " */")
        assertNull(layout.codeSpans(first))
        val after = assertNotNull(before.update(flow))
        assertEquals(unchanged, second.rev)
        after.apply(layout, HighlightTheme.DARK)
        assertTrue(layout.codeSpans(second).orEmpty().any {
            it.start == 0 && it.end == 5 && it.color == HighlightTheme.DARK.colorFor("keyword")
        })
        assertEquals(HighlightTheme.DARK.background, layout.codeBackground())
        after.apply(layout, null)
        assertNull(layout.codeSpans(second))
        assertNull(layout.codeBackground())
    }

    @Test fun exportedPageUsesTheChosenThemeOnWhitePaper() {
        val doc = note()
        doc.flow.paragraphs += line("python", "return 123")
        val file = KFiles.tempDirectory() / (Uuids.random() + ".pdf")
        val theme = HighlightTheme(mapOf("keyword" to Rgba(255, 0, 0)), Rgba(2, 25, 120))
        try {
            assertTrue(PdfExport.exportPages(doc, listOf(0), file, { _, _ -> }, { false }, code = SnapshotCode(theme)))
            assertNotNull(Pdfium.openFile(file.toString())).use { pdf ->
                val pixels = pdf.render(0, 1200, 1600)
                assertTrue(pixels.any { it == Rgba(255, 0, 0).toArgb() })
                assertTrue(pixels.any { it == Rgba(2, 25, 120).toArgb() })
                assertEquals(Rgba(255, 255, 255).toArgb(), pixels.first())
            }
        } finally {
            KFiles.system.delete(file)
        }
    }
}
