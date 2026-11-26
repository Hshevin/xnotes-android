package com.xnotes.iosapp

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.xnotes.core.model.PageEdge
import com.xnotes.core.model.PageMargins
import com.xnotes.core.model.Rgba
import com.xnotes.core.model.resolvedMargins
import com.xnotes.core.tools.MarkupMode
import com.xnotes.core.tools.Tool
import com.xnotes.core.tools.ToolConfig
import com.xnotes.core.tools.ToolConversions
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.MenuSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.iosapp.ui.theme.ToolbarPalette
import com.xnotes.iosapp.ui.theme.ToolbarSize
import kotlin.math.roundToInt

private val INSERT_SPACE_PAPERS: List<Rgba> = listOf(
    Rgba(255, 255, 255),
    Rgba(251, 248, 239),
    Rgba(244, 244, 242),
    Rgba(30, 30, 30),
    Rgba(0, 0, 0),
)

/** A tool button: arms the tool, and a second tap on an armed tool with settings opens its popup, as on Android. */
@Composable
internal fun ToolButton(editor: InkEditor, button: ToolbarButton, palette: ToolbarPalette) {
    val tool = checkNotNull(button.tool)
    val popup = ToolPopup.of(tool)
    Box {
        ToolbarIcon(button, palette, chosen = tool == editor.tool) {
            if (tool == editor.tool && popup != null) editor.popup = if (editor.popup == popup) null else popup else editor.select(tool)
        }
        if (popup != null && editor.popup == popup) ToolPopupCard(editor, popup, palette)
    }
}

@Composable
internal fun SettingsButton(editor: InkEditor, palette: ToolbarPalette) {
    Box {
        ToolbarIcon(ToolbarButton.SETTINGS, palette, chosen = editor.popup == ToolPopup.SETTINGS, enabled = !editor.active) {
            editor.popup = if (editor.popup == ToolPopup.SETTINGS) null else ToolPopup.SETTINGS
        }
        if (editor.popup == ToolPopup.SETTINGS) ToolPopupCard(editor, ToolPopup.SETTINGS, palette)
    }
}

/** The five ink swatches; the chosen one wears a ring in its own colour. */
@Composable
internal fun InkSwatches(editor: InkEditor, palette: ToolbarPalette) {
    ToolSettings.swatches(editor.dark).forEachIndexed { index, ink ->
        val color = Color(ink.r, ink.g, ink.b)
        val chosen = index == editor.tools.colorIndex
        val label = text("ink_color") + " ${index + 1}"
        Box(
            Modifier.size(ToolbarSize.swatchSlot, ToolbarSize.button)
                .clickable(enabled = !editor.active, role = Role.Button) {
                    editor.tools.pickColor(index)
                    editor.pdfInteraction?.recolorSelected(ink)
                }
                .semantics { contentDescription = label; selected = chosen },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.size(ToolbarSize.swatch)
                    .then(if (chosen) Modifier.border(ToolbarSize.swatchRing, color, CircleShape) else Modifier)
                    .padding(Space.s4).clip(CircleShape).background(color),
            )
        }
    }
}

