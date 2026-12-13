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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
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
import com.xnotes.core.geometry.Pt
import com.xnotes.core.model.PageEdge
import com.xnotes.core.model.PageMargins
import com.xnotes.core.model.PageNumbering
import com.xnotes.core.model.PagePattern
import com.xnotes.core.model.PageStyle
import com.xnotes.core.model.PageTemplates
import com.xnotes.core.model.Rgba
import com.xnotes.core.model.Stroke
import com.xnotes.core.model.TapeMode
import com.xnotes.core.model.TapePattern
import com.xnotes.core.model.resolvedMargins
import com.xnotes.core.model.resolvedPageColor
import com.xnotes.core.pal.NightInk
import com.xnotes.core.pal.Pen
import com.xnotes.core.pal.Renderer
import com.xnotes.core.stroke.Sample
import com.xnotes.core.tools.MarkupMode
import com.xnotes.core.tools.Tool
import com.xnotes.core.tools.ToolConfig
import com.xnotes.core.tools.ToolConversions
import com.xnotes.edit.PagedStrokeCapture
import com.xnotes.iosapp.audio.AudioFiles
import com.xnotes.iosapp.audio.Recording
import com.xnotes.iosapp.home.FilePicker
import com.xnotes.iosapp.ui.icons.StrokeIcons
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.kio.KFiles
import com.xnotes.platform.ios.CgSurfaceFactory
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
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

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
    val iconOverride = if (tool == Tool.PEN) StrokeIcons.forTool(editor.tools.penStyle) else null
    val bar = LocalBar.current
    val ghostIcon = iconOverride ?: button.icon
    GlidePiece(tool.id, ghost = { ToolbarIconGhost(ghostIcon, palette, bar, chosen, enabled = true) }) {
        Box {
            ToolbarIcon(
                button,
                palette,
                chosen = chosen,
                iconOverride = iconOverride,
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
}

/** The ink swatches; tapping the active swatch opens the colour picker, as on Android. */
@Composable
internal fun InkSwatches(editor: InkEditor, palette: ToolbarPalette, dark: Boolean = editor.dark) {
    val custom = editor.tools.customColor
    val drag = LocalWorkspace.current?.colors
    val bar = LocalBar.current
    ToolSettings.swatches(dark).take(AppPreferences.toolbarColors).forEachIndexed { index, baseInk ->
        val chosen = index == editor.tools.colorIndex
        val shownInk = if (chosen && custom != null) custom else baseInk
        val color = Color(shownInk.r, shownInk.g, shownInk.b)
        val label = text("ink_color") + " ${index + 1}"
        GlidePiece("color-$index", ghost = {
            Box(
                if (bar.vertical) Modifier.size(bar.button, ToolbarSize.swatchSlot) else Modifier.size(ToolbarSize.swatchSlot, bar.button),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(bar.swatch)
                        .then(if (chosen) Modifier.border(ToolbarSize.swatchRing, color, CircleShape) else Modifier)
                        .padding(Space.s4).clip(CircleShape).background(color),
                )
            }
        }) {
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
}

@Composable
private fun ToolPopupCard(editor: InkEditor, popup: ToolPopup, palette: ToolbarPalette) {
    val style = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge)
    val width = when (popup) {
        ToolPopup.COLOR, ToolPopup.PEN, ToolPopup.HIGHLIGHTER, ToolPopup.TAPE -> 320.dp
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
                    SwitchRow("caption_scale", editor.tools.eraserScale, !editor.active, palette, style) {
                        editor.tools.setEraserScale(!editor.tools.eraserScale)
                    }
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
    val cfg = editor.tools.config(activePen, editor.dark)
    fun update(change: ToolConfig.() -> ToolConfig) = editor.tools.updateStroke(activePen, change)
    val hasPressure = activePen == Tool.PEN || activePen == Tool.CALLIGRAPHY || activePen == Tool.SPEED || activePen == Tool.TAPER
    val hasGlow = activePen != Tool.DASHED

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
                    editor.popup = ToolPopup.PEN
                }
            }
        }
    }
    StrokePreviewCard(activePen, cfg, editor, palette)
    ToolColourRow(editor, cfg.colorOverride, palette, style) { picked -> update { copy(colorOverride = picked) } }
    WidthSlider("tool_width", cfg.baseWidth, ToolConversions.widthRange(activePen), palette, style) {
        editor.tools.setWidth(activePen, it)
    }
    if (activePen == Tool.DASHED) {
        PercentSlider(text("caption_dash"), cfg.dashLength, 2, 40, palette, style, unit = "") {
            update { copy(dashLength = it.toDouble()) }
        }
        PercentSlider(text("caption_gap"), cfg.dashGap, 2, 40, palette, style, unit = "") {
            update { copy(dashGap = it.toDouble()) }
        }
    }
    PopupRule(palette)
    if (hasPressure) {
        SwitchRow("caption_pressure", cfg.pressureEnabled, !editor.active, palette, style) {
            update { copy(pressureEnabled = !cfg.pressureEnabled) }
        }
        if (cfg.pressureEnabled) {
            PercentSlider(
                label = text("caption_sensitivity"),
                percent = ToolConversions.minFactorToSensitivity(cfg.pressureMinFactor),
                min = 0,
                max = 100,
                palette = palette,
                style = style,
                unit = "",
            ) { update { copy(pressureMinFactor = ToolConversions.sensitivityToMinFactor(it.toDouble())) } }
        }
    }
    if (activePen == Tool.CALLIGRAPHY) {
        PercentSlider(
            label = text("caption_multiplier"),
            percent = ToolConversions.directionStrengthToMultiplier(cfg.directionStrength),
            min = 1,
            max = 5,
            palette = palette,
            style = style,
            unit = "",
        ) { update { copy(directionStrength = ToolConversions.multiplierToDirectionStrength(it.toDouble())) } }
    }
    if (activePen == Tool.SPEED) {
        PercentSlider(
            label = text("caption_thinning"),
            percent = ToolConversions.strengthToSpeed(cfg.speedStrength),
            min = 0,
            max = 100,
            palette = palette,
            style = style,
            unit = "",
        ) { update { copy(speedStrength = ToolConversions.speedToStrength(it.toDouble())) } }
        PercentSlider(
            label = text("caption_smoothing"),
            percent = ToolConversions.blurToSmoothing(cfg.speedSmoothing),
            min = 0,
            max = 100,
            palette = palette,
            style = style,
            unit = "",
        ) { update { copy(speedSmoothing = ToolConversions.smoothingToBlur(it.toDouble())) } }
        PercentSlider(
            label = text("caption_top_speed"),
            percent = ToolConversions.dpPerMsToTopSpeed(cfg.speedTop),
            min = 0,
            max = 100,
            palette = palette,
            style = style,
            unit = "",
        ) { update { copy(speedTop = ToolConversions.topSpeedToDpPerMs(it.toDouble())) } }
    }
    if (activePen == Tool.TAPER) {
        PercentSlider(
            label = text("caption_tip_width"),
            percent = cfg.taperMinFactor * 100.0,
            min = 0,
            max = 100,
            palette = palette,
            style = style,
        ) { update { copy(taperMinFactor = it / 100.0) } }
    }
    SwitchRow("caption_stabilization", cfg.stabilize, !editor.active, palette, style) {
        update { copy(stabilize = !cfg.stabilize) }
    }
    if (cfg.stabilize) {
        PercentSlider(
            label = text("caption_strength"),
            percent = ToolConversions.trailToStrength(cfg.stabilizeTrail),
            min = 0,
            max = 100,
            palette = palette,
            style = style,
            unit = "",
        ) { update { copy(stabilizeTrail = ToolConversions.strengthToTrail(it.toDouble())) } }
        PercentSlider(
            label = text("caption_crossover"),
            percent = ToolConversions.dpPerSToCrossover(cfg.stabilizeCrossover),
            min = 0,
            max = 100,
            palette = palette,
            style = style,
            unit = "",
        ) { update { copy(stabilizeCrossover = ToolConversions.crossoverToDpPerS(it.toDouble())) } }
    }
    PopupRule(palette)
    SwitchRow("pen_shape_snap", editor.tools.shapeSnap, !editor.active, palette, style) {
        editor.tools.setShapeSnap(!editor.tools.shapeSnap)
    }
    if (!(hasGlow && cfg.neon)) {
        SwitchRow("pen_opacity_toggle", cfg.opacityEnabled, !editor.active, palette, style) {
            update { copy(opacityEnabled = !cfg.opacityEnabled) }
        }
        if (cfg.opacityEnabled) {
            PercentSlider(
                label = text("pen_opacity"),
                percent = cfg.opacity * 100.0,
                min = (ToolConfig.OPACITY_MIN * 100.0).roundToInt(),
                max = 100,
                palette = palette,
                style = style,
            ) { update { copy(opacity = it / 100.0) } }
        }
    }
    if (hasGlow) {
        SwitchRow("pen_neon", cfg.neon, !editor.active, palette, style) {
            update { copy(neon = !cfg.neon) }
        }
        if (cfg.neon) {
            PercentSlider(
                label = text("caption_glow_intensity"),
                percent = ToolConversions.neonStrengthToIntensity(cfg.neonStrength),
                min = 0,
                max = 100,
                palette = palette,
                style = style,
                unit = "",
            ) { update { copy(neonStrength = ToolConversions.intensityToNeonStrength(it.toDouble())) } }
        }
    }
    SwitchRow("caption_scale", cfg.scale, !editor.active, palette, style) {
        update { copy(scale = !cfg.scale) }
    }
}

