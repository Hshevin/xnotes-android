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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.uikit.LocalUIViewController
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
import com.xnotes.core.model.PageNumbering
import com.xnotes.core.model.PagePattern
import com.xnotes.core.model.PageStyle
import com.xnotes.core.model.PageTemplates
import com.xnotes.core.model.Rgba
import com.xnotes.core.model.TapeMode
import com.xnotes.core.model.TapePattern
import com.xnotes.core.model.resolvedMargins
import com.xnotes.core.shapes.ShapeKind
import com.xnotes.core.tools.MarkupMode
import com.xnotes.core.tools.Tool
import com.xnotes.core.tools.ToolConfig
import com.xnotes.core.tools.ToolConversions
import com.xnotes.iosapp.ui.icons.StrokeIcons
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
    val chosen = when (tool) {
        Tool.PEN -> editor.tool in PEN_STYLES
        Tool.IMAGE -> editor.popup == ToolPopup.IMAGE
        else -> tool == editor.tool
    }
    Box {
        ToolbarIcon(
            button,
            palette,
            chosen = chosen,
            iconOverride = if (tool == Tool.PEN) StrokeIcons.forTool(editor.tools.penStyle) else null,
        ) {
            if (tool == Tool.IMAGE) {
                editor.popup = if (editor.popup == ToolPopup.IMAGE) null else ToolPopup.IMAGE
            } else if (chosen && popup != null) {
                editor.popup = if (editor.popup == popup) null else popup
            } else {
                editor.select(tool)
            }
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

/** The five ink swatches; tapping the active swatch opens the colour picker, as on Android. */
@Composable
internal fun InkSwatches(editor: InkEditor, palette: ToolbarPalette) {
    val custom = editor.tools.customColor
    ToolSettings.swatches(editor.dark).forEachIndexed { index, baseInk ->
        val chosen = index == editor.tools.colorIndex
        val shownInk = if (chosen && custom != null) custom else baseInk
        val color = Color(shownInk.r, shownInk.g, shownInk.b)
        val label = text("ink_color") + " ${index + 1}"
        Box {
            Box(
                Modifier.size(ToolbarSize.swatchSlot, ToolbarSize.button)
                    .clickable(enabled = !editor.active, role = Role.Button) {
                        if (chosen) {
                            editor.popup = if (editor.popup == ToolPopup.COLOR) null else ToolPopup.COLOR
                        } else {
                            editor.tools.pickColor(index)
                            editor.pdfInteraction?.recolorSelected(baseInk)
                        }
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
            if (chosen && editor.popup == ToolPopup.COLOR) ToolPopupCard(editor, ToolPopup.COLOR, palette)
        }
    }
}

@Composable
private fun ToolPopupCard(editor: InkEditor, popup: ToolPopup, palette: ToolbarPalette) {
    val style = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge)
    val edge = with(LocalDensity.current) { MenuSize.edge.roundToPx() }
    val width = when (popup) {
        ToolPopup.SETTINGS, ToolPopup.COLOR, ToolPopup.PEN -> 320.dp
        else -> MenuSize.popupWidth
    }
    Popup(
        popupPositionProvider = remember(edge) { BelowAnchor(edge) },
        onDismissRequest = { if (editor.popup == popup) editor.popup = null },
        properties = PopupProperties(focusable = true),
    ) {
        Column(
            Modifier.width(width).heightIn(max = 540.dp)
                .clip(RoundedCornerShape(MenuSize.corner)).background(palette.menu)
                .border(MenuSize.hairline, palette.border, RoundedCornerShape(MenuSize.corner))
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Space.s16, vertical = Space.s8),
        ) {
            val titleKey = when (popup) {
                ToolPopup.COLOR -> "custom_color"
                ToolPopup.SETTINGS -> "settings"
                else -> popup.tool?.id ?: "settings"
            }
            BasicText(text(titleKey), Modifier.padding(vertical = Space.s4).semantics { heading() }, style = style.copy(fontWeight = FontWeight.Medium))
            when (popup) {
                ToolPopup.PEN -> PenPopupSection(editor, palette, style)
                ToolPopup.HIGHLIGHTER -> HighlighterPopupSection(editor, palette, style)
                ToolPopup.ERASER -> {
                    Row(Modifier.padding(vertical = Space.s4), horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
                        ModeChip("eraser_stroke", !editor.tools.area, palette, style) { editor.tools.setArea(false) }
                        ModeChip("eraser_area", editor.tools.area, palette, style) { editor.tools.setArea(true) }
                    }
                    WidthSlider("eraser_size", editor.tools.width(Tool.ERASER), ToolConversions.widthRange(Tool.ERASER), palette, style) { editor.tools.setWidth(Tool.ERASER, it) }
                    SwitchRow("eraser_auto_return", editor.tools.eraserAutoReturn, !editor.active, palette, style) {
                        editor.tools.setEraserAutoReturn(!editor.tools.eraserAutoReturn)
                    }
                    SwitchRow("scribble_erase", editor.tools.scribbleErase, !editor.active, palette, style) {
                        editor.tools.setScribbleErase(!editor.tools.scribbleErase)
                    }
                    if (editor.hasPdf) {
                        SwitchRow("caption_erase_markups", editor.tools.eraseMarkups, !editor.active, palette, style) {
                            editor.tools.setEraseMarkups(!editor.tools.eraseMarkups)
                        }
                    }
                }
                ToolPopup.SELECT -> {
                    SwitchRow("select_auto_return", editor.tools.selectAutoReturn, !editor.active, palette, style) {
                        editor.tools.setSelectAutoReturn(!editor.tools.selectAutoReturn)
                    }
                }
                ToolPopup.TEXT_BOX -> TextBoxPopupSection(editor, palette, style)
                ToolPopup.SHAPE -> ShapePopupSection(editor, palette, style)
                ToolPopup.TAPE -> TapePopupSection(editor, palette, style)
                ToolPopup.IMAGE -> ImagePopupSection(editor, palette, style)
                ToolPopup.COLOR -> ColorPickerPopupSection(editor, palette, style)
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
                ToolPopup.SETTINGS -> SettingsPopupSection(editor, palette, style)
            }
        }
    }
}

@Composable
private fun PenPopupSection(editor: InkEditor, palette: ToolbarPalette, style: TextStyle) {
    val activePen = editor.tools.penStyle
    BasicText(text("brush_style"), Modifier.padding(top = Space.s4, bottom = Space.s4), style = style.copy(color = palette.secondary, fontSize = TextSize.body))
    val rows = listOf(
        listOf(Tool.PEN to "brush_regular", Tool.DASHED to "brush_dashed", Tool.CALLIGRAPHY to "brush_calligraphy"),
        listOf(Tool.SPEED to "brush_speed", Tool.TAPER to "brush_taper"),
    )
    for (row in rows) {
        Row(Modifier.fillMaxWidth().padding(vertical = Space.s2), horizontalArrangement = Arrangement.spacedBy(Space.s6)) {
            for ((brush, key) in row) {
                ModeChip(key, activePen == brush, palette, style) {
                    editor.tools.setPenStyle(brush)
                    editor.select(brush)
                }
            }
        }
    }
    WidthSlider("tool_width", editor.tools.width(activePen), ToolConversions.widthRange(activePen), palette, style) {
        editor.tools.setWidth(activePen, it)
    }
    SwitchRow("pen_shape_snap", editor.tools.shapeSnap, !editor.active, palette, style) {
        editor.tools.setShapeSnap(!editor.tools.shapeSnap)
    }
    SwitchRow("pen_neon", editor.tools.neon, !editor.active, palette, style) {
        editor.tools.setNeon(!editor.tools.neon)
    }
    SwitchRow("pen_stabilize", editor.tools.stabilize, !editor.active, palette, style) {
        editor.tools.setStabilize(!editor.tools.stabilize)
    }
    SwitchRow("pen_opacity_toggle", editor.tools.opacityEnabled, !editor.active, palette, style) {
        editor.tools.setOpacityEnabled(!editor.tools.opacityEnabled)
    }
    if (editor.tools.opacityEnabled) {
        PercentSlider(
            label = text("pen_opacity"),
            percent = editor.tools.opacity * 100.0,
            min = (ToolConfig.OPACITY_MIN * 100.0).roundToInt(),
            max = 100,
            palette = palette,
            style = style,
        ) { editor.tools.setOpacity(it / 100.0) }
    }
}

@Composable
private fun HighlighterPopupSection(editor: InkEditor, palette: ToolbarPalette, style: TextStyle) {
    WidthSlider("tool_width", editor.tools.width(Tool.HIGHLIGHTER), ToolConversions.widthRange(Tool.HIGHLIGHTER), palette, style) {
        editor.tools.setWidth(Tool.HIGHLIGHTER, it)
    }
    PercentSlider(
        label = text("markup_intensity"),
        percent = editor.tools.highlighterAlpha * 100.0,
        min = 10,
        max = 100,
        palette = palette,
        style = style,
    ) { editor.tools.setHighlighterAlpha(it / 100.0) }
    SwitchRow("highlighter_straight", editor.tools.highlighterStraight, !editor.active, palette, style) {
        editor.tools.setHighlighterStraight(!editor.tools.highlighterStraight)
    }
}

@Composable
private fun ShapePopupSection(editor: InkEditor, palette: ToolbarPalette, style: TextStyle) {
    val rows = listOf(
        listOf(ShapeKind.LINE to "shape_line", ShapeKind.ARROW to "shape_arrow", ShapeKind.RECTANGLE to "shape_rect"),
        listOf(ShapeKind.ELLIPSE to "shape_ellipse", ShapeKind.CIRCLE to "shape_circle", ShapeKind.TRIANGLE to "shape_triangle"),
    )
    for (row in rows) {
        Row(Modifier.fillMaxWidth().padding(vertical = Space.s2), horizontalArrangement = Arrangement.spacedBy(Space.s6)) {
            for ((kind, key) in row) {
                ModeChip(key, editor.tools.shapeKind == kind, palette, style) { editor.tools.setShapeKind(kind) }
            }
        }
    }
    WidthSlider("tool_width", editor.tools.shapeWidth, ToolConversions.widthRange(Tool.PEN), palette, style) {
        editor.tools.setShapeWidth(it)
    }
    if (editor.tools.shapeKind != ShapeKind.LINE && editor.tools.shapeKind != ShapeKind.ARROW) {
        SwitchRow("shape_filled", editor.tools.shapeFilled, !editor.active, palette, style) {
            editor.tools.setShapeFilled(!editor.tools.shapeFilled)
        }
    }
    SwitchRow("shape_dashed", editor.tools.shapeDashed, !editor.active, palette, style) {
        editor.tools.setShapeDashed(!editor.tools.shapeDashed)
    }
}

@Composable
private fun TapePopupSection(editor: InkEditor, palette: ToolbarPalette, style: TextStyle) {
    Row(Modifier.fillMaxWidth().padding(vertical = Space.s4), horizontalArrangement = Arrangement.spacedBy(Space.s6)) {
        ModeChip("tape_straight", editor.tools.tapeMode == TapeMode.STRAIGHT, palette, style) { editor.tools.setTapeMode(TapeMode.STRAIGHT) }
        ModeChip("tape_rect", editor.tools.tapeMode == TapeMode.RECTANGLE, palette, style) { editor.tools.setTapeMode(TapeMode.RECTANGLE) }
        ModeChip("tape_freehand", editor.tools.tapeMode == TapeMode.FREEHAND, palette, style) { editor.tools.setTapeMode(TapeMode.FREEHAND) }
    }
    BasicText(text("tape_pattern"), Modifier.padding(top = Space.s4, bottom = Space.s2), style = style.copy(color = palette.secondary, fontSize = TextSize.body))
    Row(Modifier.fillMaxWidth().padding(vertical = Space.s2), horizontalArrangement = Arrangement.spacedBy(Space.s6)) {
        ModeChip("tape_solid", editor.tools.tapePattern == TapePattern.SOLID, palette, style) { editor.tools.setTapePattern(TapePattern.SOLID) }
        ModeChip("tape_stripes", editor.tools.tapePattern == TapePattern.STRIPES, palette, style) { editor.tools.setTapePattern(TapePattern.STRIPES) }
    }
    Row(Modifier.fillMaxWidth().padding(vertical = Space.s2), horizontalArrangement = Arrangement.spacedBy(Space.s6)) {
        ModeChip("tape_dots", editor.tools.tapePattern == TapePattern.DOTS, palette, style) { editor.tools.setTapePattern(TapePattern.DOTS) }
        ModeChip("tape_grid", editor.tools.tapePattern == TapePattern.GRID, palette, style) { editor.tools.setTapePattern(TapePattern.GRID) }
    }
    if (editor.tools.tapeMode != TapeMode.RECTANGLE) {
        WidthSlider("tool_width", editor.tools.width(Tool.TAPE), ToolConversions.widthRange(Tool.TAPE), palette, style) {
            editor.tools.setWidth(Tool.TAPE, it)
        }
    }
    Row(Modifier.fillMaxWidth().padding(top = Space.s8), horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
        TapeBulkButton(XnotesIcons.eye, text("tape_reveal_all"), palette, style, Modifier.weight(1f)) {
            editor.revealAllTapes(peel = true)
            editor.popup = null
        }
        TapeBulkButton(XnotesIcons.eyeOff, text("tape_hide_all"), palette, style, Modifier.weight(1f)) {
            editor.revealAllTapes(peel = false)
            editor.popup = null
        }
    }
}

@Composable
private fun TapeBulkButton(
    icon: ImageVector,
    label: String,
    palette: ToolbarPalette,
    style: TextStyle,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(Space.s8)
    Box(
        modifier
            .height(MinTouchTarget)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(ToolbarSize.circle)
                .clip(shape)
                .border(MenuSize.hairline, palette.border, shape)
                .padding(horizontal = Space.s8),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.s6, Alignment.CenterHorizontally),
        ) {
            Image(icon, contentDescription = null, modifier = Modifier.size(18.dp), colorFilter = ColorFilter.tint(palette.text))
            BasicText(label, maxLines = 1, style = style.copy(fontSize = TextSize.body))
        }
    }
}

