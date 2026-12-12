package com.xnotes.iosapp

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.xnotes.core.tools.InkPalette
import com.xnotes.core.model.Orientation
import com.xnotes.core.model.PageSize
import com.xnotes.core.model.PageSizeChoice
import com.xnotes.core.tools.ToolbarItem
import com.xnotes.core.tools.ToolbarLayout
import com.xnotes.core.tools.ToolbarSection
import com.xnotes.core.util.NameTemplate
import com.xnotes.explorer.ExplorerLayout
import com.xnotes.pen.pencil.PencilBinding
import com.xnotes.settings.ToolbarLook
import com.xnotes.settings.ToolbarPosition
import com.xnotes.settings.ToolbarSize
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty
import platform.Foundation.NSUserDefaults

internal enum class FingerAction(val label: String) {
    NONE("none"), UNDO("undo"), REDO("redo"), PAN("pan"), ERASER("eraser"), LASSO("lasso"),
    PREVIOUS("previous_tool"), TABS("toggle_tabs"),
}

/**
 * App-wide user preferences on iPad, persisted in [NSUserDefaults]. Only settings this iPad
 * actually honours live here; editor and home both observe the same instance so toggles take
 * effect immediately in both panes.
 */
internal class IosPreferencesState(private val defaults: NSUserDefaults = NSUserDefaults.standardUserDefaults) {
    var viewRevision by mutableStateOf(0)
        private set
    fun viewsChanged() { viewRevision++ }

    var fingerDrawing by mutableStateOf(defaults.boolForKey(FINGER))
        private set
    var doubleTapAction by mutableStateOf(defaults.stringForKey(DOUBLE_TAP)?.takeIf { it in PENCIL_ACTIONS } ?: ACTION_SYSTEM)
        private set
    var squeezeAction by mutableStateOf(defaults.stringForKey(SQUEEZE)?.takeIf { it in PENCIL_ACTIONS } ?: ACTION_SYSTEM)
        private set
    var trashDays by mutableStateOf(loadInt(TRASH_DAYS_KEY, DEFAULT_TRASH_DAYS).takeIf { it in TRASH_CHOICES } ?: DEFAULT_TRASH_DAYS)
        private set
    var dateStyle by mutableStateOf(defaults.stringForKey(DATE_STYLE)?.takeIf { it in DATE_STYLES } ?: "day")
        private set
    var keepAwake by mutableStateOf(defaults.boolForKey(KEEP_AWAKE))
        private set
    var momentum by mutableStateOf(loadBool(MOMENTUM, true))
        private set
    var minimap by mutableStateOf(loadBool(MINIMAP, true))
        private set
    private var taps by mutableStateOf((2..4).associateWith { count ->
        FingerAction.entries.firstOrNull { it.name == defaults.stringForKey("gesture.tap.$count") } ?: FingerAction.NONE
    })
    fun tap(count: Int) = taps[count] ?: FingerAction.NONE
    fun updateTap(count: Int, action: FingerAction) {
        require(count in 2..4)
        taps = taps + (count to action)
        defaults.setObject(action.name, "gesture.tap.$count")
    }
    var tabsEnabled by mutableStateOf(loadBool(TABS, DEFAULT_TABS))
        private set
    var showExtensions by mutableStateOf(defaults.boolForKey(SHOW_EXT))
        private set
    var perFolderViews by mutableStateOf(defaults.boolForKey(PER_FOLDER))
        private set
    var switcherLayouts by mutableStateOf(loadLayouts())
        private set
    var sidebarRecent by mutableStateOf(loadBool(SIDEBAR_RECENT, true))
        private set
    var sidebarPinned by mutableStateOf(loadBool(SIDEBAR_PINNED, true))
        private set
    var sidebarColours by mutableStateOf(loadBool(SIDEBAR_COLOURS, true))
        private set
    var sidebarTrash by mutableStateOf(loadBool(SIDEBAR_TRASH, true))
        private set
    var preferBodyPageNumbers by mutableStateOf(loadBool(PREFER_BODY_PAGES, true))
        private set
    /** Zoom limits in percent of the width fit, or null for none. */
    var minZoom by mutableStateOf(loadLimit(MIN_ZOOM))
        private set
    var maxZoom by mutableStateOf(loadLimit(MAX_ZOOM))
        private set
    /** Tenths of a paper millimetre a second. */
    var autoScrollSpeed by mutableStateOf(loadInt(AUTOSCROLL, DEFAULT_AUTOSCROLL).coerceIn(AUTOSCROLL_RANGE))
        private set

