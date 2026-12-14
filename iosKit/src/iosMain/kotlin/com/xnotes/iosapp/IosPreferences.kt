package com.xnotes.iosapp

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.xnotes.core.tools.InkPalette
import com.xnotes.core.infinite.CanvasBackground
import com.xnotes.core.model.Orientation
import com.xnotes.core.model.PageSize
import com.xnotes.core.model.PageStyle
import com.xnotes.core.model.PageSizeChoice
import com.xnotes.core.tools.ToolbarEntry
import com.xnotes.core.tools.ToolbarItem
import com.xnotes.core.tools.ToolbarLayout
import com.xnotes.core.tools.ToolbarSection
import com.xnotes.core.util.NameTemplate
import com.xnotes.explorer.ExplorerLayout
import com.xnotes.pen.pencil.PencilBinding
import com.xnotes.settings.ToolbarLook
import com.xnotes.settings.CornerStyle
import com.xnotes.settings.ToolbarPosition
import com.xnotes.settings.ToolbarSize
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty
import platform.Foundation.NSUserDefaults

internal enum class FingerAction(val label: String) {
    NONE("none"), UNDO("undo"), REDO("redo"), PAN("pan"), ERASER("eraser"), LASSO("lasso"),
    PREVIOUS("previous_tool"), TABS("toggle_tabs"),
}

/** A defaults key and its observed value share one reader for launch, reload and reset. */
internal abstract class KeptSettings(protected val defaults: NSUserDefaults) {
    private val kept = ArrayList<Kept<*>>()
    internal val keys get() = kept.map { it.key }.toSet()

    protected inner class Kept<T>(
        val key: String,
        private val default: T,
        private val read: NSUserDefaults.(String) -> T?,
        private val write: NSUserDefaults.(String, T) -> Unit,
    ) : ReadWriteProperty<Any?, T> {
        private val state = mutableStateOf(defaults.read(key) ?: default)
        init { kept += this }
        var value: T
            get() = state.value
            set(next) { state.value = next; defaults.write(key, next) }
        override fun getValue(thisRef: Any?, property: KProperty<*>) = value
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: T) { this.value = value }
        fun reload() { state.value = defaults.read(key) ?: default }
        fun reset() { state.value = default; defaults.removeObjectForKey(key) }
    }

    protected fun <T> keep(key: String, default: T, read: NSUserDefaults.(String) -> T?, write: NSUserDefaults.(String, T) -> Unit) = Kept(key, default, read, write)
    protected fun flag(key: String, default: Boolean = false) = keep(key, default, { k -> objectForKey(k)?.let { boolForKey(k) } }) { k, v -> setBool(v, k) }
    protected fun choice(key: String, default: String, among: Collection<String>) = keep(key, default, { k -> stringForKey(k)?.takeIf { it in among } }) { k, v -> setObject(v, k) }
    protected fun integer(key: String, default: Int, clean: (Int) -> Int = { it }) =
        keep(key, default, { k -> objectForKey(k)?.let { clean(integerForKey(k).toInt()) } }) { k, v -> setInteger(v.toLong(), k) }
    protected fun number(key: String, default: Double, clean: (Double) -> Double) =
        keep(key, default, { k -> objectForKey(k)?.let { clean(doubleForKey(k)) } }) { k, v -> setDouble(v, k) }

    open fun reload() = kept.forEach { it.reload() }
    protected fun resetKept() = kept.forEach { it.reset() }
}

/**
 * App-wide user preferences on iPad, persisted in [NSUserDefaults]. Only settings this iPad
 * actually honours live here; editor and home both observe the same instance so toggles take
 * effect immediately in both panes.
 */
internal class IosPreferencesState(defaults: NSUserDefaults = NSUserDefaults.standardUserDefaults) : KeptSettings(defaults) {
    var viewRevision by mutableStateOf(0)
        private set
    fun viewsChanged() { viewRevision++ }
    var reloadRevision by mutableStateOf(0)
        private set

