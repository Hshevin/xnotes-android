package com.xnotes.iosapp

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.xnotes.core.model.BoxDefaults
import com.xnotes.core.model.BoxStyle
import com.xnotes.core.model.Rgba
import com.xnotes.core.text.CalloutKind
import com.xnotes.core.text.SlashCommands
import com.xnotes.iosapp.home.fmt
import com.xnotes.iosapp.ui.theme.*
import kotlin.math.roundToInt

private val MENU_WIDTH = 280.dp
private const val VISIBLE_ROWS = 6

/** What a `/` or `:name` being typed could be, hanging by the caret; the keyboard stays up and keeps feeding it. */
@Composable
internal fun TypingMenu(surface: TextSurface, palette: ToolbarPalette) {
    val commands = surface.commands
    val slash = commands.slash
    val emoji = commands.emoji
    val rows = slash?.entries?.size ?: emoji?.matches?.size ?: 0
    val caret = surface.caretBox
    if (rows == 0 || caret == null) return
    val shape = RoundedCornerShape(MenuSize.corner)
    val scroll = rememberScrollState()
    val armed = if (slash != null) slash.entries.indexOfFirst { it === slash.armed } else emoji?.armed ?: -1
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val height = MinTouchTarget * minOf(rows, VISIBLE_ROWS) + Space.s8
        val below = caret.bottom.dp + Space.s6
        val y = if (below + height <= maxHeight) below else maxOf(0.dp, caret.top.dp - height - Space.s6)
        val x = caret.left.dp.coerceIn(0.dp, maxOf(0.dp, maxWidth - MENU_WIDTH))
        val row = with(androidx.compose.ui.platform.LocalDensity.current) { MinTouchTarget.toPx() }
        LaunchedEffect(armed, rows) {
            if (armed < 0) return@LaunchedEffect
            val top = (armed * row).roundToInt()
            val over = top + row.roundToInt() * (1 - VISIBLE_ROWS)
            if (top < scroll.value) scroll.animateScrollTo(top) else if (over > scroll.value) scroll.animateScrollTo(over)
        }
        Column(Modifier.offset(x, y).width(MENU_WIDTH).heightIn(max = height).clip(shape).background(palette.menu)
            .border(MenuSize.hairline, palette.border, shape).padding(vertical = Space.s4).verticalScroll(scroll)) {
            slash?.entries?.forEachIndexed { index, entry ->
                val ready = SlashCommands.ready(slash.query, entry)
                TypingRow(index == armed, ready, palette, { commands.run(entry) }) { ink, dim ->
                    PanelText(entry.id, color = ink, size = TextSize.bodyLarge, weight = FontWeight.Medium)
                    entry.param?.let { Spacer(Modifier.width(Space.s4)); PanelText(it, color = dim, size = TextSize.label) }
                    Spacer(Modifier.width(Space.s8))
                    PanelText(slashName(entry), Modifier.weight(1f), dim, TextSize.label)
                    entry.markdown?.let { PanelText(it, color = dim, size = TextSize.label) }
                }
            }
            emoji?.matches?.forEachIndexed { index, (name, sign) ->
                TypingRow(index == armed, true, palette, { commands.pickEmoji(index) }) { ink, _ ->
                    PanelText(sign, size = TextSize.heading)
                    Spacer(Modifier.width(Space.s12))
                    PanelText(":$name:", Modifier.weight(1f), ink, TextSize.bodyLarge)
                }
            }
        }
    }
}

@Composable
private fun TypingRow(armed: Boolean, ready: Boolean, palette: ToolbarPalette, onPick: () -> Unit, content: @Composable RowScope.(Color, Color) -> Unit) {
    val ink = if (!ready) palette.secondary else if (armed) palette.selectionForeground else palette.text
    Row(
        Modifier.fillMaxWidth().height(MinTouchTarget).padding(horizontal = Space.s6, vertical = 1.dp).clip(RoundedCornerShape(Space.s8))
            .background(if (armed) palette.selectionBackground else Color.Transparent)
            .clickable(ready, role = Role.Button, onClick = onPick).semantics { selected = armed }.padding(horizontal = Space.s8),
        verticalAlignment = Alignment.CenterVertically,
    ) { content(ink, if (armed) palette.selectionForeground.copy(alpha = 0.72f) else palette.secondary) }
}

