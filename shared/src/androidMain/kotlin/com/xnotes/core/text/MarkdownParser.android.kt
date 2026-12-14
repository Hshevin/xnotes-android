package com.xnotes.core.text

import com.xnotes.core.model.Rgba
import org.commonmark.ext.footnotes.FootnoteDefinition
import org.commonmark.ext.footnotes.FootnoteReference
import org.commonmark.ext.footnotes.FootnotesExtension
import org.commonmark.ext.front.matter.YamlFrontMatterBlock
import org.commonmark.ext.front.matter.YamlFrontMatterExtension
import org.commonmark.ext.gfm.alerts.Alert
import org.commonmark.ext.gfm.alerts.AlertsExtension
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.ext.task.list.items.TaskListItemMarker
import org.commonmark.ext.task.list.items.TaskListItemsExtension
import org.commonmark.node.Block
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.CustomBlock
import org.commonmark.node.CustomNode
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.LinkReferenceDefinition
import org.commonmark.node.ListBlock
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.Nodes
import org.commonmark.node.OrderedList
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text
import org.commonmark.node.ThematicBreak
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser
import org.commonmark.parser.SourceLine
import org.commonmark.parser.beta.InlineContentParser
import org.commonmark.parser.beta.InlineContentParserFactory
import org.commonmark.parser.beta.InlineParserState
import org.commonmark.parser.beta.ParsedInline
import org.commonmark.parser.beta.Scanner
import org.commonmark.parser.block.AbstractBlockParser
import org.commonmark.parser.block.AbstractBlockParserFactory
import org.commonmark.parser.block.BlockContinue
import org.commonmark.parser.block.BlockStart
import org.commonmark.parser.block.MatchedBlockParser
import org.commonmark.parser.block.ParserState
import org.commonmark.parser.delimiter.DelimiterProcessor
import org.commonmark.parser.delimiter.DelimiterRun
import org.commonmark.node.Paragraph as MdParagraph

/**
 * The "Paste as Markdown" reader: CommonMark with GitHub's tables, strikethrough
 * and task lists (commonmark-java), plus `==highlight==` and maths written as
 * `$`, `$$`, `\(...\)` and `\[...\]`. Its tree flattens into flow paragraphs: wrapped lines join, a
 * gap of blank lines leaves one empty paragraph, nested lists indent a level
 * each, quotes and GitHub's alerts become quotes and callouts, code blocks become code paragraphs (one per line, language from
 * the fence info), links and written-out addresses open what they name, images
 * keep their alt text and `:shortcodes:` become their emoji. Raw HTML and
 * footnotes stay as the text they were written as; front matter is dropped.
 */
