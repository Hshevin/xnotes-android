package com.xnotes.iosapp

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.xnotes.core.infinite.CanvasBackground
import com.xnotes.core.infinite.Waypoint
import com.xnotes.core.model.PagePattern
import com.xnotes.core.model.PageStyle
import com.xnotes.core.model.Rgba
import com.xnotes.iosapp.home.fmt
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.*
import kotlin.math.roundToInt

private enum class CanvasPage(val depth: Int) { HOME(0), STYLES(1), VIEWS(1) }

/** Android's line colours, after the grid's own grey. */
private val RULINGS = listOf(Rgba(150, 150, 150), Rgba(230, 230, 230), Rgba(40, 40, 40), Rgba(70, 120, 255), Rgba(0, 170, 160), Rgba(214, 72, 72))

private fun PagePattern.label() = if (this == PagePattern.NONE) "pattern_none" else "pattern_$id"

/** The canvas's panel, built like the note's. */
@Composable
internal fun CanvasSettings(editor: InkEditor, close: () -> Unit) {
    var page by remember { mutableStateOf(CanvasPage.HOME) }
    editor.revision
    PanelPages(page, { it.depth }) { shown ->
        when (shown) {
            CanvasPage.HOME -> CanvasHome(editor, { page = it }, close)
            CanvasPage.STYLES -> CanvasStyles(editor) { page = CanvasPage.HOME }
            CanvasPage.VIEWS -> CanvasViews(editor, { page = CanvasPage.HOME }, close)
        }
    }
}

@Composable
private fun ColumnScope.CanvasHome(editor: InkEditor, go: (CanvasPage) -> Unit, close: () -> Unit) {
    val p = LocalPanelPalette.current
    val doc = checkNotNull(editor.session.canvas)
    PanelCard {
        PanelCaption(text("title_zoom"))
        ZoomRow(editor)
        Spacer(Modifier.height(Space.s8))
        FitTile(text("fit_all"), XnotesIcons.fitAll, !editor.zoomLocked, Modifier.fillMaxWidth()) { editor.viewport?.fitAll() }
    }
    PanelGap()
    Row(horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
        QuickTile(XnotesIcons.edit, text("finger_drawing"), editor.finger) { editor.toggleFinger() }
        QuickTile(XnotesIcons.map, text("toolbar_minimap"), AppPreferences.minimap) { AppPreferences.updateMinimap(!AppPreferences.minimap) }
        val window = LocalWorkspace.current
        if (window != null && AppPreferences.tabsEnabled) HideTabsTile(window)
    }
    PanelGap()
    PanelCard(PaddingValues(0.dp)) {
        if (!editor.effectiveReadOnly) {
            NavRow(text("title_styles"), text(doc.background.pattern.label()), { go(CanvasPage.STYLES) }) {
                PatternPicture(editor, doc.background.pattern, doc.background, Modifier.fillMaxSize())
            }
            CardDivider(60.dp)
        }
        val views = doc.waypoints.size
        NavRow(text("title_waypoints"), if (views == 0) text("none") else fmt("waypoints_saved", views), { go(CanvasPage.VIEWS) }) {
            Image(XnotesIcons.bookmark, null, Modifier.size(22.dp), colorFilter = ColorFilter.tint(p.text))
        }
    }
    PanelGap()
    PanelChip(text("map2_copy_canvas_link")) { copyOpenCanvasLink(editor); close() }
}

@Composable
private fun PatternPicture(editor: InkEditor, pattern: PagePattern, background: CanvasBackground, modifier: Modifier) {
    val border = LocalPanelPalette.current.border
    val paper = background.paperColor ?: if (editor.dark) black else white
    // Shown plainly, whatever opacity the canvas uses.
    val ink = background.patternColor.let { Color(it.r, it.g, it.b, maxOf(it.a, 150)) }
    Canvas(modifier) {
        drawRect(Color(paper.r, paper.g, paper.b))
        val step = 6.dp.toPx(); val line = 1.dp.toPx()
        if (pattern != PagePattern.NONE) clipRect {
            var y = step
            while (y < size.height) {
                if (pattern == PagePattern.DOTS) { var x = step; while (x < size.width) { drawCircle(ink, line, Offset(x, y)); x += step } }
                else drawLine(ink, Offset(0f, y), Offset(size.width, y), line)
                y += step
            }
            if (pattern == PagePattern.GRID) { var x = step; while (x < size.width) { drawLine(ink, Offset(x, 0f), Offset(x, size.height), line); x += step } }
        }
        drawRect(border, style = Stroke(line))
    }
}

