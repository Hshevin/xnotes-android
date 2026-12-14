package com.xnotes.iosapp

import com.xnotes.settings.CornerStyle
import com.xnotes.core.model.*
import com.xnotes.core.pal.FontFace
import com.xnotes.core.shapes.ConnectorPresets
import com.xnotes.core.shapes.Head
import com.xnotes.core.shapes.ShapePresets
import com.xnotes.core.text.TableBorders
import com.xnotes.core.text.TableDefaults
import com.xnotes.core.text.TableStyle
import com.xnotes.core.tools.*
import com.xnotes.explorer.*
import com.xnotes.format.JsonPull
import com.xnotes.format.JsonWrite
import com.xnotes.format.SettingsArchive
import com.xnotes.iosapp.home.HomeState
import com.xnotes.settings.ToolbarPosition
import com.xnotes.settings.ToolbarSize
import okio.IOException
import okio.Path
import platform.Foundation.NSUserDefaults

/** Reads and validates off the main thread. Only applying a backup touches the destination. */
internal class SettingsTransfer(
    private val defaults: NSUserDefaults,
    private val fonts: UserFontStore,
    private val themes: CodeThemeStore = CodeColors.store,
) {
    class Backup internal constructor(
        internal val restore: (NSUserDefaults) -> Unit,
        internal val fonts: List<FontImport>,
        internal val theme: CodeThemeStore.Imported?,
        internal val resetTheme: Boolean,
    )

    fun export(to: Path) {
        val fields = Fields(current = Values(defaults))
        fields.settings()
        val theme = themes.current
        val root = linkedMapOf<String, Any>("format" to FORMAT, "version" to 1, "settings" to fields.output,
            "code_theme" to (theme != null))
        theme?.name?.let { root["code_theme_name"] = it }
        val json = buildString { JsonWrite(this).writeValue(root) }
        SettingsArchive.write(to, json.encodeToByteArray(), fonts.files(), theme?.bytes)
    }

    fun read(from: Path): Backup? = runCatching {
        val files = mutableListOf<FontImport>()
        var themeBytes: ByteArray? = null
        val json = SettingsArchive.read(from, theme = { themeBytes = it }) { name, bytes ->
            val font = FontImport(bytes, if (name.endsWith(".mono.ttf")) name.removeSuffix(".mono.ttf") + ".ttf" else name)
            require(font.problem == null)
            files += font
        }
        val parser = JsonPull(json, strict = true)
        val root = parser.readValue() as? Map<*, *> ?: return null
        if (parser.peek() != JsonPull.Token.END_DOCUMENT || root["format"] != FORMAT || root["version"] != 1.0) return null
        val changes = mutableListOf<Values.() -> Unit>()
        Fields(input = root["settings"] as? Map<*, *> ?: return null, changes = changes).settings()
        val theme = themeBytes?.let {
            requireNotNull(CodeThemeStore.parse(it, (root["code_theme_name"] as? String)?.ifEmpty { null }))
        }
        Backup({ store ->
            val destination = Values(store)
            for (change in changes) destination.change()
            destination.save()
        }, files, theme, root["code_theme"] == false)
    }.getOrNull()

    fun apply(backup: Backup) {
        for (font in backup.fonts) {
            if (fonts.import(font) is UserFonts.Result.Refused) throw IOException("Cannot save imported font")
        }
        if (backup.theme != null) themes.save(backup.theme)
        else if (backup.resetTheme) themes.reset()
        backup.restore(defaults)
    }

    private companion object {
        const val FORMAT = "xnotes-settings"
    }
}

internal val settingsTransfer by lazy { SettingsTransfer(NSUserDefaults.standardUserDefaults, UserFonts.store) }

/** Composite defaults are merged at confirmation time so a partial import keeps even recent edits. */
private class Values(private val defaults: NSUserDefaults) {
    val prefs = IosPreferencesState(defaults)
    val tools = ToolSettings(defaults)
    val views = NoteViews(defaults)
    var view = views.defaults
    var home = HomeState.loadDefaultView(defaults)
    var page = prefs.newPage
    var look = prefs.toolbarLook
    var shape = tools.shapeConfig
    var box = tools.boxDefaults
    var table = tools.tableDefaults
    val strokes = STROKE_TOOLS.associateWith { tools.strokeConfig(it) }.toMutableMap()
    val touchedStrokes = mutableSetOf<Tool>()

