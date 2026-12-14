@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.xnotes.storage.ios

import com.xnotes.kio.FileIdentity
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.kio.fileIdentity
import com.xnotes.kio.openWritable
import kotlinx.cinterop.*
import okio.Path
import okio.Path.Companion.toPath
import okio.use
import platform.Foundation.*

class IosWorkspace(val id: String, val name: String, val root: Path, val builtIn: Boolean)

enum class AddResult { ADDED, ALREADY, UNAVAILABLE, NOT_WRITABLE, OVERLAPS }

/** iOS carries the picker's scope in a regular bookmark created while access is active. */
open class WorkspaceBookmarks {
    open fun start(url: NSURL) = url.startAccessingSecurityScopedResource()
    open fun stop(url: NSURL) = url.stopAccessingSecurityScopedResource()
    open fun create(url: NSURL): NSData? = url.bookmarkDataWithOptions(0uL, null, null, null)
    open fun resolve(data: NSData): Pair<NSURL, Boolean>? = memScoped {
        val stale = alloc<BooleanVar>()
        val url = NSURL.URLByResolvingBookmarkData(data, NSURLBookmarkResolutionWithoutUI, null, stale.ptr, null)
        url?.let { it to stale.value }
    }
}

private fun writableDirectory(root: Path): Boolean = runCatching {
    val probe = root / ".xnotes-write-${Uuids.random()}"
    val handle = openWritable(probe, exclusive = true)
    try { handle.use { it.flush() } } finally { KFiles.system.delete(probe, mustExist = true) }
}.isSuccess