@Composable
private fun ColumnScope.CanvasStyles(editor: InkEditor, back: () -> Unit) {
    val p = LocalPanelPalette.current
    val background = checkNotNull(editor.session.canvas).background
    fun change(next: CanvasBackground) = editor.panels.setCanvasBackground { next }
    PanelHeader("title_styles", back) { change(CanvasBackground()) }
    PanelCaption(text("caption_pattern"))
    Row(horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
        for (pattern in PagePattern.entries) {
            val on = pattern == background.pattern
            Column(
                Modifier.weight(1f).height(84.dp).clip(RoundedCornerShape(12.dp)).background(if (on) p.selectionBackground else if (editor.dark) p.fill else p.strip)
                    .selectable(on, role = Role.RadioButton) { change(background.copy(pattern = pattern)) },
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Space.s8, Alignment.CenterVertically),
            ) {
                PatternPicture(editor, pattern, background, Modifier.size(44.dp, 30.dp))
                PanelText(text(pattern.label()), color = if (on) p.selectionForeground else p.text, size = TextSize.label, weight = if (on) FontWeight.Medium else null)
            }
        }
    }
    val ruled = background.pattern != PagePattern.NONE
    Spacer(Modifier.height(Space.s12))
    PanelSlider(text("pattern_spacing"), background.clampedSpacing.roundToInt(), PageStyle.MIN_SPACING.roundToInt()..PageStyle.MAX_SPACING.roundToInt(), { "$it" }, ruled, held = true) {
        change(background.copy(spacing = it.toDouble()))
    }
    if (ruled) {
        PanelCaption(text("caption_pattern_colour"))
        ColorChoices(RULINGS, background.patternColor, null) { it?.let { color -> change(background.copy(patternColor = color.copy(a = background.patternColor.a))) } }
    }
    PanelSlider(text("caption_opacity"), (background.patternColor.a / 2.55).roundToInt().coerceIn(5, 100), 5..100, { "$it%" }, ruled, held = true) {
        change(background.copy(patternColor = background.patternColor.copy(a = (it * 2.55).roundToInt())))
    }
    PanelCaption(text("paper_colour"))
    ColorChoices(PAPERS, background.paperColor, text("paper_theme")) { change(background.copy(paperColor = it)) }
    val saved = AppPreferences.newCanvas
    if (saved != null || background != CanvasBackground()) {
        Spacer(Modifier.height(Space.s4))
        PanelSwitch(text("default_for_new_canvases"), saved == background) { on -> AppPreferences.newCanvas = background.takeIf { on } }
    }
}

/** Named places on the canvas: save where you are, and jump back to it later. */
@Composable
private fun ColumnScope.CanvasViews(editor: InkEditor, back: () -> Unit, close: () -> Unit) {
    val p = LocalPanelPalette.current
    val doc = checkNotNull(editor.session.canvas)
    var name by remember { mutableStateOf("") }
    fun save() {
        val here = editor.liveCanvasWaypoint ?: return
        val clean = Waypoint.sanitizeName(name).ifEmpty { return }
        editor.panels.changeViews { removeAll { it.name.equals(clean, ignoreCase = true) }; add(here.copy(name = clean)) }
        name = ""
    }
    PanelHeader("title_waypoints", back)
    if (doc.waypoints.isEmpty()) PanelText(text("no_waypoints"), Modifier.padding(horizontal = Space.s4), p.secondary, TextSize.body)
    for (view in doc.waypoints) Row(
        Modifier.fillMaxWidth().height(52.dp).clickable(role = Role.Button) { editor.viewport?.showCanvasView(view); close() }.padding(start = Space.s4),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s12),
    ) {
        Image(XnotesIcons.bookmark, null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(p.text))
        PanelText(view.name, Modifier.weight(1f))
        if (!editor.effectiveReadOnly) PanelIconAction(text("remove"), XnotesIcons.close, true, p) { editor.panels.changeViews { remove(view) } }
    }
    if (editor.effectiveReadOnly) return
    Spacer(Modifier.height(Space.s12))
    PanelCaption(text("caption_save_view"))
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
        PanelField(name, { name = it.take(Waypoint.MAX_NAME_LENGTH) }, text("view_name"), Modifier.weight(1f), ::save)
        PanelChip(text("save"), enabled = name.isNotBlank(), onClick = ::save)
    }
}