@Composable
private fun HighlighterPopupSection(editor: InkEditor, palette: ToolbarPalette, style: TextStyle) {
    val cfg = editor.tools.config(Tool.HIGHLIGHTER, editor.dark)
    fun update(change: ToolConfig.() -> ToolConfig) = editor.tools.updateStroke(Tool.HIGHLIGHTER, change)
    StrokePreviewCard(Tool.HIGHLIGHTER, cfg, editor, palette)
    ToolColourRow(editor, cfg.colorOverride, palette, style) { picked -> update { copy(colorOverride = picked) } }
    WidthSlider("tool_width", cfg.baseWidth, ToolConversions.widthRange(Tool.HIGHLIGHTER), palette, style) {
        editor.tools.setWidth(Tool.HIGHLIGHTER, it)
    }
    PercentSlider(
        label = text("markup_intensity"),
        percent = cfg.highlighterAlpha * 100.0,
        min = 10,
        max = 100,
        palette = palette,
        style = style,
    ) { update { copy(highlighterAlpha = it / 100.0) } }
    PopupRule(palette)
    SwitchRow("highlighter_straight", cfg.straightLine, !editor.active, palette, style) {
        update { copy(straightLine = !cfg.straightLine) }
    }
    if (!cfg.straightLine) {
        SwitchRow("caption_stabilization", cfg.stabilize, !editor.active, palette, style) {
            update { copy(stabilize = !cfg.stabilize) }
        }
        if (cfg.stabilize) {
            PercentSlider(
                label = text("caption_strength"),
                percent = ToolConversions.trailToStrength(cfg.stabilizeTrail),
                min = 0,
                max = 100,
                palette = palette,
                style = style,
                unit = "",
            ) { update { copy(stabilizeTrail = ToolConversions.strengthToTrail(it.toDouble())) } }
            PercentSlider(
                label = text("caption_crossover"),
                percent = ToolConversions.dpPerSToCrossover(cfg.stabilizeCrossover),
                min = 0,
                max = 100,
                palette = palette,
                style = style,
                unit = "",
            ) { update { copy(stabilizeCrossover = ToolConversions.crossoverToDpPerS(it.toDouble())) } }
        }
        SwitchRow("pen_shape_snap", editor.tools.shapeSnap, !editor.active, palette, style) {
            editor.tools.setShapeSnap(!editor.tools.shapeSnap)
        }
    }
    PopupRule(palette)
    SwitchRow("caption_inverse", cfg.highlighterInverse, !editor.active, palette, style) {
        update { copy(highlighterInverse = !cfg.highlighterInverse) }
    }
    SwitchRow("caption_scale", cfg.scale, !editor.active, palette, style) {
        update { copy(scale = !cfg.scale) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ToolColourRow(
    editor: InkEditor,
    chosen: Rgba?,
    palette: ToolbarPalette,
    style: TextStyle,
    onPick: (Rgba?) -> Unit,
) {
    BasicText(text("caption_colour"), Modifier.padding(top = Space.s6, bottom = Space.s2), style = style.copy(color = palette.secondary, fontSize = TextSize.body))
    FlowRow(Modifier.fillMaxWidth(), itemVerticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.padding(end = Space.s6)) {
            ModeChip("default_choice", chosen == null, palette, style) { onPick(null) }
        }
        SwatchDots(editor, chosen, palette) { onPick(it) }
    }
}

@Composable
private fun StrokePreviewCard(tool: Tool, config: ToolConfig, editor: InkEditor, palette: ToolbarPalette) {
    val density = LocalDensity.current.density
    val paper = remember(editor.dark, editor.panels.page, editor.revision) {
        editor.session.canvas?.background?.paperColor
            ?: editor.session.note?.let { doc ->
                val page = editor.panels.page ?: doc.pages.firstOrNull()
                val isPdf = page?.pdfPage != null
                page?.resolvedPageColor(doc, if (editor.dark && !isPdf) black else white)
            }
            ?: if (editor.dark) black else white
    }
    val zoom = remember(editor.zoomPercent) { editor.dropSpace?.zoom ?: 1.0 }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val shape = RoundedCornerShape(Space.s8)
    Box(
        Modifier
            .fillMaxWidth()
            .padding(vertical = Space.s6)
            .height(56.dp)
            .clip(shape)
            .background(Color(paper.r, paper.g, paper.b))
            .border(MenuSize.hairline, palette.border, shape)
            .onSizeChanged { size = it },
    ) {
        if (size.width > 0 && size.height > 0) {
            val image = remember(tool, config, paper, zoom, size, density, editor.dark) {
                StrokePreviewRender.render(tool, config, paper, zoom, size.width, size.height, density.toDouble(), editor.dark)
            }
            Image(image, text("stroke_preview"), Modifier.fillMaxSize())
        }
    }
}

private object StrokePreviewRender {
    private const val POINTS = 120
    private const val FIT = 0.55
    private const val FAINTEST = 1.5
    private const val SLOW = 0.05
    private const val FAST = 0.7

    fun render(tool: Tool, config: ToolConfig, paper: Rgba, zoom: Double, w: Int, h: Int, density: Double, dark: Boolean): ImageBitmap {
        val surface = CgSurfaceFactory.create(w, h)
        try {
            surface.fill(paper)
            val r = surface.renderer(nightInk = NightInk.enabled(dark, paper))
            val natural = if (config.scale && zoom.isFinite() && zoom > 0.0) zoom else 1.0
            val width = config.baseWidth.coerceAtLeast(0.1)
            val s = min(max(natural, FAINTEST / width), FIT * h / width)
            r.scale(s, s)
            val cw = w / s
            val ch = h / s
            val dp = density / s
            val straight = tool == Tool.HIGHLIGHTER && config.straightLine
            if (tool == Tool.HIGHLIGHTER) paintWords(r, cw, ch, dp, paper)
            val stroke = Stroke(
                tool,
                config.copy(scale = true),
                samples(tool, config.baseWidth, cw, ch, dp, straight).toMutableList(),
                speedScale = 1.0 / dp,
                straight = straight,
                smoothScale = PagedStrokeCapture.smoothScaleFor(s),
            )
            stroke.paint(r)
            return surface.image().bitmap()
        } finally {
            surface.recycle()
        }
    }

    private fun samples(tool: Tool, width: Double, cw: Double, ch: Double, dp: Double, straight: Boolean): List<Sample> {
        val pad = (16 * dp + width / 2).coerceAtMost(cw * 0.25)
        val left = pad
        val right = cw - pad
        val cy = ch / 2
        if (straight) return listOf(Sample(left, cy, 1.0, 0.0), Sample(right, cy, 1.0, 300.0))
        val room = (ch / 2 - width / 2 - 5 * dp).coerceAtLeast(0.0)
        val amp = if (tool == Tool.HIGHLIGHTER) min(room, 1.5 * dp) else min(room, ch * 0.27)
        val turns = if (tool == Tool.SPEED) 2.2 else 1.2
        val lightest = if (tool == Tool.SPEED) 0.55 else 0.2
        val out = ArrayList<Sample>(POINTS)
        var t = 0.0
        var px = 0.0
        var py = 0.0
        for (i in 0 until POINTS) {
            val u = i / (POINTS - 1.0)
            val x = left + u * (right - left)
            val phase = 2 * PI * turns * u
            val y = cy + amp * cos(phase) * (1 - 0.2 * u)
            if (i > 0) {
                val speed = SLOW + (FAST - SLOW) * abs(sin(phase)).pow(3)
                t += hypot(x - px, y - py) / dp / speed
            }
            val pressure = lightest + (1 - lightest) * (0.5 - 0.5 * cos(2 * PI * u)).pow(0.7)
            out += Sample(x, y, pressure, t)
            px = x
            py = y
        }
        return out
    }

    private fun paintWords(r: Renderer, cw: Double, ch: Double, dp: Double, paper: Rgba) {
        val ink = (if (paper.luminance() > 0.5) Rgba(0, 0, 0) else Rgba(255, 255, 255)).withAlpha(190)
        val shares = doubleArrayOf(0.16, 0.26, 0.10, 0.22, 0.14)
        val pad = 22 * dp
        val gap = 7 * dp
        val usable = cw - 2 * pad - gap * (shares.size - 1)
        var x = pad
        for (share in shares) {
            val len = usable * share / shares.sum()
            r.strokePolyline(listOf(Pt(x, ch / 2), Pt(x + len, ch / 2)), Pen(ink, 2.5 * dp, cosmetic = false))
            x += len + gap
        }
    }
}

@Composable
private fun TapePopupSection(editor: InkEditor, palette: ToolbarPalette, style: TextStyle) {
    Row(Modifier.fillMaxWidth().padding(vertical = Space.s4), horizontalArrangement = Arrangement.spacedBy(Space.s6)) {
        ModeChip("tape_straight", editor.tools.tapeMode == TapeMode.STRAIGHT, palette, style) { editor.tools.setTapeMode(TapeMode.STRAIGHT) }
        ModeChip("tape_rect", editor.tools.tapeMode == TapeMode.RECTANGLE, palette, style) { editor.tools.setTapeMode(TapeMode.RECTANGLE) }
        ModeChip("tape_freehand", editor.tools.tapeMode == TapeMode.FREEHAND, palette, style) { editor.tools.setTapeMode(TapeMode.FREEHAND) }
    }
    ToolColourRow(editor, editor.tools.tapeColorOverride, palette, style) { editor.tools.setTapeColorOverride(it) }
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
        SwitchRow("caption_scale", editor.tools.tapeScale, !editor.active, palette, style) {
            editor.tools.setTapeScale(!editor.tools.tapeScale)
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
    Box(Modifier.fillMaxWidth().padding(vertical = Space.s6).height(MenuSize.hairline).background(palette.border))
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
    Row(Modifier.fillMaxWidth().padding(top = Space.s8).clearAndSetSemantics {}, horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        BasicText(label, style = style)
        BasicText("$shown$unit", style = style.copy(fontSize = TextSize.body, fontWeight = FontWeight.Medium))
    }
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
    Row(Modifier.fillMaxWidth().padding(top = Space.s8).clearAndSetSemantics {}, horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        BasicText(name, style = style)
        BasicText(number, style = style.copy(fontSize = TextSize.body, fontWeight = FontWeight.Medium))
    }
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