@Composable
private fun ToolPopupCard(editor: InkEditor, popup: ToolPopup, palette: ToolbarPalette) {
    val style = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge)
    val edge = with(LocalDensity.current) { MenuSize.edge.roundToPx() }
    val width = if (popup == ToolPopup.SETTINGS && editor.session.note != null) 312.dp else MenuSize.popupWidth
    Popup(
        popupPositionProvider = remember(edge) { BelowAnchor(edge) },
        onDismissRequest = { if (editor.popup == popup) editor.popup = null },
        properties = PopupProperties(focusable = true),
    ) {
        Column(
            Modifier.width(width).heightIn(max = 520.dp)
                .clip(RoundedCornerShape(MenuSize.corner)).background(palette.menu)
                .border(MenuSize.hairline, palette.border, RoundedCornerShape(MenuSize.corner))
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Space.s16, vertical = Space.s8),
        ) {
            val title = popup.tool?.id ?: "settings"
            BasicText(text(title), Modifier.padding(vertical = Space.s4).semantics { heading() }, style = style.copy(fontWeight = FontWeight.Medium))
            when (popup) {
                ToolPopup.PEN, ToolPopup.HIGHLIGHTER -> {
                    val tool = checkNotNull(popup.tool)
                    WidthSlider("tool_width", editor.tools.width(tool), ToolConversions.widthRange(tool), palette, style) { editor.tools.setWidth(tool, it) }
                }
                ToolPopup.ERASER -> {
                    Row(Modifier.padding(vertical = Space.s4), horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
                        ModeChip("eraser_stroke", !editor.tools.area, palette, style) { editor.tools.setArea(false) }
                        ModeChip("eraser_area", editor.tools.area, palette, style) { editor.tools.setArea(true) }
                    }
                    WidthSlider("eraser_size", editor.tools.width(Tool.ERASER), ToolConversions.widthRange(Tool.ERASER), palette, style) { editor.tools.setWidth(Tool.ERASER, it) }
                    if (editor.hasPdf) {
                        SwitchRow("caption_erase_markups", editor.tools.eraseMarkups, !editor.active, palette, style) {
                            editor.tools.setEraseMarkups(!editor.tools.eraseMarkups)
                        }
                    }
                }
                ToolPopup.MARKUP -> MarkupPopupSection(editor, palette, style)
                ToolPopup.INSERT_SPACE -> InsertSpacePopupSection(editor, palette, style)
                ToolPopup.MAP -> {
                    val mapSession = editor.mapSession
                    if (mapSession != null) {
                        SwitchRow("map2_connect_topic", mapSession.relatingMode, !editor.active, palette, style) {
                            mapSession.relatingMode = !mapSession.relatingMode
                        }
                        if (com.xnotes.map.ui.MapPasteboard.fragment != null) {
                            Spacer(Modifier.height(Space.s4))
                            ModeChip("selection_paste", false, palette, style) {
                                val view = editor.liveCanvasView
                                val density = 2.0
                                val center = if (view != null) com.xnotes.core.geometry.Pt(view.originX + 200.0 / (view.scale / density).coerceAtLeast(0.1), view.originY + 200.0 / (view.scale / density).coerceAtLeast(0.1))
                                    else com.xnotes.core.geometry.Pt.ZERO
                                mapSession.pasteAt(center)
                                editor.popup = null
                            }
                        }
                    }
                }
                ToolPopup.SETTINGS -> {
                    SwitchRow("finger_drawing", editor.finger, !editor.active, palette, style) { editor.toggleFinger() }
                    if (editor.session.canvas != null) {
                        Spacer(Modifier.height(Space.s8))
                        ModeChip("map2_copy_canvas_link", false, palette, style) {
                            copyOpenCanvasLink(editor)
                            editor.popup = null
                        }
                    }
                    if (editor.session.note != null) {
                        Spacer(Modifier.height(Space.s8))
                        Box(Modifier.fillMaxWidth().height(MenuSize.hairline).background(palette.border))
                        Spacer(Modifier.height(Space.s8))
                        MarginsSection(editor, palette, style)
                    }
                }
            }
        }
    }
}

@Composable
private fun MarkupPopupSection(editor: InkEditor, palette: ToolbarPalette, style: TextStyle) {
    val current = editor.tools.markupMode
    Row(Modifier.fillMaxWidth().padding(vertical = Space.s4), horizontalArrangement = Arrangement.SpaceBetween) {
        MarkupModeButton(MarkupMode.SELECT, "select", XnotesIcons.textSelect, current, palette) { editor.tools.setMarkupMode(it) }
        MarkupModeButton(MarkupMode.HIGHLIGHT, "markup_highlight", XnotesIcons.highlight, current, palette) { editor.tools.setMarkupMode(it) }
        MarkupModeButton(MarkupMode.UNDERLINE, "underline", XnotesIcons.underline, current, palette) { editor.tools.setMarkupMode(it) }
        MarkupModeButton(MarkupMode.STRIKEOUT, "strikethrough", XnotesIcons.strikethrough, current, palette) { editor.tools.setMarkupMode(it) }
        MarkupModeButton(MarkupMode.SQUIGGLY, "markup_squiggly", XnotesIcons.squiggly, current, palette) { editor.tools.setMarkupMode(it) }
    }
    if (current == MarkupMode.HIGHLIGHT) {
        val pct = (editor.tools.markupIntensity * 100.0).roundToInt().toDouble()
        PercentSlider(
            label = text("markup_intensity"),
            percent = pct,
            min = (ToolConfig.MARKUP_INTENSITY_MIN * 100.0).roundToInt(),
            max = 100,
            palette = palette,
            style = style,
        ) { nextPct ->
            editor.tools.setMarkupIntensity(nextPct / 100.0)
        }
    }
}

