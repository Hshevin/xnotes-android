package com.xnotes.iosapp

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.xnotes.core.model.Rgba
import com.xnotes.core.pal.FontFace
import com.xnotes.core.text.*
import com.xnotes.iosapp.home.HomeMenu
import com.xnotes.iosapp.home.MenuRow
import com.xnotes.iosapp.home.fmt
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.*
import kotlin.math.roundToInt

/** How the text at the caret is set, for the bar to show. */
internal data class TextLook(
    val style: CharStyle, val size: Double, val face: FontFace, val color: Rgba?,
    val heading: Int, val list: ListKind, val codeLang: String?, val align: ParaAlign, val indent: Int, val table: FlowTable?,
) {
    val code get() = codeLang != null
}

private enum class BarSheet { COLOR, HIGHLIGHT, FONT, HEADING, TABLE, CODE, SLASH }

/** Android's strip of text controls along the foot of the page, in its order. */
@Composable
internal fun FormatBar(surface: TextSurface, palette: ToolbarPalette) {
    // A label has one style of its own and no bar.
    if (!surface.paged || surface.target?.rich == false) return
    var dialog by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().background(palette.menu)) {
        Spacer(Modifier.fillMaxWidth().height(MenuSize.hairline).background(palette.border))
        Box(Modifier.fillMaxWidth().clipToBounds(), contentAlignment = Alignment.Center) {
            val scroll = rememberScrollState()
            Row(Modifier.horizontalScroll(scroll, overscrollEffect = null), verticalAlignment = Alignment.CenterVertically) {
                FormatButtons(surface, palette) { dialog = true }
            }
        }
    }
    if (dialog) TableDialog(surface, null, palette) { dialog = false }
}

