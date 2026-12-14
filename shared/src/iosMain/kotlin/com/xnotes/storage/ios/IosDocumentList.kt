@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.xnotes.storage.ios

import com.xnotes.core.model.Rgba
import com.xnotes.core.util.DocumentKind
import com.xnotes.explorer.ExplorerEntry
import com.xnotes.kio.KFiles
import com.xnotes.storage.library.listingColors
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import okio.Path
import platform.posix.SF_DATALESS
import platform.posix.S_IFDIR
import platform.posix.S_IFMT
import platform.posix.S_IFREG
import platform.posix.lstat
import platform.posix.stat
import platform.posix.timespec

data class IosDocumentEntry(
    val path: Path,
    val kind: DocumentKind?,
    val modifiedAtMillis: Long?,
    override val size: Long = 0,
    val createdAtMillis: Long? = null,
    /** Visible direct children, when this directory can be listed. */
    val childCount: Int? = null,
    override val color: Rgba? = null,
    val placeholder: Boolean = false,
) : ExplorerEntry {
    val isFolder: Boolean get() = kind == null
    override val name: String get() = path.name
    override val isDir: Boolean get() = isFolder
    override val modified: Long get() = modifiedAtMillis ?: 0
    override val created: Long get() = createdAtMillis ?: modified
}

private fun timespec.toMillis(): Long = tv_sec * 1000 + tv_nsec / 1_000_000

/** Read file type, size and birth time together, without following a symbolic link. */
private fun visibleEntry(path: Path): IosDocumentEntry? {
    // Older iCloud providers expose a hidden .<name>.icloud file until a coordinated read.
    val legacy = path.name.startsWith('.') && path.name.endsWith(".icloud")
    val visible = if (legacy) {
        val name = path.name.removePrefix(".").removeSuffix(".icloud")
        if (name.startsWith('.') || DocumentKind.ofName(name) == null) return null
        requireNotNull(path.parent) / name
    } else path
    if (visible.name.startsWith('.')) return null
    return memScoped {
        val info = alloc<stat>()
        if (lstat(path.toString(), info.ptr) != 0) return@memScoped null
        val kind = when (info.st_mode.toInt() and S_IFMT) {
            S_IFDIR -> null
            S_IFREG -> DocumentKind.ofName(visible.name) ?: return@memScoped null
            else -> return@memScoped null
        }
        if (legacy && kind == null) return@memScoped null
        val birth = info.st_birthtimespec
        IosDocumentEntry(
            path = visible,
            placeholder = legacy || info.st_flags.toInt() and SF_DATALESS != 0,
            kind = kind,
            modifiedAtMillis = info.st_mtimespec.toMillis(),
            size = if (kind == null) 0 else info.st_size,
            createdAtMillis = birth.takeUnless { it.tv_sec == 0L && it.tv_nsec == 0L }?.toMillis(),
        )
    }
}

/** Recent, tabs and cold start use the same placeholder rules as the directory listing. */
fun iosDocumentEntry(path: Path): IosDocumentEntry? {
    val item = visibleEntry(path)
    if (item != null || path.name.startsWith('.') || DocumentKind.ofName(path.name) == null) return item
    val directory = path.parent ?: return null
    return visibleEntry(directory / ".${path.name}.icloud")
}

fun listIosDocuments(dir: Path): List<IosDocumentEntry> {
    val colors = listingColors(KFiles.system, dir)
    return KFiles.system.listOrNull(dir).orEmpty().mapNotNull { path ->
        val entry = visibleEntry(path) ?: return@mapNotNull null
        val count = if (entry.isFolder && !entry.placeholder) {
            KFiles.system.listOrNull(path)?.mapNotNull(::visibleEntry)?.distinctBy { it.path }?.size
        } else null
        entry.copy(childCount = count, color = colors[entry.name])
    }.sortedBy { it.placeholder }.distinctBy { it.path }.sortedWith(compareBy({ !it.isFolder }, { it.name.lowercase() }, { it.name }))
}