    fun editStroke(tool: Tool, change: ToolConfig.() -> ToolConfig) {
        touchedStrokes += tool
        strokes[tool] = strokes.getValue(tool).change()
    }

    fun save() {
        if (view != views.defaults) views.defaults = view
        if (home != HomeState.loadDefaultView(defaults)) HomeState.saveDefaultView(defaults, home)
        if (page != prefs.newPage) prefs.newPage = page
        if (look != prefs.toolbarLook) prefs.toolbarLook = look
        if (shape != tools.shapeConfig) tools.setShape(shape)
        if (box != tools.boxDefaults) tools.setBoxDefaults(box)
        if (table != tools.tableDefaults) tools.setTableDefaults(table)
        for (tool in touchedStrokes) {
            tools.setStrokeConfig(tool, strokes.getValue(tool))
        }
    }
}

private typealias ObjectFields = Map<*, *>

/** One allowlist in both directions. On read only validated, present fields produce edits. */
private class Fields(
    val current: Values? = null,
    val input: ObjectFields = emptyMap<String, Any>(),
    val changes: MutableList<Values.() -> Unit> = mutableListOf(),
) {
    val output = linkedMapOf<String, Any?>()

    fun group(key: String, body: Fields.() -> Unit) {
        val child = if (current != null) Fields(current) else Fields(input = input[key] as? ObjectFields ?: return, changes = changes)
        child.body()
        if (current != null) output[key] = child.output
    }

    fun <T> field(key: String, get: Values.() -> Any?, decode: (Any) -> T?, set: Values.(T) -> Unit) {
        if (current != null) output[key] = current.get()
        else input[key]?.let(decode)?.let { next -> changes += { set(next) } }
    }

    fun flag(key: String, get: Values.() -> Boolean, set: Values.(Boolean) -> Unit) =
        field(key, get, { it as? Boolean }, set)

    fun int(key: String, range: IntRange, get: Values.() -> Int, set: Values.(Int) -> Unit) =
        field(key, get, { it.integer()?.takeIf { n -> n in range } }, set)

    fun number(key: String, range: ClosedFloatingPointRange<Double>, get: Values.() -> Double, set: Values.(Double) -> Unit) =
        field(key, get, { (it as? Double)?.takeIf { n -> n in range } }, set)

    fun choice(key: String, options: Collection<String>, get: Values.() -> String, set: Values.(String) -> Unit) =
        field(key, get, { (it as? String)?.takeIf { id -> id in options } }, set)

    fun color(key: String, get: Values.() -> Rgba?, set: Values.(Rgba?) -> Unit) {
        if (current != null) output[key] = current.get()?.toList()
        else if (key in input) {
            val raw = input[key]
            val next = if (raw == null) null else raw.rgba() ?: return
            changes += { set(next) }
        }
    }
}

private fun Any?.integer(): Int? = (this as? Double)?.toInt()?.takeIf { it.toDouble() == this }
private fun Any.rgba(): Rgba? {
    if (this !is List<*> || size !in 3..4) return null
    return Rgba.fromList(map { it.integer()?.takeIf { n -> n in 0..255 } ?: return null })
}

private val sharedTaps = mapOf(
    FingerAction.NONE to "none", FingerAction.UNDO to "undo", FingerAction.REDO to "redo",
    FingerAction.PAN to "toggle_pan", FingerAction.ERASER to "toggle_eraser",
    FingerAction.LASSO to "toggle_lasso", FingerAction.PREVIOUS to "toggle_previous", FingerAction.TABS to "hide_tabs",
)