@Composable
private fun MarkupModeButton(
    mode: MarkupMode,
    labelKey: String,
    icon: ImageVector,
    current: MarkupMode,
    palette: ToolbarPalette,
    onPick: (MarkupMode) -> Unit,
) {
    val chosen = mode == current
    val label = text(labelKey)
    val shape = RoundedCornerShape(Space.s8)
    Box(
        Modifier.size(MinTouchTarget).clip(shape)
            .background(if (chosen) palette.selectionBackground else palette.fill)
            .border(MenuSize.hairline, if (chosen) palette.selectionBackground else palette.border, shape)
            .clickable(role = Role.Button) { onPick(mode) }
            .semantics { contentDescription = label; selected = chosen },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            icon, contentDescription = null,
            modifier = Modifier.size(ToolbarSize.icon),
            colorFilter = ColorFilter.tint(if (chosen) palette.selectionForeground else palette.text),
        )
    }
}

@Composable
private fun InsertSpacePopupSection(editor: InkEditor, palette: ToolbarPalette, style: TextStyle) {
    val chosenColor = editor.tools.insertSpaceColor
    BasicText(text("paper_colour"), Modifier.padding(top = Space.s4, bottom = Space.s4), style = style.copy(color = palette.secondary, fontSize = TextSize.body))
    ModeChip("default_choice", chosenColor == null, palette, style) { editor.tools.setInsertSpaceColor(null) }
    Row(
        Modifier.fillMaxWidth().padding(top = Space.s8, bottom = Space.s4),
        horizontalArrangement = Arrangement.spacedBy(Space.s4),
    ) {
        INSERT_SPACE_PAPERS.forEachIndexed { idx, paper ->
            val isChosen = chosenColor == paper
            val fill = Color(paper.r, paper.g, paper.b)
            Box(
                Modifier.size(MinTouchTarget)
                    .clickable(role = Role.Button) { editor.tools.setInsertSpaceColor(paper) }
                    .semantics { contentDescription = text("paper_colour") + " ${idx + 1}"; selected = isChosen },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(ToolbarSize.swatch)
                        .then(if (isChosen) Modifier.border(ToolbarSize.swatchRing, palette.text, CircleShape) else Modifier)
                        .padding(Space.s4).clip(CircleShape)
                        .background(fill).border(MenuSize.hairline, palette.border, CircleShape),
                )
            }
        }
    }
}

@Composable
private fun MarginsSection(editor: InkEditor, palette: ToolbarPalette, style: TextStyle) {
    val doc = checkNotNull(editor.session.note)
    editor.revision
    var allPages by remember { mutableStateOf(true) }
    val page = editor.panels.page?.takeIf(doc.pages::contains) ?: doc.pages.first()
    val currentMargins = if (allPages) doc.margins else page.margins
    val resolved = if (allPages) doc.margins else page.resolvedMargins(doc)

    BasicText(text("title_margins"), Modifier.padding(bottom = Space.s4).semantics { heading() }, style = style.copy(fontWeight = FontWeight.Medium))
    Row(Modifier.padding(vertical = Space.s4), horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
        ModeChip("all_pages", allPages, palette, style) { allPages = true }
        ModeChip("current_page", !allPages, palette, style) { allPages = false }
    }
    val edges = listOf(
        PageEdge.LEFT to "edge_left",
        PageEdge.TOP to "edge_top",
        PageEdge.RIGHT to "edge_right",
        PageEdge.BOTTOM to "edge_bottom",
    )
    for ((edge, labelKey) in edges) {
        val explicit = currentMargins.edge(edge)
        val effective = ((resolved.edge(edge) ?: 0.0) * 100.0).roundToInt().coerceIn(0, 100)
        val caption = text(labelKey) + "  $effective%" + if (!allPages && explicit == null) " · " + text("default_choice") else ""
        Row(
            Modifier.fillMaxWidth().padding(top = Space.s4),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            BasicText(caption, style = style.copy(fontSize = TextSize.body))
            if (explicit != null) {
                Box(
                    Modifier.heightIn(min = MinTouchTarget).clickable(enabled = !editor.active, role = Role.Button) {
                        editor.panels.setMargins(allPages, currentMargins.withEdge(edge, null))
                    }.padding(horizontal = Space.s8),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(text("reset"), style = style.copy(color = palette.secondary, fontSize = TextSize.label))
                }
            }
        }
        MarginEdgeSlider(
            name = text(labelKey),
            percent = effective,
            enabled = !editor.active,
            palette = palette,
            onCommit = { pct ->
                val base = if (allPages) doc.margins else page.margins
                editor.panels.setMargins(allPages, base.withEdge(edge, pct / 100.0))
            },
        )
    }
}