private fun slashName(entry: SlashCommands.Entry): String = when (entry.kind) {
    SlashCommands.Kind.HEADING -> fmt("heading_n", entry.level)
    SlashCommands.Kind.BODY -> text("body_text")
    SlashCommands.Kind.BULLET -> text("bullet_list")
    SlashCommands.Kind.ORDERED -> text("ordered_list")
    SlashCommands.Kind.TODO -> text("checkbox_item")
    SlashCommands.Kind.QUOTE -> text("quote")
    SlashCommands.Kind.CALLOUT -> when (CalloutKind.entries[entry.level]) {
        CalloutKind.NOTE -> text("callout_note")
        CalloutKind.TIP -> text("callout_tip")
        CalloutKind.IMPORTANT -> text("callout_important")
        CalloutKind.WARNING -> text("callout_warning")
        CalloutKind.CAUTION -> text("callout_caution")
    }
    SlashCommands.Kind.CODE -> text("code_block")
    SlashCommands.Kind.TABLE -> text("insert_table")
    SlashCommands.Kind.PAGE_BREAK -> text("page_break")
    SlashCommands.Kind.SIZE -> text("size_pt")
    SlashCommands.Kind.COLOR -> text("colour")
    SlashCommands.Kind.MATH -> text("equation")
    SlashCommands.Kind.DATE -> text("insert_date")
    SlashCommands.Kind.TIME -> text("insert_time")
}

/** A border picked while it has no thickness takes this one, or it would show nothing. */
private const val FIRST_BORDER = 1.5

/** A text box's frame: fill and border colours, each with None, then the border's thickness and how round the corners are. */
@Composable
internal fun BoxStyleControls(editor: InkEditor, style: BoxStyle, onChange: (BoxStyle) -> Unit) {
    val colors = ToolSettings.swatches(editor.dark)
    PanelCaption(text("box_fill"))
    ColorChoices(FILLS, style.fill, text("none")) { onChange(style.copy(fill = it)) }
    PanelCaption(text("box_border"))
    ColorChoices(colors, style.border.takeIf { style.outlined }, text("none")) {
        onChange(style.copy(border = it, borderWidth = if (it == null || style.borderWidth > 0) style.borderWidth else FIRST_BORDER))
    }
    if (style.border != null) PanelSlider(text("box_thickness"), (style.borderWidth * 2).roundToInt(), 0..(BoxStyle.MAX_BORDER * 2).roundToInt(),
        { if (it % 2 == 0) "${it / 2}" else "${it / 2}.5" }, held = true) { onChange(style.copy(borderWidth = it / 2.0)) }
    PanelSlider(text("box_corners"), style.corner.roundToInt(), 0..BoxStyle.MAX_CORNER.roundToInt(), Int::toString, held = true) { onChange(style.copy(corner = it.toDouble())) }
}

/** Pale enough to read dark words on. */
private val FILLS = listOf(Rgba(255, 249, 196), Rgba(225, 245, 254), Rgba(232, 245, 233), Rgba(252, 228, 236), Rgba(238, 238, 238))

/** What a new text box starts as. The canvas keeps only a box's font, size and colour. */
@Composable
internal fun TextBoxPopupSection(editor: InkEditor, palette: ToolbarPalette) = CompositionLocalProvider(LocalPanelPalette provides palette) {
    val d = editor.tools.boxDefaults
    fun emit(next: BoxDefaults) = editor.tools.setBoxDefaults(next)
    Row(verticalAlignment = Alignment.CenterVertically) {
        PanelText(text("box_defaults_hint"), Modifier.weight(1f), palette.secondary, TextSize.label, lines = 3)
        PanelChip(text("reset")) { emit(BoxDefaults()) }
    }
    PanelCaption(text("font"))
    FlowChips(FACES.map { fontName(it) }, FACES.indexOf(d.face)) { emit(d.copy(face = FACES[it])) }
    PanelSlider(text("size_pt"), d.sizePt.roundToInt(), 6..96, Int::toString) { emit(d.copy(sizePt = it.toDouble())) }
    PanelCaption(text("colour"))
    ColorChoices(ToolSettings.swatches(editor.dark), d.color, text("auto")) { emit(d.copy(color = it)) }
    if (editor.session.note != null) BoxStyleControls(editor, d.box) { emit(d.copy(box = it)) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlowChips(labels: List<String>, chosen: Int, onPick: (Int) -> Unit) =
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s6)) { labels.forEachIndexed { i, label -> PanelChip(label, i == chosen) { onPick(i) } } }
