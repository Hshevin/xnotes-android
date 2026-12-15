package com.xnotes.iosapp

import androidx.compose.runtime.*
import com.xnotes.core.tabs.TabStrip
import com.xnotes.core.util.DocumentKind
import com.xnotes.iosapp.home.HomeState
import com.xnotes.iosapp.home.fmt
import com.xnotes.iosapp.home.nowMillis
import com.xnotes.iosapp.home.renameError
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.map.SourceRef
import com.xnotes.map.source.*
import com.xnotes.storage.library.Library
import com.xnotes.storage.library.LibraryResult
import com.xnotes.storage.lite.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okio.Path
import okio.Path.Companion.toPath
import platform.Foundation.NSURL
import platform.Foundation.NSUserDefaults
import platform.UIKit.UIPasteboard

internal class WindowPane(val home: HomeState, val owner: String = Uuids.random()) {
    var editor by mutableStateOf<InkEditor?>(null)
    var lease: DocumentLeases.Lease? = null
    var restoreMap: MapReturn? = null
    var returnTo: MapReturn? = null
    val path get() = editor?.session?.path
    val file get() = editor?.let { FileTab(it.session.path, it.session.documentId, it.pageIndex()) }
    fun release() {
        editor?.releaseOwner()
        // The editor keeps the writing lease through its last save or recovery write.
        lease = null
    }

    fun say(message: String) {
        val model = editor
        if (model == null) home.say(message) else model.notice = message
    }
}

/** A note that cannot open because its PDF is gone: where it was to be shown, and at which page. */
internal class MissingPdf(val pane: WindowPane, val path: Path, val page: Int)

/** Copies already pointed out since the app started. */
private val warned = mutableSetOf<Path>()

/** A gesture may start in the first pane while the second one is saving. Recheck both together. */
internal suspend fun awaitWorkspaceEditors(editors: List<InkEditor>): Boolean {
    while (true) {
        val results = editors.map { it.prepareReplacement() }
        if (InkEditor.Replacement.FAILED in results) return false
        val waiting = results.indexOf(InkEditor.Replacement.WAIT)
        if (waiting < 0) return true
        snapshotFlow { editors[waiting].replacementIdle }.first { it }
    }
}