private fun Fields.settings() {
    group("prefs") { preferences() }
    group("explorer_view") { explorer() }
    if (current == null) flag("canvas_minimap", { prefs.minimap }) { prefs.updateMinimap(it) }
    // Android has two filter sets. Use the selected appearance, or light when following the system.
    val dark = (input["prefs"] as? ObjectFields)?.get("ui_appearance") == "dark"
    val preferred = if (dark) "view_defaults_dark" else "view_defaults_light"
    val other = if (dark) "view_defaults_light" else "view_defaults_dark"
    // Android omits factory-default fields. Older iPad backups lack the option altogether.
    val androidViews = "ipad" !in input && "view_defaults_light" in input && "view_defaults_dark" in input
    group(preferred) { reading(androidViews) }
    if (current != null || input[preferred] !is ObjectFields) group(other) { reading(androidViews) }

    int("toolbar_color_count", 1..InkPalette.MAX_SWATCHES, { prefs.toolbarColors }) { prefs.toolbarColors = it }
    field("toolbar_layout", { prefs.noteToolbar.sectionsJson() }, { layout(it, IosPreferencesState.NOTE_BAR) }) { prefs.noteToolbar = it }
    field("canvas_toolbar_layout", { prefs.canvasToolbar.sectionsJson() }, { layout(it, IosPreferencesState.CANVAS_BAR) }) { prefs.canvasToolbar = it }
    int("active_color", InkPalette.light.indices, { tools.colorIndex }) { tools.pickColor(it) }
    field("last_tool", { tools.penStyle.id }, { Tool.fromId(it as? String)?.takeIf { tool -> tool in PEN_STYLES } }) { tools.setPenStyle(it) }
    group("tools") { toolOptions() }
    group("text_box") { textBox() }
    group("new_table") { newTable() }
    field("new_note_style", { prefs.newNoteStyle.takeUnless(PageStyle::isEmpty)?.let(NewDocumentDefaults::write) }, NewDocumentDefaults::style) { prefs.newNoteStyle = it }
    field("new_canvas_background", { prefs.newCanvas?.let(NewDocumentDefaults::write) }, NewDocumentDefaults::canvas) { prefs.newCanvas = it }
    group("ipad") {
        // Android always highlights supported languages and has no enable/disable preference.
        flag("code_highlighting", { prefs.codeHighlighting }) { prefs.codeHighlighting = it }
        choice("pencil_double_tap", IosPreferencesState.PENCIL_ACTIONS, { prefs.doubleTapAction }) { prefs.updateDoubleTap(it) }
        choice("pencil_squeeze", IosPreferencesState.PENCIL_ACTIONS, { prefs.squeezeAction }) { prefs.updateSqueeze(it) }
        flag("keep_awake", { prefs.keepAwake }) { prefs.updateKeepAwake(it) }
        flag("scroll_momentum", { prefs.momentum }) { prefs.updateMomentum(it) }
        flag("minimap", { prefs.minimap }) { prefs.updateMinimap(it) }
        flag("open_in_tabs", { prefs.tabsEnabled }) { prefs.updateTabs(it) }
        color("custom_ink_color", { tools.customColor }) { if (it == null) tools.pickColor(tools.colorIndex) else tools.setCustomColor(it) }
        tap("four_finger_tap", 4)
    }
}

private fun Fields.tap(key: String, count: Int) =
    field(key, { sharedTaps.getValue(prefs.tap(count)) }, { token -> sharedTaps.entries.find { it.value == token }?.key }) { prefs.updateTap(count, it) }

