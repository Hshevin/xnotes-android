package com.xnotes.iosapp

import androidx.compose.runtime.*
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
internal class ToolSettings(private val store: NSUserDefaults = NSUserDefaults.standardUserDefaults) {
    var colorIndex by mutableIntStateOf(store.integerForKey(COLOR_KEY).toInt().coerceIn(0, SWATCHES - 1)); private set
    var customColor by mutableStateOf(store.stringForKey(CUSTOM_COLOR_KEY)?.toIntOrNull()?.let(Rgba::fromArgb)); private set
    var penStyle by mutableStateOf(Tool.fromId(store.stringForKey(PEN_STYLE_KEY))?.takeIf { it in PEN_STYLES } ?: Tool.PEN); private set
    var neon by mutableStateOf(store.boolForKey(NEON_KEY)); private set
    var opacityEnabled by mutableStateOf(store.boolForKey(OPACITY_ENABLED_KEY)); private set
    var opacity by mutableDoubleStateOf(
        (store.objectForKey(OPACITY_KEY)?.let { store.doubleForKey(OPACITY_KEY) } ?: 0.5).coerceIn(ToolConfig.OPACITY_MIN, 1.0),
    ); private set
    var stabilize by mutableStateOf(store.boolForKey(STABILIZE_KEY)); private set
    var shapeSnap by mutableStateOf(store.objectForKey(SHAPE_SNAP_KEY)?.let { store.boolForKey(SHAPE_SNAP_KEY) } ?: true); private set
    var highlighterStraight by mutableStateOf(store.boolForKey(HIGHLIGHTER_STRAIGHT_KEY)); private set
    var highlighterAlpha by mutableDoubleStateOf(
        (store.objectForKey(HIGHLIGHTER_ALPHA_KEY)?.let { store.doubleForKey(HIGHLIGHTER_ALPHA_KEY) }
            ?: ToolDefaults.configFor(Tool.HIGHLIGHTER).highlighterAlpha).coerceIn(0.10, 1.0),
    ); private set
    var area by mutableStateOf(store.boolForKey(AREA_KEY)); private set
    var eraserAutoReturn by mutableStateOf(store.boolForKey(ERASER_AUTO_RETURN_KEY)); private set
    var selectAutoReturn by mutableStateOf(store.boolForKey(SELECT_AUTO_RETURN_KEY)); private set
    var scribbleErase by mutableStateOf(
        store.objectForKey(SCRIBBLE_ERASE_KEY)?.let { store.boolForKey(SCRIBBLE_ERASE_KEY) } ?: true,
    ); private set
    var boxDefaults by mutableStateOf(readBox(store)); private set
    var tableDefaults by mutableStateOf(readTable(store.dictionaryForKey(TABLE_KEY).orEmpty())); private set
    val codeLanguages: List<String> get() = com.xnotes.iosapp.codeLanguages
    var codeLanguage by mutableStateOf(store.stringForKey(CODE_KEY)?.takeIf { it in codeLanguages } ?: "plain"); private set
    var eraseMarkups by mutableStateOf(
        store.objectForKey(ERASE_MARKUPS_KEY)?.let { store.boolForKey(ERASE_MARKUPS_KEY) } ?: true,
    ); private set
    var markupMode by mutableStateOf(MarkupMode.fromId(store.stringForKey(MARKUP_MODE_KEY))); private set
    var markupIntensity by mutableDoubleStateOf(
        (store.objectForKey(MARKUP_INTENSITY_KEY)?.let { store.doubleForKey(MARKUP_INTENSITY_KEY) } ?: ToolConfig.DEFAULT_MARKUP_INTENSITY)
            .coerceIn(ToolConfig.MARKUP_INTENSITY_MIN, 1.0),
    ); private set
    var insertSpaceColor by mutableStateOf(
        store.stringForKey(INSERT_SPACE_COLOR_KEY)?.toIntOrNull()?.let(Rgba::fromArgb),
    ); private set
    var shapeConfig by mutableStateOf(readShape(store.dictionaryForKey(SHAPE_KEY).orEmpty())); private set
    var tapeMode by mutableStateOf(TapeMode.fromId(store.stringForKey(TAPE_MODE_KEY))); private set
    var tapePattern by mutableStateOf(
        store.stringForKey(TAPE_PATTERN_KEY)?.let(TapePattern::fromId) ?: ToolDefaults.configFor(Tool.TAPE).tapePattern,
    ); private set

    private val widths = mutableStateMapOf<Tool, Double>().apply {
        for (tool in WIDTH_TOOLS) store.objectForKey(widthKey(tool))?.let { put(tool, ToolConversions.snapWidth(tool, store.doubleForKey(widthKey(tool)))) }
    }

