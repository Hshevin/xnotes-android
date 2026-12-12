package com.xnotes.iosapp

import com.xnotes.core.model.BoxDefaults
import com.xnotes.core.model.BoxStyle
import com.xnotes.core.model.Rgba
import com.xnotes.core.model.TapeMode
import com.xnotes.core.model.TapePattern
import com.xnotes.core.pal.FontFace
import com.xnotes.core.shapes.ConnectorPresets
import com.xnotes.core.shapes.Head
import com.xnotes.core.shapes.ShapePresets
import com.xnotes.core.stroke.Stabilizer
import com.xnotes.core.stroke.StrokeEngine
import com.xnotes.core.text.TableBorders
import com.xnotes.core.text.TableDefaults
import com.xnotes.core.text.TableStyle
import com.xnotes.core.tools.EraseMode
import com.xnotes.core.tools.InkPalette
import com.xnotes.core.tools.MarkupMode
import com.xnotes.core.tools.ShapeConfig
import com.xnotes.core.tools.Tool
import com.xnotes.core.tools.ToolConfig
import com.xnotes.core.tools.ToolConversions
import com.xnotes.core.tools.ToolDefaults
import platform.Foundation.NSUserDefaults

/** What a tool's popup or the settings popup holds open, so the Pencil's palette gesture can open one too. */
internal enum class ToolPopup(val tool: Tool?) {
    PEN(Tool.PEN),
    HIGHLIGHTER(Tool.HIGHLIGHTER),
    ERASER(Tool.ERASER),
    SELECT(Tool.SELECT),
    SHAPE(Tool.SHAPE),
    TAPE(Tool.TAPE),
    IMAGE(Tool.IMAGE),
    TEXT_BOX(Tool.TEXT_BOX),
    MARKUP(Tool.MARKUP),
    INSERT_SPACE(Tool.INSERT_SPACE),
    MAP(Tool.MAP),
    COLOR(null),
    SETTINGS(null);

    companion object {
        fun of(tool: Tool): ToolPopup? = when {
            tool in PEN_STYLES -> PEN
            else -> entries.firstOrNull { it.tool == tool }
        }
    }
}

internal val PEN_STYLES: List<Tool> = listOf(Tool.PEN, Tool.DASHED, Tool.CALLIGRAPHY, Tool.SPEED, Tool.TAPER)
internal val STROKE_TOOLS: List<Tool> = PEN_STYLES + Tool.HIGHLIGHTER

/** Ink colour and per-tool configs and modes, kept across launches; the swatches follow the Android set for the theme. */
internal class ToolSettings(store: NSUserDefaults = NSUserDefaults.standardUserDefaults) : KeptSettings(store) {
    private fun color(key: String) = keep<Rgba?>(key, null, { stringForKey(it)?.toIntOrNull()?.let(Rgba::fromArgb) }) { k, v ->
        if (v == null) removeObjectForKey(k) else setObject(v.toArgb().toString(), k)
    }

