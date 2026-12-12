package com.xnotes.iosapp

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.xnotes.explorer.ExplorerLayout
import com.xnotes.pen.pencil.PencilBinding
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
    var pdfFilterPreset by mutableStateOf(defaults.stringForKey(PDF_FILTER)?.takeIf { it in PDF_FILTERS } ?: PDF_FILTER_NONE)
        private set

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
    fun updatePdfFilterPreset(preset: String) {
        if (preset in PDF_FILTERS) { pdfFilterPreset = preset; defaults.setObject(preset, PDF_FILTER) }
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
        updatePdfFilterPreset(PDF_FILTER_NONE)
    }

    val doubleTapBinding: PencilBinding get() = bindingOf(doubleTapAction)
    val squeezeBinding: PencilBinding get() = bindingOf(squeezeAction)

    private fun loadBool(key: String, fallback: Boolean): Boolean =
        if (defaults.objectForKey(key) == null) fallback else defaults.boolForKey(key)

    private fun loadInt(key: String, fallback: Int): Int =
        if (defaults.objectForKey(key) == null) fallback else defaults.integerForKey(key).toInt()

    private fun loadLayouts(): List<ExplorerLayout> {
        val raw = (defaults.stringArrayForKey(SWITCHER) ?: return ExplorerLayout.entries)
            .mapNotNull { (it as? String)?.let(ExplorerLayout::fromId) }
        return ExplorerLayout.entries.filter { it in raw }.ifEmpty { ExplorerLayout.entries }
    }

    companion object {
        const val ACTION_SYSTEM = "system"
        const val ACTION_NONE = "none"
        const val PDF_FILTER_NONE = "none"
        const val PDF_FILTER_DARK_INVERT = "dark_invert"
        const val PDF_FILTER_SEPIA = "sepia_warm"
        val PDF_FILTERS = setOf(PDF_FILTER_NONE, PDF_FILTER_DARK_INVERT, PDF_FILTER_SEPIA)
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
        private const val PDF_FILTER = "note.pdfFilterPreset"
    }
}

internal val AppPreferences by lazy { IosPreferencesState() }
