@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.xnotes.iosapp

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.xnotes.core.util.DocumentKind
import com.xnotes.kio.FileIdentity
import com.xnotes.kio.KFiles
import com.xnotes.kio.fileIdentity
import com.xnotes.storage.ios.iosDocumentEntry
import com.xnotes.storage.lite.LiteOpen
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import platform.Foundation.NSLock
import platform.Foundation.NSURL
import platform.Foundation.NSUserDefaults

/**
 * Only one pane can edit a file. A second view can scroll and zoom independently while the
 * writer saves. File changes refresh Home and update references in the tab strip.
 */
internal class DocumentLeases(private val identityOf: (Path) -> FileIdentity? = ::fileIdentity) {
    private val lock = NSLock()
    private val writers = LinkedHashMap<Long, Holder>()
    var revision by mutableIntStateOf(0)
        private set

    private data class Holder(val sceneId: String, val path: Path, val identity: FileIdentity?)
    private var nextToken = 1L

    class Lease internal constructor(
        val writable: Boolean,
        private val releaseAction: () -> Unit,
    ) : AutoCloseable {
        private var closed = false
        override fun close() {
            if (closed) return
            closed = true
            releaseAction()
        }
    }

    // Saving can atomically replace a file. Match its normalized path as well as aliases
    // of its current inode. A different pane in the same scene also needs its own lease.
    private fun holder(path: Path, identity: FileIdentity?): Holder? = writers.values.firstOrNull {
        it.path == path || identity != null && (it.identity == identity || identityOf(it.path) == identity)
    }

    fun acquire(sceneId: String, path: Path): Lease {
        val file = path.normalized()
        val identity = identityOf(file)
        lock.lock()
        val token = try {
            if (holder(file, identity) != null) null else nextToken++.also {
                writers[it] = Holder(sceneId, file, identity)
            }
        } finally { lock.unlock() }
        if (token == null) return Lease(writable = false) {}
        return Lease(writable = true) {
            lock.lock()
            val changed = try { writers.remove(token) != null } finally { lock.unlock() }
            if (changed) revision++
        }
    }

    fun isEditedElsewhere(sceneId: String, path: Path): Boolean {
        val file = path.normalized()
        val identity = identityOf(file)
        lock.lock()
        return try { holder(file, identity)?.sceneId?.let { it != sceneId } == true }
        finally { lock.unlock() }
    }

    fun inUse(path: Path): Boolean {
        val file = path.normalized()
        lock.lock()
        return try {
            writers.values.any { it.path == file || it.path.toString().startsWith("$file/") } ||
                holder(file, identityOf(file)) != null
        } finally { lock.unlock() }
    }

    private val tabs = mutableSetOf<DocumentTabs>()

    // A file operation can be initiated by either pane.
    fun register(strip: DocumentTabs) { tabs += strip }
    fun unregister(strip: DocumentTabs) { tabs -= strip }
    fun followMove(from: Path, to: Path?) {
        if (to != null) {
            lock.lock()
            try {
                for ((token, owner) in writers) if (owner.path == from) {
                    writers[token] = owner.copy(path = to, identity = identityOf(to))
                }
            } finally { lock.unlock() }
        }
        tabs.forEach { it.followMove(from, to) }
    }

    fun notifyChange() {
        revision++
    }
}

internal val ActiveDocuments = DocumentLeases()

/**
 * Lightweight per-scene cold-start reopen record: stores only the relative path under Documents
 * and the last page index while a document is open cleanly, and clears it when returning to Home.
 */
