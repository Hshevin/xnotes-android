package com.xnotes.core.text

import com.xnotes.core.util.codePointText

internal fun Char.markdownPunctuation() = this in '!'..'/' || this in ':'..'@' || this in '['..'`' || this in '{'..'~'

/** Destinations and reference definitions share escape, entity and title syntax. */
internal class MarkdownLinks(private val namedEntity: (String) -> String?) {
    private val references = mutableMapOf<String, String>()

    class Match(val value: String, val end: Int)

    fun entity(s: String, start: Int): Match? {
        var i = start + 1
        val value = if (s.getOrNull(i) == '#') {
            i++
            val hex = s.getOrNull(i) == 'x' || s.getOrNull(i) == 'X'
            if (hex) i++
            val digits = i
            val radix = if (hex) 16 else 10
            while (i < s.length && i - digits < (if (hex) 6 else 7) && s[i].digitToIntOrNull(radix) != null) i++
            if (i == digits || s.getOrNull(i) != ';') return null
            val code = s.substring(digits, i).toInt(radix)
            when {
                code == 0 || code > 0x10ffff || code in 0xd800..0xdfff -> "\uFFFD"
                else -> codePointText(code)
            }
        } else {
            while (i < s.length && i - start <= 32 && s[i].isLetterOrDigit()) i++
            if (s.getOrNull(i) != ';') return null
            namedEntity(s.substring(start + 1, i)) ?: return null
        }
        return Match(value, i + 1)
    }

    fun decode(s: String): String {
        if ('\\' !in s && '&' !in s) return s
        return buildString {
            var i = 0
            while (i < s.length) {
                val match = if (s[i] == '&') entity(s, i) else null
                if (match != null) {
                    append(match.value)
                    i = match.end
                } else {
                    if (s[i] == '\\' && s.getOrNull(i + 1)?.markdownPunctuation() == true) i++
                    append(s[i++])
                }
            }
        }
    }

    private fun spaces(s: String, from: Int): Int {
        var i = from
        while (i < s.length && s[i] in " \t\n") i++
        return i
    }

    private fun destination(s: String, from: Int): Match? {
        val start = spaces(s, from)
        var i = start
        val angle = s.getOrNull(i) == '<'
        if (angle) i++
        var depth = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '\\' && s.getOrNull(i + 1)?.markdownPunctuation() == true -> i++
                angle && c == '>' -> return Match(decode(s.substring(start + 1, i)), i + 1)
                angle && (c == '\n' || c == '<') -> return null
                angle -> Unit
                c <= ' ' || c == '\u007f' -> break
                c == '(' && ++depth > 32 -> return null
                c == ')' && depth-- == 0 -> break
            }
            i++
        }
        if (angle || depth > 0) return null
        return Match(decode(s.substring(start, i)), i)
    }

    private fun titleEnd(s: String, from: Int): Int {
        var i = spaces(s, from)
        if (i == from || i == s.length || s[i] !in "\"'(") return i
        val close = if (s[i] == '(') ')' else s[i]
        i++
        while (i < s.length) {
            if (s[i] == close) return spaces(s, i + 1)
            if (close == ')' && s[i] == '(') return -1
            if (s[i] == '\\' && s.getOrNull(i + 1)?.markdownPunctuation() == true) i++
            i++
        }
        return -1
    }

    private fun labelEnd(s: String, start: Int): Int {
        var i = start + 1
        while (i < s.length && i - start <= 1000) {
            when (s[i]) {
                '[' -> return -1
                ']' -> return i
                '\\' -> if (s.getOrNull(i + 1)?.markdownPunctuation() == true) i++
            }
            i++
        }
        return -1
    }

    private fun key(label: String) = label.trim().lowercase().replace(WHITESPACE, " ")

    /** First definition wins, including definitions following their use. */
    fun define(s: String): Boolean {
        val end = labelEnd(s, 0)
        if (end <= 1 || s.getOrNull(end + 1) != ':') return false
        val name = key(s.substring(1, end))
        if (name.isEmpty()) return false
        val dest = destination(s, end + 2) ?: return false
        if (dest.end == spaces(s, end + 2) || titleEnd(s, dest.end) != s.length) return false
        if (name !in references) references[name] = dest.value
        return true
    }

    fun resolve(s: String, open: Int, close: Int): Match? {
        val after = close + 1
        if (s.getOrNull(after) == '(') {
            val dest = destination(s, after + 1)
            if (dest != null) {
                val end = titleEnd(s, dest.end)
                if (s.getOrNull(end) == ')') return Match(dest.value, end + 1)
            }
        }
        if (references.isEmpty()) return null
        val end = if (s.getOrNull(after) == '[') labelEnd(s, after) else -1
        val label = when {
            end > after + 1 -> s.substring(after + 1, end)
            close - open > 1000 -> return null
            else -> s.substring(open + 1, close)
        }
        return Match(references[key(label)] ?: return null, if (end < 0) after else end + 1)
    }

    private companion object {
        val WHITESPACE = Regex("[ \\t\\n]+")
    }
}