/** Serialize mutations on the caller's side. Bookmark resolution and write probes belong on a worker. */
class IosWorkspaces(
    private val defaults: NSUserDefaults = NSUserDefaults.standardUserDefaults,
    builtInRoot: Path = IosStorageLocations.documents,
    privateRoot: Path = checkNotNull(IosStorageLocations.`private`.parent?.parent),
    private val bookmarks: WorkspaceBookmarks = WorkspaceBookmarks(),
    private val writable: (Path) -> Boolean = ::writableDirectory,
) : AutoCloseable {
    private val fs = KFiles.system
    private val builtIn = IosWorkspace("documents", builtInRoot.name, builtInRoot, true)
    private val documents = fs.canonicalize(builtInRoot)
    private val privateDir = fs.canonicalize(privateRoot)
    private data class Entry(val workspace: IosWorkspace, val identity: FileIdentity, val data: NSData)
    private val entries = defaults.arrayForKey(FOLDERS).orEmpty().mapNotNull { raw ->
        val row = raw as? Map<*, *> ?: return@mapNotNull null
        val id = (row["id"] as? String)?.takeIf(Uuids::isValid) ?: return@mapNotNull null
        val root = (row["path"] as? String)?.toPath()?.takeIf { it.isAbsolute } ?: return@mapNotNull null
        val device = (row["device"] as? String)?.toLongOrNull() ?: return@mapNotNull null
        val inode = (row["inode"] as? String)?.toLongOrNull() ?: return@mapNotNull null
        val data = row["bookmark"] as? NSData ?: return@mapNotNull null
        Entry(IosWorkspace(id, root.name, root, false), FileIdentity(device, inode), data)
    }.associateByTo(linkedMapOf()) { it.workspace.id }

    private var active: NSURL? = null
    var current: IosWorkspace = builtIn
        private set
    val restoreFailed: Boolean

    init {
        val last = defaults.stringForKey(SELECTED)
        restoreFailed = last != null && last != builtIn.id && !switch(last)
        if (restoreFailed) defaults.removeObjectForKey(SELECTED)
    }

    fun all(): List<IosWorkspace> = listOf(builtIn) + entries.values.map { it.workspace }

    private fun persist() {
        defaults.setObject(entries.values.map {
            mapOf("id" to it.workspace.id, "path" to it.workspace.root.toString(), "bookmark" to it.data,
                "device" to it.identity.device.toString(), "inode" to it.identity.inode.toString())
        }, FOLDERS)
    }

    private fun directory(url: NSURL): Path? {
        if (!url.isFileURL()) return null
        val path = url.path?.toPath() ?: return null
        return fs.canonicalize(path).takeIf { fs.metadata(it).isDirectory }
    }

    private fun overlaps(a: Path, b: Path): Boolean {
        // On case-insensitive volumes two different spellings can still identify the same ancestor.
        fun contains(root: Path, path: Path): Boolean {
            val ancestor = generateSequence(path) { it.parent }.firstOrNull { it.segments.size == root.segments.size }
                ?: return false
            if (ancestor == root) return true
            return runCatching {
                val id = fileIdentity(root)
                id != null && fileIdentity(ancestor) == id
            }.getOrDefault(false)
        }
        return contains(a, b) || contains(b, a)
    }

    // A folder may have moved in Files since it was last selected. Never use its saved path to open it.
    private fun refreshed(entry: Entry): Entry {
        if (entry.workspace.id == current.id) return entry
        return runCatching {
            val (url, stale) = bookmarks.resolve(entry.data) ?: return entry
            if (!bookmarks.start(url)) return entry
            try { resolve(entry, url, stale) ?: entry } finally { bookmarks.stop(url) }
        }.getOrDefault(entry)
    }

    private fun resolve(entry: Entry, url: NSURL, stale: Boolean): Entry? {
        val root = directory(url) ?: return null
        val identity = fileIdentity(root) ?: return null
        val data = if (stale) bookmarks.create(url) ?: return null else entry.data
        if (!stale && root == entry.workspace.root && identity == entry.identity) return entry
        return Entry(IosWorkspace(entry.workspace.id, root.name, root, false), identity, data)
    }

    fun add(url: NSURL): AddResult {
        if (!bookmarks.start(url)) return AddResult.UNAVAILABLE
        try {
            val root = directory(url) ?: return AddResult.UNAVAILABLE
            val identity = fileIdentity(root) ?: return AddResult.UNAVAILABLE
            if (identity == fileIdentity(documents)) return AddResult.ALREADY
            if (overlaps(root, privateDir) || overlaps(root, documents)) return AddResult.OVERLAPS
            val existing = entries.values.map(::refreshed)
            val duplicate = existing.firstOrNull { it.identity == identity }
            if (existing.any { it !== duplicate && overlaps(root, it.workspace.root) }) return AddResult.OVERLAPS
            if (!writable(root)) return AddResult.NOT_WRITABLE
            // Picking a revoked grant again repairs it without losing its history.
            val data = bookmarks.create(url) ?: return AddResult.UNAVAILABLE
            val id = duplicate?.workspace?.id ?: Uuids.random()
            existing.forEach { entries[it.workspace.id] = it }
            entries[id] = Entry(IosWorkspace(id, root.name, root, false), identity, data)
            persist()
            return if (duplicate == null) AddResult.ADDED else AddResult.ALREADY
        } catch (_: Exception) {
            return AddResult.UNAVAILABLE
        } finally { bookmarks.stop(url) }
    }

    /** Keep both scopes until the UI has saved and released every outgoing editor. */
    class Selection internal constructor(val workspace: IosWorkspace, private val finish: (Boolean) -> Unit) : AutoCloseable {
        private var done = false
        fun commit() { check(!done); done = true; finish(true) }
        override fun close() { if (!done) { done = true; finish(false) } }
    }

    fun prepareSwitch(id: String): Selection? {
        if (id == builtIn.id) {
            if (!writable(builtIn.root)) return null
            return Selection(builtIn) { if (it) activate(builtIn, null) }
        }
        val saved = entries[id] ?: return null
        var held: NSURL? = null
        try {
            val (url, stale) = bookmarks.resolve(saved.data) ?: return null
            if (!bookmarks.start(url)) return null
            held = url
            val next = resolve(saved, url, stale) ?: return null
            val root = next.workspace.root
            if (overlaps(root, privateDir) || overlaps(root, documents) || !writable(root)) return null
            if (entries.values.any { it !== saved && refreshed(it).let { other ->
                    other.identity == next.identity || overlaps(root, other.workspace.root)
                } }) return null
            return Selection(next.workspace) { commit ->
                if (commit) {
                    if (next !== saved) { entries[id] = next; persist() }
                    activate(next.workspace, url)
                } else bookmarks.stop(url)
            }.also { held = null }
        } catch (_: Exception) {
            return null
        } finally { held?.let(bookmarks::stop) }
    }

    private fun activate(workspace: IosWorkspace, url: NSURL?) {
        val previous = active
        active = url
        current = workspace
        defaults.setObject(workspace.id, SELECTED)
        previous?.let(bookmarks::stop)
    }

    fun switch(id: String): Boolean {
        val selection = prepareSwitch(id) ?: return false
        selection.commit()
        return true
    }

    fun forget(id: String) {
        if (entries.remove(id) == null) return
        if (current.id == id) activate(builtIn, null)
        persist()
    }

    override fun close() { active?.let(bookmarks::stop); active = null }

    private companion object {
        const val FOLDERS = "workspaces.folders"
        const val SELECTED = "workspaces.selected"
    }
}