@Composable
private fun TextBoxPopupSection(editor: InkEditor, palette: ToolbarPalette, style: TextStyle) {
    PercentSlider(
        label = text("textbox_font_size"),
        percent = editor.tools.textBoxFontSize,
        min = 10,
        max = 48,
        palette = palette,
        style = style,
        unit = " pt",
    ) { editor.tools.setTextBoxFontSize(it.toDouble()) }
    SwitchRow("textbox_border", editor.tools.textBoxBordered, !editor.active, palette, style) {
        editor.tools.setTextBoxBordered(!editor.tools.textBoxBordered)
    }
    SwitchRow("textbox_fill", editor.tools.textBoxFilled, !editor.active, palette, style) {
        editor.tools.setTextBoxFilled(!editor.tools.textBoxFilled)
    }
}

@Composable
private fun ImagePopupSection(editor: InkEditor, palette: ToolbarPalette, style: TextStyle) {
    val controller = LocalUIViewController.current
    Column(Modifier.fillMaxWidth().padding(vertical = Space.s4), verticalArrangement = Arrangement.spacedBy(Space.s8)) {
        PopupActionRow(text("insert_photo_library"), palette, style) {
            editor.popup = null
            IosImageInserter.presentPhotoPicker(controller) { bytes ->
                if (bytes != null && !IosImageInserter.insert(editor, bytes)) {
                    editor.notice = text("insert_image_failed")
                }
            }
        }
        PopupActionRow(text("insert_paste_image"), palette, style) {
            editor.popup = null
            val bytes = IosImageInserter.clipboardImagePng()
            if (bytes == null) {
                editor.notice = text("clipboard_no_image")
            } else if (!IosImageInserter.insert(editor, bytes)) {
                editor.notice = text("insert_image_failed")
            }
        }
    }
}