    private val kept = ArrayList<Kept<*>>()

    /** "system", "dark" or "light". */
    var appearance by choice("app.appearance", "system", APPEARANCES)
    /** Where a note opened beside another goes: "left", "right", "top" or "bottom". */
    var splitPosition by choice("app.splitPosition", "right", SPLIT_POSITIONS)
    /** How many fingers move the page while its zoom is locked: "single", "double" or "none". */
    var zoomLockPan by choice("editor.zoomLockPan", "single", LOCK_PANS)
    var noteNameTemplate by keep("note.nameTemplate", NameTemplate.DEFAULT, { stringForKey(it) }) { key, v -> setObject(v, key) }
    var newPage by keep("note.newPage", PageSizeChoice(PageSize.A4), { key -> dictionaryForKey(key)?.let(::readPage) }) { key, v -> setObject(writePage(v), key) }
    var hidePageBorders by flag("note.hidePageBorders", false)
    var pdfHeadingBookmarks by flag("note.pdfHeadingBookmarks", true)
    /** Where home starts: "top", "last" or "shelves". */
    var homeOpensTo by choice("home.opensTo", "top", HOME_STARTS)
    var tapPreviews by flag("home.tapPreviews", false)
    var showFolderCounts by flag("home.showFolderCounts", true)
    var toolbarLook by keep("toolbar.look", ToolbarLook(), { key -> dictionaryForKey(key)?.let(::readLook) }) { key, v ->
        setObject(mapOf("position" to v.position.id, "size" to v.size.id, "floating" to if (v.floating) 1 else 0), key)
    }
    var toolbarColors by keep("toolbar.colors", ToolSettings.SWATCHES, { key -> objectForKey(key)?.let { integerForKey(key).toInt().coerceIn(1, InkPalette.MAX_SWATCHES) } }) { key, v -> setInteger(v.toLong(), key) }
    /** The bars hold only [IPAD_ITEMS]; what is left out of them never shows here. */
    var noteToolbar by keep("toolbar.note", NOTE_BAR_DEFAULT, { key -> arrayForKey(key)?.let { readLayout(it, NOTE_BAR, NOTE_BAR_DEFAULT) } }) { key, v -> setObject(writeLayout(v), key) }
    var canvasToolbar by keep("toolbar.canvas", CANVAS_BAR_DEFAULT, { key -> arrayForKey(key)?.let { readLayout(it, CANVAS_BAR, CANVAS_BAR_DEFAULT) } }) { key, v -> setObject(writeLayout(v), key) }

