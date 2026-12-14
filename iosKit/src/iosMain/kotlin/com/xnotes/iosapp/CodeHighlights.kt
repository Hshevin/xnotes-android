package com.xnotes.iosapp

import com.xnotes.core.text.*
import com.xnotes.platform.ios.FlowCodeProvider
import kotlinx.coroutines.*

/** Group by paragraph identity as well as revision: joining/splitting blocks changes the
 * meaning of untouched lines, even when an edit only removes the separator between them. */
private data class Line(val paragraph: Paragraph, val rev: Int, val length: Int)
private data class Block(val language: String, val lines: List<Line>)
private typealias Captures = List<List<HighlightSpan>>

private fun blocks(flow: TextFlow): List<Block> = buildList {
    val paragraphs = flow.paragraphs
    var i = 0
    while (i < paragraphs.size) {
        val lang = paragraphs[i].codeLang
        if (lang == null || !IosCodeHighlighter.supports(lang)) { i++; continue }
        val lines = mutableListOf<Line>()
        while (i < paragraphs.size && paragraphs[i].codeLang == lang) {
            val p = paragraphs[i++]
            lines += Line(p, p.rev, p.length)
        }
        add(Block(lang, lines))
    }
}

/** A worker reads only the copied text and lengths, never the live paragraph contents. */
private class Pending(val block: Block) {
    private val text = block.lines.joinToString("\n") { it.paragraph.plainText() }

    fun parse(): Captures {
        val spans = IosCodeHighlighter.highlight(text, block.language).orEmpty().sortedBy { it.start }
        val lines = block.lines
        val out = List(lines.size) { mutableListOf<HighlightSpan>() }
        var first = 0
        var offset = 0
        for (span in spans) {
            while (first < lines.size && offset + lines[first].length < span.start) {
                offset += lines[first++].length + 1
            }
            var start = offset
            var index = first
            while (index < lines.size && start < span.end) {
                val length = lines[index].length
                val a = maxOf(0, span.start - start)
                val b = minOf(length, span.end - start)
                if (a < b) out[index] += HighlightSpan(a, b, span.capture)
                start += length + 1
                index++
            }
        }
        return out
    }
}

/** Immutable publication shared by the editor and its sidebar. Colours can change without parsing. */
internal class CodeHighlights private constructor(private val captures: Map<Block, Captures>) {
    constructor() : this(emptyMap())

    private val paragraphs = buildMap {
        for ((block, spans) in captures) block.lines.forEachIndexed { index, line ->
            put(line.paragraph, line.rev to spans[index])
        }
    }

    fun apply(layout: FlowLayout, theme: HighlightTheme?) {
        layout.codeBackground = { theme?.background }
        layout.codeSpans = spans@{ p ->
            if (theme == null) return@spans null
            val (rev, hits) = paragraphs[p] ?: return@spans null
            if (p.rev != rev) return@spans null
            hits.mapNotNull { hit -> theme.colorFor(hit.capture)?.let { CodeSpan(hit.start, hit.end, it) } }
        }
    }

    /** Called on the main thread both before dispatch and before publishing the whole block. */
    suspend fun update(flow: TextFlow): CodeHighlights? {
        val revision = flow.rev
        val keys = blocks(flow)
        if (keys.size == captures.size && keys.all { it in captures }) return null
        val pending = keys.filterNot { it in captures }.map(::Pending)
        val changes = withContext(Dispatchers.Default) {
            pending.associate { ensureActive(); it.block to it.parse() }
        }
        if (flow.rev != revision || keys.any { block -> block.lines.any {
                it.paragraph.rev != it.rev || it.paragraph.codeLang != block.language
            } }) return null
        return CodeHighlights(keys.associateWith { changes[it] ?: captures.getValue(it) })
    }

    companion object {
        fun parse(flow: TextFlow) = CodeHighlights(blocks(flow).associateWith { Pending(it).parse() })
    }
}

/** A private flow (home preview or export) needs a complete frame on its first draw. */
internal class SnapshotCode(private val theme: HighlightTheme) : FlowCodeProvider {
    override fun configure(layout: FlowLayout, flow: TextFlow) = CodeHighlights.parse(flow).apply(layout, theme)
}