private fun Fields.preferences() {
    field("corner_style", { prefs.corners.id }, { id -> CornerStyle.entries.find { it.id == id } }) { prefs.corners = it }
    choice("ui_appearance", IosPreferencesState.APPEARANCES, { prefs.appearance }) { prefs.appearance = it }
    choice("new_split_position", IosPreferencesState.SPLIT_POSITIONS, { prefs.splitPosition }) { prefs.splitPosition = it }
    choice("zoom_lock_pan", IosPreferencesState.LOCK_PANS, { prefs.zoomLockPan }) { prefs.zoomLockPan = it }
    tap("two_finger_tap", 2)
    tap("three_finger_tap", 3)
    // Newer Android builds also write these. iPad keeps them in its own section on export.
    if (current == null) {
        tap("four_finger_tap", 4)
        flag("keep_screen_on", { prefs.keepAwake }) { prefs.updateKeepAwake(it) }
        flag("scroll_momentum", { prefs.momentum }) { prefs.updateMomentum(it) }
        flag("open_in_tabs", { prefs.tabsEnabled }) { prefs.updateTabs(it) }
    }
    field("new_note_name_template", { prefs.noteNameTemplate }, { (it as? String)?.takeIf(String::isNotBlank) }) { prefs.noteNameTemplate = it }
    field("default_page_size", { page.size.displayName }, { id -> PageSize.entries.find { it.displayName == id } }) { page = page.copy(size = it) }
    field("default_page_orientation", { page.orientation.toName() }, { id -> Orientation.entries.find { it.toName() == id } }) { page = page.copy(orientation = it) }
    val mm = PageSize.CUSTOM_MIN_MM..PageSize.CUSTOM_MAX_MM
    number("custom_page_width_mm", mm, { page.customWidthMm }) { page = page.copy(customWidthMm = it) }
    number("custom_page_height_mm", mm, { page.customHeightMm }) { page = page.copy(customHeightMm = it) }
    flag("hide_page_borders", { prefs.hidePageBorders }) { prefs.hidePageBorders = it }
    flag("show_body_page_numbers", { prefs.preferBodyPageNumbers }) { prefs.updatePreferBodyPageNumbers(it) }
    zoom()
    field("switcher_layouts", { prefs.switcherLayouts.map { it.id } }, { raw ->
        (raw as? List<*>)?.mapNotNull { ExplorerLayout.fromId(it as? String) }?.takeIf { it.isNotEmpty() }
    }) { prefs.updateSwitcherLayouts(it) }
    flag("sidebar_recent", { prefs.sidebarRecent }) { prefs.updateSidebarRecent(it) }
    flag("sidebar_pinned", { prefs.sidebarPinned }) { prefs.updateSidebarPinned(it) }
    flag("sidebar_colours", { prefs.sidebarColours }) { prefs.updateSidebarColours(it) }
    flag("sidebar_trash", { prefs.sidebarTrash }) { prefs.updateSidebarTrash(it) }
    choice("home_opens_to", IosPreferencesState.HOME_STARTS, { prefs.homeOpensTo }) { prefs.homeOpensTo = it }
    choice("date_style", IosPreferencesState.DATE_STYLES, { prefs.dateStyle }) { prefs.updateDateStyle(it) }
    flag("tap_previews", { prefs.tapPreviews }) { prefs.tapPreviews = it }
    field("trash_days", { prefs.trashDays }, { it.integer()?.takeIf { days -> days in IosPreferencesState.TRASH_CHOICES } }) { prefs.updateTrashDays(it) }
    flag("per_folder_views", { prefs.perFolderViews }) { prefs.updatePerFolderViews(it) }
    flag("show_folder_counts", { prefs.showFolderCounts }) { prefs.showFolderCounts = it }
    flag("show_extensions", { prefs.showExtensions }) { prefs.updateShowExtensions(it) }
    flag("pdf_heading_bookmarks", { prefs.pdfHeadingBookmarks }) { prefs.pdfHeadingBookmarks = it }
    int("autoscroll_speed", IosPreferencesState.AUTOSCROLL_RANGE, { prefs.autoScrollSpeed }) { prefs.updateAutoScrollSpeed(it) }
    field("toolbar_position", { look.position.id }, { id -> ToolbarPosition.entries.find { it.id == id } }) { look = look.copy(position = it) }
    field("toolbar_size", { look.size.id }, { id -> ToolbarSize.entries.find { it.id == id } }) { look = look.copy(size = it) }
    flag("toolbar_floating", { look.floating }) { look = look.copy(floating = it) }
    flag("finger_draws", { prefs.fingerDrawing }) { prefs.updateFingerDrawing(it) }
    flag("detect_shapes", { tools.shapeSnap }) { tools.setShapeSnap(it) }
    choice("last_code_language", codeLanguages, { tools.codeLanguage }) { tools.setCodeLanguage(it) }
}

private fun Fields.zoom() {
    if (current != null) {
        for ((prefix, limit) in listOf("min" to current.prefs.minZoom, "max" to current.prefs.maxZoom)) {
            output["${prefix}_zoom_enabled"] = limit != null
            if (limit != null) output["${prefix}_zoom_percent"] = limit
        }
        return
    }
    fun limit(prefix: String): Int? {
        val enabled = "${prefix}_zoom_enabled"
        if (enabled in input && input[enabled] !is Boolean) return null
        if (input[enabled] == false) return 0
        return input["${prefix}_zoom_percent"].integer()?.takeIf { it in IosPreferencesState.ZOOM_LIMITS }
    }
    val min = limit("min")
    val max = limit("max")
    if (min != null || max != null) changes += {
        val low = (min ?: prefs.minZoom)?.takeUnless { it == 0 }
        val high = (max ?: prefs.maxZoom)?.takeUnless { it == 0 }
        if (low == null || high == null || low <= high) prefs.updateZoomLimits(low, high, minMoved = true)
    }
}

