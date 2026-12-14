package com.xnotes.core.text

import com.xnotes.core.model.Rgba

/**
 * Kotlin reader for iOS. First discover blocks and collect reference definitions, then
 * parse inlines and emit. Line numbers within a container suffice for blank-line gaps.
 */
internal class MarkdownReader(
    tableStyle: TableStyle,
    highlight: Rgba,
    namedEntity: (String) -> String?,
) : MarkdownEmitter(tableStyle, highlight) {
    private val links = MarkdownLinks(namedEntity)

    private class Block(
        val start: Int,
        val end: Int,
        val prose: Boolean = false,
        val render: (Int, MarkdownMarker?) -> Unit,
    )

    fun parse(source: String): List<Paragraph> {
        // A final newline terminates the last line. It does not open another line in an unfinished fence.
        val raw = source.replace('\u0000', '\uFFFD').lines()
        val lines = if (raw.lastOrNull() == "") raw.subList(0, raw.lastIndex) else raw
        var start = 0
        while (start < lines.size && lines[start].isBlank()) start++
        if (start < lines.size && yaml(lines[start], "---")) {
            start++
            while (start < lines.size) {
                val line = lines[start++]
                if (yaml(line, "---") || yaml(line, "...")) break
            }
        }
        render(Scanner(lines, 0, start).scan(), 0, gaps = true)
        return finish()
    }

    private fun yaml(line: String, marker: String) =
        line.startsWith(marker) && (line.length == 3 || line[3] in " \t")

    private fun render(blocks: List<Block>, indent: Int, gaps: Boolean, marker: MarkdownMarker? = null) {
        val group = Group(indent, gaps)
        if (marker != null && blocks.firstOrNull()?.prose != true) emit(marker.paragraph(indent))
        for ((index, block) in blocks.withIndex()) {
            group.block(block.start, block.end) {
                if (marker == null) block.render(indent, null)
                else if (index == 0 && block.prose) block.render(indent, marker)
                else block.render(innerIndent(indent), null)
            }
        }
    }

    private fun prose(start: Int, end: Int, body: String, level: Int = 0) =
        Block(start, end, prose = true) { indent, marker ->
            val base = if (level == 0) CharStyle.DEFAULT else Paragraph.HEADING_STYLE
            val lines = MarkdownInlines(body, links, highlight).read(base)
            val task = if (marker != null && level == 0) taskMarker(body, lines) else null
            text(lines, indent, level, task ?: marker)
        }

    /** Task markers are ordinary text after inline escapes, but before a soft line break. */
    private fun taskMarker(body: String, lines: MarkdownLines): MarkdownMarker? {
        val first = lines.first()
        val run = first.firstOrNull() ?: return null
        val s = run.text
        if (run.style != CharStyle.DEFAULT || s.length < 4 || s[0] != '[' || s[1] !in " xX\t" ||
            s[2] != ']' || s[3] !in " \t"
        ) return null
        val prefix = links.decode(body.substringBefore('\n').trimEnd(' ', '\t'))
        if (!prefix.startsWith(s.take(4))) return null
        run.text = s.drop(3).trimStart(' ', '\t')
        if (run.text.isEmpty()) first.removeAt(0)
        return MarkdownMarker(ListKind.CHECK, null, s[1] in "xX")
    }

    private inner class Scanner(
        val lines: List<String>,
        val depth: Int,
        var at: Int = 0,
        val rootQuote: Boolean = false,
        val lazyLines: Set<Int> = emptySet(),
    ) {
        private val blocks = mutableListOf<Block>()

        fun scan(): List<Block> {
            while (at < lines.size) {
                val line = lines[at]
                val s = line.trimStart(' ', '\t')
                if (s.isEmpty()) {
                    at++
                    continue
                }
                if (indent(line) >= 4) {
                    indented()
                    continue
                }
                val start = at
                val ch = s.first()
                val math = if (ch == '$' || ch == '\\') MarkdownMath.fence(s) else null
                val html = if (ch == '<') MarkdownHtml.block(s, interrupt = false) else null
                val bullet = if (depth < MAX_DEPTH) bullet(line) else null
                when {
                    math != null -> {
                        at++
                        while (at < lines.size && !math.matches(lines[at])) at++
                        val body = MarkdownMath.block(lines.subList(start + 1, at))
                        if (at < lines.size) at++
                        blocks += Block(start, at - 1) { i, _ -> emit(displayParagraph(body, i)) }
                    }
                    fence(s) -> fenced(s, line.length - s.length)
                    html != null -> raw(html)
                    heading(s) > 0 -> {
                        val level = heading(s)
                        val rest = s.substring(level).trimEnd(' ', '\t')
                        val stripped = rest.trimEnd('#')
                        val title = if (stripped.endsWith(' ') || stripped.endsWith('\t')) stripped else rest
                        blocks += prose(at, at, title.trim(' ', '\t'), level)
                        at++
                    }
                    rule(s) -> {
                        blocks += Block(at, at) { i, _ -> emit(Paragraph(indent = i, rule = true)) }
                        at++
                    }
                    ch == '>' && depth < MAX_DEPTH -> quote()
                    bullet != null -> list(bullet)
                    s.startsWith("[^") && depth < MAX_DEPTH && note(s) -> Unit
                    ch == '[' && reference(s) -> Unit
                    else -> paragraph()
                }
            }
            return blocks
        }

        private fun indented() {
            val start = at
            var end = at
            while (at < lines.size) {
                val line = lines[at]
                if (!line.isBlank()) {
                    if (indent(line) < 4) break
                    end = at
                }
                at++
            }
            val body = lines.subList(start, end + 1).joinToString("\n", postfix = "\n") { dedent(it, 4) }
            blocks += Block(start, lastSourceLine(at)) { i, _ -> code(body, "", i) }
        }

        // A whitespace-only source line has a span on a list or indented code block.
        // A zero-length line has none and therefore leaves a gap.
        private fun lastSourceLine(exclusive: Int): Int {
            var index = exclusive - 1
            while (index > 0 && lines[index].isEmpty()) index--
            return index
        }

        private fun fenced(s: String, padding: Int) {
            val start = at++
            val width = run(s)
            val lang = links.decode(s.substring(width).trim())
            val body = buildString {
                while (at < lines.size) {
                    val line = lines[at++]
                    val rest = line.trimStart(' ', '\t')
                    if (indent(line) < 4 && rest.firstOrNull() == s[0]) {
                        val length = run(rest)
                        if (length >= width && length == rest.trimEnd(' ', '\t').length) break
                    }
                    var drop = 0
                    while (drop < padding && line.getOrNull(drop) == ' ') drop++
                    append(line, drop, line.length).append('\n')
                }
            }
            blocks += Block(start, at - 1) { i, _ -> code(body, lang, i) }
        }

        private fun raw(tag: MarkdownHtml.Block) {
            val start = at
            while (at < lines.size && (tag.end.isNotEmpty() || !lines[at].isBlank())) {
                if (tag.closes(lines[at++])) break
            }
            val body = lines.subList(start, at).joinToString("\n")
            blocks += Block(start, at - 1) { i, _ -> html(body, i) }
        }

        private fun quote() {
            val start = at
            var kind: CalloutKind? = null
            val inner = Container()
            while (at < lines.size) {
                val line = lines[at]
                val s = line.trimStart(' ', '\t')
                if (indent(line) < 4 && s.startsWith('>')) {
                    val body = dedent(s.substring(1), 1)
                    if (at == start && (depth == 0 || rootQuote && blocks.isEmpty()) && body.startsWith("[!") && body.trimEnd().endsWith(']')) {
                        kind = CalloutKind.fromId(body.trimEnd().drop(2).dropLast(1))
                    }
                    if (at != start || kind == null) inner += body
                } else if (inner.continues(line)) inner.lazyLine(line)
                else break
                at++
            }
            val children = Scanner(
                inner.lines, depth + 1, rootQuote = depth == 0 && kind == null, lazyLines = inner.lazyLines,
            ).scan()
            blocks += Block(start, at - 1) { i, _ -> quoted(kind) { render(children, i, gaps = true) } }
        }

        private fun list(first: Bullet) {
            val start = at
            val items = mutableListOf<Pair<MarkdownMarker, List<Block>>>()
            var current = first
            var end: Int
            while (true) {
                val body = Container()
                body += current.body
                at++
                while (at < lines.size) {
                    val line = lines[at]
                    when {
                        line.isBlank() -> {
                            if (body.lines.size == 1 && current.body.isBlank()) break
                            body += ""
                        }
                        indent(line) >= current.padding -> body += dedent(line, current.padding)
                        !body.continues(line) -> break
                        else -> body.lazyLine(line)
                    }
                    at++
                }
                end = lastSourceLine(at)
                at -= body.trimBlankLines()
                val children = Scanner(body.lines, depth + 1, lazyLines = body.lazyLines).scan()
                val number = first.number?.takeIf { items.isEmpty() && it != 1 }
                val kind = if (first.number == null) ListKind.BULLET else ListKind.ORDERED
                items += MarkdownMarker(kind, number, null) to children
                var next = at
                while (next < lines.size && lines[next].isBlank()) next++
                if (next == lines.size) break
                val sibling = bullet(lines[next]) ?: break
                if (sibling.symbol != first.symbol || rule(lines[next].trimStart())) break
                current = sibling
                at = next
            }
            blocks += Block(start, end) { i, _ ->
                for ((marker, children) in items) render(children, i, gaps = false, marker)
            }
        }

        private fun note(s: String): Boolean {
            val end = s.indexOf("]:", 2)
            if (end <= 2 || end > 1001) return false
            val name = s.substring(2, end)
            if (name.any { it == '[' || it == ']' || it.isWhitespace() }) return false
            val start = at++
            val body = Container()
            body += s.substring(end + 2).trimStart()
            while (at < lines.size) {
                val line = lines[at]
                if (indent(line) < 4 && !line.isBlank() && !body.continues(line)) break
                body += dedent(line, 4)
                at++
            }
            at -= body.trimBlankLines()
            val children = Scanner(body.lines, depth + 1).scan()
            blocks += Block(start, at - 1) { i, _ -> footnote(name, i) { render(children, i, gaps = false) } }
            return true
        }

        private fun reference(s: String): Boolean {
            if ("]:" !in s) return false
            val next = lines.getOrNull(at + 1)?.trim()
            if (s.trimEnd().endsWith("]:") && !next.isNullOrEmpty()) {
                val title = lines.getOrNull(at + 2)?.trim()
                if (!title.isNullOrEmpty() && title[0] in "\"'(" && links.define("$s\n$next\n$title")) {
                    at += 3
                    return true
                }
            }
            if (!next.isNullOrEmpty() && (s.trimEnd().endsWith("]:") || next[0] in "\"'(") &&
                links.define("$s\n$next")
            ) {
                at += 2
                return true
            }
            if (!links.define(s)) return false
            at++
            return true
        }

        private fun paragraph() {
            val start = at
            var level = 0
            at++
            while (at < lines.size) {
                val line = lines[at]
                val s = line.trim(' ', '\t')
                if (s.isEmpty()) break
                if (indent(line) < 4 && at !in lazyLines) {
                    if (s[0] in "=-" && run(s) == s.length) {
                        level = if (s[0] == '=') 1 else 2
                        break
                    }
                    if (s[0] in "|-:" && '|' in s && '|' in lines[at - 1]) {
                        val aligns = separator(s)
                        if (aligns != null) {
                            val cells = cells(lines[at - 1])
                            if (cells.isNotEmpty() && cells.size <= aligns.size) {
                                if (at > start + 1) addProse(start, at - 1, 0)
                                pipeTable(cells, aligns.take(cells.size))
                                return
                            }
                        }
                    }
                    if (interrupts(line)) break
                }
                at++
            }
            addProse(start, at, level)
            if (level > 0) at++
        }

        private fun addProse(start: Int, end: Int, level: Int) {
            val body = lines.subList(start, end).joinToString("\n") { it.trimStart(' ', '\t') }.trimEnd(' ', '\t')
            blocks += prose(start, if (level == 0) end - 1 else end, body, level)
        }

        private fun pipeTable(header: List<String>, aligns: List<ParaAlign>) {
            val start = at - 1
            val rows = mutableListOf(header)
            at++
            while (at < lines.size && !lines[at].isBlank() && !interrupts(lines[at])) {
                rows += cells(lines[at++])
            }
            blocks += Block(start, at - 1) { _, _ ->
                table(aligns, rows.size) { row, col ->
                    rows[row].getOrNull(col)?.let { MarkdownInlines(it, links, highlight).read() }.orEmpty()
                }
            }
        }
    }

    /** Only prose may continue when the next line omits a quote or list prefix. */
    private inner class Container {
        val lines = mutableListOf<String>()
        val lazyLines = mutableSetOf<Int>()
        private var prose = false
        private var fenceChar = ' '
        private var width = 0
        private var math: Regex? = null
        private var tag: MarkdownHtml.Block? = null

        operator fun plusAssign(line: String) {
            lines += line
            val s = line.trim(' ', '\t')
            when {
                width > 0 -> {
                    if (indent(line) < 4 && s.length >= width && s[0] == fenceChar && run(s) == s.length) width = 0
                }
                math != null -> if (math!!.matches(line)) math = null
                tag != null -> if (tag!!.closes(line) || tag!!.end.isEmpty() && s.isEmpty()) tag = null
                s.isEmpty() -> prose = false
                indent(line) >= 4 -> Unit
                fence(s) -> {
                    width = run(s)
                    fenceChar = s[0]
                    prose = false
                }
                s == "$$" || s == "\\[" -> {
                    math = MarkdownMath.fence(s)
                    prose = false
                }
                s[0] == '<' && MarkdownHtml.block(s, prose) != null -> {
                    tag = MarkdownHtml.block(s, prose)?.takeUnless { it.closes(s) }
                    prose = false
                }
                else -> prose = !rule(s) && heading(s) == 0 && !(prose && s[0] in "=-" && run(s) == s.length)
            }
        }

        fun continues(line: String) = prose && !line.isBlank() && !interrupts(line) && bullet(line) == null

        /** Without the container prefix a line may continue prose, never underline a heading. */
        fun lazyLine(line: String) {
            lazyLines += lines.size
            lines += line
        }

        fun trimBlankLines(): Int {
            val count = lines.size
            while (lines.size > 1 && lines.last().isBlank()) lines.removeAt(lines.lastIndex)
            return count - lines.size
        }
    }

    private class Bullet(val symbol: Char, val number: Int?, val padding: Int, val body: String)

    private fun bullet(line: String): Bullet? {
        var i = indent(line)
        if (i >= 4 || i >= line.length) return null
        val start = i
        while (i < line.length && line[i] in '0'..'9' && i - start < 9) i++
        val number = if (i == start) null else line.substring(start, i).toInt()
        val symbol = line.getOrNull(i) ?: return null
        if (symbol !in (if (number == null) "+-*" else ".)")) return null
        i++
        if (i < line.length && line[i] !in " \t") return null
        var column = i
        var j = i
        while (j < line.length && line[j] in " \t") {
            column += if (line[j++] == ' ') 1 else 4 - column % 4
        }
        if (j == line.length) return Bullet(symbol, number, i + 1, "")
        if (column - i <= 4) return Bullet(symbol, number, column, line.substring(j))
        return Bullet(symbol, number, i + 1, " ".repeat(column - i - 1) + line.substring(j))
    }

    private fun interrupts(line: String): Boolean {
        if (indent(line) >= 4) return false
        val s = line.trimStart(' ', '\t')
        if (s.isEmpty()) return true
        return when (s[0]) {
            '>' -> true
            '[' -> s.startsWith("[^") && "]:" in s
            '#' -> heading(s) > 0
            '<' -> MarkdownHtml.block(s, interrupt = true) != null
            '`', '~' -> fence(s)
            '$', '\\' -> MarkdownMath.fence(s) != null
            '-', '*', '_', '+', in '0'..'9' -> rule(s) || bullet(line)?.let {
                (it.number == null || it.number == 1) && it.body.isNotEmpty()
            } == true
            else -> false
        }
    }

    private fun heading(s: String): Int {
        if (!s.startsWith('#')) return 0
        val level = run(s)
        return if (level <= 6 && (s.length == level || s[level] in " \t")) level else 0
    }

    private fun fence(s: String): Boolean {
        if (s.length < 3 || s[0] !in "`~") return false
        val width = run(s)
        return width >= 3 && (s[0] == '~' || s.indexOf('`', width) < 0)
    }

    private fun run(s: String): Int {
        var i = 1
        while (i < s.length && s[i] == s[0]) i++
        return i
    }

    private fun rule(s: String): Boolean {
        if (s.length < 3 || s[0] !in "*-_") return false
        var marks = 0
        for (c in s) {
            if (c == s[0]) marks++ else if (c !in " \t") return false
        }
        return marks >= 3
    }

    private fun indent(line: String): Int {
        var n = 0
        for (c in line) {
            if (c == ' ') n++ else if (c == '\t') n += 4 - n % 4 else break
        }
        return n
    }

    private fun dedent(line: String, columns: Int): String {
        var i = 0
        var n = 0
        while (n < columns && i < line.length && line[i] in " \t") {
            n += if (line[i++] == ' ') 1 else 4 - n % 4
        }
        val rest = line.substring(i)
        return if (n > columns) " ".repeat(n - columns) + rest else rest
    }

    private fun separator(s: String): List<ParaAlign>? {
        val result = mutableListOf<ParaAlign>()
        for (cell in cells(s)) {
            val left = cell.startsWith(':')
            val right = cell.endsWith(':')
            val dashes = cell.removePrefix(":").removeSuffix(":")
            if (dashes.isEmpty() || dashes.any { it != '-' }) return null
            result += when {
                left && right -> ParaAlign.CENTER
                right -> ParaAlign.RIGHT
                else -> ParaAlign.LEFT
            }
        }
        return result
    }

    private fun cells(line: String): List<String> {
        val s = line.trim()
        val result = mutableListOf<String>()
        val cell = StringBuilder()
        var i = if (s.startsWith('|')) 1 else 0
        while (i < s.length) {
            val c = s[i++]
            when {
                c == '\\' && s.getOrNull(i) == '|' -> { cell.append('|'); i++ }
                c == '|' -> { result += cell.toString().trim(); cell.clear() }
                else -> cell.append(c)
            }
        }
        if (cell.isNotEmpty()) result += cell.toString().trim()
        return result
    }

    private companion object {
        // Flow indentation saturates at six. Preserve deeper content as text once the
        // container budget is reached, including hostile single lines of nested markers.
        const val MAX_DEPTH = 48
    }
}