    var codeHighlighting by flag("code.highlighting", true)
    var fingerDrawing by flag(FINGER); private set
    var doubleTapAction by choice(DOUBLE_TAP, ACTION_SYSTEM, PENCIL_ACTIONS); private set
    var squeezeAction by choice(SQUEEZE, ACTION_SYSTEM, PENCIL_ACTIONS); private set
    var trashDays by integer(TRASH_DAYS_KEY, DEFAULT_TRASH_DAYS) { it.takeIf { it in TRASH_CHOICES } ?: DEFAULT_TRASH_DAYS }; private set
    var dateStyle by choice(DATE_STYLE, "day", DATE_STYLES); private set
    var keepAwake by flag(KEEP_AWAKE); private set
    var momentum by flag(MOMENTUM, true); private set
    var minimap by flag(MINIMAP, true); private set
    private val taps = (2..4).associateWith { count ->
        keep("gesture.tap.$count", FingerAction.NONE, { key ->
            val action = stringForKey(key)
            FingerAction.entries.firstOrNull { it.name == action }
        }) { k, v -> setObject(v.name, k) }
    }
    fun tap(count: Int) = taps[count]?.value ?: FingerAction.NONE
    fun updateTap(count: Int, action: FingerAction) {
        require(count in 2..4)
        taps.getValue(count).value = action
    }
    var tabsEnabled by flag(TABS, DEFAULT_TABS); private set
    var showExtensions by flag(SHOW_EXT); private set
    var perFolderViews by flag(PER_FOLDER); private set
    var switcherLayouts by keep(SWITCHER, ExplorerLayout.entries.toList(), { loadLayouts() }) { k, v -> setObject(v.map { it.id }, k) }
        private set
    var sidebarRecent by flag(SIDEBAR_RECENT, true); private set
    var sidebarPinned by flag(SIDEBAR_PINNED, true); private set
    var sidebarColours by flag(SIDEBAR_COLOURS, true); private set
    var sidebarTrash by flag(SIDEBAR_TRASH, true); private set
    var preferBodyPageNumbers by flag(PREFER_BODY_PAGES, true); private set
    /** Zoom limits in percent of the width fit, or null for none. */
    private fun limit(key: String) = keep<Int?>(key, null, { k -> integerForKey(k).toInt().takeIf { it in ZOOM_LIMITS } }) { k, v ->
        setInteger((v ?: 0).toLong(), k)
    }
    var minZoom by limit(MIN_ZOOM); private set
    var maxZoom by limit(MAX_ZOOM); private set
    /** Tenths of a paper millimetre a second. */
    var autoScrollSpeed by integer(AUTOSCROLL, DEFAULT_AUTOSCROLL) { it.coerceIn(AUTOSCROLL_RANGE) }; private set