internal class LastPresentationStore(
    private val defaults: NSUserDefaults = NSUserDefaults.standardUserDefaults,
    private val root: Path = Workspaces.current.root,
    private val fs: FileSystem = KFiles.system,
) {
    private val prefix = workspacePrefix(root)
    private fun key(sceneId: String) = prefix + "scene.$sceneId.lastPresentation"

    data class Entry(val path: Path, val pageIndex: Int, val id: String? = null)

    fun save(sceneId: String, path: Path, pageIndex: Int = 0, id: String? = null) {
        if (!path.toString().startsWith("$root/")) return
        val rel = path.relativeTo(root).toString()
        defaults.setObject(id, key(sceneId) + ".id")
        defaults.setObject("${pageIndex.coerceAtLeast(0)}\t$rel", key(sceneId))
    }

    fun clear(sceneId: String) {
        defaults.removeObjectForKey(key(sceneId))
        defaults.removeObjectForKey(key(sceneId) + ".id")
    }

    fun load(sceneId: String, pendingRecoveryPaths: Set<Path> = emptySet(), onPending: () -> Unit = {}): Entry? {
        val raw = defaults.stringForKey(key(sceneId)) ?: return null
        val parts = raw.split('\t', limit = 2)
        if (parts.size != 2) return null
        val page = parts[0].toIntOrNull()?.coerceAtLeast(0) ?: 0
        val rel = parts[1].takeIf { it.isNotBlank() && !it.startsWith("/") && ".." !in it.split('/') } ?: return null
        val target = root / rel
        if (target in pendingRecoveryPaths) onPending()
        val meta = runCatching { fs.metadataOrNull(target) }.getOrElse { return null }
        val available = if (meta == null) iosDocumentEntry(target)?.placeholder == true
            else meta.isRegularFile && meta.symlinkTarget == null
        if (!available || target in pendingRecoveryPaths) {
            clear(sceneId)
            return null
        }
        val kind = DocumentKind.ofName(target.name)
        if (kind != DocumentKind.NOTE && kind != DocumentKind.CANVAS) {
            clear(sceneId)
            return null
        }
        return Entry(target, page, defaults.stringForKey(key(sceneId) + ".id"))
    }
}

/**
 * Receives files opened from the iPadOS Files app or AirDrop (`scene(_:openURLContexts:)`) for a
 * specific scene. Files already inside Documents open directly; external `.xnote` / `.xcanvas`
 * bundles are copied into Documents with a fresh independent document UUID; external PDFs and Word files import
 * as annotated notes.
 */
object SceneUrlOpener {
    private val lock = NSLock()
    private val listeners = LinkedHashMap<String, (NSURL) -> Unit>()
    private val pending = LinkedHashMap<String, MutableList<NSURL>>()

    fun deliver(sceneId: String, url: NSURL) {
        var listener: ((NSURL) -> Unit)? = null
        lock.lock()
        try {
            listener = listeners[sceneId]
            if (listener == null) pending.getOrPut(sceneId, ::mutableListOf).add(url)
        } finally {
            lock.unlock()
        }
        listener?.invoke(url)
    }

    internal fun bind(sceneId: String, onUrl: (NSURL) -> Unit): () -> Unit {
        val queued: List<NSURL>
        lock.lock()
        try {
            listeners[sceneId] = onUrl
            queued = pending.remove(sceneId).orEmpty()
        } finally {
            lock.unlock()
        }
        queued.forEach(onUrl)
        return {
            lock.lock()
            try {
                if (listeners[sceneId] === onUrl) listeners.remove(sceneId)
            } finally {
                lock.unlock()
            }
        }
    }

    internal fun resolveIncomingUrl(
        url: NSURL,
        targetDir: Path = Workspaces.current.root,
        root: Path = Workspaces.current.root,
        storage: com.xnotes.storage.lite.LiteStore = store,
    ): Pair<Path?, LiteOpen.Opened?> {
        if (!url.isFileURL()) return null to null
        val rawPath = url.path?.takeIf { it.isNotBlank() } ?: return null to null
        val normalizedRoot = KFiles.system.canonicalizeOrNull(root) ?: root
        val access = url.startAccessingSecurityScopedResource()
        try {
            val source = rawPath.toPath()
            val canonical = KFiles.system.canonicalizeOrNull(source) ?: source
            val incoming = source.isIncomingSource()
            if (!incoming && canonical.toString().startsWith("$normalizedRoot/") && "/.xnote/" !in canonical.toString()) {
                val relative = canonical.toString().removePrefix("$normalizedRoot/")
                return (root / relative) to null
            }
            if (incoming) {
                val opened = storage.importCoordinated(url, source, targetDir)
                return opened?.session?.path to opened
            }
            val kind = DocumentKind.ofName(source.name)
            if (kind != DocumentKind.NOTE && kind != DocumentKind.CANVAS) return null to null
            return storage.importBundle(targetDir, canonical) to null
        } catch (_: Throwable) {
            return null to null
        } finally {
            if (access) url.stopAccessingSecurityScopedResource()
        }
    }
}

private fun FileSystem.canonicalizeOrNull(path: Path): Path? = runCatching { canonicalize(path) }.getOrNull()
