package com.xnotes.iosapp

import androidx.compose.runtime.*
import com.xnotes.core.text.*
import com.xnotes.edit.SlashEdit
import platform.Foundation.*

// TreeSitter currently exposes parsing on iOS, but no highlight captures for FlowLayout.
internal val codeLanguages: List<String> = listOf("plain")

internal class TextCommands(private val surface: TextSurface) {
    data class Slash(val query: SlashCommands.Query, val entries: List<SlashCommands.Entry>, val armed: SlashCommands.Entry?)
    data class Emoji(val matches: List<Pair<String, String>>, val armed: Int)

    var slash by mutableStateOf<Slash?>(null)
        private set
    var emoji by mutableStateOf<Emoji?>(null)
        private set
    private var owner: TextTarget? = null
    private var dismissed: FlowPos? = null
    private var selected = -1

    private fun current() = surface.target?.takeIf {
        it.rich && it.writable() && it.input.marked == null && it.input.selection.collapsed
    }

    fun refresh() {
        if (owner !== surface.target) dismissed = null
        owner = surface.target
        selected = -1
        slash = null
        emoji = null
        val target = current() ?: return
        val at = target.input.selection.end
        dismissed = dismissed?.takeIf { it.para == at.para && it.offset < at.offset }
        val flow = target.flow
        val query = SlashCommands.queryAt(flow, at)
        if (query != null && query.range.start != dismissed) {
            val entries = SlashCommands.candidates(query).filter {
                SlashEdit.allowed(it.kind, target.page, flow.paragraphs[at.para])
            }
            if (entries.isNotEmpty()) slash = Slash(query, entries, SlashEdit.armed(query, entries, -1))
            return
        }
        val name = EmojiShortcodes.queryAt(flow, at) ?: return
        if (name.range.start != dismissed) emoji = Emoji(EmojiShortcodes.complete(name.text), 0)
    }

    fun dismiss() {
        val target = current() ?: return
        dismissed = slash?.query?.range?.start ?:
            EmojiShortcodes.queryAt(target.flow, target.input.selection.end)?.range?.start
        slash = null
        emoji = null
        selected = -1
    }

    fun step(delta: Int): Boolean {
        if (current() == null) return false
        val count = slash?.entries?.size ?: emoji?.matches?.size ?: return false
        val from = if (selected in 0 until count) selected else if (delta > 0) -1 else 0
        selected = (from + delta).mod(count)
        slash?.let { slash = it.copy(armed = it.entries[selected]) }
        emoji?.let { emoji = it.copy(armed = selected) }
        return true
    }

    fun run(entry: SlashCommands.Entry): Boolean {
        val target = current() ?: return false
        val menu = slash ?: return false
        if (entry !in menu.entries || menu.query.range.end != target.input.selection.end) return false
        val tools = surface.editor.tools
        var applied = false
        surface.view.externalChange(true) {
            val result = SlashEdit.run(target.flow, menu.query, entry, target.page, tools.tableDefaults,
                tools.codeLanguage, { tools.codeLanguages }) { time ->
                NSDateFormatter().apply {
                    if (time) timeStyle = NSDateFormatterShortStyle else dateStyle = NSDateFormatterMediumStyle
                }.stringFromDate(NSDate())
            } ?: return@externalChange
            target.input.selection = FlowRange.caret(result.caret)
            target.input.typingStyle = result.typingStyle
            target.committed(result.command)
            result.language?.let(tools::setCodeLanguage)
            dismissed = null
            surface.changed()
            applied = true
        }
        return applied
    }

    fun pickEmoji(index: Int): Boolean {
        val target = current() ?: return false
        val pick = emoji?.matches?.getOrNull(index) ?: return false
        val query = EmojiShortcodes.queryAt(target.flow, target.input.selection.end) ?: return false
        if (!pick.first.startsWith(query.text)) return false
        surface.view.externalChange(true) {
            val (command, caret) = EmojiShortcodes.replace(target.flow, query, pick.second)
            target.input.selection = FlowRange.caret(caret)
            target.input.typingStyle = null
            command?.let(target::committed)
            surface.changed()
        }
        return true
    }

    fun enter(): Boolean {
        slash?.armed?.let { return run(it) }
        emoji?.let { return pickEmoji(it.armed) }
        val target = current() ?: return false
        val at = target.input.selection.end
        val rule = InputRules.forEnter(target.flow, at, markdown = false) ?: return false
        surface.view.externalChange(true) {
            val result = InputRules.apply(target.flow, at, rule)
            target.input.selection = FlowRange.caret(result.caret)
            target.input.typingStyle = result.pending
            result.command?.let(target::committed)
            surface.changed()
        }
        return true
    }

    fun typed(text: String) {
        val target = current() ?: return
        val input = target.input
        val at = input.selection.end
        if (text.endsWith('/')) {
            val offset = SlashCommands.escapeAt(target.flow, at) ?: return
            val caret = FlowPos(at.para, offset)
            val (cmd, _) = FlowEditor(target.flow).deleteRange(FlowRange(caret, at))
            input.selection = FlowRange.caret(caret)
            cmd?.let(target::committed)
            dismissed = FlowPos(at.para, offset - 1)
        } else if (text.endsWith(':')) {
            val rule = InputRules.forTyped(target.flow, at, text) ?: return
            val result = InputRules.apply(target.flow, at, rule)
            input.selection = FlowRange.caret(result.caret)
            input.typingStyle = result.pending
            result.command?.let(target::committed)
        }
    }
}
