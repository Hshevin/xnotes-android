package com.xnotes.iosapp.home

import androidx.compose.runtime.*
import com.xnotes.core.model.Rgba
import com.xnotes.core.util.DocumentKind
import com.xnotes.explorer.*
import com.xnotes.iosapp.AppPreferences
import com.xnotes.iosapp.IosPreferencesState
import com.xnotes.iosapp.Workspaces
import com.xnotes.iosapp.workspacePrefix
import com.xnotes.storage.ios.IosDocumentEntry
import okio.Path
import okio.Path.Companion.toPath
import platform.Foundation.NSUserDefaults

/** Where the home screen is: a folder's files, AI, Zotero, Recent, Recovery, Trash, Preferences or About. */
internal enum class HomePane { FILES, AI, ZOTERO, RECENT, RECOVERY, TRASH, PREFERENCES, ABOUT }

/** Items copied or cut, waiting to be pasted. */
internal class Clip(val items: List<Path>, val cut: Boolean)

/** A short message at the bottom of the screen, with one action (Undo) when it has one. */
internal class Notice(val text: String, val action: String? = null, val run: (() -> Unit)? = null)

/** A document opened on this iPad, and when. */
internal class RecentDoc(val path: Path, val opened: Long)

/** All five layouts supported by the explorer. */
internal val HomeLayouts: List<ExplorerLayout> = ExplorerLayout.entries

/**
 * The home screen's state that outlives opening a document: the folder shown, the pane, the sidebar's width,
 * and the view options (global default plus optional per-folder overrides), kept between launches.
 */