@Composable
private fun FormatButtons(surface: TextSurface, palette: ToolbarPalette, insertTable: () -> Unit) {
    val look = surface.look
    val on = look != null
    val prose = on && look.table == null
    // A text box holds neither code blocks nor tables.
    val page = surface.target?.page != false
    val style = look?.style ?: CharStyle.DEFAULT
    var sheet by remember { mutableStateOf<BarSheet?>(null) }
    // A menu takes the keyboard away while it is up.
    fun close() { sheet = null; surface.refocus() }

    ToolbarIcon(ToolbarButton.LIST_CHECK, palette, look?.list == ListKind.CHECK, prose) { surface.format("check") }
    ToolbarSeparator(palette)
    val ink = style.color ?: look?.color ?: if (surface.editor.dark) white else black
    BarButton(text("text_colour"), on, palette, { sheet = BarSheet.COLOR }) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            BarText("A", if (on) palette.text else palette.disabled, TextSize.title)
            Spacer(Modifier.size(16.dp, 3.dp).clip(RoundedCornerShape(2.dp)).background(Color(ink.r, ink.g, ink.b)))
        }
        if (sheet == BarSheet.COLOR) TextColorPopup(surface.editor, style.color, ink, "default_choice", palette, ::close) { surface.edit { setColor(it) } }
    }
    val mark = style.highlight
    BarButton(text(if (mark != null) "remove_highlight" else "markup_highlight"), on, palette, {
        if (mark != null) surface.edit { setHighlight(null) } else sheet = BarSheet.HIGHLIGHT
    }) {
        val shape = RoundedCornerShape(Space.s6)
        Box(Modifier.size(26.dp).clip(shape).background(mark?.let { Color(it.r, it.g, it.b) } ?: palette.menu).border(MenuSize.hairline, palette.border, shape),
            contentAlignment = Alignment.Center) {
            BarText("A", if (mark != null) (if (mark.luminance() > 0.55) Color.Black else Color.White) else if (on) palette.secondary else palette.disabled, TextSize.body)
        }
        if (sheet == BarSheet.HIGHLIGHT) TextColorPopup(surface.editor, null, HIGHLIGHT, null, palette, ::close) { surface.edit { setHighlight(it) } }
    }
    ToolbarSeparator(palette)
    Box {
        Box(Modifier.height(ToolbarSize.button).clickable(on, role = Role.Button) { sheet = BarSheet.FONT }.padding(horizontal = Space.s12)
            .semantics { contentDescription = text("font") }, contentAlignment = Alignment.Center) {
            BarText(fontName(style.face ?: look?.face ?: FontFace.SANS), if (on) palette.text else palette.disabled, TextSize.bodyLarge, FontWeight.Normal)
        }
        if (sheet == BarSheet.FONT) HomeMenu(::close) {
            MenuRow(text("default_choice"), chosen = style.face == null) { close(); surface.edit { setFace(null) } }
            for (face in FACES) MenuRow(fontName(face), chosen = style.face == face) { close(); surface.edit { setFace(face) } }
        }
    }
    BarStep(XnotesIcons.minus, text("smaller"), on, palette) { surface.edit { adjustSize(-1.0) } }
    BarText("${(look?.size ?: TextFlow.DEFAULT_SIZE_PT).roundToInt()}", if (on) palette.text else palette.disabled, TextSize.bodyLarge, FontWeight.Normal, Modifier.width(28.dp))
    BarStep(XnotesIcons.plus, text("larger"), on, palette) { surface.edit { adjustSize(1.0) } }
    ToolbarSeparator(palette)
    ToolbarIcon(ToolbarButton.BOLD, palette, style.bold, on) { surface.format("bold") }
    ToolbarIcon(ToolbarButton.ITALIC, palette, style.italic, on) { surface.format("italic") }
    ToolbarIcon(ToolbarButton.UNDERLINE, palette, style.underline, on) { surface.format("underline") }
    ToolbarIcon(ToolbarButton.STRIKE, palette, style.strike, on) { surface.format("strike") }
    ToolbarSeparator(palette)
    val heading = look?.heading ?: 0
    BarButton(text("heading"), prose, palette, { sheet = BarSheet.HEADING }, chosen = heading > 0) {
        BarText(if (heading > 0) "H$heading" else "H", palette.tint(heading > 0, prose), if (heading > 0) TextSize.body else TextSize.title)
        if (sheet == BarSheet.HEADING) HomeMenu(::close) {
            for (n in 0..Paragraph.MAX_HEADING) {
                MenuRow(if (n == 0) text("body_text") else fmt("heading_n", n), chosen = n == heading) { close(); surface.edit { setHeading(n) } }
            }
        }
    }
    ToolbarIcon(ToolbarButton.LIST_ORDERED, palette, look?.list == ListKind.ORDERED, prose) { surface.format("ordered") }
    ToolbarIcon(ToolbarButton.LIST, palette, look?.list == ListKind.BULLET, prose) { surface.format("list") }
    if (page) Box {
        ToolbarIcon(ToolbarButton.CODE, palette, look?.code == true, prose, onLongClick = { sheet = BarSheet.CODE }, longClickLabel = text("code_language")) { surface.toggleCodeBlock() }
        if (sheet == BarSheet.CODE) HomeMenu(::close) {
            val now = look?.codeLang?.ifEmpty { "plain" } ?: surface.editor.tools.codeLanguage
            for (token in CodeColors.languages) MenuRow(if (token == "plain") text("code_plain") else token, chosen = token == now) { close(); surface.pickCodeLanguage(token) }
        }
    }
    ToolbarIcon(ToolbarButton.EQUATION, palette, style.math, on) { if (surface.selected) surface.edit { toggleMath() } else surface.editor.notice = text("select_latex_first") }
    if (page) Box {
        val table = look?.table
        // In a cell the button holds what can be done to that table.
        ToolbarIcon(ToolbarButton.TABLE, palette, table != null, on) { if (table == null) insertTable() else sheet = BarSheet.TABLE }
        if (sheet == BarSheet.TABLE && table != null) HomeMenu(::close) {
            MenuRow(text("edit_table"), XnotesIcons.tableEdit) { sheet = null; surface.editTable(table) }
            MenuRow(text("fit_columns"), XnotesIcons.magicWand) { close(); surface.fitColumns(table) }
            MenuRow(text("table_style"), XnotesIcons.palette) { sheet = null; surface.stylingTable = table }
            MenuRow(text("delete_table"), XnotesIcons.trash) { close(); surface.edit { deleteTable(table) } }
        }
    }
    ToolbarSeparator(palette)
    val align = look?.align ?: ParaAlign.LEFT
    ToolbarIcon(ToolbarButton.ALIGN, palette, align != ParaAlign.LEFT, on, iconOverride = when (align) {
        ParaAlign.LEFT -> XnotesIcons.alignLeft
        ParaAlign.CENTER -> XnotesIcons.alignCenter
        ParaAlign.RIGHT -> XnotesIcons.alignRight
        ParaAlign.JUSTIFY -> XnotesIcons.alignJustify
    }) { surface.edit { cycleAlign() } }
    ToolbarIcon(ToolbarButton.INDENT, palette, enabled = prose) { surface.edit { indent(1) } }
    ToolbarIcon(ToolbarButton.OUTDENT, palette, enabled = (look?.indent ?: 0) > 0) { surface.edit { indent(-1) } }
}