private fun ToolbarLayout.sectionsJson() = mapOf("sections" to sections.map { section ->
    section.entries.map { mapOf("id" to it.item.id, "visible" to it.visible) }
})

private fun layout(raw: Any, among: Set<ToolbarItem>): ToolbarLayout? {
    val sections = (raw as? ObjectFields)?.get("sections") as? List<*> ?: return null
    val rows = sections.map { section ->
        (section as? List<*> ?: return null).map { item ->
            val entry = item as? ObjectFields ?: return null
            val id = entry["id"] as? String ?: return null
            id to (entry["visible"] as? Boolean ?: return null)
        }
    }
    if (rows.none { row -> row.any { ToolbarItem.fromId(it.first) in among } }) return null
    return ToolbarLayout.fromRaw(rows, among)
}

private fun Fields.explorer() {
    field("layout", { home.layout.id }, { id -> ExplorerLayout.entries.find { it.id == id } }) { home = home.copy(layout = it) }
    field("tile_size", { home.tileSize.id }, { id -> TileSize.entries.find { it.id == id } }) { home = home.copy(tileSize = it) }
    field("thumb", { home.thumb.id }, { id -> ThumbShape.entries.find { it.id == id } }) { home = home.copy(thumb = it) }
    flag("show_kind", { home.showKind }) { home = home.copy(showKind = it) }
    flag("show_pages", { home.showPages }) { home = home.copy(showPages = it) }
    flag("show_time", { home.showTime }) { home = home.copy(showTime = it) }
    flag("show_size", { home.showSize }) { home = home.copy(showSize = it) }
    flag("show_colour", { home.showColour }) { home = home.copy(showColour = it) }
    field("group_by", { home.groupBy.id }, { id -> GroupBy.entries.find { it.id == id } }) { home = home.copy(groupBy = it) }
    field("sort_key", { home.sortKey.id }, { id -> ExplorerSortKey.entries.find { it.id == id } }) { home = home.copy(sortKey = it) }
    flag("descending", { home.descending }) { home = home.copy(descending = it) }
    field("folders", { home.folders.id }, { id -> FolderPlacement.entries.find { it.id == id } }) { home = home.copy(folders = it) }
    flag("compact_rows", { home.compactRows }) { home = home.copy(compactRows = it) }
    flag("timeline_by_created", { home.timelineByCreated }) { home = home.copy(timelineByCreated = it) }
}

private fun Fields.reading(androidViews: Boolean) {
    field("mode", { view.mode.name.lowercase() }, { id -> ViewingMode.entries.find { it.name.lowercase() == id } }) { view = view.copy(mode = it) }
    if (androidViews && "keepImages" !in input) changes += { view = view.copy(keepImages = true) }
    else flag("keepImages", { view.keepImages }) { view = view.copy(keepImages = it) }
    flag("scrollbar", { view.scrollbar }) { view = view.copy(scrollbar = it) }
    flag("verticalScroll", { view.verticalScroll }) { view = view.copy(verticalScroll = it) }
    flag("freeMovement", { view.freeMovement }) { view = view.copy(freeMovement = it) }
    field("rotation", { view.rotation }, { raw -> (raw as? Number)?.toInt()?.takeIf { it in NoteView.ROTATIONS } }) { view = view.copy(rotation = it) }
    int("contrast", 0..200, { view.contrast }) { view = view.copy(contrast = it) }
    int("invert", 0..100, { view.invert }) { view = view.copy(invert = it) }
    int("brightness", 0..200, { view.brightness }) { view = view.copy(brightness = it) }
    int("sepia", 0..200, { view.sepia }) { view = view.copy(sepia = it) }
    fun blend(raw: Any) = Rgba.fromHex(raw as? String)?.withAlpha(255)
    field("multiply", { Rgba.toHex(view.multiply) }, ::blend) { view = view.copy(multiply = it) }
    field("screen", { Rgba.toHex(view.screen) }, ::blend) { view = view.copy(screen = it) }
}