internal class HomeState(
    private val defaults: NSUserDefaults = NSUserDefaults.standardUserDefaults,
    val prefs: IosPreferencesState = IosPreferencesState(defaults),
    val root: Path = Workspaces.current.root,
    private val onMove: (Path, Path?) -> Unit = { _, _ -> },
) {
    private val keyPrefix = workspacePrefix(root)

    /** The folders opened under [root], outermost first. */
    var folders by mutableStateOf(if (prefs.homeOpensTo == "last") lastFolders() else emptyList())
        private set
    var pane by mutableStateOf(HomePane.FILES)
    var rail by mutableStateOf(defaults.boolForKey(RAIL))
        private set
    // Folder and ordering changes must survive later edits from the other pane.
    val defaultView by derivedStateOf { prefs.viewRevision; loadDefaultView(defaults) }
    private val folderViews by derivedStateOf { prefs.viewRevision; loadFolderViews() }

    val view: ExplorerView
        get() = if (prefs.perFolderViews && pane == HomePane.FILES) {
            folderViews[folderKey(current)] ?: defaultView
        } else {
            defaultView
        }

    /** Folders open in the sidebar's tree. */
    var expanded by mutableStateOf(emptySet<Path>())
    /** Only this kind of file shows, or everything. Not kept, as on Android. */
    var kindFilter by mutableStateOf<EntryKind?>(null)
    /** Bumped to open Zotero settings from the top header when Zotero is connected. */
    var zoteroEditing by mutableStateOf(false)
    var zoteroConnected by mutableStateOf(false)
    var revision by mutableIntStateOf(0)
    var notice by mutableStateOf<Notice?>(null)
    /** Items picked in select mode; selecting while any are. */
    var selected by mutableStateOf(emptySet<Path>())
    val selecting: Boolean get() = selected.isNotEmpty()
    var clip by mutableStateOf<Clip?>(null)
    /** The search box's text while it is open, or null. */
    var query by mutableStateOf<String?>(null)
    /** Everything in this colour, across the top folder, in place of a folder. */
    var colorFilter by mutableStateOf<Rgba?>(null)
    /** Folders pinned to the sidebar on this iPad. */
    val pinnedFolders by derivedStateOf { prefs.viewRevision; loadPinned() }

    fun togglePinned(folder: Path) {
        val current = loadPinned()
        savePinned(if (folder in current) current - folder else current + folder)
    }

    private fun savePinned(folders: List<Path>) {
        defaults.setObject(folders.map { it.relativeTo(root).toString() }, keyPrefix + PINNED)
        prefs.viewsChanged()
    }

    private fun relativePath(raw: String?): Path? = raw?.takeIf { value ->
        value.split('/').all { it.isNotEmpty() && !it.startsWith('.') }
    }?.let { root / it }

    private fun loadPinned(): List<Path> =
        (defaults.stringArrayForKey(keyPrefix + PINNED) ?: emptyList<Any?>()).mapNotNull { relativePath(it as? String) }

    val current: Path get() = folders.lastOrNull() ?: root

    /** Documents opened on this iPad, newest first, as Android keeps them. */
    var recents by mutableStateOf(loadRecents())
        private set

    fun refresh() { recents = loadRecents(); revision++ }

    fun opened(path: Path, now: Long) = setRecents((listOf(RecentDoc(path, now)) + loadRecents().filter { it.path != path }).take(RECENT_MAX))

    /** Pins, per-folder views and Recent follow what moved from [from] to [to], or forget it when [to] is null. */
    fun followMove(from: Path, to: Path?) {
        moved(from, to)
        onMove(from, to)
        val prefix = "$from/"
        val nextPinned = pinnedFolders.mapNotNull { f ->
            val p = f.toString()
            when {
                f == from -> to
                p.startsWith(prefix) -> to?.let { "$it/${p.removePrefix(prefix)}".toPath() }
                else -> f
            }
        }
        if (nextPinned != pinnedFolders) savePinned(nextPinned)
        val fromKey = folderKey(from)
        val fromPrefix = if (fromKey.isEmpty()) "" else "$fromKey/"
        val updatedViews = LinkedHashMap<String, ExplorerView>()
        for ((k, v) in folderViews) {
            when {
                k == fromKey -> if (to != null) updatedViews[folderKey(to)] = v
                fromPrefix.isNotEmpty() && k.startsWith(fromPrefix) -> if (to != null) {
                    val toKey = folderKey(to)
                    val tail = k.removePrefix(fromPrefix)
                    updatedViews[if (toKey.isEmpty()) tail else "$toKey/$tail"] = v
                }
                else -> updatedViews[k] = v
            }
        }
        if (updatedViews != folderViews) {
            saveFolderViews(updatedViews)
        }
    }

    /** Recent follows what moved from [from] to [to], or forgets it when [to] is null. */
    fun moved(from: Path, to: Path?) {
        val prefix = "$from/"
        setRecents(loadRecents().mapNotNull { r ->
            val p = r.path.toString()
            when {
                r.path == from -> to?.let { RecentDoc(it, r.opened) }
                p.startsWith(prefix) -> to?.let { RecentDoc("$to/${p.removePrefix(prefix)}".toPath(), r.opened) }
                else -> r
            }
        })
    }

    private fun setRecents(list: List<RecentDoc>) {
        recents = list
        defaults.setObject(list.map { "${it.opened}\t${it.path.relativeTo(root)}" }, keyPrefix + RECENTS)
    }

    private fun loadRecents(): List<RecentDoc> = (defaults.stringArrayForKey(keyPrefix + RECENTS) ?: emptyList<Any?>()).mapNotNull { line ->
        val (opened, rel) = (line as? String)?.split('\t', limit = 2)?.takeIf { it.size == 2 } ?: return@mapNotNull null
        RecentDoc(relativePath(rel) ?: return@mapNotNull null, opened.toLongOrNull() ?: return@mapNotNull null)
    }

    fun go(path: Path) {
        pane = HomePane.FILES
        query = null
        colorFilter = null
        selected = emptySet()
        folders = chainTo(path)
        kindFilter = null
        defaults.setObject(if (folders.isEmpty()) "" else path.relativeTo(root).toString(), keyPrefix + LAST_FOLDER)
    }

    private fun chainTo(path: Path): List<Path> = generateSequence(path) { it.parent }.takeWhile { it != root && it.isWithin(root) }.toList().asReversed()

    /** Home checks availability on a worker, after construction. */
    private fun lastFolders(): List<Path> =
        relativePath(defaults.stringForKey(keyPrefix + LAST_FOLDER))?.let(::chainTo).orEmpty()

    fun toggleRail() { rail = !rail; defaults.setBool(rail, RAIL) }

    fun setView(v: ExplorerView) {
        if (prefs.perFolderViews && pane == HomePane.FILES) {
            val next = folderViews + (folderKey(current) to v)
            saveFolderViews(next)
        } else {
            saveDefaultView(v)
        }
    }

    fun setDefaultLayout(layout: ExplorerLayout) {
        saveDefaultView(defaultView.copy(layout = layout))
    }

    fun setEveryFolder(everyFolder: Boolean) {
        val active = view
        prefs.updatePerFolderViews(!everyFolder)
        if (everyFolder) {
            saveDefaultView(active)
        } else {
            val next = folderViews + (folderKey(current) to active)
            saveFolderViews(next)
        }
    }

    fun resetView() {
        val fresh = ExplorerView()
        if (prefs.perFolderViews && pane == HomePane.FILES) {
            val next = folderViews - folderKey(current)
            saveFolderViews(next)
        } else {
            saveDefaultView(fresh)
        }
    }

    fun resetAllViews() {
        defaults.removeObjectForKey(keyPrefix + FOLDER_VIEWS)
        saveDefaultView(ExplorerView())
    }

    private fun saveDefaultView(v: ExplorerView) {
        saveDefaultView(defaults, v)
        prefs.viewsChanged()
    }

    fun say(message: String, action: String? = null, run: (() -> Unit)? = null) { notice = Notice(message, action, run) }

    /** Shows another place: leaves select mode, the search and the colour view. */
    fun show(next: HomePane) { pane = next; query = null; colorFilter = null; selected = emptySet(); kindFilter = null }

    private fun folderKey(path: Path): String = if (path == root) "" else path.relativeTo(root).toString()

    private fun loadFolderViews(): Map<String, ExplorerView> {
        val lines = defaults.stringArrayForKey(keyPrefix + FOLDER_VIEWS) ?: return emptyMap()
        val out = LinkedHashMap<String, ExplorerView>()
        for (raw in lines) {
            val parts = (raw as? String)?.split('\n', limit = 2) ?: continue
            if (parts.size == 2) decodeView(parts[1])?.let { out[parts[0]] = it }
        }
        return out
    }

    private fun saveFolderViews(views: Map<String, ExplorerView>) {
        defaults.setObject(views.entries.map { (k, v) -> "$k\n${encodeView(v)}" }, keyPrefix + FOLDER_VIEWS)
        prefs.viewsChanged()
    }

    companion object {
        private const val RAIL = "home.rail"
        private const val LAST_FOLDER = "home.lastFolder"
        private const val LAYOUT = "home.layout"
        private const val SORT = "home.sortKey"
        private const val DESCENDING = "home.descending"
        private const val GROUP = "home.groupBy"
        private const val VIEW_BLOB = "home.viewBlob"
        private const val FOLDER_VIEWS = "home.folderViews"
        private const val RECENTS = "home.recents"
        private const val PINNED = "home.pinnedFolders"
        private const val RECENT_MAX = 40

        fun saveDefaultView(defaults: NSUserDefaults, v: ExplorerView) {
            defaults.setObject(v.layout.id, LAYOUT)
            defaults.setObject(v.sortKey.id, SORT)
            defaults.setBool(v.descending, DESCENDING)
            defaults.setObject(v.groupBy.id, GROUP)
            defaults.setObject(encodeView(v), VIEW_BLOB)
        }

        fun loadDefaultView(defaults: NSUserDefaults): ExplorerView {
            defaults.stringForKey(VIEW_BLOB)?.let(::decodeView)?.let { return it }
            val layout = ExplorerLayout.fromId(defaults.stringForKey(LAYOUT))?.takeIf { it in HomeLayouts } ?: ExplorerLayout.GRID
            val descending = if (defaults.objectForKey(DESCENDING) == null) true else defaults.boolForKey(DESCENDING)
            return ExplorerView(
                layout = layout,
                sortKey = ExplorerSortKey.fromId(defaults.stringForKey(SORT) ?: "modified"),
                descending = descending,
                groupBy = GroupBy.fromId(defaults.stringForKey(GROUP)),
            )
        }

        private fun encodeView(v: ExplorerView): String = listOf(
            v.layout.id, v.tileSize.id, v.thumb.id,
            v.showKind, v.showPages, v.showTime, v.showSize, v.showColour,
            v.groupBy.id, v.sortKey.id, v.descending, v.folders.id,
            v.compactRows, v.timelineByCreated,
        ).joinToString("\t")

        private fun decodeView(raw: String): ExplorerView? {
            val p = raw.split('\t')
            if (p.size < 14) return null
            val layout = ExplorerLayout.fromId(p[0])?.takeIf { it in HomeLayouts } ?: ExplorerLayout.GRID
            return ExplorerView(
                layout = layout,
                tileSize = TileSize.fromId(p[1]),
                thumb = ThumbShape.fromId(p[2]),
                showKind = p[3].toBooleanStrictOrNull() ?: true,
                showPages = p[4].toBooleanStrictOrNull() ?: true,
                showTime = p[5].toBooleanStrictOrNull() ?: true,
                showSize = p[6].toBooleanStrictOrNull() ?: false,
                showColour = p[7].toBooleanStrictOrNull() ?: true,
                groupBy = GroupBy.fromId(p[8]),
                sortKey = ExplorerSortKey.fromId(p[9]),
                descending = p[10].toBooleanStrictOrNull() ?: true,
                folders = FolderPlacement.fromId(p[11]),
                compactRows = p[12].toBooleanStrictOrNull() ?: false,
                timelineByCreated = p[13].toBooleanStrictOrNull() ?: true,
            )
        }
    }
}