private val HIGHLIGHT = Rgba(255, 235, 59)
private val BUILT_IN = listOf(FontFace.SANS, FontFace.SERIF, FontFace.MONO, FontFace.HAND)
internal val FACES get() = BUILT_IN + UserFonts.all.map { it.face }

internal fun fontName(face: FontFace) = if (face in BUILT_IN) text("font_" + face.id) else face.id

@Composable
private fun BarText(value: String, color: Color, size: androidx.compose.ui.unit.TextUnit, weight: FontWeight = FontWeight.SemiBold, modifier: Modifier = Modifier) =
    androidx.compose.foundation.text.BasicText(value, modifier, maxLines = 1, style = TextStyle(color = color, fontSize = size, fontWeight = weight, textAlign = TextAlign.Center))

@Composable
private fun BarButton(label: String, enabled: Boolean, palette: ToolbarPalette, onClick: () -> Unit, chosen: Boolean = false, content: @Composable BoxScope.() -> Unit) {
    Box(
        Modifier.size(ToolbarSize.button).clickable(enabled, role = Role.Button, onClick = onClick).semantics { contentDescription = label; selected = chosen },
        contentAlignment = Alignment.Center,
    ) {
        if (chosen) Spacer(Modifier.size(ToolbarSize.circle).clip(androidx.compose.foundation.shape.CircleShape).background(palette.selectionBackground))
        content()
    }
}

@Composable
private fun BarStep(icon: ImageVector, label: String, enabled: Boolean, palette: ToolbarPalette, onClick: () -> Unit) {
    Box(Modifier.size(36.dp, ToolbarSize.button).clickable(enabled, role = Role.Button, onClick = onClick).semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
        Image(icon, null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(palette.tint(false, enabled)))
    }
}

/** The colour picker over the keyboard: it must not take the focus, or the selection it colours goes. */
@Composable
private fun TextColorPopup(editor: InkEditor, chosen: Rgba?, shown: Rgba, none: String?, palette: ToolbarPalette, dismiss: () -> Unit, onPick: (Rgba?) -> Unit) {
    val edge = with(LocalDensity.current) { MenuSize.edge.roundToPx() }
    val shape = RoundedCornerShape(MenuSize.corner)
    Popup(remember(edge) { BelowAnchor(edge, above = true) }, onDismissRequest = dismiss, properties = PopupProperties(focusable = false)) {
        Column(Modifier.width(320.dp).clip(shape).background(palette.menu).border(MenuSize.hairline, palette.border, shape).padding(horizontal = Space.s16, vertical = Space.s8)) {
            if (none != null) CompositionLocalProvider(LocalPanelPalette provides palette) { PanelChip(text(none), chosen == null) { dismiss(); onPick(null) } }
            ColorPicker(shown, editor.dark, palette, TextStyle(color = palette.text, fontSize = TextSize.bodyLarge), hide = dismiss) { color, settled ->
                if (settled) onPick(color)
            }
        }
    }
}
