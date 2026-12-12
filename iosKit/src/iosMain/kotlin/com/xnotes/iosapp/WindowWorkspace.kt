package com.xnotes.iosapp

import androidx.compose.runtime.*
import com.xnotes.core.tabs.TabStrip
import com.xnotes.core.util.DocumentKind
import com.xnotes.iosapp.home.HomeState
import com.xnotes.iosapp.home.nowMillis
import com.xnotes.kio.Uuids
import com.xnotes.map.SourceRef
import com.xnotes.map.source.*
import com.xnotes.storage.ios.IosStorageLocations
import com.xnotes.storage.lite.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okio.Path
import okio.Path.Companion.toPath
import platform.Foundation.NSURL
import platform.Foundation.NSUserDefaults
import platform.UIKit.UIPasteboard

internal class WindowPane(val home: HomeState) {
    val owner = Uuids.random()
    var editor by mutableStateOf<InkEditor?>(null)
    var lease: DocumentLeases.Lease? = null
    var restoreMap: MapReturn? = null
    var returnTo: MapReturn? = null
    val path get() = editor?.session?.path
    val file get() = editor?.let { FileTab(it.session.path, it.session.documentId, it.pageIndex()) }
    fun release() {
        editor?.releaseOwner()
        lease?.close()
        lease = null
    }