    /** "system", "dark" or "light". */
    var appearance by choice("app.appearance", "system", APPEARANCES)
    var corners by keep("app.corners", CornerStyle.ROUNDED, { key -> CornerStyle.entries.find { it.id == stringForKey(key) } }) { key, v -> setObject(v.id, key) }
    /** Where a note opened beside another goes: "left", "right", "top" or "bottom". */
    var splitPosition by choice("app.splitPosition", "right", SPLIT_POSITIONS)
    /** How many fingers move the page while its zoom is locked: "single", "double" or "none". */
    var zoomLockPan by choice("editor.zoomLockPan", "single", LOCK_PANS)
    var noteNameTemplate by keep("note.nameTemplate", NameTemplate.DEFAULT, { stringForKey(it) }) { key, v -> setObject(v, key) }
    var newPage by keep("note.newPage", PageSizeChoice(PageSize.A4), { key -> dictionaryForKey(key)?.let(::readPage) }) { key, v -> setObject(writePage(v), key) }
    /** The paper a new note starts on, empty until a note's own is made the default. */
    var newNoteStyle by keep("note.newStyle", PageStyle(), { NewDocumentDefaults.style(dictionaryForKey(it)) }) { key, v -> setObject(NewDocumentDefaults.write(v), key) }
    var newCanvas by keep<CanvasBackground?>("canvas.new", null, { NewDocumentDefaults.canvas(dictionaryForKey(it)) }) { key, v ->
        if (v == null) removeObjectForKey(key) else setObject(NewDocumentDefaults.write(v), key)
    }
    var hidePageBorders by flag("note.hidePageBorders", false)
    var pdfHeadingBookmarks by flag("note.pdfHeadingBookmarks", true)
    /** Where home starts: "top", "last" or "shelves". */
    var homeOpensTo by choice("home.opensTo", "top", HOME_STARTS)
    var tapPreviews by flag("home.tapPreviews", false)
    var showFolderCounts by flag("home.showFolderCounts", true)
    var toolbarLook by keep("toolbar.look", ToolbarLook(), { key -> dictionaryForKey(key)?.let(::readLook) }) { key, v ->
        setObject(mapOf("position" to v.position.id, "size" to v.size.id, "floating" to if (v.floating) 1 else 0), key)
    }
    var toolbarColors by integer("toolbar.colors", ToolSettings.SWATCHES) { it.coerceIn(1, InkPalette.MAX_SWATCHES) }
    /** The bars hold only [IPAD_ITEMS]; what is left out of them never shows here. */
    var noteToolbar by keep("toolbar.note", NOTE_BAR_DEFAULT, { key -> arrayForKey(key)?.let { readLayout(it, NOTE_BAR, NOTE_BAR_DEFAULT) } }) { key, v -> setObject(writeLayout(v), key) }
    var canvasToolbar by keep("toolbar.canvas", CANVAS_BAR_DEFAULT, { key -> arrayForKey(key)?.let { readCanvasLayout(it) } }) { key, v -> setObject(writeLayout(v), key) }

    fun updateFingerDrawing(on: Boolean) { fingerDrawing = on }
    fun updateDoubleTap(action: String) { if (action in PENCIL_ACTIONS) doubleTapAction = action }
    fun updateSqueeze(action: String) { if (action in PENCIL_ACTIONS) squeezeAction = action }
    fun updateTrashDays(days: Int) { if (days in TRASH_CHOICES) trashDays = days }
    fun updateDateStyle(style: String) { if (style in DATE_STYLES) dateStyle = style }
    fun updateKeepAwake(on: Boolean) { keepAwake = on }
    fun updateMomentum(on: Boolean) { momentum = on }
    fun updateMinimap(on: Boolean) { minimap = on }
    fun updateTabs(on: Boolean) { tabsEnabled = on }
    fun updateShowExtensions(on: Boolean) { showExtensions = on }
    fun updatePerFolderViews(on: Boolean) { perFolderViews = on }
    fun updateSwitcherLayouts(layouts: List<ExplorerLayout>) {
        val clean = ExplorerLayout.entries.filter { it in layouts }
        if (clean.isEmpty()) return
        switcherLayouts = clean
    }
    fun updateSidebarRecent(on: Boolean) { sidebarRecent = on }
    fun updateSidebarPinned(on: Boolean) { sidebarPinned = on }
    fun updateSidebarColours(on: Boolean) { sidebarColours = on }
    fun updateSidebarTrash(on: Boolean) { sidebarTrash = on }
    fun updatePreferBodyPageNumbers(on: Boolean) { preferBodyPageNumbers = on }
    /** A limit set past the other one moves the other along, so the range never turns inside out. */
    fun updateZoomLimits(min: Int?, max: Int?, minMoved: Boolean) {
        var low = min?.coerceIn(ZOOM_LIMITS); var high = max?.coerceIn(ZOOM_LIMITS)
        if (low != null && high != null && low > high) { if (minMoved) high = low else low = high }
        minZoom = low; maxZoom = high
    }
    fun updateAutoScrollSpeed(tenths: Int) {
        autoScrollSpeed = tenths.coerceIn(AUTOSCROLL_RANGE)
    }