    /** One setting: read once, watched by the screens that show it, and written as it changes. */
    private inner class Kept<T>(private val key: String, private val default: T, read: NSUserDefaults.(String) -> T?, private val write: NSUserDefaults.(String, T) -> Unit) : ReadWriteProperty<Any?, T> {
        private val state = mutableStateOf(defaults.read(key) ?: default)
        init { kept += this }
        override fun getValue(thisRef: Any?, property: KProperty<*>): T = state.value
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: T) { state.value = value; defaults.write(key, value) }
        fun reset() { state.value = default; defaults.removeObjectForKey(key) }
    }
    private fun <T> keep(key: String, default: T, read: NSUserDefaults.(String) -> T?, write: NSUserDefaults.(String, T) -> Unit) = Kept(key, default, read, write)
    private fun flag(key: String, default: Boolean) = keep(key, default, { k -> objectForKey(k)?.let { boolForKey(k) } }) { k, v -> setBool(v, k) }
    private fun choice(key: String, default: String, among: List<String>) = keep(key, default, { k -> stringForKey(k)?.takeIf { it in among } }) { k, v -> setObject(v, k) }

    fun updateFingerDrawing(on: Boolean) { fingerDrawing = on; defaults.setBool(on, FINGER) }
    fun updateDoubleTap(action: String) { if (action in PENCIL_ACTIONS) { doubleTapAction = action; defaults.setObject(action, DOUBLE_TAP) } }
    fun updateSqueeze(action: String) { if (action in PENCIL_ACTIONS) { squeezeAction = action; defaults.setObject(action, SQUEEZE) } }
    fun updateTrashDays(days: Int) { if (days in TRASH_CHOICES) { trashDays = days; defaults.setInteger(days.toLong(), TRASH_DAYS_KEY) } }
    fun updateDateStyle(style: String) { if (style in DATE_STYLES) { dateStyle = style; defaults.setObject(style, DATE_STYLE) } }
    fun updateKeepAwake(on: Boolean) { keepAwake = on; defaults.setBool(on, KEEP_AWAKE) }
    fun updateMomentum(on: Boolean) { momentum = on; defaults.setBool(on, MOMENTUM) }
    fun updateMinimap(on: Boolean) { minimap = on; defaults.setBool(on, MINIMAP) }
    fun updateTabs(on: Boolean) { tabsEnabled = on; defaults.setBool(on, TABS) }
    fun updateShowExtensions(on: Boolean) { showExtensions = on; defaults.setBool(on, SHOW_EXT) }
    fun updatePerFolderViews(on: Boolean) { perFolderViews = on; defaults.setBool(on, PER_FOLDER) }
    fun updateSwitcherLayouts(layouts: List<ExplorerLayout>) {
        val clean = ExplorerLayout.entries.filter { it in layouts }
        if (clean.isEmpty()) return
        switcherLayouts = clean
        defaults.setObject(clean.map { it.id }, SWITCHER)
    }
    fun updateSidebarRecent(on: Boolean) { sidebarRecent = on; defaults.setBool(on, SIDEBAR_RECENT) }
    fun updateSidebarPinned(on: Boolean) { sidebarPinned = on; defaults.setBool(on, SIDEBAR_PINNED) }
    fun updateSidebarColours(on: Boolean) { sidebarColours = on; defaults.setBool(on, SIDEBAR_COLOURS) }
    fun updateSidebarTrash(on: Boolean) { sidebarTrash = on; defaults.setBool(on, SIDEBAR_TRASH) }
    fun updatePreferBodyPageNumbers(on: Boolean) { preferBodyPageNumbers = on; defaults.setBool(on, PREFER_BODY_PAGES) }
    /** A limit set past the other one moves the other along, so the range never turns inside out. */
    fun updateZoomLimits(min: Int?, max: Int?, minMoved: Boolean) {
        var low = min?.coerceIn(ZOOM_LIMITS); var high = max?.coerceIn(ZOOM_LIMITS)
        if (low != null && high != null && low > high) { if (minMoved) high = low else low = high }
        minZoom = low; maxZoom = high
        saveLimit(MIN_ZOOM, low); saveLimit(MAX_ZOOM, high)
    }
    fun updateAutoScrollSpeed(tenths: Int) {
        autoScrollSpeed = tenths.coerceIn(AUTOSCROLL_RANGE)
        defaults.setInteger(autoScrollSpeed.toLong(), AUTOSCROLL)
    }

    fun reset() {
        updateFingerDrawing(false)
        updateDoubleTap(ACTION_SYSTEM)
        updateSqueeze(ACTION_SYSTEM)
        updateTrashDays(DEFAULT_TRASH_DAYS)
        updateDateStyle("day")
        updateTabs(DEFAULT_TABS)
        updateKeepAwake(false)
        updateMomentum(true)
        updateMinimap(true)
        for (count in 2..4) updateTap(count, FingerAction.NONE)
        updateShowExtensions(false)
        updatePerFolderViews(false)
        updateSwitcherLayouts(ExplorerLayout.entries)
        updateSidebarRecent(true)
        updateSidebarPinned(true)
        updateSidebarColours(true)
        updateSidebarTrash(true)
        updatePreferBodyPageNumbers(true)
        updateZoomLimits(null, null, minMoved = true)
        updateAutoScrollSpeed(DEFAULT_AUTOSCROLL)
        NoteViews(defaults).defaults = NoteView()
        kept.forEach { it.reset() }
    }

    val doubleTapBinding: PencilBinding get() = bindingOf(doubleTapAction)
    val squeezeBinding: PencilBinding get() = bindingOf(squeezeAction)

    private fun loadBool(key: String, fallback: Boolean): Boolean =
        if (defaults.objectForKey(key) == null) fallback else defaults.boolForKey(key)

    private fun loadInt(key: String, fallback: Int): Int =
        if (defaults.objectForKey(key) == null) fallback else defaults.integerForKey(key).toInt()

    private fun loadLimit(key: String): Int? = loadInt(key, 0).takeIf { it in ZOOM_LIMITS }
    private fun saveLimit(key: String, value: Int?) = defaults.setInteger((value ?: 0).toLong(), key)

    private fun loadLayouts(): List<ExplorerLayout> {
        val raw = (defaults.stringArrayForKey(SWITCHER) ?: return ExplorerLayout.entries)
            .mapNotNull { (it as? String)?.let(ExplorerLayout::fromId) }
        return ExplorerLayout.entries.filter { it in raw }.ifEmpty { ExplorerLayout.entries }
    }

    companion object {
        val APPEARANCES = listOf("system", "dark", "light")
        val SPLIT_POSITIONS = listOf("left", "right", "top", "bottom")
        val LOCK_PANS = listOf("single", "double", "none")
        val HOME_STARTS = listOf("top", "last", "shelves")

        /** Home, the title and the panel button always lead the bar, and the pen styles live in the pen's own popup. */
        private val IPAD_ITEMS = ToolbarItem.entries.toSet() - setOf(ToolbarItem.HOME, ToolbarItem.TITLE, ToolbarItem.SIDEBAR, ToolbarItem.DASHED, ToolbarItem.CALLIGRAPHY,
            ToolbarItem.SPEED, ToolbarItem.TAPER, ToolbarItem.WAND, ToolbarItem.LAYERS)
        val NOTE_BAR: Set<ToolbarItem> = ToolbarLayout.NOTE_ITEMS intersect IPAD_ITEMS
        val CANVAS_BAR: Set<ToolbarItem> = (ToolbarLayout.CANVAS_ITEMS intersect IPAD_ITEMS) - ToolbarItem.TEXT_BOX

        val NOTE_BAR_DEFAULT: ToolbarLayout = ToolbarLayout.DEFAULT.on(NOTE_BAR)
        val CANVAS_BAR_DEFAULT: ToolbarLayout = ToolbarLayout.CANVAS_DEFAULT.on(CANVAS_BAR)

        /** This layout with only the [among] items, and no section left empty by it. */
        private fun ToolbarLayout.on(among: Set<ToolbarItem>): ToolbarLayout =
            ToolbarLayout(sections.map { s -> ToolbarSection(s.entries.filter { it.item in among }) }.filter { it.entries.isNotEmpty() })

        private fun writeLayout(layout: ToolbarLayout): List<List<String>> =
            layout.sections.map { s -> s.entries.map { (if (it.visible) "+" else "-") + it.item.id } }

        private fun readLayout(saved: List<*>, among: Set<ToolbarItem>, default: ToolbarLayout): ToolbarLayout = ToolbarLayout.fromRaw(
            saved.map { section -> (section as? List<*>).orEmpty().filterIsInstance<String>().map { it.drop(1) to it.startsWith("+") } },
            among, default,
        )

        private fun writePage(page: PageSizeChoice): Map<Any?, *> = mapOf(
            "size" to page.size.displayName, "landscape" to if (page.orientation == Orientation.LANDSCAPE) 1 else 0,
            "width" to page.customWidthMm, "height" to page.customHeightMm,
        )

        private fun readPage(saved: Map<Any?, *>): PageSizeChoice? {
            fun mm(key: String, default: Double) = ((saved[key] as? Number)?.toDouble() ?: default).coerceIn(PageSize.CUSTOM_MIN_MM, PageSize.CUSTOM_MAX_MM)
            return PageSizeChoice(
                PageSize.entries.firstOrNull { it.displayName == saved["size"] } ?: return null,
                if ((saved["landscape"] as? Number)?.toInt() == 1) Orientation.LANDSCAPE else Orientation.PORTRAIT,
                mm("width", PageSize.A4.shortMm), mm("height", PageSize.A4.longMm),
            )
        }

        private fun readLook(saved: Map<Any?, *>) = ToolbarLook(
            ToolbarPosition.fromId(saved["position"] as? String ?: ""), ToolbarSize.fromId(saved["size"] as? String ?: ""),
            (saved["floating"] as? Number)?.toInt() == 1,
        )

        const val ACTION_SYSTEM = "system"
        const val ACTION_NONE = "none"
        val ZOOM_LIMITS = 20..1600
        val AUTOSCROLL_RANGE = 1..100
        private const val DEFAULT_AUTOSCROLL = 20
        const val TRASH_FOREVER = -1
        const val DEFAULT_TRASH_DAYS = 30
        val TRASH_CHOICES = setOf(0, 7, 30, TRASH_FOREVER)
        val DATE_STYLES = setOf("relative", "day", "date")
        val PENCIL_ACTIONS = listOf(
            ACTION_SYSTEM,
            "toggle_eraser",
            "toggle_previous",
            "pen",
            "highlighter",
            "eraser",
            "select",
            "lasso",
            "undo",
            "redo",
            ACTION_NONE,
        )

        fun bindingOf(action: String): PencilBinding = when (action) {
            ACTION_SYSTEM -> PencilBinding.FollowSystem
            ACTION_NONE -> PencilBinding.None
            "pen", "highlighter", "eraser", "select", "lasso" -> PencilBinding.Tool(action)
            "undo", "redo", "toggle_previous", "toggle_eraser" -> PencilBinding.Command(action)
            else -> PencilBinding.FollowSystem
        }

        private const val FINGER = "fingerDrawing"
        private const val DOUBLE_TAP = "pencil.doubleTap"
        private const val SQUEEZE = "pencil.squeeze"
        private const val TRASH_DAYS_KEY = "home.trashDays"
        private const val DATE_STYLE = "home.dateStyle"
        private const val KEEP_AWAKE = "editor.keepAwake"
        private const val MOMENTUM = "editor.scrollMomentum"
        private const val MINIMAP = "canvas.minimap"
        private const val TABS = "home.openInTabs"
        private const val DEFAULT_TABS = true
        private const val SHOW_EXT = "home.showExtensions"
        private const val PER_FOLDER = "home.perFolderViews"
        private const val SWITCHER = "home.switcherLayouts"
        private const val SIDEBAR_RECENT = "home.sidebarRecent"
        private const val SIDEBAR_PINNED = "home.sidebarPinned"
        private const val SIDEBAR_COLOURS = "home.sidebarColours"
        private const val SIDEBAR_TRASH = "home.sidebarTrash"
        private const val PREFER_BODY_PAGES = "note.preferBodyPageNumbers"
        private const val MIN_ZOOM = "note.minZoom"
        private const val MAX_ZOOM = "note.maxZoom"
        private const val AUTOSCROLL = "note.autoScrollSpeed"
    }
}

internal val AppPreferences by lazy { IosPreferencesState() }