@Composable
private fun MarginEdgeSlider(
    name: String,
    percent: Int,
    enabled: Boolean,
    palette: ToolbarPalette,
    onCommit: (Int) -> Unit,
) {
    var draggingPct by remember(percent) { mutableStateOf<Int?>(null) }
    val shown = draggingPct ?: percent
    val fraction = (shown / 100f).coerceIn(0f, 1f)
    val latestCommit by rememberUpdatedState(onCommit)
    Box(
        Modifier.fillMaxWidth().height(MinTouchTarget)
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                fun pctAt(x: Float) = ((x / size.width).coerceIn(0f, 1f) * 100f).roundToInt()
                detectTapGestures { pos -> latestCommit(pctAt(pos.x)) }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                fun pctAt(x: Float) = ((x / size.width).coerceIn(0f, 1f) * 100f).roundToInt()
                var last = percent
                detectHorizontalDragGestures(
                    onDragStart = { start -> last = pctAt(start.x); draggingPct = last },
                    onDragCancel = { draggingPct = null },
                    onDragEnd = { val final = draggingPct; draggingPct = null; if (final != null) latestCommit(final) },
                ) { change, _ ->
                    change.consume()
                    last = pctAt(change.position.x)
                    draggingPct = last
                }
            }
            .semantics {
                contentDescription = name
                stateDescription = "$shown%"
                progressBarRangeInfo = ProgressBarRangeInfo(shown.toFloat(), 0f..100f, 99)
                setProgress { latestCommit(it.roundToInt().coerceIn(0, 100)); true }
            }
            .drawBehind {
                val y = size.height / 2; val knob = MenuSize.knob.toPx() / 2
                val left = knob; val right = size.width - knob; val x = left + (right - left) * fraction
                drawLine(palette.fill, Offset(left, y), Offset(right, y), MenuSize.track.toPx(), StrokeCap.Round)
                drawLine(palette.text, Offset(left, y), Offset(x, y), MenuSize.track.toPx(), StrokeCap.Round)
                drawCircle(palette.text, knob, Offset(x, y))
            },
    )
}

@Composable
private fun PercentSlider(
    label: String,
    percent: Double,
    min: Int,
    max: Int,
    palette: ToolbarPalette,
    style: TextStyle,
    onChange: (Int) -> Unit,
) {
    val shown = percent.roundToInt().coerceIn(min, max)
    val fraction = ((shown - min).toFloat() / (max - min).coerceAtLeast(1)).coerceIn(0f, 1f)
    val latest by rememberUpdatedState(onChange)
    BasicText("$label  $shown%", Modifier.padding(top = Space.s8).clearAndSetSemantics {}, style = style)
    Box(
        Modifier.fillMaxWidth().height(MinTouchTarget)
            .pointerInput(min, max) {
                fun at(x: Float) = (min + (x / size.width).coerceIn(0f, 1f) * (max - min)).roundToInt()
                detectTapGestures { latest(at(it.x)) }
            }
            .pointerInput(min, max) {
                fun at(x: Float) = (min + (x / size.width).coerceIn(0f, 1f) * (max - min)).roundToInt()
                detectHorizontalDragGestures { change, _ -> change.consume(); latest(at(change.position.x)) }
            }
            .semantics {
                contentDescription = label
                stateDescription = "$shown%"
                progressBarRangeInfo = ProgressBarRangeInfo(shown.toFloat(), min.toFloat()..max.toFloat(), (max - min - 1).coerceAtLeast(0))
                setProgress { latest(it.roundToInt().coerceIn(min, max)); true }
            }
            .drawBehind {
                val y = size.height / 2; val knob = MenuSize.knob.toPx() / 2
                val left = knob; val right = size.width - knob; val x = left + (right - left) * fraction
                drawLine(palette.fill, Offset(left, y), Offset(right, y), MenuSize.track.toPx(), StrokeCap.Round)
                drawLine(palette.text, Offset(left, y), Offset(x, y), MenuSize.track.toPx(), StrokeCap.Round)
                drawCircle(palette.text, knob, Offset(x, y))
            },
    )
}

