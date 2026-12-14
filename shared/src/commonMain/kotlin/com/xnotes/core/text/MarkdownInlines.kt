package com.xnotes.core.text

import com.xnotes.core.model.Rgba
import com.xnotes.core.util.codePointAt
import com.xnotes.core.util.codePointBefore

/**
 * Tokenize first, then resolve delimiter runs, then emit in source order. A successful link
 * resolves the delimiters inside its label immediately, so emphasis cannot cross its boundary.
 * All stacks live on the heap, even for arbitrarily many nested brackets.
 */
internal class MarkdownInlines(
    private val s: String,
    private val links: MarkdownLinks,
    private val highlight: Rgba,
) {
    private class Token(var value: String, val kind: Char = ' ', var target: String? = null) {
        var opens: MutableList<Char>? = null
        var closes = 0
        var remaining = value.length
        fun wrap(end: Token, style: Char) {
            val list = opens ?: mutableListOf<Char>().also { opens = it }
            list += style
            end.closes++
        }
    }

    private class Bracket(val at: Int, val image: Boolean, val token: Token, val bottom: Int)
    private class Delimiter(val token: Token, val open: Boolean, val close: Boolean) {
        val char = token.value[0]
        val minimum = if (char == '~' || char == '=') 2 else 1
        val group = when (char) { '*' -> 0; '_' -> 6; '~' -> 12; else -> 18 }
        val slot = group + token.value.length % 3 + if (close) 3 else 0
        var previous = -1
        var stackBelow = -1
    }

    private val tokens = mutableListOf<Token>()
    private val brackets = mutableListOf<Bracket>()
    private val delimiters = mutableListOf<Delimiter>()
    private var lastLink = -1
    private var ticks: Map<Int, Int>? = null
    private var noParen = false
    private var noSquare = false

    fun read(base: CharStyle = CharStyle.DEFAULT): MarkdownLines {
        var plain = 0
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch !in "*_~=`[]!\\$&<\n") {
                i++
                continue
            }
            if (i > plain) tokens += Token(s.substring(plain, i))
            val end = when (ch) {
                '*', '_', '~', '=' -> delimiter(i)
                '`' -> code(i)
                '[' -> bracket(i, false)
                '!' -> if (s.getOrNull(i + 1) == '[') bracket(i + 1, true) else -1
                ']' -> closeBracket(i)
                '\\' -> escape(i)
                '$' -> dollar(i)
                '<' -> angle(i)
                '&' -> links.entity(s, i)?.let { tokens += Token(it.value); it.end } ?: -1
                else -> lineBreak(i)
            }
            if (end <= i) {
                tokens += Token(ch.toString())
                i++
            } else i = end
            plain = i
        }
        if (plain == 0) return listOf(if (s.isEmpty()) mutableListOf() else mutableListOf(Run(s, base)))
        if (plain < s.length) tokens += Token(s.substring(plain))
        resolve(0)
        return render(base)
    }

    private fun lineBreak(i: Int): Int {
        val previous = tokens.lastOrNull()
        val tail = previous?.value.orEmpty()
        val hard = tail.endsWith("  ")
        if (previous != null && previous.kind == ' ' && tail.endsWith(' ')) {
            previous.remaining = tail.trimEnd(' ').length
        }
        tokens += if (hard) Token("", '\n') else Token(" ")
        return i + 1
    }

    private fun escape(i: Int): Int {
        val next = s.getOrNull(i + 1) ?: return -1
        if (next == '\n') {
            tokens += Token("", '\n')
            return i + 2
        }
        if (next == '(' && !noParen || next == '[' && !noSquare) {
            val square = next == '['
            val close = s.indexOf(if (square) "\\]" else "\\)", i + 2)
            if (close >= 0) {
                val formula = MarkdownMath.inline(s.substring(i + 2, close), dollar = false)
                if (formula != null) {
                    tokens += Token(formula, if (square) 'D' else 'm')
                    return close + 2
                }
            } else if (square) noSquare = true else noParen = true
        }
        if (!next.markdownPunctuation()) return -1
        tokens += Token(next.toString())
        return i + 2
    }

    private fun dollar(i: Int): Int {
        val display = s.getOrNull(i + 1) == '$'
        val start = i + if (display) 2 else 1
        val end = if (display) s.indexOf("$$", start) else s.indexOf('$', start)
        if (end < 0 || !display && s.getOrNull(end + 1) == '$') return -1
        val formula = MarkdownMath.inline(s.substring(start, end), dollar = true) ?: return -1
        tokens += Token(formula, if (display) 'D' else 'm')
        return end + if (display) 2 else 1
    }

    private fun runEnd(start: Int): Int {
        var i = start + 1
        while (i < s.length && s[i] == s[start]) i++
        return i
    }

    private fun code(i: Int): Int {
        val from = runEnd(i)
        val width = from - i
        // Track the last run for each size after a failed search. A second unmatched opener
        // never rescans the tail, including inputs with many different backtick lengths.
        if (ticks == null || (ticks?.get(width) ?: -1) >= from) {
            val seen = mutableMapOf<Int, Int>()
            var j = s.indexOf('`', from)
            while (j >= 0) {
                val end = runEnd(j)
                if (end - j == width) {
                    var body = s.substring(from, j).replace('\n', ' ')
                    if (body.startsWith(' ') && body.endsWith(' ') && body.any { it != ' ' }) {
                        body = body.substring(1, body.lastIndex)
                    }
                    tokens += Token(body, 'c')
                    return end
                }
                seen[end - j] = j
                j = s.indexOf('`', end)
            }
            ticks = seen
        }
        tokens += Token(s.substring(i, from))
        return from
    }

    private fun angle(i: Int): Int {
        var end = i + 1
        while (end < s.length && s[end] !in "<> \t\n") end++
        if (s.getOrNull(end) == '>') {
            val body = s.substring(i + 1, end)
            val target = MarkdownHtml.autolink(body)
            if (target != null) {
                tokens += Token(body, 'a', target.ifEmpty { null })
                return end + 1
            }
        }
        val html = MarkdownHtml.inlineEnd(s, i)
        if (html > i) tokens += Token(s.substring(i, html))
        return html
    }

    private fun bracket(i: Int, image: Boolean): Int {
        val token = Token(if (image) "![" else "[")
        tokens += token
        brackets += Bracket(i, image, token, delimiters.size)
        return i + 1
    }

    private fun closeBracket(i: Int): Int {
        val opener = brackets.removeLastOrNull() ?: return -1
        if (!opener.image && opener.at < lastLink) return -1
        val match = links.resolve(s, opener.at, i) ?: return -1
        resolve(opener.bottom)
        opener.token.remaining = 0
        if (!opener.image) {
            lastLink = opener.at
            val target = MarkdownParser.linkTarget(match.value)
            if (target != null) {
                val end = Token("")
                tokens += end
                opener.token.target = target
                opener.token.wrap(end, 'a')
            }
        }
        return match.end
    }

    private fun Char?.punctuation(): Boolean = this != null && (markdownPunctuation() || category in PUNCTUATION)

    private fun delimiter(i: Int): Int {
        val end = runEnd(i)
        val token = Token(s.substring(i, end))
        tokens += token
        val c = s[i]
        if (c == '~' && end - i != 2 || c == '=' && end - i < 2) return end
        val before = s.getOrNull(i - 1)
        val after = s.getOrNull(end)
        val leftSpace = before == null || before.isWhitespace()
        val rightSpace = after == null || after.isWhitespace()
        // CommonMark treats symbols as punctuation. An emoji's individual UTF-16 units
        // have category SURROGATE, so check the supplementary pictograph range as a pair.
        val leftPunct = before.punctuation() || before?.isLowSurrogate() == true && s.codePointBefore(i) in 0x1f000..0x1faff
        val rightPunct = after.punctuation() || after?.isHighSurrogate() == true && s.codePointAt(end) in 0x1f000..0x1faff
        val left = !rightSpace && (!rightPunct || leftSpace || leftPunct)
        val right = !leftSpace && (!leftPunct || rightSpace || rightPunct)
        val open = left && (c != '_' || !right || leftPunct)
        val close = right && (c != '_' || !left || rightPunct)
        if (open || close) delimiters += Delimiter(token, open, close)
        return end
    }

    /**
     * Six slots per character distinguish opener length mod 3 and possible closers. Thus the
     * CommonMark multiple-of-three exception needs a fixed number of probes per closer.
     * Matching pops intervening openers, so pairs never cross.
     */
    private fun resolve(bottom: Int) {
        if (delimiters.size == bottom) return
        val heads = IntArray(24) { -1 }
        var top = -1
        fun pop() {
            val d = delimiters[top]
            heads[d.slot] = d.previous
            top = d.stackBelow
        }
        for (i in bottom until delimiters.size) {
            val d = delimiters[i]
            val end = d.token
            while (d.close && end.remaining >= d.minimum) {
                var best = -1
                for (j in 0..5) {
                    val candidate = heads[d.group + j]
                    if (candidate <= best) continue
                    if (d.minimum == 1 && (d.open || j >= 3) && j % 3 != 0 &&
                        (j + end.value.length) % 3 == 0
                    ) continue
                    best = candidate
                }
                if (best < 0) break
                while (top != best) pop()
                val start = delimiters[best].token
                val available = minOf(start.remaining, end.remaining)
                val count = if (d.minimum == 2) available - available % 2 else available
                when (d.char) {
                    '~', '=' -> start.wrap(end, d.char)
                    else -> {
                        if (count >= 2) start.wrap(end, 'b')
                        if (count % 2 != 0) start.wrap(end, 'i')
                    }
                }
                start.remaining -= count
                end.remaining -= count
                if (start.remaining < d.minimum) pop()
            }
            if (d.open && end.remaining >= d.minimum) {
                d.previous = heads[d.slot]
                d.stackBelow = top
                heads[d.slot] = i
                top = i
            }
        }
        while (delimiters.size > bottom) delimiters.removeAt(delimiters.lastIndex)
    }

    private fun render(base: CharStyle): MarkdownLines {
        val lines = mutableListOf(mutableListOf<Run>())
        val stack = mutableListOf(base)
        val body = StringBuilder()
        var current = base
        fun flush() {
            if (body.isEmpty()) return
            lines.last() += Run(body.toString(), current)
            body.clear()
        }
        for (t in tokens) {
            repeat(t.closes) { stack.removeAt(stack.lastIndex) }
            if (t.kind == '\n') {
                flush()
                lines += mutableListOf<Run>()
            } else if (t.remaining > 0) {
                val style = stack.last()
                val next = when (t.kind) {
                    'c' -> style.copy(code = true)
                    'm', 'D' -> style.copy(math = true, mathDisplay = t.kind == 'D')
                    'a' -> if (t.target != null) style.copy(link = t.target) else style
                    else -> style
                }
                if (next != current) {
                    flush()
                    current = next
                }
                body.append(t.value, 0, t.remaining)
            }
            val opens = t.opens ?: continue
            for (index in opens.indices.reversed()) {
                val style = stack.last()
                stack += when (opens[index]) {
                    'b' -> style.copy(bold = true)
                    'i' -> style.copy(italic = true)
                    '~' -> style.copy(strike = true)
                    '=' -> style.copy(highlight = highlight)
                    else -> style.copy(link = t.target)
                }
            }
        }
        flush()
        return lines
    }

    private companion object {
        val PUNCTUATION = setOf(
            CharCategory.CONNECTOR_PUNCTUATION, CharCategory.DASH_PUNCTUATION, CharCategory.START_PUNCTUATION,
            CharCategory.END_PUNCTUATION, CharCategory.INITIAL_QUOTE_PUNCTUATION, CharCategory.FINAL_QUOTE_PUNCTUATION,
            CharCategory.OTHER_PUNCTUATION, CharCategory.MATH_SYMBOL, CharCategory.CURRENCY_SYMBOL,
            CharCategory.MODIFIER_SYMBOL, CharCategory.OTHER_SYMBOL,
        )
    }
}
