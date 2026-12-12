package com.xnotes.edit

import com.xnotes.core.history.Command
import com.xnotes.core.text.*
import com.xnotes.core.text.SlashCommands.Kind
import com.xnotes.format.SvgColors

/** The host supplies the keyboard session, preferences and local clock. The edit is already applied. */
object SlashEdit {
    data class Result(val command: Command, val caret: FlowPos, val typingStyle: CharStyle?, val language: String?)

    fun armed(query: SlashCommands.Query, entries: List<SlashCommands.Entry>, selected: Int): SlashCommands.Entry? =
        entries.getOrNull(selected) ?: if (query.text.isEmpty()) null else entries.firstOrNull { SlashCommands.ready(query, it) }

    fun allowed(kind: Kind, page: Boolean, paragraph: Paragraph): Boolean = when (kind) {
        Kind.TABLE, Kind.PAGE_BREAK, Kind.CODE -> page && paragraph.table == null
        Kind.QUOTE, Kind.CALLOUT -> page && paragraph.table == null && paragraph.quote == null && !paragraph.rule
        Kind.HEADING, Kind.BODY, Kind.BULLET, Kind.ORDERED, Kind.TODO -> paragraph.table == null
        Kind.SIZE, Kind.COLOR, Kind.MATH, Kind.DATE, Kind.TIME -> true
    }

    private val grid = Regex("""(\d{1,2})\s*[x×*]\s*(\d{1,2})""")

    fun run(
        flow: TextFlow,
        query: SlashCommands.Query,
        entry: SlashCommands.Entry,
        page: Boolean,
        table: TableDefaults,
        lastLanguage: String,
        languages: () -> List<String>,
        stamp: (time: Boolean) -> String,
    ): Result? {
        val para = flow.paragraphs.getOrNull(query.para) ?: return null
        if (!allowed(entry.kind, page, para) || !SlashCommands.ready(query, entry)) return null
        val actual = SlashCommands.queryAt(flow, query.range.end) ?: return null
        if (actual.slash != query.slash || actual.text != query.text || entry !in SlashCommands.candidates(actual)) return null
        val arg = query.arg
        val size = if (entry.kind == Kind.SIZE) {
            arg.toDoubleOrNull()?.takeIf { it.isFinite() }?.coerceIn(6.0, 96.0) ?: return null
        } else null
        val color = if (entry.kind == Kind.COLOR) {
            runCatching { SvgColors.parse(arg) }.getOrNull() ?: return null
        } else null
        val dimensions = if (entry.kind == Kind.TABLE && arg.isNotEmpty()) {
            val (rows, cols) = grid.matchEntire(arg)?.destructured ?: return null
            table.copy(rows = rows.toInt(), cols = cols.toInt()).takeIf { it.rows > 0 && it.cols > 0 } ?: return null
        } else table
        val language = if (entry.kind == Kind.CODE) {
            val choices = languages()
            choices.firstOrNull { it.equals(arg, ignoreCase = true) } ?: lastLanguage.takeIf { it in choices } ?: "plain"
        } else null
        val text = when (entry.kind) {
            Kind.DATE, Kind.TIME -> stamp(entry.kind == Kind.TIME)
            Kind.MATH -> arg
            else -> ""
        }
        val editor = FlowEditor(flow)
        val (prefix, at) = editor.replaceRange(query.range, text, if (entry.kind == Kind.MATH) CharStyle(math = true) else null)
        val range = FlowRange.caret(at)
        val format = FlowFormat(flow, range)
        var caret = at
        val edit = when (entry.kind) {
            Kind.HEADING, Kind.BODY -> format.setHeading(entry.level)
            Kind.BULLET, Kind.ORDERED, Kind.TODO -> editor.setParaStyle(range) {
                it.list = when (entry.kind) {
                    Kind.BULLET -> ListKind.BULLET
                    Kind.ORDERED -> ListKind.ORDERED
                    else -> ListKind.CHECK
                }
                if (it.list != ListKind.CHECK) it.checked = false
                it.codeLang = null
            }
            Kind.QUOTE, Kind.CALLOUT -> editor.setParaStyle(range) {
                it.quote = FlowQuote(if (entry.kind == Kind.QUOTE) null else CalloutKind.entries[entry.level])
            }
            Kind.CODE -> format.setCodeLanguage(checkNotNull(language))
            Kind.TABLE -> format.insertTable(dimensions.rows, dimensions.cols, dimensions.style)
            Kind.PAGE_BREAK -> {
                val (split, next) = editor.insertText(at, "\n")
                caret = next
                val mark = editor.setParaStyle(FlowRange.caret(next)) { it.breakBefore = true }
                editor.combined(listOfNotNull(split, mark))
            }
            Kind.COLOR -> format.setColor(color)
            Kind.SIZE, Kind.DATE, Kind.TIME, Kind.MATH -> null
        }
        val style = when (entry.kind) {
            Kind.SIZE -> editor.charStyleAt(at).copy(sizePt = size)
            Kind.MATH -> CharStyle.DEFAULT
            else -> format.typingStyle
        }
        return Result(editor.combined(listOfNotNull(prefix, edit)) ?: return null, format.caret ?: caret, style, language)
    }
}