private fun Path.isWithin(root: Path) = toString().startsWith(root.toString() + "/")

/** What an entry shows as; a note reads as a PDF note once its preview shows it marks up a PDF. */
internal fun kindOf(e: IosDocumentEntry, preview: DocPreview?): EntryKind = when (e.kind) {
    null -> EntryKind.FOLDER
    DocumentKind.CANVAS -> EntryKind.CANVAS
    DocumentKind.MIND_MAP -> EntryKind.MIND_MAP
    DocumentKind.SPLIT -> EntryKind.SPLIT
    DocumentKind.PDF -> EntryKind.PDF
    DocumentKind.NOTE -> if (preview?.pdf == true) EntryKind.PDF else EntryKind.NOTE
}

/** A document's name, without its extension unless [showExtensions] is on. */
internal fun shownName(e: IosDocumentEntry, showExtensions: Boolean = AppPreferences.showExtensions): String =
    if (e.isFolder || showExtensions) e.name else DocumentKind.stripSuffix(e.name)

/** The name of what is at [path], without a document's extension unless [showExtensions] is on. */
internal fun shownName(path: Path, showExtensions: Boolean = AppPreferences.showExtensions): String =
    if (DocumentKind.ofName(path.name) == null || showExtensions) path.name else DocumentKind.stripSuffix(path.name)
