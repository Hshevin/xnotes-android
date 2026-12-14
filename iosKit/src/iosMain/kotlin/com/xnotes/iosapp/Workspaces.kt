package com.xnotes.iosapp

import androidx.compose.runtime.*
import com.xnotes.iosapp.home.HomeThumbs
import com.xnotes.iosapp.home.nowMillis
import com.xnotes.kio.KFiles
import com.xnotes.platform.ios.CgImageCodec
import com.xnotes.platform.ios.CgTextMeasurer
import com.xnotes.storage.ios.*
import com.xnotes.storage.library.Library
import com.xnotes.storage.lite.LiteStore
import com.xnotes.zotero.ZoteroLinkStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.Path
import platform.Foundation.NSURL

/** One immutable set per selection. A queued operation must keep its original store and index together. */
internal class WorkspaceFiles(
    val workspace: IosWorkspace,
    privateRoot: Path = IosStorageLocations.`private`,
    builtInRoot: Path = IosStorageLocations.documents,
) {
    private val records = if (workspace.builtIn) privateRoot else privateRoot / "workspaces" / workspace.id
    val store = LiteStore(KFiles.system, workspace.root, privateRoot, CgImageCodec, CgTextMeasurer, legacyDocuments = builtInRoot)
    val library = Library(KFiles.system, workspace.root, store, ::nowMillis)
    val index = IosDocumentIndex(KFiles.system, workspace.root, records / "document-index.json")
    val links = ZoteroLinkStore(KFiles.system, records / "zotero-links.json")
}

/** Resolve once at construction, so disposal callbacks still write the outgoing folder's keys. */
internal fun workspacePrefix(root: Path): String {
    if (root == IosStorageLocations.documents) return ""
    val workspace = Workspaces.current
    return if (root == workspace.root) "workspace.${workspace.id}." else "workspace.$root."
}

/** Wait as one group across scenes. No suspension between the final idle check and relinquishing ownership. */
internal suspend fun closeWorkspaceWindows(windows: Set<WindowWorkspace>): Boolean {
    while (true) {
        snapshotFlow { windows.none { it.busy } }.first { it }
        val before = windows.toList()
        val editors = before.flatMap { it.panes }.mapNotNull { it.editor }
        if (!awaitWorkspaceEditors(editors)) return false
        if (windows.toList() != before || before.any { it.busy } ||
            before.flatMap { it.panes }.mapNotNull { it.editor } != editors) continue
        before.forEach { if (it.hasDocument) it.rememberPosition() }
        before.forEach(WindowWorkspace::close)
        return true
    }
}

/** Main-thread facade shared by all scenes. Only the prepared selection holds a second access grant. */
internal object Workspaces {
    private val changes = Mutex()
    private val manager by lazy { IosWorkspaces() }
    private val windows = mutableStateSetOf<WindowWorkspace>()
    private var selected by mutableStateOf<WorkspaceFiles?>(null)
    private var folders by mutableStateOf<List<IosWorkspace>>(emptyList())
    private val initial by lazy { WorkspaceFiles(IosWorkspace("documents", "Documents", IosStorageLocations.documents, true)) }

    val ready get() = selected != null
    val files get() = selected ?: initial
    val current: IosWorkspace get() = files.workspace
    val restoreFailed get() = ready && manager.restoreFailed
    fun all(): List<IosWorkspace> = folders.ifEmpty { listOf(current) }

    fun attach(window: WindowWorkspace) { windows.add(window) }
    fun detach(window: WindowWorkspace) { windows.remove(window) }

    suspend fun initialize() = changes.withLock {
        if (!ready) {
            selected = withContext(Dispatchers.Default) { WorkspaceFiles(manager.current) }
            folders = manager.all()
        }
    }

    suspend fun add(url: NSURL): AddResult = changes.withLock {
        val result = withContext(Dispatchers.Default) { manager.add(url) }
        folders = manager.all()
        result
    }

    suspend fun switch(id: String): Boolean = changes.withLock { select(id) }

    suspend fun forget(id: String): Boolean = changes.withLock {
        if (id == current.id && (current.builtIn || !select(all().first().id))) return@withLock false
        manager.forget(id)
        folders = manager.all()
        true
    }

    private suspend fun select(id: String): Boolean {
        if (id == current.id) {
            if (current.builtIn) return true
            return withContext(Dispatchers.Default) { manager.prepareSwitch(id)?.use { true } ?: false }
        }
        var grant: IosWorkspaces.Selection? = null
        try {
            val next = withContext(Dispatchers.Default) {
                val candidate = manager.prepareSwitch(id) ?: return@withContext null
                grant = candidate
                runCatching { WorkspaceFiles(candidate.workspace) }.getOrNull()
            } ?: return false
            if (!closeWorkspaceWindows(windows)) return false
            windows.clear()
            checkNotNull(grant).commit()
            selected = next
            folders = manager.all()
            HomeThumbs.refilter()
            return true
        } finally { grant?.close() }
    }
}
