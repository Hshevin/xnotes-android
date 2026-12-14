package com.xnotes.core.text

/** Raw HTML is never rendered. Blocks stop at their terminator or the next blank line. */
internal object MarkdownHtml {
    private val blockTags = setOf(
        "address", "article", "aside", "base", "basefont", "blockquote", "body", "caption", "center", "col",
        "colgroup", "dd", "details", "dialog", "dir", "div", "dl", "dt", "fieldset", "figcaption", "figure",
        "footer", "form", "frame", "frameset", "h1", "h2", "h3", "h4", "h5", "h6", "head", "header",
        "hr", "html", "iframe", "legend", "li", "link", "main", "menu", "menuitem", "nav", "noframes",
        "ol", "optgroup", "option", "p", "param", "search", "section", "source", "summary", "table",
        "tbody", "td", "tfoot", "th", "thead", "title", "tr", "track", "ul",
    )
    private val rawTags = setOf("pre", "script", "style", "textarea")
    private val rawEnd = Regex("</(?:pre|script|style|textarea)>", RegexOption.IGNORE_CASE)
    private val uri = Regex("[a-zA-Z][a-zA-Z0-9+.\\-]{1,31}:[^<>\\u0000-\\u0020]*")
    private val email = Regex("[a-zA-Z0-9.!#$%&'*+/=?^_`{|}~-]+@[a-zA-Z0-9-]+(?:\\.[a-zA-Z0-9-]+)*")

    fun autolink(body: String): String? = when {
        ':' in body && uri.matches(body) -> MarkdownParser.linkTarget(body).orEmpty()
        '@' in body && email.matches(body) && body.substringAfter('@').split('.').all {
            it.length <= 63 && it.first() != '-' && it.last() != '-'
        } -> "mailto:$body"
        else -> null
    }

    private fun special(s: String, i: Int) = when {
        s.startsWith("<!--", i) -> "-->"
        s.startsWith("<?", i) -> "?>"
        s.startsWith("<![CDATA[", i) -> "]]>"
        s.startsWith("<!", i) && s.getOrNull(i + 2)?.isLetter() == true -> ">"
        else -> null
    }

    class Block(val end: String) {
        fun closes(line: String) = when (end) {
            "" -> false
            "raw" -> rawEnd.containsMatchIn(line)
            else -> end in line
        }
    }

    fun block(s: String, interrupt: Boolean): Block? {
        special(s, 0)?.let { return Block(it) }
        val from = if (s.startsWith("</")) 2 else 1
        val end = tagNameEnd(s, from)
        if (end == from) return null
        if (end == s.length || s[end] in " \t>" || s.startsWith("/>", end)) {
            val name = s.substring(from, end).lowercase()
            if (from == 1 && name in rawTags) return Block("raw")
            if (name in blockTags) return Block("")
        }
        if (interrupt) return null
        val tag = inlineEnd(s, 0)
        return if (tag > 0 && s.substring(tag).isBlank()) Block("") else null
    }

    private fun tagNameEnd(s: String, from: Int): Int {
        var i = from
        if (i >= s.length || !s[i].isLetter()) return i
        while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '-')) i++
        return i
    }

    /** Scan attributes iteratively. Repeating a regex group for every attribute can exhaust the stack. */
    fun inlineEnd(s: String, start: Int): Int {
        special(s, start)?.let { terminator ->
            val end = s.indexOf(terminator, start + 2)
            return if (end < 0) -1 else end + terminator.length
        }
        val closing = s.getOrNull(start + 1) == '/'
        val from = start + if (closing) 2 else 1
        var i = tagNameEnd(s, from)
        if (i == from) return -1
        while (i < s.length) {
            val space = i
            while (i < s.length && s[i] in " \t\n") i++
            if (s.getOrNull(i) == '>') return i + 1
            if (closing || i == s.length) return -1
            if (s.startsWith("/>", i)) return i + 2
            if (space == i || !(s[i].isLetter() || s[i] in "_:")) return -1
            while (i < s.length && (s[i].isLetterOrDigit() || s[i] in "_.:-")) i++
            var eq = i
            while (eq < s.length && s[eq] in " \t\n") eq++
            if (s.getOrNull(eq) != '=') continue
            i = eq + 1
            while (i < s.length && s[i] in " \t\n") i++
            if (i == s.length) return -1
            if (s[i] in "\"'") {
                val end = s.indexOf(s[i], i + 1)
                if (end < 0) return -1
                i = end + 1
            } else {
                val begin = i
                while (i < s.length && s[i] !in " \t\n\"'=<>`") i++
                if (i == begin) return -1
            }
        }
        return -1
    }
}