    var colorIndex by integer(COLOR_KEY, 0) { it.coerceIn(InkPalette.light.indices) }; private set
    var customColor by color(CUSTOM_COLOR_KEY); private set
    var penStyle by keep(PEN_STYLE_KEY, Tool.PEN, { Tool.fromId(stringForKey(it))?.takeIf { it in PEN_STYLES } }) { k, v -> setObject(v.id, k) }; private set
    var shapeSnap by flag(SHAPE_SNAP_KEY, true); private set
    var area by flag(AREA_KEY); private set
    var eraserScale by flag(ERASER_SCALE_KEY, true); private set
    var eraserAutoReturn by flag(ERASER_AUTO_RETURN_KEY); private set
    var selectAutoReturn by flag(SELECT_AUTO_RETURN_KEY); private set
    var scribbleErase by flag(SCRIBBLE_ERASE_KEY, true); private set
    var boxDefaults by keep(BOX_KEY, BoxDefaults(), { dictionaryForKey(it)?.let(::readBox) }) { k, v -> setObject(writeBox(v), k) }; private set
    var tableDefaults by keep(TABLE_KEY, TableDefaults(), { dictionaryForKey(it)?.let(::readTable) }) { k, v -> setObject(writeTable(v), k) }; private set
    val codeLanguages: List<String> get() = com.xnotes.iosapp.codeLanguages
    var codeLanguage by choice(CODE_KEY, "plain", codeLanguages); private set
    var eraseMarkups by flag(ERASE_MARKUPS_KEY, true); private set
    var markupMode by keep(MARKUP_MODE_KEY, MarkupMode.HIGHLIGHT, { MarkupMode.fromId(stringForKey(it)) }) { k, v -> setObject(v.id, k) }; private set
    var markupIntensity by number(MARKUP_INTENSITY_KEY, ToolConfig.DEFAULT_MARKUP_INTENSITY) { it.coerceIn(ToolConfig.MARKUP_INTENSITY_MIN, 1.0) }; private set
    var insertSpaceColor by color(INSERT_SPACE_COLOR_KEY); private set
    var shapeConfig by keep(SHAPE_KEY, ShapeConfig(), { dictionaryForKey(it)?.let(::readShape) }) { k, v -> setObject(writeShape(v), k) }; private set
    var tapeMode by keep(TAPE_MODE_KEY, TapeMode.fromId(null), { TapeMode.fromId(stringForKey(it)) }) { k, v -> setObject(v.id, k) }; private set
    var tapePattern by keep(TAPE_PATTERN_KEY, ToolDefaults.configFor(Tool.TAPE).tapePattern, { stringForKey(it)?.let(TapePattern::fromId) }) { k, v -> setObject(v.id, k) }; private set
    var tapeScale by flag(TAPE_SCALE_KEY, true); private set
    var tapeColorOverride by color(TAPE_COLOR_OVERRIDE_KEY); private set

    private val strokes = STROKE_TOOLS.associateWith { tool ->
        keep(
            strokeKey(tool),
            ToolDefaults.configFor(tool),
            { key -> dictionaryForKey(key)?.let { readStroke(tool, it) } ?: readLegacyStroke(tool) },
        ) { k, v -> setObject(writeStroke(tool, v), k) }
    }

    private val widths = NON_STROKE_WIDTH_TOOLS.associateWith { tool ->
        number(widthKey(tool), ToolDefaults.configFor(tool).baseWidth) { ToolConversions.snapWidth(tool, it) }
    }

    val neon: Boolean get() = strokeConfig(penStyle).neon
    val opacityEnabled: Boolean get() = strokeConfig(penStyle).opacityEnabled
    val opacity: Double get() = strokeConfig(penStyle).opacity
    val stabilize: Boolean get() = strokeConfig(penStyle).stabilize
    val highlighterStraight: Boolean get() = strokeConfig(Tool.HIGHLIGHTER).straightLine
    val highlighterAlpha: Double get() = strokeConfig(Tool.HIGHLIGHTER).highlighterAlpha

    fun strokeConfig(tool: Tool): ToolConfig = strokes[tool]?.value ?: ToolDefaults.configFor(tool)
    fun setStrokeConfig(tool: Tool, next: ToolConfig) {
        strokes[tool]?.value = sanitizeStroke(tool, next)
    }
    fun updateStroke(tool: Tool, change: ToolConfig.() -> ToolConfig) = setStrokeConfig(tool, strokeConfig(tool).change())

    fun pickColor(index: Int) {
        colorIndex = index.coerceIn(InkPalette.light.indices)
        customColor = null
    }

