package com.xnotes.core.text

import com.xnotes.core.model.Rgba
import com.xnotes.core.pdf.LinkFinder

internal typealias MarkdownLines = List<MutableList<Run>>

/** A nullable check state distinguishes ordinary items from unchecked tasks. */
internal class MarkdownMarker(val kind: ListKind, val start: Int?, val checked: Boolean?) {
    fun paragraph(indent: Int, runs: MutableList<Run> = mutableListOf(), level: Int = 0) = Paragraph(
        runs, indent = indent,
        list = if (checked != null) ListKind.CHECK else kind,
        checked = checked == true,
        headingLevel = level,
        listStart = start.takeIf { checked == null },
    )
}

/** Source-independent part of both readers. The platform parser only has to supply blocks and styled lines. */
internal open class MarkdownEmitter(private val tableStyle: TableStyle, protected val highlight: Rgba) {
    private val FENCE_LANG = Regex("^[A-Za-z0-9+#-]*")

    /** LaTeX's page breaks, which is how markdown headed for print writes one. */
    private val PAGE_BREAK = Regex("\\s*\\\\(pagebreak|newpage)\\s*")

    private val paras = mutableListOf<Paragraph>()

    /** Set by a `\pagebreak` or `\newpage` line: the next paragraph starts a page. */
    private var pendingBreak = false

    /** The quote or callout being read, which what is emitted goes into where it may. */
    private var quote: FlowQuote? = null

    /** Everything emitted; a break with nothing after it still breaks, on an empty line. */
    fun finish(): List<Paragraph> {
        if (pendingBreak) emit(Paragraph())
        return paras
    }

    protected fun emit(p: Paragraph) {
        if (pendingBreak && p.table == null) {
            p.breakBefore = true
            pendingBreak = false
        }
        // Code, rules, tables and display equations cannot sit in a quote: one cuts it in
        // two, and what follows goes into a fresh quote of the same kind.
        quote?.let { q ->
            val alone = p.codeLang != null || p.rule || p.table != null || (p.runs.size == 1 && p.runs[0].style.mathDisplay)
            if (alone) quote = FlowQuote(q.kind) else p.quote = q
        }
        paras += p
    }

    protected fun quoted(kind: CalloutKind?, body: () -> Unit) {
        val outer = quote
        if (outer == null || kind != null) quote = FlowQuote(kind ?: outer?.kind)
        body()
        quote = outer?.let { if (kind != null) FlowQuote(it.kind) else quote }
    }

    /** Track gaps separately in each container. Ignored blocks must leave no gap of their own. */
    protected inner class Group(private val indent: Int, private val gaps: Boolean) {
        private var previousEnd: Int? = null

        fun block(start: Int?, end: Int?, body: () -> Unit) {
            val before = paras.size
            val prev = previousEnd
            if (gaps && prev != null && start != null && !pendingBreak && start > prev + 1) {
                emit(Paragraph(indent = indent))
            }
            val mark = paras.size
            val broke = pendingBreak
            body()
            if (paras.size > mark) {
                previousEnd = end
            } else {
                while (paras.size > before) paras.removeAt(paras.lastIndex)
                if (pendingBreak != broke) previousEnd = end
            }
        }
    }

    protected fun innerIndent(indent: Int) = (indent + 1).coerceAtMost(Paragraph.MAX_INDENT)

    protected fun text(lines: MarkdownLines, indent: Int, heading: Int = 0, marker: MarkdownMarker? = null) {
        if (heading == 0 && marker == null && lines.any { runs -> runs.any { '\\' in it.text } }) {
            val plain = lines.joinToString("\n") { line -> line.joinToString("") { it.text } }
            if (PAGE_BREAK.matches(plain)) {
                pendingBreak = true
                return
            }
        }
        val level = heading.coerceIn(0, Paragraph.MAX_HEADING)
        for ((i, line) in lines.withIndex()) {
            val runs = asTyped(line)
            emit(when {
                marker != null && i == 0 -> marker.paragraph(indent, runs, level)
                marker != null -> Paragraph(runs, indent = innerIndent(indent), headingLevel = level)
                level > 0 -> Paragraph(runs, indent = indent, headingLevel = level)
                runs.size == 1 && runs[0].style.mathDisplay -> displayParagraph(runs[0].text, indent)
                else -> Paragraph(runs, indent = indent)
            })
        }
    }

    protected fun html(literal: String, indent: Int) {
        for (line in literal.trimEnd('\n').split('\n')) {
            emit(Paragraph(runsOf(line, CharStyle.DEFAULT), indent = indent))
        }
    }