    fun say(message: String) {
        val model = editor
        if (model == null) home.say(message) else model.notice = message
    }
}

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
    root: Path = IosStorageLocations.documents,
    private val leases: DocumentLeases = ActiveDocuments,
    private val record: (Path) -> Unit = { documentIndex.record(it) },
) {
    val tabs = DocumentTabs(scene, defaults, root)
    val tray = WindowTray(scene, defaults)
    private val last = LastPresentationStore(defaults, root)
    private val secondary = "$scene.secondary"
    private val layoutKey = "scene.$scene.stacked"
    private val ratioKey = "scene.$scene.ratio"
    private var disposed = false
    private var started = false
    var importing by mutableStateOf<String?>(null)
        private set
    private fun home() = HomeState(defaults, prefs, onMove = tabs::followMove)
    var panes by mutableStateOf(listOf(WindowPane(home())))
        private set
    var focused by mutableStateOf(panes.first())
        private set
    var stacked by mutableStateOf(defaults.boolForKey(layoutKey))
        private set
    var ratio by mutableFloatStateOf(defaults.floatForKey(ratioKey).takeIf { it in 0.18f..0.82f } ?: 0.5f)
    var busy by mutableStateOf(false)
        private set
    val split get() = panes.size == 2
    val singleBar get() = !stacked && split && panes.all { it.editor != null }
    val hasDocument get() = panes.any { it.editor != null }
    val showTabs get() = prefs.tabsEnabled && !tabs.hidden && hasDocument && focused.editor?.readingMode != true

    fun saveRatio() = defaults.setFloat(ratio, ratioKey)

    fun close() {
        disposed = true
        panes.forEach { it.release() }
    }

    private fun runChange(action: suspend () -> Unit) {
        if (busy || disposed) return
        started = true
        busy = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try { action() }
            finally { busy = false }
        }
    }

    fun focus(pane: WindowPane) {
        if (pane !in panes || pane === focused || disposed) return
        if (singleBar) tabs.toolbar.capture()
        focused = pane
        pane.path?.let(tabs::focus)
    }

    fun syncTabs() {
        if (prefs.tabsEnabled) tabs.sync(panes.mapNotNull { it.file }, focused.path)
        else tabs.clear()
    }

    fun rememberPosition() {
        val showing = panes.mapNotNull { it.file }
        fun remember(key: String, tab: FileTab?) {
            if (tab == null) last.clear(key)
            else {
                last.save(key, tab.path, tab.page, tab.id)
                if (prefs.tabsEnabled) tabs.rememberPage(tab.path, tab.page)
            }
        }
        remember(scene, showing.firstOrNull())
        remember(secondary, showing.getOrNull(1)?.takeIf {
            showing.all { item -> DocumentKind.ofName(item.path.name) == DocumentKind.NOTE }
        })
    }

    private fun commit(next: List<WindowPane>, focus: WindowPane, strip: TabStrip? = null) {
        check(next.size in 1..2 && focus in next)
        tabs.toolbar.capture()
        val removed = panes.filterNot { it in next }
        removed.forEach { pane -> pane.file?.let { tabs.rememberPage(it.path, it.page) } }
        strip?.let(tabs::apply)
        panes = next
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
        val editor = InkEditor(session, readOnly = !held.writable) { back(pane) }
        pane.editor = editor
        fun index() { scope.launch(Dispatchers.Default) { runCatching { record(path) } } }
        index()
        editor.onSaved = { index(); leases.notifyChange() }
        editor.onRequestEnablePageIds = { index -> enablePageIds(pane, index) }
        editor.onFocus = { focus(pane) }
        editor.onReopenTab = { reopen() }
        editor.onToggleTabs = { if (prefs.tabsEnabled) tabs.toggleHidden() }
        session.note?.pages?.getOrNull(page)?.let { editor.panels.page = it }
        pane.home.opened(path, nowMillis())
    }

    private fun back(pane: WindowPane) {
        if (busy || disposed || pane !in panes) return
        val empty = WindowPane(pane.home)
        commit(panes.map { if (it === pane) empty else it }, empty)
    }

    fun openSide() {
        if (busy || split || disposed) return
        val empty = WindowPane(home().apply { go(focused.home.current) })
        commit(panes + empty, empty)
    }

    fun rotate() {
        if (!split || busy) return
        stacked = !stacked
        defaults.setBool(stacked, layoutKey)
    }

    fun swap() {
        if (!split || busy) return
        val next = tabs.strip.a?.let { tabs.strip.swapSides(it) }
        commit(panes.reversed(), focused, next)
    }

    fun keep(pane: WindowPane) {
        if (!split || pane !in panes) return
        runChange {
            if (awaitWorkspaceEditors(panes.filterNot { it === pane }.mapNotNull { it.editor })) {
                commit(listOf(pane), pane)
            }
        }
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
        val existing = tabs.keyOf(path)
        if (existing != null && !split && recovery == null && prefs.tabsEnabled) {
            return changeTabs(tabs.strip.select(existing))
        }
        runChange {
            val page = existing?.let { tabs[it]?.page } ?: 0
            replace(pane, path, page, recovery = recovery)
        }
    }

    fun duplicateView(pane: WindowPane) {
        val ref = pane.file ?: return
        if (split || pane !in panes) return
        runChange {
            if (!awaitWorkspaceEditors(listOfNotNull(pane.editor))) return@runChange
            val side = WindowPane(home().apply { go(pane.home.current) })
            replace(side, ref.path, ref.page, expected = ref.id, append = true)
        }
    }

    private suspend fun replace(
        pane: WindowPane, path: Path, page: Int, recovery: LiteRecovery? = null,
        supplied: LiteOpen.Opened? = null, expected: String? = null, append: Boolean = false,
        returnTo: MapReturn? = null, restoreMap: MapReturn? = null,
    ): Boolean {
        val ready = WindowPane(pane.home)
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
            if (owned == null) withContext(Dispatchers.Default) {
                val result = runCatching {
                    when {
                        recovery != null -> storage.restore(recovery)
                        storage.pendingRecoveries().any { it.original == path } -> null
                        else -> storage.open(path)
                    }
                }.getOrNull()
                owned = result as? LiteOpen.Opened
                error = when ((result as? LiteOpen.Refused)?.reason) {
                    LiteRefusal.NOT_FOUND -> "open_missing"
                    LiteRefusal.UNSUPPORTED_KIND -> if (DocumentKind.ofName(path.name) == DocumentKind.MIND_MAP) "open_legacy_map" else "open_unsupported"
                    LiteRefusal.FUTURE_VERSION -> "open_future"
                    else -> if (result == null) "tab_unavailable" else "open_corrupt"
                }
            }
            val opened = owned
            if (opened == null || expected != null && opened.session.documentId != expected) {
                (if (append) focused else pane).say(text(if (opened != null) "tab_unavailable" else error))
                return false
            }
            if (disposed || (!append && pane !in panes) || !awaitWorkspaceEditors(listOfNotNull(pane.editor))) return false
            ready.returnTo = returnTo
            ready.restoreMap = restoreMap
            bind(ready, opened, page, reserved)
            owned = null
            reserved = null
            commit(if (append) panes + ready else panes.map { if (it === pane) ready else it }, ready)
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
            listOfNotNull(first, last.load(secondary, pending))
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

    suspend fun incoming(url: NSURL) {
        started = true
        snapshotFlow { busy }.first { !it }
        if (disposed) return
        busy = true
        var owned: LiteOpen.Opened? = null
        val source = url.path?.toPath()
        importing = source?.takeIf { it.isFixedPageSource() }?.name
        var published = false
        try {
            val pane = focused
            val path = withContext(Dispatchers.Default) {
                val (file, opened) = SceneUrlOpener.resolveIncomingUrl(url, pane.home.current)
                owned = opened
                published = opened != null
                file
            }
            val existing = panes.firstOrNull { it.path == path && path != null }
            when {
                path == null -> pane.say(text(when {
                    source?.isWord() == true -> "import_word_failed"
                    source?.isFixedPageSource() == true -> "import_pdf_failed"
                    else -> "open_corrupt"
                }))
                existing != null -> focus(existing)
                else -> {
                    val supplied = owned
                    owned = null
                    val tab = tabs.keyOf(path)?.let(tabs::get)
                    replace(pane, path, tab?.page ?: 0, supplied = supplied, expected = tab?.id)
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

    fun closeTabs(ids: Collection<Long>) {
        if (ids.isEmpty() || busy) return
        if (ids.none { it in tabs.strip.shown }) {
            tabs.apply(tabs.strip.close(ids))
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

    fun changeTabs(next: TabStrip) {
        if (!prefs.tabsEnabled || busy || next == tabs.strip) return
        if (next.shown == tabs.strip.shown && next.order == tabs.strip.order && next.pairs == tabs.strip.pairs) {
            panes.firstOrNull { it.path == next.current?.let(tabs::get)?.path }?.let(::focus)
            return
        }
        runChange {
            if (realize(next) == Outcome.UNAVAILABLE) focused.say(text("tab_unavailable"))
        }
    }

    fun reopen() {
        if (!prefs.tabsEnabled || tabs.closed.isEmpty()) return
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
        val retained = targets.mapNotNull { target -> panes.firstOrNull { it.path == target.path && it.file?.id == target.id } }
        val owned = mutableMapOf<FileTab, LiteOpen.Opened>()
        val before = tabs.open
        try {
            for (target in targets) {
                if (retained.any { it.path == target.path }) continue
                withContext(Dispatchers.Default) {
                    target.openForSwitch(storage, null) { id -> documentIndex.locations(id).singleOrNull()?.toPath() }
                        ?.let { owned[target] = it }
                }
                if (target !in owned) return Outcome.UNAVAILABLE
            }
            val resolved = targets.map { owned[it]?.session?.path ?: it.path }
            if (resolved.distinct().size != resolved.size) return Outcome.UNAVAILABLE
            val outgoing = panes - retained.toSet()
            if (!awaitWorkspaceEditors(outgoing.mapNotNull { it.editor }) || disposed ||
                !prefs.tabsEnabled || tabs.open != before) return Outcome.BLOCKED
            val result = targets.mapIndexed { index, target ->
                retained.firstOrNull { it.path == target.path } ?: run {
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
            commit(result, focus, next)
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
        var owned: LiteOpen.Opened? = null
        try {
            withContext(Dispatchers.Default) {
                owned = ref.openForSwitch(storage, null) { null }
            }
            val opened = owned ?: return false
            if (disposed || pane !in panes || !awaitWorkspaceEditors(listOfNotNull(pane.editor))) return false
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
