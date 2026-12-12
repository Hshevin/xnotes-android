package com.xnotes.iosapp

import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.nativelibs.Docx
import com.xnotes.storage.ios.IosStorageLocations
import com.xnotes.storage.lite.LiteOpen
import com.xnotes.storage.lite.LiteStore
import okio.Path
import okio.Path.Companion.toPath

internal fun Path.isWord() = name.endsWith(".docx", ignoreCase = true)
internal fun Path.isFixedPageSource() = isWord() || name.endsWith(".pdf", ignoreCase = true)
internal fun Path.importStem() = name.substringBeforeLast('.', name)
    .trimStart { it.isWhitespace() || it == '.' }
    .map { if (it == '/' || it == '\\' || it.isISOControl()) '_' else it }
    .joinToString("").trim().ifBlank { text("untitled") }

/** Files and the in-app picker both publish self-contained, independently editable notes. */
internal fun LiteStore.importFixedPage(
    folder: Path,
    name: String,
    source: Path,
    cache: Path = IosStorageLocations.cache,
): LiteOpen.Opened? = runCatching {
    if (!source.isFixedPageSource()) return null
    if (!source.isWord()) return importPdf(folder, name, source) as? LiteOpen.Opened
    KFiles.system.createDirectories(cache)
    val temporary = cache / "docx-${Uuids.random()}.pdf"
    if (!Docx.convert(source.toString(), temporary.toString())) return null
    try {
        importPdf(folder, name, temporary) as? LiteOpen.Opened
    } finally {
        runCatching { KFiles.system.delete(temporary) }
    }
}.getOrNull()

internal data class ImportResult(val imported: Int, val failed: List<String>, val skipped: Int)

/** Run on an IO dispatcher. At most one document's decoded model is resident at a time. */
internal suspend fun LiteStore.importBatch(
    folder: Path,
    files: List<Path>,
    cache: Path = IosStorageLocations.cache,
    progress: suspend (index: Int, source: Path) -> Boolean,
): ImportResult {
    var imported = 0
    val failed = mutableListOf<String>()
    for ((index, source) in files.withIndex()) {
        if (!progress(index, source)) break
        val opened = importFixedPage(folder, source.importStem(), source, cache)
        if (opened == null) failed += source.name
        else {
            opened.session.close()
            imported++
        }
    }
    return ImportResult(imported, failed, files.size - imported - failed.size)
}

/** Snapshot a File Provider URL during the read grant, then release it before writing Documents. */
@OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
internal fun LiteStore.importCoordinated(url: platform.Foundation.NSURL, source: Path, target: Path): LiteOpen.Opened? {
    val fs = KFiles.system
    val dir = IosStorageLocations.cache / "incoming-${Uuids.random()}"
    fs.createDirectories(dir, mustCreate = true)
    try {
        val copy = dir / if (source.isWord()) "input.docx" else "input.pdf"
        var received = false
        platform.Foundation.NSFileCoordinator(filePresenter = null)
            .coordinateReadingItemAtURL(url, options = 0uL, error = null) { item ->
                val path = item?.path?.toPath() ?: return@coordinateReadingItemAtURL
                received = runCatching {
                    val info = fs.metadata(path)
                    require(info.isRegularFile && info.symlinkTarget == null)
                    if (source.isWord()) require((info.size ?: 0) <= 128L * 1024 * 1024)
                    fs.copy(path, copy)
                }.isSuccess
            }
        if (!received) return null
        return importFixedPage(target, source.importStem(), copy)
    } finally {
        runCatching { fs.deleteRecursively(dir) }
    }
}
