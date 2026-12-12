package com.xnotes.iosapp

import com.xnotes.core.model.BoxDefaults
import com.xnotes.core.model.BoxStyle
import com.xnotes.core.model.Rgba
import com.xnotes.core.pal.FontFace
import com.xnotes.core.text.TableBorders
import com.xnotes.core.text.TableDefaults
import com.xnotes.core.text.TableStyle
import com.xnotes.core.model.TapeMode
import com.xnotes.core.model.TapePattern
import com.xnotes.core.shapes.ConnectorPresets
import com.xnotes.core.shapes.Head
import com.xnotes.core.shapes.ShapePresets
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

/** Ink colour and per-tool width and modes, kept across launches; the swatches follow the Android set for the theme. */
internal class ToolSettings(store: NSUserDefaults = NSUserDefaults.standardUserDefaults) : KeptSettings(store) {
    private fun color(key: String) = keep<Rgba?>(key, null, { stringForKey(it)?.toIntOrNull()?.let(Rgba::fromArgb) }) { k, v ->
        if (v == null) removeObjectForKey(k) else setObject(v.toArgb().toString(), k)
    }

    var colorIndex by integer(COLOR_KEY, 0) { it.coerceIn(0, SWATCHES - 1) }; private set
    var customColor by color(CUSTOM_COLOR_KEY); private set
    var penStyle by keep(PEN_STYLE_KEY, Tool.PEN, { Tool.fromId(stringForKey(it))?.takeIf { it in PEN_STYLES } }) { k, v -> setObject(v.id, k) }; private set
    var neon by flag(NEON_KEY); private set
    var opacityEnabled by flag(OPACITY_ENABLED_KEY); private set
    var opacity by number(OPACITY_KEY, 0.5) { it.coerceIn(ToolConfig.OPACITY_MIN, 1.0) }; private set
    var stabilize by flag(STABILIZE_KEY); private set
    var shapeSnap by flag(SHAPE_SNAP_KEY, true); private set
    var highlighterStraight by flag(HIGHLIGHTER_STRAIGHT_KEY); private set
    var highlighterAlpha by number(HIGHLIGHTER_ALPHA_KEY, ToolDefaults.configFor(Tool.HIGHLIGHTER).highlighterAlpha) { it.coerceIn(0.10, 1.0) }; private set
    var area by flag(AREA_KEY); private set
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

    private val widths = WIDTH_TOOLS.associateWith { tool ->
        number(widthKey(tool), ToolDefaults.configFor(tool).baseWidth) { ToolConversions.snapWidth(tool, it) }
    }

    fun pickColor(index: Int) {
        colorIndex = index.coerceIn(0, SWATCHES - 1)
        customColor = null
    }

    fun setCustomColor(color: Rgba) { customColor = color.withAlpha(255) }
    fun ink(dark: Boolean): Rgba = customColor ?: swatches(dark)[colorIndex]
    fun width(tool: Tool): Double = widths[tool]?.value ?: ToolDefaults.configFor(tool).baseWidth
    fun setWidth(tool: Tool, value: Double) { widths[tool]?.value = ToolConversions.snapWidth(tool, value) }
    fun setPenStyle(style: Tool) { if (style in PEN_STYLES) penStyle = style }
    fun setNeon(on: Boolean) { neon = on }
    fun setOpacityEnabled(on: Boolean) { opacityEnabled = on }
    fun setOpacity(value: Double) { opacity = value.coerceIn(ToolConfig.OPACITY_MIN, 1.0) }
    fun setStabilize(on: Boolean) { stabilize = on }
    fun setShapeSnap(on: Boolean) { shapeSnap = on }
    fun setHighlighterStraight(on: Boolean) { highlighterStraight = on }
    fun setHighlighterAlpha(value: Double) { highlighterAlpha = value.coerceIn(0.10, 1.0) }
    fun setArea(on: Boolean) { area = on }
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

    fun config(tool: Tool, dark: Boolean): ToolConfig = ToolDefaults.configFor(tool).let { base ->
        when (tool) {
            Tool.PEN, Tool.DASHED, Tool.CALLIGRAPHY, Tool.SPEED, Tool.TAPER -> base.copy(
                baseWidth = width(tool),
                rgba = ink(dark),
                neon = neon,
                stabilize = stabilize,
                opacityEnabled = opacityEnabled,
                opacity = opacity,
            )
            Tool.HIGHLIGHTER -> base.copy(
                baseWidth = width(tool),
                rgba = ink(dark),
                straightLine = highlighterStraight,
                highlighterAlpha = highlighterAlpha,
            )
            Tool.ERASER -> base.copy(baseWidth = width(tool), eraseMode = if (area) EraseMode.AREA else EraseMode.STROKE, scribbleErase = scribbleErase, eraseMarkups = eraseMarkups)
            Tool.MARKUP -> base.copy(rgba = ink(dark), markupMode = markupMode, markupIntensity = markupIntensity)
            Tool.TAPE -> base.copy(baseWidth = width(tool), rgba = ink(dark), tapeMode = tapeMode, tapePattern = tapePattern)
            else -> base
        }
    }

    companion object {
        /** As many swatches as Android's bar shows by default. */
        const val SWATCHES = 5
        private val WIDTH_TOOLS = listOf(Tool.PEN, Tool.DASHED, Tool.CALLIGRAPHY, Tool.SPEED, Tool.TAPER, Tool.HIGHLIGHTER, Tool.ERASER, Tool.TAPE)
        private const val COLOR_KEY = "activeColor"
        private const val CUSTOM_COLOR_KEY = "customInkColor"
        private const val PEN_STYLE_KEY = "penStyle"
        private const val NEON_KEY = "penNeon"
        private const val OPACITY_ENABLED_KEY = "penOpacityEnabled"
        private const val OPACITY_KEY = "penOpacity"
        private const val STABILIZE_KEY = "penStabilize"
        private const val SHAPE_SNAP_KEY = "penShapeSnap"
        private const val HIGHLIGHTER_STRAIGHT_KEY = "highlighterStraight"
        private const val HIGHLIGHTER_ALPHA_KEY = "highlighterAlpha"
        private const val AREA_KEY = "areaEraser"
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
        private fun widthKey(tool: Tool) = "width." + tool.id

        // Property lists hand Booleans back as numbers, so they are kept as numbers.
        private fun Boolean.toInt() = if (this) 1 else 0

        private fun Map<Any?, *>.number(key: String, default: Double) =
            (get(key) as? Number)?.toDouble()?.takeIf { it.isFinite() } ?: default
        private fun Map<Any?, *>.color(key: String) = (get(key) as? String)?.toIntOrNull()?.let(Rgba::fromArgb)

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

        fun swatches(dark: Boolean): List<Rgba> = (if (dark) InkPalette.dark else InkPalette.light).take(SWATCHES)
        fun extendedSwatches(dark: Boolean): List<Rgba> = if (dark) InkPalette.dark else InkPalette.light
    }
}