/** Opens under its anchor, kept [edge] inside the window. */
private class BelowAnchor(private val edge: Int) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize) =
        IntOffset(anchorBounds.left.coerceAtMost(windowSize.width - popupContentSize.width - edge).coerceAtLeast(edge), anchorBounds.bottom)
}

@Composable
private fun WidthSlider(label: String, value: Double, range: ClosedFloatingPointRange<Double>, palette: ToolbarPalette, style: TextStyle, onChange: (Double) -> Unit) {
    val step = ToolConversions.WIDTH_STEP
    val number = if (value % 1.0 == 0.0) value.toInt().toString() else value.toString()
    val name = text(label)
    val fraction = ((value - range.start) / (range.endInclusive - range.start)).toFloat().coerceIn(0f, 1f)
    val latest by rememberUpdatedState(onChange)
    BasicText("$name  $number", Modifier.padding(top = Space.s8).clearAndSetSemantics {}, style = style)
    Box(
        Modifier.fillMaxWidth().height(MinTouchTarget)
            .pointerInput(range) {
                fun at(x: Float) = range.start + (x / size.width).coerceIn(0f, 1f) * (range.endInclusive - range.start)
                detectTapGestures { latest(at(it.x)) }
            }
            .pointerInput(range) {
                fun at(x: Float) = range.start + (x / size.width).coerceIn(0f, 1f) * (range.endInclusive - range.start)
                detectHorizontalDragGestures { change, _ -> change.consume(); latest(at(change.position.x)) }
            }
            .semantics {
                contentDescription = name
                stateDescription = number
                progressBarRangeInfo = ProgressBarRangeInfo(value.toFloat(), range.start.toFloat()..range.endInclusive.toFloat(),
                    ((range.endInclusive - range.start) / step).roundToInt() - 1)
                setProgress { latest(it.toDouble()); true }
            }
            .drawBehind {
                val y = size.height / 2; val knob = MenuSize.knob.toPx() / 2
                val left = knob; val right = size.width - knob; val x = left + (right - left) * fraction
                drawLine(palette.fill, Offset(left, y), Offset(right, y), MenuSize.track.toPx(), StrokeCap.Round)
                drawLine(palette.text, Offset(left, y), Offset(x, y), MenuSize.track.toPx(), StrokeCap.Round)
                drawCircle(palette.text, knob, Offset(x, y))
            },
    )
}

@Composable
private fun ModeChip(label: String, chosen: Boolean, palette: ToolbarPalette, style: TextStyle, onClick: () -> Unit) {
    val shape = RoundedCornerShape(Space.s4)
    Box(
        Modifier.heightIn(min = MinTouchTarget).clip(shape)
            .background(if (chosen) palette.selectionBackground else palette.fill)
            .border(MenuSize.hairline, if (chosen) palette.selectionBackground else palette.border, shape)
            .clickable(role = Role.Button, onClick = onClick).semantics { selected = chosen }
            .padding(horizontal = Space.s16),
        contentAlignment = Alignment.Center,
    ) { BasicText(text(label), style = style.copy(color = if (chosen) palette.selectionForeground else palette.text, fontWeight = FontWeight.Medium)) }
}

@Composable
private fun SwitchRow(label: String, on: Boolean, enabled: Boolean, palette: ToolbarPalette, style: TextStyle, onToggle: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = MinTouchTarget).toggleable(on, enabled = enabled, role = Role.Switch) { onToggle() },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        BasicText(text(label), Modifier.weight(1f), style = if (enabled) style else style.copy(color = palette.disabled))
        Box(Modifier.size(MenuSize.switchWidth, MenuSize.switchHeight).drawBehind {
            val r = size.height / 2
            drawRoundRect(if (on) palette.text else palette.fill, cornerRadius = androidx.compose.ui.geometry.CornerRadius(r))
            if (!on) drawRoundRect(palette.border, cornerRadius = androidx.compose.ui.geometry.CornerRadius(r), style = androidx.compose.ui.graphics.drawscope.Stroke(MenuSize.hairline.toPx()))
            val inset = Space.s2.toPx() + MenuSize.hairline.toPx()
            drawCircle(if (on) palette.menu else palette.secondary, r - inset, Offset(if (on) size.width - r else r, r))
        })
    }
}