@Composable
private fun ColorPickerPopupSection(editor: InkEditor, palette: ToolbarPalette, style: TextStyle) {
    val current = editor.tools.ink(editor.dark)
    val swatches = ToolSettings.extendedSwatches(editor.dark)
    Row(Modifier.fillMaxWidth().padding(vertical = Space.s4), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s12)) {
        Box(
            Modifier.size(36.dp).clip(CircleShape)
                .background(Color(current.r, current.g, current.b))
                .border(MenuSize.hairline, palette.border, CircleShape),
        )
        val hex = "#" + listOf(current.r, current.g, current.b).joinToString("") { it.toString(16).padStart(2, '0').uppercase() }
        BasicText(hex, style = style.copy(fontWeight = FontWeight.Medium))
    }
    for (row in swatches.chunked(6)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s4)) {
            for (ink in row) {
                val chosen = current.r == ink.r && current.g == ink.g && current.b == ink.b
                val color = Color(ink.r, ink.g, ink.b)
                Box(
                    Modifier.size(MinTouchTarget).clickable(role = Role.Button) {
                        editor.tools.setCustomColor(ink)
                        editor.pdfInteraction?.recolorSelected(ink)
                    },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier.size(ToolbarSize.swatch)
                            .then(if (chosen) Modifier.border(ToolbarSize.swatchRing, palette.text, CircleShape) else Modifier)
                            .padding(Space.s4).clip(CircleShape).background(color)
                            .border(MenuSize.hairline, palette.border, CircleShape),
                    )
                }
            }
        }
    }
    ChannelSlider("R", current.r, palette, style) { r ->
        val next = Rgba(r, current.g, current.b)
        editor.tools.setCustomColor(next); editor.pdfInteraction?.recolorSelected(next)
    }
    ChannelSlider("G", current.g, palette, style) { g ->
        val next = Rgba(current.r, g, current.b)
        editor.tools.setCustomColor(next); editor.pdfInteraction?.recolorSelected(next)
    }
    ChannelSlider("B", current.b, palette, style) { b ->
        val next = Rgba(current.r, current.g, b)
        editor.tools.setCustomColor(next); editor.pdfInteraction?.recolorSelected(next)
    }
}