    fun setCustomColor(color: Rgba) { customColor = color.withAlpha(255) }
    fun ink(dark: Boolean): Rgba = customColor ?: swatches(dark)[colorIndex]
    fun width(tool: Tool): Double = strokes[tool]?.value?.baseWidth ?: widths[tool]?.value ?: ToolDefaults.configFor(tool).baseWidth
    fun setWidth(tool: Tool, value: Double) {
        val snapped = ToolConversions.snapWidth(tool, value)
        val stroke = strokes[tool]
        if (stroke != null) stroke.value = sanitizeStroke(tool, stroke.value.copy(baseWidth = snapped))
        else widths[tool]?.value = snapped
    }
    fun setPenStyle(style: Tool) { if (style in PEN_STYLES) penStyle = style }
    fun setNeon(on: Boolean) = updateStroke(penStyle) { copy(neon = on) }
    fun setOpacityEnabled(on: Boolean) = updateStroke(penStyle) { copy(opacityEnabled = on) }
    fun setOpacity(value: Double) = updateStroke(penStyle) { copy(opacity = value.coerceIn(ToolConfig.OPACITY_MIN, 1.0)) }
    fun setStabilize(on: Boolean) = updateStroke(penStyle) { copy(stabilize = on) }
    fun setShapeSnap(on: Boolean) { shapeSnap = on }
    fun setHighlighterStraight(on: Boolean) = updateStroke(Tool.HIGHLIGHTER) { copy(straightLine = on) }
    fun setHighlighterAlpha(value: Double) = updateStroke(Tool.HIGHLIGHTER) { copy(highlighterAlpha = value.coerceIn(0.10, 1.0)) }
    fun setArea(on: Boolean) { area = on }
    fun setEraserScale(on: Boolean) { eraserScale = on }
    fun setEraserAutoReturn(on: Boolean) { eraserAutoReturn = on }
    fun setSelectAutoReturn(on: Boolean) { selectAutoReturn = on }
    fun setScribbleErase(on: Boolean) { scribbleErase = on }
    fun setBoxDefaults(next: BoxDefaults) { boxDefaults = readBox(writeBox(next)) }
    fun setTableDefaults(next: TableDefaults) { tableDefaults = readTable(writeTable(next)) }
    fun setCodeLanguage(token: String) { codeLanguage = token.takeIf { it in codeLanguages } ?: "plain" }
    fun setEraseMarkups(on: Boolean) { eraseMarkups = on }
    fun setMarkupMode(mode: MarkupMode) { markupMode = mode }
    fun setMarkupIntensity(value: Double) { markupIntensity = value.coerceIn(ToolConfig.MARKUP_INTENSITY_MIN, 1.0) }
    fun setInsertSpaceColor(color: Rgba?) { insertSpaceColor = color }
    fun setShape(next: ShapeConfig) { shapeConfig = next }
    fun canSnap(tool: Tool) = shapeSnap && (tool in PEN_STYLES || tool == Tool.HIGHLIGHTER && !highlighterStraight)
    fun setTapeMode(mode: TapeMode) { tapeMode = mode }
    fun setTapePattern(pattern: TapePattern) { tapePattern = pattern }
    fun setTapeScale(on: Boolean) { tapeScale = on }
    fun setTapeColorOverride(color: Rgba?) { tapeColorOverride = color?.withAlpha(255) }

    fun config(tool: Tool, dark: Boolean): ToolConfig = when (tool) {
        in STROKE_TOOLS -> {
            val stored = strokeConfig(tool)
            stored.copy(rgba = stored.colorOverride ?: ink(dark))
        }
        Tool.ERASER -> ToolDefaults.configFor(Tool.ERASER).copy(
            baseWidth = width(Tool.ERASER),
            eraseMode = if (area) EraseMode.AREA else EraseMode.STROKE,
            switchBackAfterErase = eraserAutoReturn,
            scale = eraserScale,
            scribbleErase = scribbleErase,
            eraseMarkups = eraseMarkups,
        )
        Tool.SELECT -> ToolDefaults.configFor(Tool.SELECT).copy(switchBackAfterSelect = selectAutoReturn)
        Tool.MARKUP -> ToolDefaults.configFor(Tool.MARKUP).copy(rgba = ink(dark), markupMode = markupMode, markupIntensity = markupIntensity)
        Tool.TAPE -> ToolDefaults.configFor(Tool.TAPE).copy(
            baseWidth = width(Tool.TAPE),
            rgba = tapeColorOverride ?: ink(dark),
            colorOverride = tapeColorOverride,
            scale = tapeScale,
            tapeMode = tapeMode,
            tapePattern = tapePattern,
        )
        Tool.INSERT_SPACE -> ToolDefaults.configFor(Tool.INSERT_SPACE).copy(colorOverride = insertSpaceColor)
        else -> ToolDefaults.configFor(tool)
    }