actual object MarkdownParser : MarkdownSyntax() {

    private val parser: Parser by lazy {
        Parser.builder()
            .extensions(
                listOf(
                    TablesExtension.create(),
                    // A lone tilde is prose ("~5 min"), not strikethrough.
                    StrikethroughExtension.builder().requireTwoTildes(true).build(),
                    TaskListItemsExtension.create(),
                    FootnotesExtension.create(),
                    YamlFrontMatterExtension.create(),
                    AlertsExtension.create(),
                ),
            )
            .customDelimiterProcessor(MarkDelimiters())
            .customBlockParserFactory(MathBlockFactory())
            .customInlineContentParserFactory(DollarMathFactory())
            .customInlineContentParserFactory(BracketMathFactory())
            .includeSourceSpans(IncludeSourceSpans.BLOCKS)
            .build()
    }

    override fun parse(text: String, tableStyle: TableStyle, highlight: Rgba): List<Paragraph> =
        Emitter(tableStyle, highlight).apply { blocks(parser.parse(text), indent = 0, gaps = true) }.finish()

    private class Emitter(tableStyle: TableStyle, highlight: Rgba) : MarkdownEmitter(tableStyle, highlight) {
        fun blocks(parent: Node, indent: Int, gaps: Boolean) {
            val group = Group(indent, gaps)
            var child = parent.firstChild
            while (child != null) {
                val node = child
                if (node is Block) {
                    val spans = node.sourceSpans
                    group.block(spans.firstOrNull()?.lineIndex, spans.lastOrNull()?.lineIndex) { block(node, indent) }
                }
                child = node.next
            }
        }

        private fun block(node: Node, indent: Int) {
            when (node) {
                is MdParagraph, is Heading -> paragraph(node, indent)
                is FencedCodeBlock -> code(node.literal, node.info, indent)
                is IndentedCodeBlock -> code(node.literal, "", indent)
                is MathBlock -> emit(displayParagraph(node.latex, indent))
                is BulletList, is OrderedList -> list(node as ListBlock, indent)
                is BlockQuote -> quoted(null) { blocks(node, indent, gaps = true) }
                is Alert -> quoted(CalloutKind.fromId(node.type)) { blocks(node, indent, gaps = true) }
                is ThematicBreak -> emit(Paragraph(indent = indent, rule = true))
                is HtmlBlock -> html(node.literal, indent)
                is TableBlock -> table(node)
                is FootnoteDefinition -> footnote(node.label, indent) { blocks(node, indent, gaps = false) }
                is YamlFrontMatterBlock, is LinkReferenceDefinition -> Unit
                else -> blocks(node, indent, gaps = false)
            }
        }

        private fun paragraph(node: Node, indent: Int, marker: MarkdownMarker? = null) {
            val level = (node as? Heading)?.level ?: 0
            text(lines(node, if (level > 0) Paragraph.HEADING_STYLE else CharStyle.DEFAULT), indent, level, marker)
        }

        private fun lines(node: Node, base: CharStyle): MarkdownLines {
            val lines = mutableListOf(mutableListOf<Run>())
            inlines(node, base, lines)
            return lines
        }

        /**
         * Each item's first paragraph takes the marker; the item's later blocks
         * continue it a level in, and a list nested in it sits a level deeper.
         */
        private fun list(node: ListBlock, indent: Int) {
            val kind = if (node is OrderedList) ListKind.ORDERED else ListKind.BULLET
            var start = (node as? OrderedList)?.markerStartNumber?.takeIf { it != 1 }
            var item = node.firstChild
            while (item != null) {
                if (item is ListItem) {
                    listItem(item, kind, indent, start)
                    start = null
                }
                item = item.next
            }
        }

        private fun listItem(item: ListItem, kind: ListKind, indent: Int, start: Int?) {
            val marker = MarkdownMarker(kind, start, taskMarker(item)?.isChecked)
            var first = true
            var child = item.firstChild
            while (child != null) {
                if (child is Block) {
                    if (first && (child is MdParagraph || child is Heading)) {
                        paragraph(child, indent, marker)
                    } else {
                        if (first) emit(marker.paragraph(indent))
                        block(child, innerIndent(indent))
                    }
                    first = false
                }
                child = child.next
            }
            if (first) emit(marker.paragraph(indent))
        }

        private fun taskMarker(item: ListItem): TaskListItemMarker? =
            item.firstChild as? TaskListItemMarker ?: item.firstChild?.firstChild as? TaskListItemMarker

        private fun table(node: TableBlock) {
            val rows = mutableListOf<List<TableCell>>()
            fun collect(n: Node) {
                var c = n.firstChild
                while (c != null) {
                    if (c is TableRow) rows += generateSequence(c.firstChild) { it.next }.filterIsInstance<TableCell>().toList()
                    else collect(c)
                    c = c.next
                }
            }
            collect(node)
            val cols = rows.firstOrNull()?.size ?: return
            if (cols == 0) return
            val aligns = rows[0].map {
                when (it.alignment) {
                    TableCell.Alignment.CENTER -> ParaAlign.CENTER
                    TableCell.Alignment.RIGHT -> ParaAlign.RIGHT
                    else -> ParaAlign.LEFT
                }
            }
            table(aligns, rows.size) { r, c ->
                rows[r].getOrNull(c)?.let { lines(it, CharStyle.DEFAULT) }.orEmpty()
            }
        }

        /** Inline content of [parent] in [style], appended to the last of [lines]; a hard break opens another. */
        private fun inlines(parent: Node, style: CharStyle, lines: MutableList<MutableList<Run>>) {
            var node = parent.firstChild
            while (node != null) {
                val runs = lines.last()
                when (node) {
                    is Text -> appendRun(runs, node.literal, style)
                    is Code -> appendRun(runs, node.literal, style.copy(code = true))
                    is MathInline -> appendRun(runs, node.latex, style.copy(math = true, mathDisplay = node.display))
                    is Emphasis -> inlines(node, style.copy(italic = true), lines)
                    is StrongEmphasis -> inlines(node, style.copy(bold = true), lines)
                    is Strikethrough -> inlines(node, style.copy(strike = true), lines)
                    is Marked -> inlines(node, style.copy(highlight = highlight), lines)
                    is Link -> inlines(node, linkTarget(node.destination.orEmpty())?.let { style.copy(link = it) } ?: style, lines)
                    is Image -> inlines(node, style, lines)
                    is SoftLineBreak -> appendRun(runs, " ", style)
                    is HardLineBreak -> lines += mutableListOf<Run>()
                    is HtmlInline -> appendRun(runs, node.literal, style)
                    is FootnoteReference -> appendRun(runs, "[^${node.label}]", style)
                    is TaskListItemMarker -> Unit
                    else -> inlines(node, style, lines)
                }
                node = node.next
            }
        }
    }

    // --- ==highlight== ---

    private class Marked : CustomNode()

    /** `==text==`, Obsidian's and many editors' highlight, as a delimiter run like `~~`. */
    private class MarkDelimiters : DelimiterProcessor {
        override fun getOpeningCharacter(): Char = '='

        override fun getClosingCharacter(): Char = '='

        override fun getMinLength(): Int = 2

        override fun process(opening: DelimiterRun, closing: DelimiterRun): Int {
            if (opening.length() < 2 || closing.length() < 2) return 0
            val mark = Marked()
            val opener = opening.opener
            for (node in Nodes.between(opener, closing.closer)) mark.appendChild(node)
            opener.insertAfter(mark)
            return 2
        }
    }

    // --- maths ---

    /** A formula met inline: its LaTeX, and whether it was written in display form. */
    private class MathInline(val latex: String, val display: Boolean) : CustomNode()

    /** A display equation written as a block: `$$` or `\[` on a line of its own, closed the same way. */
    private class MathBlock : CustomBlock() {
        var latex = ""
    }

    private class MathBlockParser(private val close: Regex) : AbstractBlockParser() {
        private val block = MathBlock()
        private val body = mutableListOf<String>()
        private var opened = false

        override fun getBlock(): Block = block

        override fun tryContinue(state: ParserState): BlockContinue {
            val content = state.line.content
            return if (close.matches(content.subSequence(state.index, content.length))) {
                BlockContinue.finished()
            } else {
                BlockContinue.atIndex(state.index)
            }
        }

        // The first line handed over is the rest of the opening one, which is empty.
        override fun addLine(line: SourceLine) {
            if (opened) body += line.content.toString() else opened = true
        }

        // Everything between is one formula, so its lines join rather than standing apart.
        override fun closeBlock() {
            block.latex = MarkdownMath.block(body)
        }
    }

    private class MathBlockFactory : AbstractBlockParserFactory() {
        override fun tryStart(state: ParserState, matched: MatchedBlockParser): BlockStart? {
            if (state.indent >= 4) return BlockStart.none()
            val content = state.line.content
            val rest = content.subSequence(state.nextNonSpaceIndex, content.length)
            val close = MarkdownMath.fence(rest) ?: return BlockStart.none()
            return BlockStart.of(MathBlockParser(close)).atIndex(content.length)
        }
    }

    /**
     * `$...$` and `$$...$$`, read the way typing converts them, so pasting and
     * typing land the same paragraph. The span closes at the first marker after
     * it opens, and only counts when padded the same on both sides, or not padded
     * at all: "$x$" and "$ x $" are maths, while "$5 and $10" pads only where it
     * closes and is money.
     */
    private class DollarMathFactory : InlineContentParserFactory {
        override fun getTriggerCharacters(): Set<Char> = setOf('$')

        override fun create(): InlineContentParser = InlineContentParser { state -> tryParse(state) }

        private fun tryParse(state: InlineParserState): ParsedInline? {
            val sc = state.scanner()
            val display = sc.next("$$")
            if (!display) sc.next()
            val body = StringBuilder()
            while (true) {
                val c = sc.peek()
                if (c == Scanner.END) return ParsedInline.none()
                if (c == '$') {
                    if (display) {
                        if (sc.next("$$")) break
                    } else {
                        sc.next()
                        // A single "$" must not close on the first half of a doubled one.
                        if (sc.peek() == '$') return ParsedInline.none()
                        break
                    }
                }
                body.append(c)
                sc.next()
            }
            val s = MarkdownMath.inline(body.toString(), dollar = true) ?: return ParsedInline.none()
            return ParsedInline.of(MathInline(s, display), sc.position())
        }
    }

    /** `\(...\)` inline and `\[...\]` display, LaTeX's own delimiters. */
    private class BracketMathFactory : InlineContentParserFactory {
        override fun getTriggerCharacters(): Set<Char> = setOf('\\')

        override fun create(): InlineContentParser = InlineContentParser { state -> tryParse(state) }

        private fun tryParse(state: InlineParserState): ParsedInline? {
            val sc = state.scanner()
            sc.next()
            val display = when (sc.peek()) {
                '(' -> false
                '[' -> true
                else -> return ParsedInline.none()
            }
            sc.next()
            val close = if (display) "\\]" else "\\)"
            val body = StringBuilder()
            while (true) {
                val c = sc.peek()
                if (c == Scanner.END) return ParsedInline.none()
                if (c == '\\' && sc.next(close)) break
                body.append(c)
                sc.next()
            }
            val s = MarkdownMath.inline(body.toString(), dollar = false) ?: return ParsedInline.none()
            return ParsedInline.of(MathInline(s, display), sc.position())
        }
    }
}
