package com.xnotes.core.text

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTimedValue

class MarkdownPerformanceTest {
    @Test fun ordinaryMarkdown() {
        val section = "## Project notes\n\n" +
            "A paragraph with **strong emphasis**, *italics* and a short `code` example. " +
            "The lines of the paragraph wrap naturally when reading notes on a tablet.\n" +
            "The next line contains a formula \$v = d/t\$ and a [reference](https://example.org).\n\n" +
            "- [x] Review the first draft\n- [ ] Add the remaining examples\n\n" +
            "> A longer quotation with a second sentence and some ==highlighted text==.\n\n"
        val bytes = 1024 * 1024
        val source = section.repeat(bytes / section.length + 1).take(bytes)
        val (paragraphs, elapsed) = measureTimedValue { MarkdownParser.parse(source) }
        println("Markdown $bytes bytes, ${paragraphs.size} paragraphs in $elapsed")
        assertEquals(bytes / section.length, paragraphs.count { it.quote != null && it.plainText().endsWith(".") })
        assertTrue(elapsed < 2.seconds, "1 MiB Markdown took $elapsed")
    }

    @Test fun unmatchedRunsAndDeepContainers() {
        val n = 20_000
        val inputs = listOf(
            "*".repeat(n) + "x" + "*".repeat(n),
            "[".repeat(n) + "x" + "]".repeat(n),
            "$".repeat(n) + "x",
            "a" + "`".repeat(n) + "x",
            "a " + (1..240).joinToString(" ") { "`".repeat(it) } + " x",
            "\\(".repeat(n) + "x",
            "> ".repeat(n) + "x",
            "- ".repeat(n) + "x",
            "*a ".repeat(n) + "x",
            "[a](".repeat(n) + "x",
        )
        for (input in inputs) {
            val (paragraphs, elapsed) = measureTimedValue { MarkdownParser.parse(input) }
            val sample = input.take(12)
            assertTrue(paragraphs.any { 'x' in it.plainText() }, sample)
            assertTrue(elapsed < 2.seconds, "$sample took $elapsed")
        }
    }
}