private fun Fields.toolOptions() {
    for (tool in PEN_STYLES) group(tool.id) {
        val get: Values.() -> ToolConfig = { strokes.getValue(tool) }
        number("base_width", ToolConversions.widthRange(tool), { get().baseWidth }) { editStroke(tool) { copy(baseWidth = it) } }
        if (tool != Tool.DASHED) {
            flag("pressure_enabled", { get().pressureEnabled }) { editStroke(tool) { copy(pressureEnabled = it) } }
            number("pressure_min_factor", 0.1..1.0, { get().pressureMinFactor }) { editStroke(tool) { copy(pressureMinFactor = it) } }
        }
        if (tool == Tool.CALLIGRAPHY) {
            number("direction_strength", 0.0..0.95, { get().directionStrength }) { editStroke(tool) { copy(directionStrength = it) } }
        }
        if (tool == Tool.SPEED) {
            number("speed_strength", 0.0..0.92, { get().speedStrength }) { editStroke(tool) { copy(speedStrength = it) } }
            number("speed_smoothing", 0.0..1.0, { get().speedSmoothing }) { editStroke(tool) { copy(speedSmoothing = it) } }
            number("speed_top", ToolSettings.SPEED_TOP_RANGE, { get().speedTop }) { editStroke(tool) { copy(speedTop = it) } }
        }
        if (tool == Tool.TAPER) {
            number("taper_min_factor", 0.0..1.0, { get().taperMinFactor }) { editStroke(tool) { copy(taperMinFactor = it) } }
        }
        if (tool == Tool.DASHED) {
            number("dash_length", 2.0..40.0, { get().dashLength }) { editStroke(tool) { copy(dashLength = it) } }
            number("dash_gap", 2.0..40.0, { get().dashGap }) { editStroke(tool) { copy(dashGap = it) } }
        }
        flag("stabilize", { get().stabilize }) { editStroke(tool) { copy(stabilize = it) } }
        number("stabilize_trail", ToolSettings.STABILIZE_TRAIL_RANGE, { get().stabilizeTrail }) { editStroke(tool) { copy(stabilizeTrail = it) } }
        number("stabilize_crossover", ToolSettings.STABILIZE_CROSSOVER_RANGE, { get().stabilizeCrossover }) { editStroke(tool) { copy(stabilizeCrossover = it) } }
        flag("opacity_enabled", { get().opacityEnabled }) { editStroke(tool) { copy(opacityEnabled = it) } }
        number("opacity", ToolConfig.OPACITY_MIN..1.0, { get().opacity }) { editStroke(tool) { copy(opacity = it) } }
        if (tool != Tool.DASHED) {
            flag("neon", { get().neon }) { editStroke(tool) { copy(neon = it) } }
            number("neon_strength", 0.0..1.0, { get().neonStrength }) { editStroke(tool) { copy(neonStrength = it) } }
        }
        flag("scale", { get().scale }) { editStroke(tool) { copy(scale = it) } }
        color("color_override", { get().colorOverride }) { editStroke(tool) { copy(colorOverride = it) } }
    }
    group("highlighter") {
        val get: Values.() -> ToolConfig = { strokes.getValue(Tool.HIGHLIGHTER) }
        number("base_width", ToolConversions.widthRange(Tool.HIGHLIGHTER), { get().baseWidth }) { editStroke(Tool.HIGHLIGHTER) { copy(baseWidth = it) } }
        flag("straight_line", { get().straightLine }) { editStroke(Tool.HIGHLIGHTER) { copy(straightLine = it) } }
        number("highlighter_alpha", 0.10..1.0, { get().highlighterAlpha }) { editStroke(Tool.HIGHLIGHTER) { copy(highlighterAlpha = it) } }
        flag("highlighter_inverse", { get().highlighterInverse }) { editStroke(Tool.HIGHLIGHTER) { copy(highlighterInverse = it) } }
        flag("stabilize", { get().stabilize }) { editStroke(Tool.HIGHLIGHTER) { copy(stabilize = it) } }
        number("stabilize_trail", ToolSettings.STABILIZE_TRAIL_RANGE, { get().stabilizeTrail }) { editStroke(Tool.HIGHLIGHTER) { copy(stabilizeTrail = it) } }
        number("stabilize_crossover", ToolSettings.STABILIZE_CROSSOVER_RANGE, { get().stabilizeCrossover }) { editStroke(Tool.HIGHLIGHTER) { copy(stabilizeCrossover = it) } }
        flag("scale", { get().scale }) { editStroke(Tool.HIGHLIGHTER) { copy(scale = it) } }
        color("color_override", { get().colorOverride }) { editStroke(Tool.HIGHLIGHTER) { copy(colorOverride = it) } }
    }
    group("eraser") {
        width(Tool.ERASER)
        choice("erase_mode", EraseMode.entries.map { it.id }, { if (tools.area) "area" else "stroke" }) { tools.setArea(it == "area") }
        flag("scale", { tools.eraserScale }) { tools.setEraserScale(it) }
        flag("switch_back_after_erase", { tools.eraserAutoReturn }) { tools.setEraserAutoReturn(it) }
        flag("erase_markups", { tools.eraseMarkups }) { tools.setEraseMarkups(it) }
        flag("scribble_erase", { tools.scribbleErase }) { tools.setScribbleErase(it) }
    }
    group("select") { flag("switch_back_after_select", { tools.selectAutoReturn }) { tools.setSelectAutoReturn(it) } }
    group("tape") {
        width(Tool.TAPE)
        field("tape_mode", { tools.tapeMode.id }, { id -> TapeMode.entries.find { it.id == id } }) { tools.setTapeMode(it) }
        field("tape_pattern", { tools.tapePattern.id }, { id -> TapePattern.entries.find { it.id == id } }) { tools.setTapePattern(it) }
        flag("scale", { tools.tapeScale }) { tools.setTapeScale(it) }
        color("color_override", { tools.tapeColorOverride }) { tools.setTapeColorOverride(it) }
    }
    group("markup") {
        field("markup_mode", { tools.markupMode.id }, { id -> MarkupMode.entries.find { it.id == id } }) { tools.setMarkupMode(it) }
        number("markup_intensity", ToolConfig.MARKUP_INTENSITY_MIN..1.0, { tools.markupIntensity }) { tools.setMarkupIntensity(it) }
    }
    group("insert_space") { color("color_override", { tools.insertSpaceColor }) { tools.setInsertSpaceColor(it) } }
    group("shape") { shapes() }
}