    protected fun code(literal: String, info: String?, indent: Int) {
        if (literal.isEmpty()) return
        val lang = lang(info)
        for (line in literal.removeSuffix("\n").split('\n')) emit(Paragraph(runsOf(line, CharStyle.DEFAULT), indent = indent, codeLang = lang))
    }

    private fun lang(info: String?): String =
        MarkdownParser.normalizeLang(FENCE_LANG.find(info.orEmpty().trim())?.value.orEmpty().lowercase())

    protected fun footnote(name: String, indent: Int, body: () -> Unit) {
        val at = paras.size
        body()
        val label = "[^$name]:"
        if (paras.size == at) {
            emit(Paragraph(runsOf(label, CharStyle.DEFAULT), indent = indent))
        } else {
            paras[at].runs.add(0, Run("$label ", CharStyle.DEFAULT))
            mergeRuns(paras[at].runs)
        }
    }

    protected fun table(aligns: List<ParaAlign>, rowCount: Int, cell: (Int, Int) -> MarkdownLines) {
        val cols = aligns.size
        if (cols == 0) return
        if (pendingBreak) emit(Paragraph())
        val table = FlowTable(FlowTable.even(cols), List(rowCount) { 0.0 }, tableStyle.copy(headerRow = true))
        for (row in 0 until rowCount) {
            for (c in 0 until cols) {
                val runs = cell(row, c)
                val flat = mutableListOf<Run>()
                for ((i, line) in runs.withIndex()) {
                    if (i > 0) appendRun(flat, " ", CharStyle.DEFAULT)
                    line.forEach { appendRun(flat, it.text, it.style) }
                }
                emit(Paragraph(asTyped(flat), align = aligns[c], table = table, cellStart = true))
            }
        }
    }

    /**
     * One display equation on a line of its own. The layout centres such a line
     * itself, so the paragraph keeps the default alignment rather than carrying
     * one the reader would have to undo.
     */
    protected fun displayParagraph(latex: String, indent: Int): Paragraph =
        if (latex.isEmpty()) {
            Paragraph(indent = indent)
        } else {
            Paragraph(mutableListOf(Run(latex, CharStyle(math = true, mathDisplay = true))), indent = indent)
        }

    private fun runsOf(text: String, style: CharStyle): MutableList<Run> =
        if (text.isEmpty()) mutableListOf() else mutableListOf(Run(text, style))

    protected fun appendRun(out: MutableList<Run>, text: String, style: CharStyle) {
        if (text.isEmpty()) return
        val last = out.lastOrNull()
        if (last != null && last.style == style) last.text += text else out.add(Run(text, style))
    }

    /** [runs] as typing would have left them: shortcodes turned into emoji, written-out addresses linked. */
    private fun asTyped(runs: MutableList<Run>): MutableList<Run> {
        for (run in runs) if (!run.style.code && !run.style.math) run.text = EmojiShortcodes.replaceAll(run.text)
        return linkBareUrls(runs)
    }

    /** [runs] with the addresses written out in their prose made links, as typing would. */
    private fun linkBareUrls(runs: MutableList<Run>): MutableList<Run> {
        val text = runs.singleOrNull()?.text ?: runs.joinToString("") { it.text }
        if ('@' !in text && "://" !in text && !text.contains("www.", ignoreCase = true)) return runs
        val found = LinkFinder.find(text)
        if (found.isEmpty()) return runs
        val out = mutableListOf<Run>()
        var at = 0
        var next = 0
        for (run in runs) {
            val end = at + run.text.length
            var cut = at
            if (run.style.link == null && !run.style.code && !run.style.math) {
                while (next < found.size && found[next].end <= at) next++
                for (i in next until found.size) {
                    val l = found[i]
                    if (l.start >= end) break
                    val a = maxOf(l.start, at)
                    val b = minOf(l.end, end)
                    if (b <= a) continue
                    if (a > cut) appendRun(out, text.substring(cut, a), run.style)
                    appendRun(out, text.substring(a, b), run.style.copy(link = l.uri))
                    cut = b
                }
            }
            if (end > cut) appendRun(out, text.substring(cut, end), run.style)
            at = end
        }
        return out
    }

    private fun mergeRuns(runs: MutableList<Run>) {
        val merged = mutableListOf<Run>()
        for (r in runs) appendRun(merged, r.text, r.style)
        runs.clear()
        runs.addAll(merged)
    }
}
