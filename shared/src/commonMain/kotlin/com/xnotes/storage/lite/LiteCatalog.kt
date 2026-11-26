package com.xnotes.storage.lite

import com.xnotes.core.pal.asAssetFile
import com.xnotes.core.util.DocumentKind
import com.xnotes.format.*
import com.xnotes.kio.KFileHandle
import com.xnotes.map.source.SourceCatalog
import okio.FileSystem
import okio.Path
import okio.Source
import okio.use

/** Only the identity, anchor marker and manifest contribute to source navigation. */
internal fun readLiteCatalog(fs: FileSystem, path: Path): SourceCatalog {
    fun catalog(header: BundleHeader, manifest: Source): SourceCatalog {
        val id = requireNotNull(header.identity).documentId
        val ids = header.anchors?.let { AnchorManifest.inspectSource({ manifest }, true).orderedPageIds }
        val kind = if (ids != null || bundleFormat(manifest) == "xnote") SourceCatalog.Kind.NOTE else SourceCatalog.Kind.CANVAS
        return SourceCatalog(id, kind, DocumentKind.stripSuffix(path.name), ids)
    }
    KFileHandle(fs.openReadOnly(path)).use { handle ->
        val directory = ZipTail.read(handle, allowComment = true)
        val header = directory?.let { BundleHeader.read(handle, it) }
        if (directory != null && header != null) {
            val entry = directory.entries.single { it.name == "manifest.json" }
            return requireNotNull(ZipTail.readEntry(handle, entry) { catalog(header, it) })
        }
    }
    val file = path.asAssetFile()
    val header = BundleHeader.read(file)
    return bundleDirectory(file).use { zip -> zip.open("manifest.json").use { catalog(header, it) } }
}
