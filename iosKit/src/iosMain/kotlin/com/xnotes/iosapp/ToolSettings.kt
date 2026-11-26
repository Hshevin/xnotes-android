package com.xnotes.iosapp

import androidx.compose.runtime.*
import com.xnotes.core.model.Rgba
import com.xnotes.core.tools.EraseMode
import com.xnotes.core.tools.InkPalette
import com.xnotes.core.tools.MarkupMode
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
    MARKUP(Tool.MARKUP),
    INSERT_SPACE(Tool.INSERT_SPACE),
    MAP(Tool.MAP),
    SETTINGS(null);

    companion object { fun of(tool: Tool) = entries.firstOrNull { it.tool == tool } }
}

/** Ink colour and per-tool width and modes, kept across launches; the swatches follow the Android set for the theme. */
internal class ToolSettings(private val store: NSUserDefaults = NSUserDefaults.standardUserDefaults) {
    var colorIndex by mutableIntStateOf(store.integerForKey(COLOR_KEY).toInt().coerceIn(0, SWATCHES - 1)); private set
    var area by mutableStateOf(store.boolForKey(AREA_KEY)); private set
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

    private val widths = mutableStateMapOf<Tool, Double>().apply {
        for (tool in WIDTH_TOOLS) store.objectForKey(widthKey(tool))?.let { put(tool, ToolConversions.snapWidth(tool, store.doubleForKey(widthKey(tool)))) }
    }

    fun pickColor(index: Int) { colorIndex = index.coerceIn(0, SWATCHES - 1); store.setInteger(colorIndex.toLong(), COLOR_KEY) }
    fun ink(dark: Boolean): Rgba = swatches(dark)[colorIndex]
    fun width(tool: Tool): Double = widths[tool] ?: ToolDefaults.configFor(tool).baseWidth
    fun setWidth(tool: Tool, value: Double) { val snapped = ToolConversions.snapWidth(tool, value); widths[tool] = snapped; store.setDouble(snapped, widthKey(tool)) }
    fun setArea(on: Boolean) { area = on; store.setBool(on, AREA_KEY) }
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

    fun config(tool: Tool, dark: Boolean): ToolConfig = ToolDefaults.configFor(tool).let { base ->
        when (tool) {
            Tool.PEN, Tool.HIGHLIGHTER -> base.copy(baseWidth = width(tool), rgba = ink(dark))
            Tool.ERASER -> base.copy(baseWidth = width(tool), eraseMode = if (area) EraseMode.AREA else EraseMode.STROKE, eraseMarkups = eraseMarkups)
            Tool.MARKUP -> base.copy(rgba = ink(dark), markupMode = markupMode, markupIntensity = markupIntensity)
            else -> base
        }
    }

    companion object {
        /** As many swatches as Android's bar shows by default. */
        const val SWATCHES = 5
        private val WIDTH_TOOLS = listOf(Tool.PEN, Tool.HIGHLIGHTER, Tool.ERASER)
        private const val COLOR_KEY = "activeColor"
        private const val AREA_KEY = "areaEraser"
        private const val ERASE_MARKUPS_KEY = "eraseMarkups"
        private const val MARKUP_MODE_KEY = "markupMode"
        private const val MARKUP_INTENSITY_KEY = "markupIntensity"
        private const val INSERT_SPACE_COLOR_KEY = "insertSpaceColor"
        private fun widthKey(tool: Tool) = "width." + tool.id
        fun swatches(dark: Boolean): List<Rgba> = (if (dark) InkPalette.dark else InkPalette.light).take(SWATCHES)
    }
}
