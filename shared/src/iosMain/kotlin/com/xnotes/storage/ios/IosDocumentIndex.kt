package com.xnotes.storage.ios

import com.xnotes.core.util.CoreLock
import com.xnotes.core.util.DocumentKind
import com.xnotes.core.util.locked
import com.xnotes.format.JsonPull
import com.xnotes.format.JsonWrite
import com.xnotes.kio.FileIdentity
import com.xnotes.kio.Uuids
import com.xnotes.kio.KFiles
import com.xnotes.kio.atomicWrite
import com.xnotes.map.source.SourceCatalog
import com.xnotes.map.source.SourceCatalogs
import com.xnotes.storage.lite.*
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath

class IosDocumentIndex(
    private val fs: FileSystem = KFiles.system,
    private val documentsRoot: Path = IosStorageLocations.documents,
    private val indexFile: Path = IosStorageLocations.`private` / "document-index.json",
) : SourceCatalogs {
    private data class Entry(val stamp: Stamp, val catalog: SourceCatalog)
    private val lock = CoreLock()
    private var dirty = false
    private val entries = load().toMutableMap()

    private fun visible(path: Path): Boolean {
        if (!path.isAbsolute || path != path.normalized() || LiteKind.of(path) == null) return false
        var current = path
        while (current != documentsRoot) {
            if (current.name.startsWith('.') || fs.metadataOrNull(current)?.symlinkTarget != null) return false
            current = current.parent ?: return false
        }
        return fs.metadataOrNull(documentsRoot)?.symlinkTarget == null
    }

    private fun inspect(path: Path): SourceCatalog? {
        if (!visible(path) || fs.metadataOrNull(path)?.isRegularFile != true) return null
        val stamp = fileStamp(path) ?: return null
        entries[path]?.takeIf { it.stamp == stamp }?.let { return it.catalog }
        return coordinateLiteRead(path) {
            // A File Provider may replace a placeholder while granting the read.
            val available = requireNotNull(fileStamp(path))
            val catalog = readLiteCatalog(fs, path)
            check(visible(path) && fileStamp(path) == available)
            entries[path] = Entry(available, catalog)
            dirty = true
            catalog
        }
    }

    override fun locations(documentId: String): List<String> = lock.locked {
        val seen = mutableSetOf<Path>()
        fun visit(directory: Path) {
            for (path in fs.list(directory)) {
                if (path.name.startsWith('.')) continue
                val metadata = fs.metadataOrNull(path) ?: continue
                if (metadata.symlinkTarget != null) continue
                if (metadata.isDirectory) visit(path)
                else if (metadata.isRegularFile && LiteKind.of(path) != null) {
                    seen.add(path)
                    // Keep a prior association on read failure so the resolver can report Unavailable.
                    try { inspect(path) } catch (_: Exception) {}
                }
            }
        }
        if (fs.metadataOrNull(documentsRoot)?.symlinkTarget == null) visit(documentsRoot)
        if (entries.keys.retainAll(seen)) dirty = true
        persist()
        entries.filterValues { it.catalog.documentId == documentId }.keys.sorted().map(Path::toString)
    }

    override fun read(location: String): SourceCatalog? = lock.locked {
        inspect(location.toPath()).also { persist() }
    }

    fun pathFor(documentId: String): Path? = locations(documentId).firstOrNull {
        try { read(it)?.documentId == documentId } catch (_: Exception) { false }
    }?.toPath()

    /** Unlike reference resolution, don't offer stale associations for unreadable files. */
    fun duplicates(path: Path): List<Path> {
        val id = runCatching { read(path.toString())?.documentId }.getOrNull() ?: return emptyList()
        return locations(id).mapNotNull { location ->
            val other = location.toPath()
            other.takeIf { it != path && runCatching { read(location)?.documentId == id }.getOrDefault(false) }
        }
    }

    fun invalidate() = lock.locked {
        entries.clear()
        dirty = true
        persist()
    }

    fun record(path: Path) = lock.locked {
        if (inspect(path) == null && entries.remove(path) != null) dirty = true
        persist()
    }

    private fun load(): Map<Path, Entry> = try {
        val p = JsonPull(fs.read(indexFile) { readUtf8() }, strict = true)
        p.beginObject()
        buildMap {
            while (p.hasNext()) {
                val relative = p.nextName().toPath()
                require(!relative.isAbsolute && relative.segments.none { it.startsWith('.') })
                val path = documentsRoot / relative
                p.beginArray()
                fun number() = p.nextNumberLiteral().toLong()
                val stamp = Stamp(FileIdentity(number(), number()), number(), number())
                val id = p.nextString()
                val kind = SourceCatalog.Kind.valueOf(p.nextString())
                val pages = if (p.peek() == JsonPull.Token.NULL) { p.nextNull(); null } else {
                    p.beginArray()
                    buildList { while (p.hasNext()) add(p.nextString()) }.also { p.endArray() }
                }
                require(Uuids.isValid(id) && id == id.lowercase())
                require(kind == SourceCatalog.Kind.NOTE || kind == SourceCatalog.Kind.CANVAS && pages == null)
                if (pages != null) require(pages.isNotEmpty() && pages.all(Uuids::isValid) && pages.toSet().size == pages.size)
                p.endArray()
                require(path !in this)
                put(path, Entry(stamp, SourceCatalog(id, kind, DocumentKind.stripSuffix(path.name), pages)))
            }
            p.endObject()
            require(p.peek() == JsonPull.Token.END_DOCUMENT)
        }
    } catch (_: Exception) {
        dirty = true
        emptyMap()
    }

    private fun persist() {
        if (!dirty) return
        try {
            val json = buildString {
                val out = JsonWrite(this).beginObject()
                for ((path, entry) in entries) {
                    val (stamp, catalog) = entry
                    out.name(path.relativeTo(documentsRoot).toString()).beginArray()
                        .value(stamp.identity.device).value(stamp.identity.inode).value(stamp.size).value(stamp.modifiedNanos)
                        .value(catalog.documentId).value(catalog.kind.name)
                    if (catalog.pageIds == null) out.nullValue() else {
                        out.beginArray()
                        catalog.pageIds.forEach(out::value)
                        out.endArray()
                    }
                    out.endArray()
                }
                out.endObject()
            }
            indexFile.parent?.let(fs::createDirectories)
            atomicWrite(fs, indexFile) { it.writeUtf8(json) }
            dirty = false
        } catch (_: Exception) { /* The next query retries. Documents remain accessible. */ }
    }
}