/** A window has one or two live editors. A proposed replacement owns its candidates until commit. */
internal class WindowWorkspace(
    val scene: String,
    private val scope: CoroutineScope,
    private val prefs: IosPreferencesState = AppPreferences,
    private val storage: LiteStore = store,
    private val defaults: NSUserDefaults = NSUserDefaults.standardUserDefaults,
    private val root: Path = Workspaces.current.root,
    private val leases: DocumentLeases = ActiveDocuments,
    private val worker: SaveWorker = SaveWorker.Background,
    private val locate: (String) -> Path? = documentIndex.let { index -> { id -> index.locations(id).singleOrNull()?.toPath() } },
    private val copies: (Path) -> List<Path> = documentIndex::duplicates,
    private val identify: (Path) -> String? = documentIndex.let { index -> { path -> index.read(path.toString())?.documentId } },
    internal val preload: TabPreloader = TabPreloader(scope, storage),
    private val record: (Path) -> Unit = documentIndex::record,
) {
    val tabs = DocumentTabs(scene, defaults, root).also {
        it.onMove = preload::clear
        leases.register(it)
    }
    val tray = WindowTray(scene, defaults)
    val colors = ColorTransfers(scope, this)
    private val last = LastPresentationStore(defaults, root)
    private val secondary = "$scene.secondary"
    private val layoutKey = workspacePrefix(root) + "scene.$scene.stacked"
    private val ratioKey = workspacePrefix(root) + "scene.$scene.ratio"
    private var disposed = false
    private var started = false
    var importing by mutableStateOf<String?>(null)
        private set
    private fun home() = HomeState(defaults, prefs, root, leases::followMove)
    var panes by mutableStateOf(listOf(WindowPane(home())))
        private set
    var focused by mutableStateOf(panes.first())
        private set
    var stacked by mutableStateOf(defaults.boolForKey(layoutKey))
        private set
    private var splitRatio by mutableFloatStateOf(defaults.floatForKey(ratioKey).takeIf { it in 0.18f..0.82f } ?: 0.5f)
    var ratio: Float
        get() = splitRatio
        set(value) {
            if (value != splitRatio) colors.cancelPreview()
            splitRatio = value
        }
    /** A note whose PDF cannot be found waits here for the user's answer. */
    var missing by mutableStateOf<MissingPdf?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    val split get() = panes.size == 2
    val singleBar get() = !stacked && split && panes.all { it.editor != null }
    val hasDocument get() = panes.any { it.editor != null }
    val showTabs get() = prefs.tabsEnabled && !tabs.hidden && hasDocument
    val showRestoreTabs get() = !split && prefs.tabsEnabled && !hasDocument
    val canRestoreTabs get() = showRestoreTabs && tabs.open.isNotEmpty()
    val openTabCount get() = if (showRestoreTabs) tabs.open.size else 0
    val canReopenTab get() = prefs.tabsEnabled && tabs.closed.isNotEmpty()
    val showTray get() = hasDocument && tray.items.isNotEmpty()
    val trayHost get() = if (showTabs || showTray) null else focused.editor ?: panes.firstNotNullOfOrNull { it.editor }
    val hideTools get() = showTray && tray.has(com.xnotes.core.tray.TrayItem.HIDE_TOOLBAR) && tray.toolbarHidden

    fun saveRatio() = defaults.setFloat(ratio, ratioKey)

    fun toggleToolbar() {
        if (!canResize) return
        colors.cancelPreview()
        tray.toggleToolbar()
    }

    fun close() {
        if (disposed) return
        disposed = true
        colors.cancel()
        leases.unregister(tabs)
        preload.close()
        panes.forEach { it.release() }
    }

    private fun runChange(action: suspend () -> Unit) {
        if (busy || disposed) return
        started = true
        colors.cancelPreview()
        busy = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try { action() }
            finally { busy = false }
        }
    }

    fun focus(pane: WindowPane) {
        if (pane !in panes || pane === focused || disposed) return
        focused = pane
        pane.path?.let(tabs::focus)
    }

    fun syncTabs() {
        tabs.sync(panes.mapNotNull { it.file }, focused.path)
        if (!prefs.tabsEnabled) tabs.keepVisible()
        updatePreload()
    }

    private fun updatePreload() {
        if (!prefs.tabsEnabled || disposed) return preload.clear()
        val strip = tabs.strip
        preload.update(strip.leastRecent().asReversed().filter { it in strip.used }.mapNotNull(tabs::get))
    }

    private fun rememberPages(views: List<WindowPane>) {
        if (!prefs.tabsEnabled) return
        for (pane in views) {
            // Two views of one document share a tab. Resume the view the user was reading.
            if (pane !== focused && pane.path == focused.path) continue
            pane.file?.let { tabs.rememberPage(it.path, it.page) }
        }
    }

    fun rememberPosition() {
        val showing = panes.mapNotNull { it.file }
        fun remember(key: String, tab: FileTab?) {
            if (tab == null) last.clear(key)
            else last.save(key, tab.path, tab.page, tab.id)
        }
        remember(scene, showing.firstOrNull())
        // Retain even a canvas path for recovery checks. Only a pair of paged notes reopens together.
        remember(secondary, showing.getOrNull(1))
        rememberPages(panes)
    }

    private fun commit(next: List<WindowPane>, focus: WindowPane, strip: TabStrip? = null) {
        check(next.size in 1..2 && focus in next)
        colors.cancelPreview()
        val removed = panes.filterNot { it in next }
        rememberPages(removed)
        strip?.let(tabs::apply)
        panes = next
        if (!hasDocument) { tray.preferencesOpen = false; tray.adding = false }
        focused = focus
        removed.forEach { it.release() }
        syncTabs()
        rememberPosition()
        next.forEach { it.home.revision++ }
    }

    private fun bind(pane: WindowPane, opened: LiteOpen.Opened, page: Int, lease: DocumentLeases.Lease? = null) {
        val session = opened.session
        val path = session.path
        val held = lease ?: leases.acquire(pane.owner, path)
        pane.lease = held
        val editor = InkEditor(session, worker, readOnly = !held.writable, prefs = prefs) { back(pane) }
        editor.onClosed = held::close
        pane.editor = editor
        fun index() { scope.launch(Dispatchers.Default) { runCatching { record(session.path) } } }
        index()
        if (held.writable) warnOfCopy(pane, editor, path)
        editor.onSaved = { index(); leases.notifyChange() }
        editor.onRequestEnablePageIds = { index -> enablePageIds(pane, index) }
        editor.pencilFocused = { !disposed && focused === pane && pane.editor === editor }
        editor.onFocus = { focus(pane) }
        editor.onReopenTab = { reopen() }
        editor.onPreferences = { tray.preferencesOpen = true }
        editor.onToggleTabs = {
            if (canResize && prefs.tabsEnabled) {
                colors.cancelPreview()
                tabs.toggleHidden()
            }
        }
        session.note?.pages?.getOrNull(page)?.let { editor.panels.page = it }
        pane.home.opened(path, nowMillis())
    }

    private fun back(pane: WindowPane) {
        if (busy || disposed || pane !in panes) return
        val empty = WindowPane(pane.home)
        commit(panes.map { if (it === pane) empty else it }, empty)
    }

    val canResize get() = !busy && !disposed && panes.none { it.editor?.active == true }

    fun openSide() {
        if (!canResize || split) return
        val empty = WindowPane(home().apply { go(focused.home.current) })
        commit(beside(empty), empty)
    }

    /** The open pane and a [fresh] one laid out as Preferences ask: which side of it, and which way the pair runs. */
    private fun beside(fresh: WindowPane): List<WindowPane> {
        stack(prefs.splitPosition == "top" || prefs.splitPosition == "bottom")
        return if (prefs.splitPosition == "left" || prefs.splitPosition == "top") listOf(fresh) + panes else panes + fresh
    }

    private fun stack(on: Boolean) {
        stacked = on
        defaults.setBool(on, layoutKey)
    }

    fun rotate() {
        if (!split || !canResize) return
        colors.cancelPreview()
        stack(!stacked)
    }

    /** Shows [path] with Home kept beside it. */
    fun openBeside(pane: WindowPane, path: Path) {
        if (split || pane !in panes) return open(pane, path)
        runChange {
            replace(WindowPane(home().apply { go(pane.home.current) }), path, 0, append = true, fresh = true)
        }
    }

    /** Shows two documents picked in Home side by side. */
    fun openPair(pane: WindowPane, first: Path, second: Path) {
        if (split || pane !in panes) return
        runChange {
            if (replace(pane, first, 0)) replace(WindowPane(home().apply { go(pane.home.current) }), second, 0, append = true, fresh = true)
        }
    }

    /** Opens several documents picked in Home as tabs, showing the first one. */
    fun openTabs(pane: WindowPane, paths: List<Path>) {
        if (split || !prefs.tabsEnabled || pane !in panes) return
        val unique = paths.distinct()
        if (unique.size < 2) return
        runChange {
            val first = unique.first()
            val old = tabs.keyOf(first)?.let(tabs::get)
            if (!replace(pane, first, old?.page ?: 0, pageOwner = old?.id)) return@runChange
            val known = unique.drop(1).associateWith { path -> tabs.keyOf(path)?.let(tabs::get) }
            val rest = withContext(Dispatchers.Default) {
                unique.drop(1).mapNotNull { path ->
                    known[path]
                        ?: runCatching { identify(path) }.getOrNull()?.let { FileTab(path, it) }
                        ?: storage.documentId(path)?.let { FileTab(path, it) }
                }
            }
            if (disposed || !prefs.tabsEnabled || focused.path != first) return@runChange
            if (tabs.hidden) tabs.toggleHidden()
            tabs.openBatch(first, rest)
            updatePreload()
        }
    }

    fun swap() {
        if (!split || !canResize) return
        val next = tabs.strip.a?.let { tabs.strip.swapSides(it) }
        commit(panes.reversed(), focused, next)
    }

    fun keep(pane: WindowPane) {
        if (!split || pane !in panes) return
        runChange {
            if (awaitWorkspaceEditors(panes.mapNotNull { it.editor }) && !disposed) {
                commit(listOf(pane), pane)
            }
        }
    }

    fun goHome(pane: WindowPane) {
        if (split) homeAll(pane.home.current)
        else if (!busy && pane in panes) pane.editor?.save(back = true)
    }

    fun homeAll(folder: Path? = null) {
        runChange {
            if (!awaitWorkspaceEditors(panes.mapNotNull { it.editor })) return@runChange
            val empty = WindowPane(focused.home)
            if (folder != null) empty.home.go(folder)
            commit(listOf(empty), empty)
        }
    }

    fun created(pane: WindowPane, opened: LiteOpen.Opened): Boolean {
        if (busy || disposed || pane !in panes || pane.editor != null) return false
        val ready = WindowPane(pane.home)
        bind(ready, opened, 0)
        commit(panes.map { if (it === pane) ready else it }, ready)
        leases.notifyChange()
        return true
    }

    fun open(pane: WindowPane, path: Path, recovery: LiteRecovery? = null) {
        if (pane !in panes) return
        runChange { openFile(pane, path, recovery) }
    }

    /** Activating a file in Home or Files brings back its tab group, unless targeting a specific pane. */
    private suspend fun openFile(pane: WindowPane, path: Path, recovery: LiteRecovery? = null, supplied: LiteOpen.Opened? = null) {
        val existing = tabs.keyOf(path)
        val old = existing?.let(tabs::get)
        if (existing != null && !split && recovery == null && supplied == null && prefs.tabsEnabled) {
            // Explicitly choosing this file is still valid when its saved partner has disappeared.
            if (realize(tabs.strip.select(existing)) != Outcome.UNAVAILABLE) return
        }
        replace(pane, path, old?.page ?: 0, recovery = recovery, supplied = supplied, pageOwner = old?.id)
    }

    fun duplicateView(pane: WindowPane) {
        val ref = pane.file ?: return
        if (split || pane !in panes) return
        runChange {
            if (!awaitWorkspaceEditors(listOfNotNull(pane.editor))) return@runChange
            val side = WindowPane(home().apply { go(pane.home.current) })
            replace(side, ref.path, ref.page, expected = ref.id, append = true, fresh = true)
        }
    }

    /** A writer can finish, release its lease and leave a protected copy while another pane is waiting. */
    private suspend fun readyToBind(editors: List<InkEditor>, candidates: Collection<LiteOpen.Opened>, revision: Int): Boolean {
        var checked = revision
        while (awaitWorkspaceEditors(editors) && !disposed) {
            if (candidates.isEmpty()) return true
            if (checked == leases.revision) return candidates.all { it.session.sourceIsCurrent() }
            checked = leases.revision
            val paths = candidates.map { it.session.path }.toSet()
            val clear = withContext(Dispatchers.Default) {
                runCatching { storage.pendingRecoveries().none { it.original in paths } }.getOrDefault(false)
            }
            if (!clear) return false
        }
        return false
    }

    private suspend fun replace(
        pane: WindowPane, path: Path, page: Int, recovery: LiteRecovery? = null,
        supplied: LiteOpen.Opened? = null, expected: String? = null, append: Boolean = false, fresh: Boolean = false,
        returnTo: MapReturn? = null, restoreMap: MapReturn? = null, pageOwner: String? = null,
    ): Boolean {
        val ready = if (pane.path == path && recovery == null) WindowPane(pane.home, pane.owner) else WindowPane(pane.home)
        val initialRevision = leases.revision
        var owned = supplied
        var reserved: DocumentLeases.Lease? = null
        try {
            if (recovery != null) {
                reserved = leases.acquire(ready.owner, path)
                if (!reserved.writable) {
                    pane.say(text("file_busy"))
                    return false
                }
            }
            var error = "open_corrupt"
            var pdfGone = false
            if (owned == null) withContext(Dispatchers.Default) {
                val result = runCatching {
                    when {
                        recovery != null -> storage.restore(recovery)
                        storage.pendingRecoveries().any { it.original == path } -> null
                        else -> storage.open(path)
                    }
                }.getOrNull()
                owned = result as? LiteOpen.Opened
                val reason = (result as? LiteOpen.Refused)?.reason
                pdfGone = reason == LiteRefusal.MISSING_PDF
                error = when (reason) {
                    LiteRefusal.NOT_FOUND -> "open_missing"
                    LiteRefusal.UNSUPPORTED_KIND -> if (DocumentKind.ofName(path.name) == DocumentKind.MIND_MAP) "open_legacy_map" else "open_unsupported"
                    LiteRefusal.FUTURE_VERSION -> "open_future"
                    else -> if (result == null) "tab_unavailable" else "open_corrupt"
                }
            }
            if (pdfGone) {
                missing = MissingPdf(if (append) focused else pane, path, page)
                return false
            }
            val opened = owned
            if (opened == null || expected != null && opened.session.documentId != expected) {
                (if (append) focused else pane).say(text(if (opened != null) "tab_unavailable" else error))
                return false
            }
            val current = pane.editor
            val sameFile = !append && recovery == null && current != null && pane.path == path &&
                current.session.documentId == opened.session.documentId
            if (sameFile && (!awaitWorkspaceEditors(listOf(current)) || disposed)) return false
            if (sameFile && restoreMap == null && current.session.sourceIsCurrent()) {
                pane.returnTo = returnTo
                current.session.note?.pages?.getOrNull(page)?.let {
                    current.panels.page = it
                    current.panels.scrollTo?.invoke(it)
                }
                focus(pane)
                rememberPosition()
                return true
            }
            val check = if (recovery == null) listOf(opened) else emptyList()
            if (disposed || (!append && pane !in panes)) return false
            val affected = if (append) panes.mapNotNull { it.editor } else listOfNotNull(pane.editor)
            if (!readyToBind(affected, check, initialRevision)) {
                if (!disposed && pane.editor?.warning == null) pane.say(text("tab_unavailable"))
                return false
            }
            if (sameFile && pane.lease?.writable == true) {
                // The old view can still be on screen. Transfer the lease without exposing a writable gap.
                reserved = pane.lease
                current?.onClosed = null
                pane.lease = null
            }
            ready.returnTo = returnTo
            ready.restoreMap = restoreMap
            bind(ready, opened, if (pageOwner == null || pageOwner == opened.session.documentId) page else 0, reserved)
            owned = null
            reserved = null
            commit(if (fresh) beside(ready) else if (append) panes + ready else panes.map { if (it === pane) ready else it }, ready)
            return true
        } finally {
            reserved?.close()
            owned?.session?.close()
        }
    }

    suspend fun restore() {
        val entries = withContext(Dispatchers.Default) {
            val pending = runCatching { storage.pendingRecoveries().map { it.original }.toSet() }.getOrNull()
                ?: return@withContext emptyList()
            val first = last.load(scene, pending) ?: return@withContext emptyList()
            var needsRecovery = false
            val second = last.load(secondary, pending) { needsRecovery = true }
            if (needsRecovery) {
                last.clear(scene)
                emptyList()
            } else listOfNotNull(first, second?.takeIf {
                DocumentKind.ofName(first.path.name) == DocumentKind.NOTE && DocumentKind.ofName(it.path.name) == DocumentKind.NOTE
            })
        }
        if (started || disposed || entries.isEmpty()) return
        runChange {
            val first = entries.first()
            val pair = entries.getOrNull(1)
            if (pair != null && pair.path != first.path && prefs.tabsEnabled) {
                val a = tabs.keyOf(first.path)
                val b = tabs.keyOf(pair.path)
                if (a != null && b != null && tabs.strip.pairs[a] == b &&
                    tabs[a]?.id == first.id && tabs[b]?.id == pair.id &&
                    realize(tabs.strip.select(a)) != Outcome.UNAVAILABLE) return@runChange
            }
            if (replace(focused, first.path, first.pageIndex, expected = first.id) && pair != null) {
                val other = WindowPane(home())
                if (replace(other, pair.path, pair.pageIndex, expected = pair.id, append = true)) focus(panes.first())
            }
        }
    }

    suspend fun incoming(url: NSURL) = receiveFile(url.path?.toPath()) { target ->
        SceneUrlOpener.resolveIncomingUrl(url, target, root, storage)
    }

    suspend fun droppedPdf(copy: Path, suggested: String) {
        val name = suggested.substringAfterLast('/').ifBlank { text("untitled") }
        val pdfName = if (name.endsWith(".pdf", ignoreCase = true)) name else "$name.pdf"
        val display = pdfName.toPath()
        receiveFile(display) { target ->
            val opened = storage.importFixedPage(target, display.importStem(), copy)
            opened?.session?.path to opened
        }
    }

    private suspend fun receiveFile(source: Path?, resolve: (Path) -> Pair<Path?, LiteOpen.Opened?>) {
        started = true
        snapshotFlow { busy }.first { !it }
        if (disposed) return
        colors.cancelPreview()
        busy = true
        var owned: LiteOpen.Opened? = null
        importing = source?.takeIf { it.isIncomingSource() }?.name
        var published = false
        try {
            val pane = focused
            val target = pane.home.current
            val path = withContext(Dispatchers.Default) {
                val (file, opened) = resolve(target)
                owned = opened
                published = opened != null
                file
            }
            val existing = panes.firstOrNull { it.path == path && path != null }
            when {
                path == null -> pane.say(text(when {
                    source?.isWord() == true -> "import_word_failed"
                    source?.isMarkdown() == true -> "import_markdown_failed"
                    importing != null -> "import_pdf_failed"
                    else -> "open_corrupt"
                }))
                existing != null -> focus(existing)
                else -> {
                    val supplied = owned
                    owned = null
                    openFile(pane, path, supplied = supplied)
                }
            }
        } finally {
            owned?.session?.close()
            importing = null
            if (published) leases.notifyChange()
            busy = false
        }
    }

    private enum class Outcome { APPLIED, UNAVAILABLE, BLOCKED }

    /** Reveal a background tab through the usual save and identity checks before offering its name. */
    fun requestRename(id: Long, show: (FileTab) -> Unit) {
        if (!canResize || !prefs.tabsEnabled || id !in tabs.strip) return
        if (id in tabs.strip.shown) {
            tabs[id]?.let(show)
            return
        }
        runChange {
            when (realize(tabs.strip.select(id))) {
                Outcome.APPLIED -> focused.file?.let(show)
                Outcome.UNAVAILABLE -> focused.say(text("tab_unavailable"))
                Outcome.BLOCKED -> Unit
            }
        }
    }

    fun renameTab(file: FileTab, name: String, done: (String?) -> Unit) {
        if (!canResize) return done(text("file_busy"))
        val views = panes.filter { it.path == file.path && it.file?.id == file.id }
        val owner = views.singleOrNull { it.lease?.writable == true } ?: return done(text("tab_unavailable"))
        val writer = owner.editor ?: return done(text("tab_unavailable"))
        val reference = views.firstOrNull { it !== owner }?.editor?.session
        runChange {
            if (!awaitWorkspaceEditors(listOf(writer)) || disposed || !writer.session.sourceIsCurrent()) {
                done(writer.warning ?: text("tab_unavailable"))
                return@runChange
            }
            val result = withContext(Dispatchers.Default) {
                Library(KFiles.system, root, storage).rename(writer.session, name, reference)
            }
            when (result) {
                is LibraryResult.Failure -> done(renameError(result))
                is LibraryResult.Success -> {
                    val path = result.path
                    views.forEach { it.editor?.renamed() }
                    owner.home.followMove(file.path, path)
                    for (pane in panes) {
                        val back = pane.returnTo
                        if (back?.canvasDocumentId == file.id && back.canvasLocation == file.path.toString()) {
                            pane.returnTo = back.copy(canvasLocation = path.toString())
                        }
                        if (pane !== owner) pane.home.refresh()
                    }
                    rememberPosition()
                    leases.notifyChange()
                    scope.launch(Dispatchers.Default) { runCatching { record(file.path); record(path) } }
                    done(null)
                }
            }
        }
    }

    fun closeTabs(ids: Collection<Long>) {
        if (ids.isEmpty() || busy) return
        if (ids.none { it in tabs.strip.shown }) {
            tabs.apply(tabs.strip.close(ids))
            updatePreload()
            return
        }
        runChange {
            var skipped = false
            for (next in tabs.afterClosing(ids)) {
                when (realize(next)) {
                    Outcome.UNAVAILABLE -> skipped = true
                    Outcome.BLOCKED -> return@runChange
                    Outcome.APPLIED -> {
                        if (skipped) focused.say(text("tab_unavailable"))
                        return@runChange
                    }
                }
            }
        }
    }

    fun dropTab(landing: TabLanding) {
        if (!showTabs || !canResize || tabs.strip != landing.source) return
        when (landing.action) {
            TabDrop.SWAP -> swap()
            TabDrop.REPLACE -> changeTabs(landing.next)
            TabDrop.OPEN -> changeTabs(landing.next, evenSplit = true)
        }
    }

    fun changeTabs(next: TabStrip, evenSplit: Boolean = false) {
        if (!prefs.tabsEnabled || busy || next == tabs.strip) return
        if (next.order.any { tabs[it] == null }) return
        if (next.shown == tabs.strip.shown) {
            val switchFocus = next.current != tabs.strip.current
            tabs.apply(next)
            updatePreload()
            if (switchFocus) panes.firstOrNull { it.path == next.current?.let(tabs::get)?.path }?.let(::focus)
            return
        }
        runChange {
            when (realize(next)) {
                Outcome.UNAVAILABLE -> focused.say(text("tab_unavailable"))
                Outcome.APPLIED -> if (evenSplit) { ratio = 0.5f; saveRatio() }
                Outcome.BLOCKED -> Unit
            }
        }
    }

    fun restoreTabs() {
        if (!canRestoreTabs || busy) return
        val id = tabs.restoreTarget() ?: return
        runChange {
            val first = tabs.strip.select(id)
            val candidates = buildList {
                add(first)
                for (other in tabs.strip.order) {
                    if (other in first.shown) continue
                    add(tabs.strip.select(other))
                }
            }.distinctBy { it.shown }
            for (next in candidates) {
                when (realize(next)) {
                    Outcome.APPLIED -> return@runChange
                    Outcome.BLOCKED -> return@runChange
                    Outcome.UNAVAILABLE -> continue
                }
            }
            focused.say(text("tab_unavailable"))
        }
    }

    fun reopen() {
        if (!canReopenTab) return
        runChange {
            for (ref in tabs.closed) {
                when (realize(null, ref)) {
                    Outcome.UNAVAILABLE -> tabs.discardClosed(ref)
                    else -> return@runChange
                }
            }
            focused.say(text("tab_unavailable"))
        }
    }

    private suspend fun realize(next: TabStrip?, reopening: FileTab? = null): Outcome {
        val targets = if (next == null) listOfNotNull(reopening) else next.shown.map { tabs[it] ?: return Outcome.UNAVAILABLE }
        val retained = mutableMapOf<FileTab, WindowPane>()
        fun matching(path: Path, id: String) = panes.filter { it.path == path && it.file?.id == id }
            .minByOrNull { it.editor?.readOnly == true }
        val initialRevision = leases.revision
        val owned = mutableMapOf<FileTab, LiteOpen.Opened>()
        val before = tabs.open
        try {
            for (target in targets) {
                val present = matching(target.path, target.id)
                if (present != null) {
                    retained[target] = present
                    continue
                }
                val cached = preload.take(target)
                try {
                    withContext(Dispatchers.Default) {
                        target.openForSwitch(storage, null, cached, locate)?.let { owned[target] = it }
                    }
                } finally {
                    if (cached != null && owned[target] !== cached.opened) {
                        withContext(NonCancellable + Dispatchers.Default) { cached.close() }
                    }
                }
                val candidate = owned[target]?.session ?: return Outcome.UNAVAILABLE
                matching(candidate.path, target.id)?.let {
                    retained[target] = it
                    owned.remove(target)
                    candidate.close()
                }
            }
            val resolved = targets.map { owned[it]?.session?.path ?: retained[it]?.path }
            if (resolved.distinct().size != resolved.size) return Outcome.UNAVAILABLE
            val outgoing = panes - retained.values.toSet()
            // Retained surfaces must also finish a stroke before changing size or side.
            val editors = panes.mapNotNull { it.editor }
            if (!readyToBind(editors, owned.values, initialRevision)) {
                return if (disposed || editors.any { it.warning != null }) Outcome.BLOCKED else Outcome.UNAVAILABLE
            }
            if (!prefs.tabsEnabled || tabs.open != before) return Outcome.BLOCKED
            val result = targets.mapIndexed { index, target ->
                retained[target] ?: run {
                    val pane = WindowPane(outgoing.getOrNull(index)?.home ?: home())
                    bind(pane, owned.getValue(target), target.page)
                    owned.remove(target)
                    pane
                }
            }.ifEmpty { listOf(WindowPane(focused.home)) }
            val focus = if (next?.focusB == true) result.last() else result.first()
            targets.zip(result).forEach { (old, pane) ->
                if (old.path != pane.path) tabs.followMove(old.path, pane.path)
            }
            commit(result, focus, next?.retain { tabs[it] != null })
            return Outcome.APPLIED
        } finally {
            owned.values.forEach { it.session.close() }
        }
    }

    fun followSource(pane: WindowPane, ref: SourceRef, from: MapReturn) {
        if (pane !in panes) return
        runChange {
            val status = withContext(Dispatchers.Default) {
                runCatching { SourceResolver(documentIndex).resolve(ref) }.getOrNull()
            }
            if (status !is SourceStatus.Ready) pane.say(text(sourceProblemKey(status) ?: "map2_open_failed"))
            else replace(pane, status.location.toPath(), ((status.pageNumber ?: 1) - 1).coerceAtLeast(0),
                expected = ref.documentId, returnTo = from)
        }
    }

    fun backToMap(pane: WindowPane) {
        val from = pane.returnTo ?: return
        if (pane !in panes) return
        runChange {
            val check = withContext(Dispatchers.Default) {
                runCatching { documentIndex.read(from.canvasLocation) }.getOrNull()
            }
            if (check?.kind != SourceCatalog.Kind.CANVAS || check.documentId != from.canvasDocumentId) {
                pane.say(text("map2_map_gone"))
            } else replace(pane, from.canvasLocation.toPath(), 0, expected = from.canvasDocumentId, restoreMap = from)
        }
    }

    /** Re-read a reference view when its owner releases the lease. Never promote a stale model. */
    suspend fun refreshDocuments() {
        panes.forEach { it.home.refresh() }
        snapshotFlow { busy }.first { !it }
        for (pane in panes) {
            if (disposed) return
            promote(pane)
            snapshotFlow { busy }.first { !it }
        }
    }

    fun promote(pane: WindowPane) {
        val editor = pane.editor ?: return
        val file = pane.file ?: return
        if (!editor.readOnly || pane !in panes || leases.isEditedElsewhere(pane.owner, file.path)) return
        runChange { reload(pane, file) }
    }

    private suspend fun reload(pane: WindowPane, ref: FileTab): Boolean {
        val initialRevision = leases.revision
        var owned: LiteOpen.Opened? = null
        try {
            withContext(Dispatchers.Default) {
                owned = ref.openForSwitch(storage, null) { null }
            }
            val opened = owned ?: return false
            if (disposed || pane !in panes || !readyToBind(listOfNotNull(pane.editor), listOf(opened), initialRevision)) return false
            val next = WindowPane(pane.home)
            next.restoreMap = pane.restoreMap
            next.returnTo = pane.returnTo
            pane.lease?.close()
            bind(next, opened, ref.page)
            owned = null
            commit(panes.map { if (it === pane) next else it }, if (focused === pane) next else focused)
            return true
        } finally { owned?.session?.close() }
    }

    private fun warnOfCopy(pane: WindowPane, editor: InkEditor, path: Path) {
        if (!warned.add(path)) return
        scope.launch {
            val found = withContext(Dispatchers.Default) { runCatching { record(path); copies(path) }.getOrDefault(emptyList()) }
            if (found.isEmpty() || disposed || pane.editor !== editor || editor.notice != null) return@launch
            editor.showNotice(text("duplicate_note"), text("make_independent") to { makeIndependent(pane) }, 10_000)
        }
    }

    private fun makeIndependent(pane: WindowPane) {
        val ref = pane.file ?: return
        val editor = pane.editor ?: return
        if (pane !in panes || editor.readOnly) return
        runChange {
            val views = panes.filter { it.path == ref.path }.sortedBy { it !== pane }
            if (!awaitWorkspaceEditors(views.mapNotNull { it.editor })) return@runChange
            views.forEach { it.editor?.replacing = true }
            try {
                val id = withContext(Dispatchers.Default) {
                    if (storage.makeIndependent(ref.path)) runCatching { record(ref.path); identify(ref.path) }.getOrNull() else null
                }
                if (id == null || views.any { view -> !reload(view, (view.file ?: ref).copy(id = id)) }) {
                    warned.remove(ref.path)
                    pane.say(text("make_independent_failed"))
                    return@runChange
                }
                leases.notifyChange()
                panes.firstOrNull { it.path == ref.path }?.say(text("made_independent"))
            } finally { views.forEach { it.editor?.replacing = false } }
        }
    }

    fun dismissMissing(note: MissingPdf) { if (missing === note) missing = null }

    /** Searches the work folder, then puts the PDF back when exactly the same one turns up. */
    suspend fun findPdf(note: MissingPdf): Boolean {
        val found = withContext(Dispatchers.Default) {
            val active = { coroutineContext.ensureActive() }
            val id = storage.missingPdfId(note.path) ?: return@withContext false
            val pdf = storage.findOriginalPdf(id, active) ?: return@withContext false
            storage.relinkPdf(note.path, pdf, active) == LiteRelink.RELINKED
        }
        if (found) reopen(note)
        return found
    }

    suspend fun relinkPdf(note: MissingPdf, source: Path): LiteRelink {
        val result = withContext(Dispatchers.Default) {
            val active = { coroutineContext.ensureActive() }
            storage.relinkPdf(note.path, source, active)
        }
        if (result == LiteRelink.RELINKED) reopen(note)
        return result
    }

    private fun reopen(note: MissingPdf) {
        if (missing !== note) return
        missing = null
        leases.notifyChange()
        open(note.pane.takeIf { it in panes } ?: focused, note.path)
    }

    /** The writing on blank pages, as a new note beside the one that lost its PDF. */
    suspend fun openInkOnly(note: MissingPdf): Boolean {
        val stem = DocumentKind.stripSuffix(note.path.name)
        val copy = withContext(Dispatchers.Default) { storage.inkCopy(note.path, fmt("ink_only_name", stem)) } ?: return false
        if (missing !== note) return true
        missing = null
        leases.notifyChange()
        val pane = note.pane.takeIf { it in panes } ?: focused
        runChange {
            if (replace(pane, copy.path, note.page))
                focused.editor?.showNotice(if (copy.omitted == 0) text("ink_only_opened") else fmt("ink_only_omitted", copy.omitted), durationMs = 8000)
        }
        return true
    }

    private fun enablePageIds(pane: WindowPane, page: Int) {
        val ref = pane.file?.copy(page = page) ?: return
        val editor = pane.editor ?: return
        if (pane !in panes || editor.readOnly) return
        runChange {
            if (!awaitWorkspaceEditors(listOf(editor))) return@runChange
            editor.replacing = true
            try {
                val upgraded = withContext(Dispatchers.Default) { storage.enablePageIds(ref.path) }
                if (!upgraded || !reload(pane, ref)) {
                    pane.say(text("map2_enable_failed"))
                    return@runChange
                }
                val newPane = panes.firstOrNull { it.path == ref.path && it.editor?.readOnly == false } ?: return@runChange
                val doc = newPane.editor?.session?.note ?: return@runChange
                val target = doc.pages.getOrNull(page) ?: return@runChange
                when (val offer = SourceLinks.forPage(doc, target) { Uuids.random() }) {
                    is PageLinkOffer.Ready -> {
                        UIPasteboard.generalPasteboard.string = PageLink.encode(offer.ref)
                        newPane.say(text("map2_link_copied"))
                    }
                    else -> newPane.say(text("map2_enable_failed"))
                }
            } finally { editor.replacing = false }
        }
    }
}