@Composable
private fun ChannelSlider(label: String, value: Int, palette: ToolbarPalette, style: TextStyle, onChange: (Int) -> Unit) {
    val fraction = (value / 255f).coerceIn(0f, 1f)
    val latest by rememberUpdatedState(onChange)
    BasicText("$label  $value", Modifier.padding(top = Space.s4), style = style.copy(fontSize = TextSize.body))
    Box(
        Modifier.fillMaxWidth().height(MinTouchTarget)
            .pointerInput(Unit) {
                fun at(x: Float) = ((x / size.width).coerceIn(0f, 1f) * 255f).roundToInt()
                detectTapGestures { latest(at(it.x)) }
            }
            .pointerInput(Unit) {
                fun at(x: Float) = ((x / size.width).coerceIn(0f, 1f) * 255f).roundToInt()
                detectHorizontalDragGestures { change, _ -> change.consume(); latest(at(change.position.x)) }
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
private fun SettingsPopupSection(editor: InkEditor, palette: ToolbarPalette, style: TextStyle) {
    SwitchRow("finger_drawing", editor.finger, !editor.active, palette, style) { editor.toggleFinger() }
    if (editor.session.canvas != null) {
        Spacer(Modifier.height(Space.s8))
        PopupRule(palette)
        Spacer(Modifier.height(Space.s8))
        CanvasBackgroundSection(editor, palette, style)
        Spacer(Modifier.height(Space.s8))
        ModeChip("map2_copy_canvas_link", false, palette, style) {
            copyOpenCanvasLink(editor)
            editor.popup = null
        }
    }
    if (editor.session.note != null) {
        SwitchRow("reading_mode", editor.readingMode, !editor.active && !editor.readOnly, palette, style) {
            editor.popup = null
            editor.toggleReadingMode()
        }
        Spacer(Modifier.height(Space.s8))
        PopupRule(palette)
        Spacer(Modifier.height(Space.s8))
        PageJumpAndNumberingSection(editor, palette, style)
        Spacer(Modifier.height(Space.s8))
        PopupRule(palette)
        Spacer(Modifier.height(Space.s8))
        NotePaperAndTemplateSection(editor, palette, style)
        if (editor.hasPdf) {
            Spacer(Modifier.height(Space.s8))
            PopupRule(palette)
            Spacer(Modifier.height(Space.s8))
            PdfFilterSection(editor, palette, style)
        }
        Spacer(Modifier.height(Space.s8))
        PopupRule(palette)
        Spacer(Modifier.height(Space.s8))
        MarginsSection(editor, palette, style)
    }
}

@Composable
private fun PageJumpAndNumberingSection(editor: InkEditor, palette: ToolbarPalette, style: TextStyle) {
    val doc = checkNotNull(editor.session.note)
    editor.revision
    val page = editor.panels.page?.takeIf(doc.pages::contains) ?: doc.pages.first()
    val currentIdx = doc.pages.indexOf(page).coerceAtLeast(0)
    val numbering = PageNumbering(doc.pages.size, doc.bodyStartPage ?: 0)
    val byBody = AppPreferences.preferBodyPageNumbers && numbering.hasBodyOffset
    var input by remember(currentIdx) { mutableStateOf("") }
    var invalid by remember(currentIdx) { mutableStateOf(false) }

    BasicText(text("page_jump_title"), Modifier.padding(bottom = Space.s4).semantics { heading() }, style = style.copy(fontWeight = FontWeight.Medium))
    if (numbering.hasBodyOffset) {
        // Canonical left-to-right order: Absolute | Body (matches master commit 55295c50)
        Row(Modifier.padding(vertical = Space.s4), horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
            ModeChip("page_mode_absolute", !AppPreferences.preferBodyPageNumbers, palette, style) {
                AppPreferences.updatePreferBodyPageNumbers(false)
            }
            ModeChip("page_mode_body", AppPreferences.preferBodyPageNumbers, palette, style) {
                AppPreferences.updatePreferBodyPageNumbers(true)
            }
        }
    }
    val rangeHint = numbering.validRangeLabel(byBody)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
        val fieldShape = RoundedCornerShape(Space.s8)
        Box(
            Modifier.weight(1f).height(MenuSize.chipHeight).clip(fieldShape)
                .background(palette.fill).border(MenuSize.hairline, palette.border, fieldShape)
                .padding(horizontal = Space.s12),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (input.isEmpty()) BasicText(rangeHint, style = style.copy(color = palette.secondary, fontSize = TextSize.body))
            BasicTextField(
                value = input,
                onValueChange = { input = it; invalid = false },
                singleLine = true,
                textStyle = style.copy(fontSize = TextSize.body),
                cursorBrush = SolidColor(palette.text),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        ModeChip("page_jump_go", false, palette, style) {
            val targetIdx = if (byBody) numbering.resolve(input) else numbering.resolveAbsolute(input)
            if (targetIdx != null && targetIdx in doc.pages.indices) {
                invalid = false
                editor.panels.focus(doc.pages[targetIdx])
                editor.popup = null
            } else {
                invalid = true
            }
        }
    }
    if (invalid) {
        BasicText(text("page_jump_invalid"), Modifier.padding(bottom = Space.s4), style = style.copy(color = palette.secondary, fontSize = TextSize.body))
    }
    Column(Modifier.fillMaxWidth().padding(top = Space.s4), verticalArrangement = Arrangement.spacedBy(Space.s6)) {
        if (doc.bodyStartPage != currentIdx && currentIdx > 0) {
            PopupActionRow(text("set_body_start_here"), palette, style) {
                editor.panels.setBodyStartPage(currentIdx)
                AppPreferences.updatePreferBodyPageNumbers(true)
            }
        }
        if (doc.bodyStartPage != null) {
            PopupActionRow(text("clear_body_start"), palette, style) {
                editor.panels.setBodyStartPage(null)
            }
        }
    }
}

@Composable
private fun NotePaperAndTemplateSection(editor: InkEditor, palette: ToolbarPalette, style: TextStyle) {
    val doc = checkNotNull(editor.session.note)
    editor.revision
    var allPages by remember { mutableStateOf(true) }
    val page = editor.panels.page?.takeIf(doc.pages::contains) ?: doc.pages.first()
    val currentStyle = if (allPages) doc.style else page.style

    BasicText(text("paper_and_template"), Modifier.padding(bottom = Space.s4).semantics { heading() }, style = style.copy(fontWeight = FontWeight.Medium))
    Row(Modifier.padding(vertical = Space.s4), horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
        ModeChip("all_pages", allPages, palette, style) { allPages = true }
        ModeChip("current_page", !allPages, palette, style) { allPages = false }
    }
    BasicText(text("paper_colour"), Modifier.padding(top = Space.s4, bottom = Space.s2), style = style.copy(color = palette.secondary, fontSize = TextSize.body))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s4)) {
        ModeChip("default_choice", currentStyle.pageColor == null, palette, style) {
            editor.panels.setPageStyle(allPages) { it.copy(pageColor = null) }
        }
        INSERT_SPACE_PAPERS.forEach { paper ->
            val chosen = currentStyle.pageColor == paper
            Box(
                Modifier.size(MinTouchTarget).clickable(role = Role.Button) {
                    editor.panels.setPageStyle(allPages) { it.copy(pageColor = paper) }
                },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(ToolbarSize.swatch)
                        .then(if (chosen) Modifier.border(ToolbarSize.swatchRing, palette.text, CircleShape) else Modifier)
                        .padding(Space.s4).clip(CircleShape).background(Color(paper.r, paper.g, paper.b))
                        .border(MenuSize.hairline, palette.border, CircleShape),
                )
            }
        }
    }
    BasicText(text("template_pattern"), Modifier.padding(top = Space.s4, bottom = Space.s2), style = style.copy(color = palette.secondary, fontSize = TextSize.body))
    val activeKey = currentStyle.template ?: PageTemplates.NONE
    Row(Modifier.fillMaxWidth().padding(vertical = Space.s2), horizontalArrangement = Arrangement.spacedBy(Space.s6)) {
        ModeChip("pattern_none", activeKey == PageTemplates.NONE, palette, style) {
            editor.panels.setPageStyle(allPages) { it.copy(template = PageTemplates.NONE) }
        }
        ModeChip("pattern_lines", activeKey == PagePattern.LINES.id, palette, style) {
            editor.panels.setPageStyle(allPages) { it.copy(template = PagePattern.LINES.id) }
        }
    }
    Row(Modifier.fillMaxWidth().padding(vertical = Space.s2), horizontalArrangement = Arrangement.spacedBy(Space.s6)) {
        ModeChip("pattern_dots", activeKey == PagePattern.DOTS.id, palette, style) {
            editor.panels.setPageStyle(allPages) { it.copy(template = PagePattern.DOTS.id) }
        }
        ModeChip("pattern_grid", activeKey == PagePattern.GRID.id, palette, style) {
            editor.panels.setPageStyle(allPages) { it.copy(template = PagePattern.GRID.id) }
        }
    }
    if (activeKey != PageTemplates.NONE) {
        val spacing = (currentStyle.spacing ?: PageStyle.DEFAULT_SPACING).coerceIn(PageStyle.MIN_SPACING, PageStyle.MAX_SPACING)
        WidthSlider("pattern_spacing", spacing, PageStyle.MIN_SPACING..PageStyle.MAX_SPACING, palette, style) { next ->
            editor.panels.setPageStyle(allPages) { it.copy(spacing = next.roundToInt().toDouble()) }
        }
    }
}

@Composable
private fun PdfFilterSection(editor: InkEditor, palette: ToolbarPalette, style: TextStyle) {
    val active = AppPreferences.pdfFilterPreset
    BasicText(text("pdf_color_filter"), Modifier.padding(bottom = Space.s4).semantics { heading() }, style = style.copy(fontWeight = FontWeight.Medium))
    Row(Modifier.fillMaxWidth().padding(vertical = Space.s2), horizontalArrangement = Arrangement.spacedBy(Space.s6)) {
        ModeChip("pdf_filter_none", active == IosPreferencesState.PDF_FILTER_NONE, palette, style) {
            AppPreferences.updatePdfFilterPreset(IosPreferencesState.PDF_FILTER_NONE)
            editor.invalidate?.invoke()
        }
        ModeChip("pdf_filter_invert", active == IosPreferencesState.PDF_FILTER_DARK_INVERT, palette, style) {
            AppPreferences.updatePdfFilterPreset(IosPreferencesState.PDF_FILTER_DARK_INVERT)
            editor.invalidate?.invoke()
        }
        ModeChip("pdf_filter_sepia", active == IosPreferencesState.PDF_FILTER_SEPIA, palette, style) {
            AppPreferences.updatePdfFilterPreset(IosPreferencesState.PDF_FILTER_SEPIA)
            editor.invalidate?.invoke()
        }
    }
}

@Composable
private fun CanvasBackgroundSection(editor: InkEditor, palette: ToolbarPalette, style: TextStyle) {
    val doc = checkNotNull(editor.session.canvas)
    editor.revision
    val bg = doc.background
    BasicText(text("canvas_background"), Modifier.padding(bottom = Space.s4).semantics { heading() }, style = style.copy(fontWeight = FontWeight.Medium))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s4)) {
        ModeChip("default_choice", bg.paperColor == null, palette, style) {
            editor.panels.setCanvasBackground { it.copy(paperColor = null) }
        }
        INSERT_SPACE_PAPERS.forEach { paper ->
            val chosen = bg.paperColor == paper
            Box(
                Modifier.size(MinTouchTarget).clickable(role = Role.Button) {
                    editor.panels.setCanvasBackground { it.copy(paperColor = paper) }
                },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(ToolbarSize.swatch)
                        .then(if (chosen) Modifier.border(ToolbarSize.swatchRing, palette.text, CircleShape) else Modifier)
                        .padding(Space.s4).clip(CircleShape).background(Color(paper.r, paper.g, paper.b))
                        .border(MenuSize.hairline, palette.border, CircleShape),
                )
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(top = Space.s4), horizontalArrangement = Arrangement.spacedBy(Space.s6)) {
        ModeChip("pattern_none", bg.pattern == PagePattern.NONE, palette, style) {
            editor.panels.setCanvasBackground { it.copy(pattern = PagePattern.NONE) }
        }
        ModeChip("pattern_lines", bg.pattern == PagePattern.LINES, palette, style) {
            editor.panels.setCanvasBackground { it.copy(pattern = PagePattern.LINES) }
        }
    }
    Row(Modifier.fillMaxWidth().padding(top = Space.s2), horizontalArrangement = Arrangement.spacedBy(Space.s6)) {
        ModeChip("pattern_dots", bg.pattern == PagePattern.DOTS, palette, style) {
            editor.panels.setCanvasBackground { it.copy(pattern = PagePattern.DOTS) }
        }
        ModeChip("pattern_grid", bg.pattern == PagePattern.GRID, palette, style) {
            editor.panels.setCanvasBackground { it.copy(pattern = PagePattern.GRID) }
        }
    }
    if (bg.pattern != PagePattern.NONE) {
        WidthSlider("pattern_spacing", bg.clampedSpacing, PageStyle.MIN_SPACING..PageStyle.MAX_SPACING, palette, style) { next ->
            editor.panels.setCanvasBackground { it.copy(spacing = next.roundToInt().toDouble()) }
        }
    }
}

