package com.xnotes.iosapp

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.graphics.vector.ImageVector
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
import com.xnotes.core.tools.MarkupMode
import com.xnotes.core.tools.Tool
import com.xnotes.core.tools.ToolConfig
import com.xnotes.core.tools.ToolConversions
import com.xnotes.iosapp.audio.AudioFiles
import com.xnotes.iosapp.audio.Recording
import com.xnotes.iosapp.home.FilePicker
import com.xnotes.iosapp.ui.icons.StrokeIcons
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.kio.KFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import platform.UniformTypeIdentifiers.UTTypeAudio
import com.xnotes.iosapp.ui.theme.MenuSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.iosapp.ui.theme.ToolbarPalette
import com.xnotes.iosapp.ui.theme.ToolbarSize
import kotlin.math.roundToInt

/** A tool button: arms the tool, and a second tap on an armed tool with settings opens its popup, as on Android. */
@Composable
internal fun ToolButton(editor: InkEditor, button: ToolbarButton, palette: ToolbarPalette) {
    val tool = checkNotNull(button.tool)
    val popup = ToolPopup.of(tool)
    val focused = LocalWorkspace.current?.let { it.focused.editor === editor } ?: true
    val chosen = focused && when (tool) {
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

/** The ink swatches; tapping the active swatch opens the colour picker, as on Android. */
@Composable
internal fun InkSwatches(editor: InkEditor, palette: ToolbarPalette) {
    val custom = editor.tools.customColor
    val drag = LocalWorkspace.current?.colors
    val bar = LocalBar.current
    ToolSettings.swatches(editor.dark).take(AppPreferences.toolbarColors).forEachIndexed { index, baseInk ->
        val chosen = index == editor.tools.colorIndex
        val shownInk = if (chosen && custom != null) custom else baseInk
        val color = Color(shownInk.r, shownInk.g, shownInk.b)
        val label = text("ink_color") + " ${index + 1}"
        Box {
            Box(
                (if (bar.vertical) Modifier.size(bar.button, ToolbarSize.swatchSlot) else Modifier.size(ToolbarSize.swatchSlot, bar.button))
                    .colorSource(drag, shownInk)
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
                    Modifier.size(bar.swatch)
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
    val width = when (popup) {
        ToolPopup.COLOR, ToolPopup.PEN -> 320.dp
        ToolPopup.SHAPE -> SHAPE_POPUP_WIDTH
        ToolPopup.TEXT_BOX -> 340.dp
        else -> MenuSize.popupWidth
    }
    Popup(
        popupPositionProvider = rememberBesideBar(),
        onDismissRequest = { if (editor.popup == popup) editor.popup = null },
        properties = PopupProperties(focusable = true),
    ) {
        Column(
            Modifier.width(width).heightIn(max = 680.dp)
                .clip(RoundedCornerShape(MenuSize.corner)).background(palette.menu)
                .border(MenuSize.hairline, palette.border, RoundedCornerShape(MenuSize.corner))
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Space.s16, vertical = Space.s8),
        ) {
            val titleKey = when (popup) {
                ToolPopup.COLOR -> "custom_color"
                ToolPopup.IMAGE -> "insert"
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
                ToolPopup.TEXT_BOX -> TextBoxPopupSection(editor, palette)
                ToolPopup.SHAPE -> ShapePopupSection(editor, palette)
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
                ToolPopup.SETTINGS -> Unit // [SettingsButton] opens its own panel.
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
    SwitchRow("pen_shape_snap", editor.tools.shapeSnap, !editor.active && !editor.tools.highlighterStraight, palette, style) {
        editor.tools.setShapeSnap(!editor.tools.shapeSnap)
    }
    SwitchRow("highlighter_straight", editor.tools.highlighterStraight, !editor.active, palette, style) {
        editor.tools.setHighlighterStraight(!editor.tools.highlighterStraight)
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
private fun ImagePopupSection(editor: InkEditor, palette: ToolbarPalette, style: TextStyle) {
    val controller = LocalUIViewController.current
    val scope = rememberCoroutineScope()
    val picker = remember { FilePicker() }
    val recording = Recording.session
    Column(Modifier.fillMaxWidth().padding(vertical = Space.s4)) {
        BasicText(text("insert_group_image"), Modifier.padding(vertical = Space.s4), style = style.copy(color = palette.secondary, fontSize = TextSize.label))
        AudioMenuRow(XnotesIcons.image, text("insert_photo_library"), palette, style) {
            editor.popup = null
            IosImageInserter.presentPhotoPicker(controller) { bytes ->
                if (bytes != null && !IosImageInserter.insert(editor, bytes)) {
                    editor.showNotice(text("insert_image_failed"))
                }
            }
        }
        AudioMenuRow(XnotesIcons.paste, text("insert_paste_image"), palette, style) {
            editor.popup = null
            val bytes = IosImageInserter.clipboardImagePng()
            if (bytes == null) {
                editor.showNotice(text("clipboard_no_image"))
            } else if (!IosImageInserter.insert(editor, bytes)) {
                editor.showNotice(text("insert_image_failed"))
            }
        }
        Box(Modifier.fillMaxWidth().padding(vertical = Space.s6).height(MenuSize.hairline).background(palette.border))
        BasicText(text("insert_group_audio"), Modifier.padding(vertical = Space.s4), style = style.copy(color = palette.secondary, fontSize = TextSize.label))
        AudioMenuRow(
            icon = XnotesIcons.mic,
            label = text("record_audio"),
            palette = palette,
            style = style,
            enabled = recording == null,
            supporting = when {
                recording == null -> null
                recording.owner === editor.audio -> text("recording_in_progress")
                else -> text("recording_other_pane")
            },
        ) {
            editor.popup = null
            editor.audio.startRecording()
        }
        AudioMenuRow(XnotesIcons.music, text("audio_from_file"), palette, style) {
            editor.popup = null
            picker.pick(controller, listOfNotNull(UTTypeAudio)) { paths ->
                val picked = paths.firstOrNull() ?: return@pick
                scope.launch {
                    val attached = withContext(Dispatchers.Default) {
                        AudioFiles.attach(picked, editor.audio.recordingDir).also { runCatching { KFiles.system.delete(picked) } }
                    }
                    if (attached == null) editor.showNotice(text("err_audio_unplayable"))
                    else editor.audio.placeAttached(attached, picked.name.substringBeforeLast('.'))
                }
            }
        }
        AudioMenuRow(XnotesIcons.mic, text("recording_recovery_title"), palette, style) {
            editor.popup = null
            editor.audio.recoveryOpen = true
        }
    }
}

@Composable
private fun ColorPickerPopupSection(editor: InkEditor, palette: ToolbarPalette, style: TextStyle) {
    ColorPicker(editor.tools.ink(editor.dark), editor.dark, palette, style) { color, _ ->
        editor.tools.setCustomColor(color)
        editor.pdfInteraction?.recolorSelected(color)
    }
}

/** The swatches and a slider each for red, green and blue. [onPick] hears every step of a drag, and whether it has settled. */
@Composable
internal fun ColorPicker(shown: Rgba, dark: Boolean, palette: ToolbarPalette, style: TextStyle, onPick: (Rgba, settled: Boolean) -> Unit) {
    var dragged by remember(shown) { mutableStateOf<Rgba?>(null) }
    val current = dragged ?: shown
    Row(Modifier.fillMaxWidth().padding(vertical = Space.s4), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s12)) {
        Box(
            Modifier.size(36.dp).clip(CircleShape)
                .background(Color(current.r, current.g, current.b))
                .border(MenuSize.hairline, palette.border, CircleShape),
        )
        val hex = "#" + listOf(current.r, current.g, current.b).joinToString("") { it.toString(16).padStart(2, '0').uppercase() }
        BasicText(hex, style = style.copy(fontWeight = FontWeight.Medium))
    }
    for (row in ToolSettings.swatches(dark).chunked(6)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s4)) {
            for (ink in row) {
                val chosen = current.r == ink.r && current.g == ink.g && current.b == ink.b
                val color = Color(ink.r, ink.g, ink.b)
                Box(
                    Modifier.size(MinTouchTarget).clickable(role = Role.Button) {
                        onPick(ink, true)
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
    fun change(color: Rgba, settled: Boolean) { dragged = if (settled) null else color; onPick(color, settled) }
    ChannelSlider("R", current.r, palette, style) { r, settled -> change(Rgba(r, current.g, current.b), settled) }
    ChannelSlider("G", current.g, palette, style) { g, settled -> change(Rgba(current.r, g, current.b), settled) }
    ChannelSlider("B", current.b, palette, style) { b, settled -> change(Rgba(current.r, current.g, b), settled) }
}

@Composable
private fun ChannelSlider(label: String, value: Int, palette: ToolbarPalette, style: TextStyle, onChange: (Int, settled: Boolean) -> Unit) {
    val shown = value.coerceIn(0, 255)
    val fraction = shown / 255f
    BasicText("$label  $shown", Modifier.padding(top = Space.s4).clearAndSetSemantics {}, style = style.copy(fontSize = TextSize.body))
    ElasticSliderTrack(
        fraction = fraction,
        trackColor = palette.fill,
        activeColor = palette.text,
        thumbColor = palette.text,
        contentDesc = label,
        stateDesc = shown.toString(),
        rangeInfo = ProgressBarRangeInfo(shown.toFloat(), 0f..255f, 254),
        onSetProgress = { onChange(it.roundToInt().coerceIn(0, 255), true); true },
        onDragFraction = { f -> onChange((f * 255f).roundToInt().coerceIn(0, 255), false) },
        onCommitFraction = { f -> onChange((f * 255f).roundToInt().coerceIn(0, 255), true) },
        modifier = Modifier.fillMaxWidth(),
    )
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
        PAPERS.forEachIndexed { idx, paper ->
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
    val span = (max - min).coerceAtLeast(1)
    val fraction = ((shown - min).toFloat() / span).coerceIn(0f, 1f)
    BasicText("$label  $shown$unit", Modifier.padding(top = Space.s8).clearAndSetSemantics {}, style = style)
    ElasticSliderTrack(
        fraction = fraction,
        trackColor = palette.fill,
        activeColor = palette.text,
        thumbColor = palette.text,
        contentDesc = label,
        stateDesc = "$shown$unit",
        rangeInfo = ProgressBarRangeInfo(shown.toFloat(), min.toFloat()..max.toFloat(), (max - min - 1).coerceAtLeast(0)),
        onSetProgress = { onChange(it.roundToInt().coerceIn(min, max)); true },
        onDragFraction = { f -> onChange((min + f * span).roundToInt().coerceIn(min, max)) },
        modifier = Modifier.fillMaxWidth(),
    )
}

/** Opens under (or over) its anchor, kept [edge] inside the window. */
internal class BelowAnchor(private val edge: Int, private val above: Boolean = false) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize) =
        IntOffset(anchorBounds.left.coerceAtMost(windowSize.width - popupContentSize.width - edge).coerceAtLeast(edge),
            if (above) (anchorBounds.top - popupContentSize.height - edge / 2).coerceAtLeast(edge) else anchorBounds.bottom)
}

@Composable
private fun WidthSlider(label: String, value: Double, range: ClosedFloatingPointRange<Double>, palette: ToolbarPalette, style: TextStyle, onChange: (Double) -> Unit) {
    val step = ToolConversions.WIDTH_STEP
    val number = if (value % 1.0 == 0.0) value.toInt().toString() else value.toString()
    val name = text(label)
    val span = (range.endInclusive - range.start).coerceAtLeast(1e-6)
    val fraction = ((value - range.start) / span).toFloat().coerceIn(0f, 1f)
    BasicText("$name  $number", Modifier.padding(top = Space.s8).clearAndSetSemantics {}, style = style)
    ElasticSliderTrack(
        fraction = fraction,
        trackColor = palette.fill,
        activeColor = palette.text,
        thumbColor = palette.text,
        contentDesc = name,
        stateDesc = number,
        rangeInfo = ProgressBarRangeInfo(
            value.toFloat(),
            range.start.toFloat()..range.endInclusive.toFloat(),
            ((range.endInclusive - range.start) / step).roundToInt() - 1,
        ),
        onSetProgress = { onChange(it.toDouble()); true },
        onDragFraction = { f -> onChange(range.start + f * span) },
        modifier = Modifier.fillMaxWidth(),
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
