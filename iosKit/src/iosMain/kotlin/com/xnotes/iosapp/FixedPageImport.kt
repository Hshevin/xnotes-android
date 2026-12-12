package com.xnotes.iosapp

import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.nativelibs.Docx
import com.xnotes.storage.ios.IosStorageLocations
import com.xnotes.storage.lite.LiteOpen
import com.xnotes.storage.lite.LiteStore
import okio.Path

internal fun Path.isWord() = name.endsWith(".docx", ignoreCase = true)
internal fun Path.isFixedPageSource() = isWord() || name.endsWith(".pdf", ignoreCase = true)
internal fun Path.importStem() = name.substringBeforeLast('.', name).trim().ifBlank { text("untitled") }

/** Files and the in-app picker both publish self-contained, independently editable notes. */
internal fun LiteStore.importFixedPage(
    folder: Path,
    name: String,
    source: Path,
    cache: Path = IosStorageLocations.cache,
): LiteOpen.Opened? = runCatching {
    if (!source.isFixedPageSource()) return null
    if (!source.isWord()) return importPdf(folder, name, source) as? LiteOpen.Opened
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
    progress: suspend (index: Int, source: Path) -> Boolean,
): ImportResult {
    var imported = 0
    val failed = mutableListOf<String>()
    for ((index, source) in files.withIndex()) {
        if (!progress(index, source)) break
        val opened = importFixedPage(folder, source.importStem(), source)
        if (opened == null) failed += source.name
        else {
            opened.session.close()
            imported++
        }
    }
    return ImportResult(imported, failed, files.size - imported - failed.size)
}