    companion object {
        /** As many swatches as the bar shows until told otherwise, as on Android. */
        const val SWATCHES = 5
        val SPEED_TOP_RANGE = (StrokeEngine.SPEED_HI / 3.0)..(StrokeEngine.SPEED_HI * 3.0)
        val STABILIZE_TRAIL_RANGE = 0.0..24.0
        val STABILIZE_CROSSOVER_RANGE = (Stabilizer.DEFAULT_CROSSOVER / 3.0)..(Stabilizer.DEFAULT_CROSSOVER * 3.0)

        private val NON_STROKE_WIDTH_TOOLS = listOf(Tool.ERASER, Tool.TAPE)
        private const val COLOR_KEY = "activeColor"
        private const val CUSTOM_COLOR_KEY = "customInkColor"
        private const val PEN_STYLE_KEY = "penStyle"
        private const val LEGACY_NEON_KEY = "penNeon"
        private const val LEGACY_OPACITY_ENABLED_KEY = "penOpacityEnabled"
        private const val LEGACY_OPACITY_KEY = "penOpacity"
        private const val LEGACY_STABILIZE_KEY = "penStabilize"
        private const val SHAPE_SNAP_KEY = "penShapeSnap"
        private const val LEGACY_HIGHLIGHTER_STRAIGHT_KEY = "highlighterStraight"
        private const val LEGACY_HIGHLIGHTER_ALPHA_KEY = "highlighterAlpha"
        private const val AREA_KEY = "areaEraser"
        private const val ERASER_SCALE_KEY = "eraserScale"
        private const val ERASER_AUTO_RETURN_KEY = "eraserAutoReturn"
        private const val SELECT_AUTO_RETURN_KEY = "selectAutoReturn"
        private const val SCRIBBLE_ERASE_KEY = "scribbleErase"
        private const val BOX_KEY = "textBoxDefaults"
        private const val TABLE_KEY = "tableDefaults"
        private const val CODE_KEY = "lastCodeLanguage"
        private const val ERASE_MARKUPS_KEY = "eraseMarkups"
        private const val MARKUP_MODE_KEY = "markupMode"
        private const val MARKUP_INTENSITY_KEY = "markupIntensity"
        private const val INSERT_SPACE_COLOR_KEY = "insertSpaceColor"
        private const val SHAPE_KEY = "shapeStyle"
        private const val TAPE_MODE_KEY = "tapeMode"
        private const val TAPE_PATTERN_KEY = "tapePattern"
        private const val TAPE_SCALE_KEY = "tapeScale"
        private const val TAPE_COLOR_OVERRIDE_KEY = "tapeColorOverride"
        private fun widthKey(tool: Tool) = "width." + tool.id
        private fun strokeKey(tool: Tool) = "tool." + tool.id

        // Property lists hand Booleans back as numbers, so they are kept as numbers.
        private fun Boolean.toInt() = if (this) 1 else 0

        private fun Map<Any?, *>.number(key: String, default: Double) =
            (get(key) as? Number)?.toDouble()?.takeIf { it.isFinite() } ?: default
        private fun Map<Any?, *>.flag(key: String, default: Boolean) =
            (get(key) as? Number)?.let { it.toInt() != 0 } ?: default
        private fun Map<Any?, *>.color(key: String) = (get(key) as? String)?.toIntOrNull()?.let(Rgba::fromArgb)

        internal fun sanitizeStroke(tool: Tool, c: ToolConfig): ToolConfig {
            val d = ToolDefaults.configFor(tool)
            val hasPressure = tool == Tool.PEN || tool == Tool.CALLIGRAPHY || tool == Tool.SPEED || tool == Tool.TAPER
            val hasGlow = tool in PEN_STYLES && tool != Tool.DASHED
            return d.copy(
                baseWidth = ToolConversions.snapWidth(tool, c.baseWidth),
                pressureEnabled = if (hasPressure) c.pressureEnabled else false,
                pressureMinFactor = if (hasPressure) c.pressureMinFactor.coerceIn(0.1, 1.0) else 1.0,
                directionStrength = if (tool == Tool.CALLIGRAPHY) c.directionStrength.coerceIn(0.0, 0.95) else 0.0,
                speedStrength = if (tool == Tool.SPEED) c.speedStrength.coerceIn(0.0, 0.92) else 0.0,
                speedSmoothing = if (tool == Tool.SPEED) c.speedSmoothing.coerceIn(0.0, 1.0) else d.speedSmoothing,
                speedTop = if (tool == Tool.SPEED) c.speedTop.coerceIn(SPEED_TOP_RANGE) else d.speedTop,
                taperEnabled = tool == Tool.TAPER,
                taperMinFactor = if (tool == Tool.TAPER) c.taperMinFactor.coerceIn(0.0, 1.0) else d.taperMinFactor,
                neon = if (hasGlow) c.neon else false,
                neonStrength = if (hasGlow) c.neonStrength.coerceIn(0.0, 1.0) else d.neonStrength,
                dashLength = if (tool == Tool.DASHED) c.dashLength.coerceIn(2.0, 40.0) else d.dashLength,
                dashGap = if (tool == Tool.DASHED) c.dashGap.coerceIn(2.0, 40.0) else d.dashGap,
                straightLine = if (tool == Tool.HIGHLIGHTER) c.straightLine else false,
                scale = c.scale,
                highlighterAlpha = if (tool == Tool.HIGHLIGHTER) c.highlighterAlpha.coerceIn(0.10, 1.0) else d.highlighterAlpha,
                highlighterInverse = if (tool == Tool.HIGHLIGHTER) c.highlighterInverse else false,
                colorOverride = c.colorOverride?.withAlpha(255),
                stabilize = c.stabilize,
                stabilizeTrail = c.stabilizeTrail.coerceIn(STABILIZE_TRAIL_RANGE),
                stabilizeCrossover = c.stabilizeCrossover.coerceIn(STABILIZE_CROSSOVER_RANGE),
                opacityEnabled = if (tool != Tool.HIGHLIGHTER) c.opacityEnabled else false,
                opacity = if (tool != Tool.HIGHLIGHTER) c.opacity.coerceIn(ToolConfig.OPACITY_MIN, 1.0) else d.opacity,
            )
        }

        private fun writeStroke(tool: Tool, raw: ToolConfig): Map<Any?, *> {
            val c = sanitizeStroke(tool, raw)
            return buildMap {
                put("baseWidth", c.baseWidth)
                put("pressureEnabled", c.pressureEnabled.toInt())
                put("pressureMinFactor", c.pressureMinFactor)
                put("directionStrength", c.directionStrength)
                put("speedStrength", c.speedStrength)
                put("speedSmoothing", c.speedSmoothing)
                put("speedTop", c.speedTop)
                put("taperMinFactor", c.taperMinFactor)
                put("neon", c.neon.toInt())
                put("neonStrength", c.neonStrength)
                put("dashLength", c.dashLength)
                put("dashGap", c.dashGap)
                put("straightLine", c.straightLine.toInt())
                put("scale", c.scale.toInt())
                put("highlighterAlpha", c.highlighterAlpha)
                put("highlighterInverse", c.highlighterInverse.toInt())
                put("stabilize", c.stabilize.toInt())
                put("stabilizeTrail", c.stabilizeTrail)
                put("stabilizeCrossover", c.stabilizeCrossover)
                put("opacityEnabled", c.opacityEnabled.toInt())
                put("opacity", c.opacity)
                c.colorOverride?.let { put("colorOverride", it.toArgb().toString()) }
            }
        }

        private fun readStroke(tool: Tool, saved: Map<Any?, *>): ToolConfig {
            val d = ToolDefaults.configFor(tool)
            return sanitizeStroke(
                tool,
                d.copy(
                    baseWidth = saved.number("baseWidth", d.baseWidth),
                    pressureEnabled = saved.flag("pressureEnabled", d.pressureEnabled),
                    pressureMinFactor = saved.number("pressureMinFactor", d.pressureMinFactor),
                    directionStrength = saved.number("directionStrength", d.directionStrength),
                    speedStrength = saved.number("speedStrength", d.speedStrength),
                    speedSmoothing = saved.number("speedSmoothing", d.speedSmoothing),
                    speedTop = saved.number("speedTop", d.speedTop),
                    taperMinFactor = saved.number("taperMinFactor", d.taperMinFactor),
                    neon = saved.flag("neon", d.neon),
                    neonStrength = saved.number("neonStrength", d.neonStrength),
                    dashLength = saved.number("dashLength", d.dashLength),
                    dashGap = saved.number("dashGap", d.dashGap),
                    straightLine = saved.flag("straightLine", d.straightLine),
                    scale = saved.flag("scale", d.scale),
                    highlighterAlpha = saved.number("highlighterAlpha", d.highlighterAlpha),
                    highlighterInverse = saved.flag("highlighterInverse", d.highlighterInverse),
                    stabilize = saved.flag("stabilize", d.stabilize),
                    stabilizeTrail = saved.number("stabilizeTrail", d.stabilizeTrail),
                    stabilizeCrossover = saved.number("stabilizeCrossover", d.stabilizeCrossover),
                    opacityEnabled = saved.flag("opacityEnabled", d.opacityEnabled),
                    opacity = saved.number("opacity", d.opacity),
                    colorOverride = saved.color("colorOverride"),
                ),
            )
        }

        /** One-way read fallback for installs that saved the older shared pen/highlighter keys. */
        private fun NSUserDefaults.readLegacyStroke(tool: Tool): ToolConfig? {
            val d = ToolDefaults.configFor(tool)
            val widthKey = widthKey(tool)
            val hasWidth = objectForKey(widthKey) != null
            if (tool == Tool.HIGHLIGHTER) {
                val hasStraight = objectForKey(LEGACY_HIGHLIGHTER_STRAIGHT_KEY) != null
                val hasAlpha = objectForKey(LEGACY_HIGHLIGHTER_ALPHA_KEY) != null
                if (!hasWidth && !hasStraight && !hasAlpha) return null
                return sanitizeStroke(
                    tool,
                    d.copy(
                        baseWidth = if (hasWidth) doubleForKey(widthKey) else d.baseWidth,
                        straightLine = if (hasStraight) boolForKey(LEGACY_HIGHLIGHTER_STRAIGHT_KEY) else d.straightLine,
                        highlighterAlpha = if (hasAlpha) doubleForKey(LEGACY_HIGHLIGHTER_ALPHA_KEY) else d.highlighterAlpha,
                    ),
                )
            }
            val hasNeon = objectForKey(LEGACY_NEON_KEY) != null
            val hasStabilize = objectForKey(LEGACY_STABILIZE_KEY) != null
            val hasOpacityOn = objectForKey(LEGACY_OPACITY_ENABLED_KEY) != null
            val hasOpacity = objectForKey(LEGACY_OPACITY_KEY) != null
            if (!hasWidth && !hasNeon && !hasStabilize && !hasOpacityOn && !hasOpacity) return null
            return sanitizeStroke(
                tool,
                d.copy(
                    baseWidth = if (hasWidth) doubleForKey(widthKey) else d.baseWidth,
                    neon = if (hasNeon) boolForKey(LEGACY_NEON_KEY) else d.neon,
                    stabilize = if (hasStabilize) boolForKey(LEGACY_STABILIZE_KEY) else d.stabilize,
                    opacityEnabled = if (hasOpacityOn) boolForKey(LEGACY_OPACITY_ENABLED_KEY) else d.opacityEnabled,
                    opacity = if (hasOpacity) doubleForKey(LEGACY_OPACITY_KEY) else d.opacity,
                ),
            )
        }

        private fun writeBox(d: BoxDefaults): Map<Any?, *> = buildMap {
            put("face", d.face.id); put("size", d.sizePt)
            d.color?.let { put("color", it.toArgb().toString()) }
            d.box.fill?.let { put("fill", it.toArgb().toString()) }
            d.box.border?.let { put("border", it.toArgb().toString()) }
            put("width", d.box.borderWidth); put("corner", d.box.corner)
        }

        private fun readBox(saved: Map<Any?, *>): BoxDefaults {
            val d = BoxDefaults()
            return BoxDefaults(FontFace.fromId(saved["face"] as? String ?: d.face.id),
                saved.number("size", d.sizePt).coerceIn(6.0, 96.0), saved.color("color"),
                BoxStyle(saved.color("fill"), saved.color("border"), saved.number("width", 0.0).coerceIn(0.0, BoxStyle.MAX_BORDER),
                    saved.number("corner", 0.0).coerceIn(0.0, BoxStyle.MAX_CORNER)))
        }

        private fun writeTable(d: TableDefaults): Map<Any?, *> = buildMap {
            put("rows", d.rows); put("cols", d.cols)
            val s = d.style
            put("padding", s.paddingPt); put("width", s.lineWidthPt); put("borders", s.borders.id)
            put("header", s.headerRow.toInt()); put("banded", s.banded.toInt())
            s.lineColor?.let { put("line", it.toArgb().toString()) }
            s.tint?.let { put("tint", it.toArgb().toString()) }
        }

        private fun readTable(saved: Map<Any?, *>) = TableDefaults(
            saved.number("rows", TableDefaults.DEFAULT_ROWS.toDouble()).toInt().coerceIn(1, TableDefaults.MAX_ROWS),
            saved.number("cols", TableDefaults.DEFAULT_COLS.toDouble()).toInt().coerceIn(1, TableDefaults.MAX_COLS),
            TableStyle(saved.number("padding", TableStyle.DEFAULT_PADDING_PT), saved.color("line"),
                saved.number("width", TableStyle.DEFAULT_LINE_PT), TableBorders.fromId(saved["borders"] as? String),
                saved.number("header", 0.0) != 0.0, saved.number("banded", 0.0) != 0.0, saved.color("tint")).clamped(),
        )

        private fun writeShape(c: ShapeConfig): Map<Any?, *> = buildMap {
            put("preset", c.preset); put("width", c.strokeWidth); put("perfect", c.perfect.toInt()); put("fromCentre", c.fromCentre.toInt())
            put("fill", c.fill.toInt()); put("fillAlpha", c.fillAlpha); c.fillColor?.let { put("fillColor", it.toArgb().toString()) }
            put("neon", c.neon.toInt()); put("neonStrength", c.neonStrength)
            put("dashed", c.dashed.toInt()); put("dashLength", c.dashLength); put("dashGap", c.dashGap)
            put("n", c.n); put("headStart", c.headStart.id); put("headEnd", c.headEnd.id)
            put("shapePage", c.shapePage); put("connectorPage", c.connectorPage)
        }

        private fun readShape(saved: Map<Any?, *>): ShapeConfig {
            val d = ShapeConfig()
            fun number(key: String, default: Double) = (saved[key] as? Number)?.toDouble() ?: default
            fun flag(key: String) = number(key, 0.0) != 0.0
            return ShapeConfig(
                preset = (saved["preset"] as? String)?.takeIf { ShapePresets.byKey(it) != null || ConnectorPresets.byKey(it) != null } ?: d.preset,
                strokeWidth = number("width", d.strokeWidth), perfect = flag("perfect"), fromCentre = flag("fromCentre"),
                fill = flag("fill"),
                fillAlpha = number("fillAlpha", d.fillAlpha).coerceIn(ShapeConfig.FILL_ALPHA_MIN, ShapeConfig.FILL_ALPHA_MAX),
                fillColor = (saved["fillColor"] as? String)?.toIntOrNull()?.let(Rgba::fromArgb),
                neon = flag("neon"), neonStrength = number("neonStrength", d.neonStrength),
                dashed = flag("dashed"), dashLength = number("dashLength", d.dashLength), dashGap = number("dashGap", d.dashGap),
                n = number("n", 0.0).toInt(),
                headStart = Head.fromId(saved["headStart"] as? String), headEnd = Head.fromId(saved["headEnd"] as? String),
                shapePage = number("shapePage", 0.0).toInt(), connectorPage = number("connectorPage", 0.0).toInt(),
            )
        }

        fun swatches(dark: Boolean): List<Rgba> = if (dark) InkPalette.dark else InkPalette.light
    }
}
