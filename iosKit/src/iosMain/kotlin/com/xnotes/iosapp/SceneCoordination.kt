@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.xnotes.iosapp

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.xnotes.core.util.DocumentKind
import com.xnotes.kio.FileIdentity
import com.xnotes.kio.KFiles
import com.xnotes.kio.fileIdentity
import com.xnotes.storage.ios.IosStorageLocations
import com.xnotes.storage.lite.LiteOpen
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import platform.Foundation.NSLock
import platform.Foundation.NSURL
import platform.Foundation.NSUserDefaults

/**
 * Coordinates open documents across iPadOS Split View / multi-window scenes so two scenes never
 * mutate the same file at once: the first scene holds the write lease, and any second scene opening
 * the same file gets a read-only reference view (scrolling and zooming freely without saving over
 * the writer). Also broadcasts cross-scene file changes so open Home screens stay fresh.
 */
internal class DocumentLeases(private val identityOf: (Path) -> FileIdentity? = ::fileIdentity) {
    private val lock = NSLock()
    private val writers = LinkedHashMap<Any, Holder>()
    var revision by mutableIntStateOf(0)
        private set

    private data class Holder(val sceneId: String, val token: Long)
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

    private fun keyFor(path: Path): Any = identityOf(path) ?: path.normalized().toString()

    fun acquire(sceneId: String, path: Path): Lease {
        val key = keyFor(path)
        lock.lock()
        val token: Long?
        try {
            val existing = writers[key]
            if (existing != null && existing.sceneId != sceneId) {
                token = null
            } else {
                val assigned = nextToken++
                writers[key] = Holder(sceneId, assigned)
                token = assigned
            }
        } finally {
            lock.unlock()
        }
        if (token == null) return Lease(writable = false) {}
        return Lease(writable = true) {
            var changed = false
            lock.lock()
            try {
                val currentKey = writers.entries.firstOrNull { it.value.token == token }?.key
                if (currentKey != null) {
                    writers.remove(currentKey)
                    changed = true
                }
            } finally {
                lock.unlock()
            }
            if (changed) revision++
        }
    }

    fun isEditedElsewhere(sceneId: String, path: Path): Boolean {
        val key = keyFor(path)
        lock.lock()
        return try {
            val holder = writers[key]
            holder != null && holder.sceneId != sceneId
        } finally {
            lock.unlock()
        }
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
    private val root: Path = IosStorageLocations.documents,
    private val fs: FileSystem = KFiles.system,
) {
    private fun key(sceneId: String) = "scene.$sceneId.lastPresentation"

    data class Entry(val path: Path, val pageIndex: Int)

    fun save(sceneId: String, path: Path, pageIndex: Int = 0) {
        if (!path.toString().startsWith("$root/")) return
        val rel = path.relativeTo(root).toString()
        defaults.setObject("${pageIndex.coerceAtLeast(0)}\t$rel", key(sceneId))
    }

    fun clear(sceneId: String) {
        defaults.removeObjectForKey(key(sceneId))
    }

    fun load(sceneId: String, pendingRecoveryPaths: Set<Path> = emptySet()): Entry? {
        val raw = defaults.stringForKey(key(sceneId)) ?: return null
        val parts = raw.split('\t', limit = 2)
        if (parts.size != 2) return null
        val page = parts[0].toIntOrNull()?.coerceAtLeast(0) ?: 0
        val rel = parts[1].takeIf { it.isNotBlank() && !it.startsWith("/") && ".." !in it.split('/') } ?: return null
        val target = root / rel
        val meta = fs.metadataOrNull(target)
        if (meta == null || !meta.isRegularFile || meta.symlinkTarget != null || target in pendingRecoveryPaths) {
            clear(sceneId)
            return null
        }
        val kind = DocumentKind.ofName(target.name)
        if (kind != DocumentKind.NOTE && kind != DocumentKind.CANVAS) {
            clear(sceneId)
            return null
        }
        return Entry(target, page)
    }
}

/**
 * Receives files opened from the iPadOS Files app or AirDrop (`scene(_:openURLContexts:)`) for a
 * specific scene. Files already inside Documents open directly; external `.xnote` / `.xcanvas`
 * bundles are copied into Documents with a fresh independent document UUID; external PDFs import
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
        targetDir: Path = IosStorageLocations.documents,
    ): Pair<Path?, LiteOpen.Opened?> {
        val rawPath = url.path?.takeIf { it.isNotBlank() } ?: return null to null
        val root = IosStorageLocations.documents
        val normalizedRoot = KFiles.system.canonicalizeOrNull(root) ?: root
        val access = url.startAccessingSecurityScopedResource()
        try {
            val source = rawPath.toPath()
            val canonical = KFiles.system.canonicalizeOrNull(source) ?: source
            if (!source.name.endsWith(".pdf", ignoreCase = true) && canonical.toString().startsWith("$normalizedRoot/") && "/.xnote/" !in canonical.toString()) {
                val relative = canonical.toString().removePrefix("$normalizedRoot/")
                return (root / relative) to null
            }
            val lower = source.name.lowercase()
            if (lower.endsWith(".pdf")) {
                val stem = source.name.substringBeforeLast('.', source.name).ifBlank { text("untitled") }
                val opened = store.importPdf(targetDir, stem, canonical) as? LiteOpen.Opened
                return opened?.session?.path to opened
            }
            val kind = DocumentKind.ofName(source.name)
            if (kind != DocumentKind.NOTE && kind != DocumentKind.CANVAS) return null to null
            return store.importBundle(targetDir, canonical) to null
        } catch (_: Throwable) {
            return null to null
        } finally {
            if (access) url.stopAccessingSecurityScopedResource()
        }
    }
}

private fun FileSystem.canonicalizeOrNull(path: Path): Path? = runCatching { canonicalize(path) }.getOrNull()
