package com.xnotes.core.text

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Golden output captured on Android/JVM with commonmark-java. To refresh, use a temporary
 * androidUnitTest with the following body, run :shared:testDebugUnitTest --tests '*CaptureTest',
 * and replace the expected strings in MarkdownCorpus.kt with the lines in tmp/markdown.txt.
 *
 *     java.io.File("../tmp/markdown.txt").printWriter().use { out ->
 *         for ((input, _) in markdownCorpus) out.println(normalizeMarkdown(MarkdownParser.parse(input)))
 *     }
 *
 * Preserve run boundaries, shared quote/table identities and empty paragraphs, even at EOF.
 */
class MarkdownCorpusTest {
    @Test fun matchesAndroid() {
        assertTrue(markdownCorpus.size >= 60)
        val differences = markdownCorpus.mapIndexedNotNull { i, (input, expected) ->
            val actual = normalizeMarkdown(MarkdownParser.parse(input))
            if (expected == actual) null else "#$i $input\nexpected $expected\ngot $actual"
        }
        assertEquals("", differences.joinToString("\n"))
    }
}

internal fun normalizeMarkdown(paragraphs: List<Paragraph>): String {
    val quotes = mutableMapOf<FlowQuote, Int>()
    val tables = mutableMapOf<FlowTable, Int>()
    fun String.escaped() = replace("\\", "\\\\").replace("\n", "\\n").replace("\t", "\\t").replace("}", "\\}")
    return paragraphs.joinToString(" / ") { p ->
        buildString {
            if (p.breakBefore) append("page ")
            if (p.rule) append("rule ")
            if (p.headingLevel > 0) append("h${p.headingLevel} ")
            if (p.indent > 0) append("i${p.indent} ")
            if (p.list != ListKind.NONE) append(p.list.id).append(p.listStart ?: "").append(if (p.checked) "+ " else " ")
            p.codeLang?.let { append("code($it) ") }
            p.quote?.let { q ->
                append("q").append(quotes.getOrPut(q) { quotes.size }).append(q.kind?.id.orEmpty()).append(' ')
            }
            p.table?.let { t ->
                append("t").append(tables.getOrPut(t) { tables.size }).append('(').append(t.cols).append('x')
                append(t.minHeights.size).append(if (t.style.headerRow) "h)" else ")")
                if (p.cellStart) append('+')
                append(p.align.id).append(' ')
            }
            append('[')
            for ((i, r) in p.runs.withIndex()) {
                if (i > 0) append(',')
                with(r.style) {
                    if (bold) append('b')
                    if (italic) append('i')
                    if (strike) append('s')
                    if (code) append('c')
                    if (math) append(if (mathDisplay) 'D' else 'm')
                    highlight?.let { append('#').append(it.toArgb()) }
                    link?.let { append('<').append(it.escaped()).append('>') }
                }
                append('{').append(r.text.escaped()).append('}')
            }
            append(']')
        }
    }
}