private fun Fields.width(tool: Tool) =
    number("base_width", ToolConversions.widthRange(tool), { tools.width(tool) }) { tools.setWidth(tool, it) }

private fun Fields.shapes() {
    if (current != null) output["shape"] = current.shape.shape.id
    field("preset", { shape.preset }, { raw ->
        (raw as? String)?.takeIf { ShapePresets.byKey(it) != null || ConnectorPresets.byKey(it) != null }
    }) { shape = shape.copy(preset = it) }
    number("stroke_width", ToolConversions.widthRange(Tool.SHAPE), { shape.strokeWidth }) { shape = shape.copy(strokeWidth = it) }
    flag("from_centre", { shape.fromCentre }) { shape = shape.copy(fromCentre = it) }
    flag("perfect", { shape.perfect }) { shape = shape.copy(perfect = it) }
    flag("fill", { shape.fill }) { shape = shape.copy(fill = it) }
    number("fill_alpha", ShapeConfig.FILL_ALPHA_MIN..ShapeConfig.FILL_ALPHA_MAX, { shape.fillAlpha }) { shape = shape.copy(fillAlpha = it) }
    color("fill_color", { shape.fillColor }) { shape = shape.copy(fillColor = it) }
    flag("neon", { shape.neon }) { shape = shape.copy(neon = it) }
    number("neon_strength", 0.0..1.0, { shape.neonStrength }) { shape = shape.copy(neonStrength = it) }
    flag("dashed", { shape.dashed }) { shape = shape.copy(dashed = it) }
    number("dash_length", 2.0..40.0, { shape.dashLength }) { shape = shape.copy(dashLength = it) }
    number("dash_gap", 2.0..40.0, { shape.dashGap }) { shape = shape.copy(dashGap = it) }
    int("n", 0..ShapePresets.all.maxOf { it.kind.nRange?.last ?: 0 }, { shape.n }) {
        if (it == 0 || shape.shape.nRange?.contains(it) == true) shape = shape.copy(n = it)
    }
    field("head_start", { shape.headStart.id }, { id -> Head.entries.find { it.id == id } }) { shape = shape.copy(headStart = it) }
    field("head_end", { shape.headEnd.id }, { id -> Head.entries.find { it.id == id } }) { shape = shape.copy(headEnd = it) }
    int("shape_page", ShapePresets.pages.indices, { shape.shapePage }) { shape = shape.copy(shapePage = it) }
    int("connector_page", ConnectorPresets.pages.indices, { shape.connectorPage }) { shape = shape.copy(connectorPage = it) }
}