@Composable
private fun PopupRule(palette: ToolbarPalette) {
    Box(Modifier.fillMaxWidth().height(MenuSize.hairline).background(palette.border))
}

@Composable
private fun PopupActionRow(label: String, palette: ToolbarPalette, style: TextStyle, onClick: () -> Unit) {
    val shape = RoundedCornerShape(Space.s8)
    Box(
        Modifier.fillMaxWidth().height(MinTouchTarget).clip(shape)
            .background(palette.fill).border(MenuSize.hairline, palette.border, shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = Space.s12),
        contentAlignment = Alignment.CenterStart,
    ) {
        BasicText(label, style = style.copy(fontWeight = FontWeight.Medium))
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
internal fun PercentSlider(
    label: String,
    percent: Double,
    min: Int,
    max: Int,
    palette: ToolbarPalette,
    style: TextStyle,
    unit: String = "%",
    onChange: (Int) -> Unit,
) {
    val shown = percent.roundToInt().coerceIn(min, max)
    val fraction = ((shown - min).toFloat() / (max - min).coerceAtLeast(1)).coerceIn(0f, 1f)
    val latest by rememberUpdatedState(onChange)
    BasicText("$label  $shown$unit", Modifier.padding(top = Space.s8).clearAndSetSemantics {}, style = style)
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
                stateDescription = "$shown$unit"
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
    val shape = RoundedCornerShape(Space.s8)
    Box(
        Modifier.height(MinTouchTarget)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { selected = chosen },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.height(MenuSize.chipHeight).clip(shape)
                .background(if (chosen) palette.selectionBackground else palette.fill)
                .border(MenuSize.hairline, if (chosen) palette.selectionBackground else palette.border, shape)
                .padding(horizontal = Space.s12),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                text(label),
                maxLines = 1,
                style = style.copy(
                    color = if (chosen) palette.selectionForeground else palette.text,
                    fontSize = TextSize.body,
                    fontWeight = FontWeight.Medium,
                ),
            )
        }
    }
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