    fun pickColor(index: Int) {
        colorIndex = index.coerceIn(0, SWATCHES - 1)
        customColor = null
        store.setInteger(colorIndex.toLong(), COLOR_KEY)
        store.removeObjectForKey(CUSTOM_COLOR_KEY)
    }

    fun setCustomColor(color: Rgba) {
        val opaque = color.withAlpha(255)
        customColor = opaque
        store.setObject(opaque.toArgb().toString(), CUSTOM_COLOR_KEY)
    }

    fun ink(dark: Boolean): Rgba = customColor ?: swatches(dark)[colorIndex]
    fun width(tool: Tool): Double = widths[tool] ?: ToolDefaults.configFor(tool).baseWidth
    fun setWidth(tool: Tool, value: Double) { val snapped = ToolConversions.snapWidth(tool, value); widths[tool] = snapped; store.setDouble(snapped, widthKey(tool)) }
    fun setPenStyle(style: Tool) { if (style in PEN_STYLES) { penStyle = style; store.setObject(style.id, PEN_STYLE_KEY) } }
    fun setNeon(on: Boolean) { neon = on; store.setBool(on, NEON_KEY) }
    fun setOpacityEnabled(on: Boolean) { opacityEnabled = on; store.setBool(on, OPACITY_ENABLED_KEY) }
    fun setOpacity(value: Double) { val clamped = value.coerceIn(ToolConfig.OPACITY_MIN, 1.0); opacity = clamped; store.setDouble(clamped, OPACITY_KEY) }
    fun setStabilize(on: Boolean) { stabilize = on; store.setBool(on, STABILIZE_KEY) }
    fun setShapeSnap(on: Boolean) { shapeSnap = on; store.setBool(on, SHAPE_SNAP_KEY) }
    fun setHighlighterStraight(on: Boolean) { highlighterStraight = on; store.setBool(on, HIGHLIGHTER_STRAIGHT_KEY) }
    fun setHighlighterAlpha(value: Double) { val clamped = value.coerceIn(0.10, 1.0); highlighterAlpha = clamped; store.setDouble(clamped, HIGHLIGHTER_ALPHA_KEY) }
    fun setArea(on: Boolean) { area = on; store.setBool(on, AREA_KEY) }
    fun setEraserAutoReturn(on: Boolean) { eraserAutoReturn = on; store.setBool(on, ERASER_AUTO_RETURN_KEY) }
    fun setSelectAutoReturn(on: Boolean) { selectAutoReturn = on; store.setBool(on, SELECT_AUTO_RETURN_KEY) }
    fun setScribbleErase(on: Boolean) { scribbleErase = on; store.setBool(on, SCRIBBLE_ERASE_KEY) }
    fun setBoxDefaults(next: BoxDefaults) {
        val saved = writeBox(next)
        store.setObject(saved, BOX_KEY)
        boxDefaults = readBox(store)
    }
    fun setTableDefaults(next: TableDefaults) {
        val saved = writeTable(next)
        store.setObject(saved, TABLE_KEY)
        tableDefaults = readTable(saved)
    }
    fun setCodeLanguage(token: String) {
        codeLanguage = token.takeIf { it in codeLanguages } ?: "plain"
        store.setObject(codeLanguage, CODE_KEY)
    }
    fun setEraseMarkups(on: Boolean) { eraseMarkups = on; store.setBool(on, ERASE_MARKUPS_KEY) }
    fun setMarkupMode(mode: MarkupMode) { markupMode = mode; store.setObject(mode.id, MARKUP_MODE_KEY) }
    fun setMarkupIntensity(value: Double) {
        val clamped = value.coerceIn(ToolConfig.MARKUP_INTENSITY_MIN, 1.0)
        markupIntensity = clamped
        store.setDouble(clamped, MARKUP_INTENSITY_KEY)
    }
    fun setInsertSpaceColor(color: Rgba?) {
        insertSpaceColor = color
        if (color == null) store.removeObjectForKey(INSERT_SPACE_COLOR_KEY) else store.setObject(color.toArgb().toString(), INSERT_SPACE_COLOR_KEY)
    }
    fun setShape(next: ShapeConfig) { shapeConfig = next; store.setObject(writeShape(next), SHAPE_KEY) }
    fun canSnap(tool: Tool) = shapeSnap && (tool in PEN_STYLES || tool == Tool.HIGHLIGHTER && !highlighterStraight)
    fun setTapeMode(mode: TapeMode) { tapeMode = mode; store.setObject(mode.id, TAPE_MODE_KEY) }
    fun setTapePattern(pattern: TapePattern) { tapePattern = pattern; store.setObject(pattern.id, TAPE_PATTERN_KEY) }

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

        private fun readBox(store: NSUserDefaults): BoxDefaults {
            val d = BoxDefaults()
            val saved = store.dictionaryForKey(BOX_KEY).orEmpty()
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