private fun Fields.textBox() {
    field("face", { box.face.id }, { (it as? String)?.takeIf(String::isNotBlank) }) { box = box.copy(face = FontFace(it)) }
    number("size_pt", 6.0..96.0, { box.sizePt }) { box = box.copy(sizePt = it) }
    color("color", { box.color }) { box = box.copy(color = it) }
    color("fill", { box.box.fill }) { box = box.copy(box = box.box.copy(fill = it)) }
    color("border", { box.box.border }) { box = box.copy(box = box.box.copy(border = it)) }
    number("border_width", 0.0..BoxStyle.MAX_BORDER, { box.box.borderWidth }) { box = box.copy(box = box.box.copy(borderWidth = it)) }
    number("corner", 0.0..BoxStyle.MAX_CORNER, { box.box.corner }) { box = box.copy(box = box.box.copy(corner = it)) }
}

private fun Fields.newTable() {
    int("rows", 1..TableDefaults.MAX_ROWS, { table.rows }) { table = table.copy(rows = it) }
    int("cols", 1..TableDefaults.MAX_COLS, { table.cols }) { table = table.copy(cols = it) }
    number("padding_pt", 0.0..TableStyle.MAX_PADDING_PT, { table.style.paddingPt }) { table = table.copy(style = table.style.copy(paddingPt = it)) }
    number("line_width_pt", TableStyle.MIN_LINE_PT..TableStyle.MAX_LINE_PT, { table.style.lineWidthPt }) { table = table.copy(style = table.style.copy(lineWidthPt = it)) }
    field("borders", { table.style.borders.id }, { id -> TableBorders.entries.find { it.id == id } }) { table = table.copy(style = table.style.copy(borders = it)) }
    flag("header_row", { table.style.headerRow }) { table = table.copy(style = table.style.copy(headerRow = it)) }
    flag("banded", { table.style.banded }) { table = table.copy(style = table.style.copy(banded = it)) }
    color("line_color", { table.style.lineColor }) { table = table.copy(style = table.style.copy(lineColor = it)) }
    color("tint", { table.style.tint }) { table = table.copy(style = table.style.copy(tint = it)) }
}

private fun JsonWrite.writeValue(value: Any?) {
    when (value) {
        is Map<*, *> -> {
            beginObject()
            for ((k, v) in value) { name(k as String); writeValue(v) }
            endObject()
        }
        is List<*> -> { beginArray(); value.forEach { writeValue(it) }; endArray() }
        is String -> value(value)
        is Boolean -> value(value)
        is Double -> value(value)
        is Int -> value(value)
        null -> nullValue()
        else -> error("Unexpected settings type")
    }
}

private fun JsonPull.readValue(): Any? = when (peek()) {
    JsonPull.Token.BEGIN_OBJECT -> {
        val values = mutableMapOf<String, Any?>()
        beginObject()
        while (hasNext()) {
            val key = nextName()
            require(key !in values)
            values[key] = readValue()
        }
        endObject()
        values
    }
    JsonPull.Token.BEGIN_ARRAY -> {
        val values = mutableListOf<Any?>()
        beginArray()
        while (hasNext()) values += readValue()
        endArray()
        values
    }
    JsonPull.Token.STRING -> nextString()
    JsonPull.Token.NUMBER -> nextNumberLiteral().toDouble()
    JsonPull.Token.BOOLEAN -> nextBoolean()
    JsonPull.Token.NULL -> { nextNull(); null }
    else -> error("Unexpected settings token")
}