    override fun reload() {
        super.reload()
        viewsChanged()
        reloadRevision++
    }

    fun reset() {
        NoteViews(defaults).defaults = NoteView()
        resetKept()
    }

    val doubleTapBinding: PencilBinding get() = bindingOf(doubleTapAction)
    val squeezeBinding: PencilBinding get() = bindingOf(squeezeAction)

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
            ToolbarItem.SPEED, ToolbarItem.TAPER, ToolbarItem.LAYERS)
        val NOTE_BAR: Set<ToolbarItem> = ToolbarLayout.NOTE_ITEMS intersect IPAD_ITEMS
        val CANVAS_BAR: Set<ToolbarItem> = (ToolbarLayout.CANVAS_ITEMS intersect IPAD_ITEMS) - ToolbarItem.TEXT_BOX

        val NOTE_BAR_DEFAULT: ToolbarLayout = ToolbarLayout.DEFAULT.on(NOTE_BAR)
        /** Matches Android's note-aligned canvas bar order so common tools glide together instead of crossing paths. */
        val CANVAS_BAR_DEFAULT: ToolbarLayout = ToolbarLayout(
            listOf(
                ToolbarSection(listOf(ToolbarEntry(ToolbarItem.PEN), ToolbarEntry(ToolbarItem.HIGHLIGHTER), ToolbarEntry(ToolbarItem.ERASER))),
                ToolbarSection(listOf(ToolbarEntry(ToolbarItem.PAN), ToolbarEntry(ToolbarItem.SELECT), ToolbarEntry(ToolbarItem.LASSO), ToolbarEntry(ToolbarItem.SCREENSHOT), ToolbarEntry(ToolbarItem.AI))),
                ToolbarSection(listOf(ToolbarEntry(ToolbarItem.WAND), ToolbarEntry(ToolbarItem.TAPE), ToolbarEntry(ToolbarItem.SHAPE), ToolbarEntry(ToolbarItem.MAP), ToolbarEntry(ToolbarItem.RULER), ToolbarEntry(ToolbarItem.TEXT))),
                ToolbarSection(listOf(ToolbarEntry(ToolbarItem.IMAGE))),
                ToolbarSection(listOf(ToolbarEntry(ToolbarItem.COLORS))),
                ToolbarSection(listOf(ToolbarEntry(ToolbarItem.UNDO), ToolbarEntry(ToolbarItem.REDO))),
            ),
        )
        private val CANVAS_BAR_DEFAULT_BEFORE: ToolbarLayout = ToolbarLayout.CANVAS_DEFAULT.on(CANVAS_BAR)

        /** This layout with only the [among] items, and no section left empty by it. */
        private fun ToolbarLayout.on(among: Set<ToolbarItem>): ToolbarLayout =
            ToolbarLayout(sections.map { s -> ToolbarSection(s.entries.filter { it.item in among }) }.filter { it.entries.isNotEmpty() })

        private fun writeLayout(layout: ToolbarLayout): List<List<String>> =
            layout.sections.map { s -> s.entries.map { (if (it.visible) "+" else "-") + it.item.id } }

        private fun readLayout(saved: List<*>, among: Set<ToolbarItem>, default: ToolbarLayout): ToolbarLayout = ToolbarLayout.fromRaw(
            saved.map { section -> (section as? List<*>).orEmpty().filterIsInstance<String>().map { it.drop(1) to it.startsWith("+") } },
            among, default,
        )

        private fun readCanvasLayout(saved: List<*>): ToolbarLayout =
            readLayout(saved, CANVAS_BAR, CANVAS_BAR_DEFAULT).let { if (it == CANVAS_BAR_DEFAULT_BEFORE) CANVAS_BAR_DEFAULT else it }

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
