package com.xnotes.core.text

import com.xnotes.core.model.Rgba

actual object MarkdownParser : MarkdownSyntax() {
    private val entities by lazy {
        markdownEntities.lineSequence().filter { '=' in it }.associate {
            it.substringBefore('=') to it.substringAfter('=').ifEmpty { "\n" }
        }
    }

    override fun parse(text: String, tableStyle: TableStyle, highlight: Rgba): List<Paragraph> =
        MarkdownReader(tableStyle, highlight) { entities[it] }.parse(text)
}
