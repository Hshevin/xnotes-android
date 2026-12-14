package com.xnotes.core.text

import com.xnotes.core.model.Rgba

actual object MarkdownParser : MarkdownSyntax() {
    override fun parse(text: String, tableStyle: TableStyle, highlight: Rgba): List<Paragraph> =
        text.lines().map { Paragraph(if (it.isEmpty()) mutableListOf() else mutableListOf(Run(it, CharStyle.DEFAULT))) }
}
