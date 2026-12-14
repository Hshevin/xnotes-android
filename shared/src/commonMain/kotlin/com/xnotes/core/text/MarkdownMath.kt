package com.xnotes.core.text

/** Paste and import use these rules directly. AI normalizes monetary amounts before parsing. */
internal object MarkdownMath {
    private val DOLLAR_FENCE = Regex("\\s*\\$\\$\\s*")
    private val BRACKET_OPEN = Regex("\\\\\\[\\s*")
    private val BRACKET_CLOSE = Regex("\\s*\\\\]\\s*")

    fun fence(rest: CharSequence): Regex? = when {
        DOLLAR_FENCE.matches(rest) -> DOLLAR_FENCE
        BRACKET_OPEN.matches(rest) -> BRACKET_CLOSE
        else -> null
    }

    fun block(lines: List<String>): String = lines.joinToString(" ") { it.trim() }.trim()

    /** Dollar spans accept matching outer padding. An asymmetrically padded pair is usually money. */
    fun inline(body: String, dollar: Boolean): String? {
        if (body.isBlank()) return null
        if (dollar && body.first().isWhitespace() != body.last().isWhitespace()) return null
        return body.replace('\n', ' ').trim()
    }
}
