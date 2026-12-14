package com.xnotes.iosapp

import com.xnotes.core.model.Document
import com.xnotes.core.model.Page
import com.xnotes.core.model.PageSize
import com.xnotes.core.model.PageStyle
import com.xnotes.core.model.PageTemplates
import com.xnotes.core.model.sourceHeight
import com.xnotes.core.model.sourceWidth
import com.xnotes.core.text.FlowLayout
import com.xnotes.core.text.PageBox
import com.xnotes.core.text.TableStyle
import com.xnotes.edit.FlowPaste
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.nativelibs.Docx
import com.xnotes.platform.ios.CgTextMeasurer
import com.xnotes.storage.ios.IosStorageLocations
import com.xnotes.storage.lite.LiteNoteSetup
import com.xnotes.storage.lite.LiteOpen
import com.xnotes.storage.lite.LiteStore
import okio.Path
import okio.Path.Companion.toPath

internal fun Path.isWord() = name.endsWith(".docx", ignoreCase = true)
internal fun Path.isMarkdown() = name.endsWith(".md", ignoreCase = true) || name.endsWith(".markdown", ignoreCase = true)
/** A file that becomes a note of its own: a PDF or Word document on fixed pages, or markdown as typed text. */
internal fun Path.isNoteSource() = isWord() || isMarkdown() || name.endsWith(".pdf", ignoreCase = true)
// Some chat clients give a shared PDF a temporary name. Verify its header inside the read grant.
private val temporaryExtensions = setOf("", "tmp", "bin", "dat")
internal fun Path.isIncomingSource() = isNoteSource() || name.substringAfterLast('.', "").lowercase() in temporaryExtensions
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
    if (!source.isNoteSource()) return null
    if (source.isMarkdown()) return importMarkdown(folder, name, source) as? LiteOpen.Opened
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

/** Bigger than this is a book, not notes. */
private const val MAX_MARKDOWN_BYTES = 8L * 1024 * 1024

/** A note of the file's words, on the new-note defaults, with as many pages as they fill. */
private fun LiteStore.importMarkdown(folder: Path, name: String, source: Path, prefs: IosPreferencesState = AppPreferences): LiteOpen {
    val fs = KFiles.system
    require((fs.metadata(source).size ?: 0) <= MAX_MARKDOWN_BYTES)
    val words = fs.read(source) { readUtf8() }.removePrefix("\uFEFF")
    val page = prefs.newPage
    val style = prefs.newNoteStyle
    val known = style.template.let { it == null || it == PageTemplates.NONE || templates().entry(it) != null }
    val (w, h) = page.pixels(PageSize.DEFAULT_DPI).let { (x, y) -> PageSize.pxToMm(x, PageSize.DEFAULT_DPI) to PageSize.pxToMm(y, PageSize.DEFAULT_DPI) }
    return create(folder, name, LiteNoteSetup(w, h, if (known) style else PageStyle())) { doc -> doc.fillWith(words) }
}

internal fun Document.fillWith(markdown: String) {
    val layout = FlowLayout(CgTextMeasurer, CgTextMeasurer.math)
    fun frame() = layout.layout(flow, pages.map { PageBox(it.sourceWidth, it.sourceHeight) }, dpi)
    val width = pages.first().let { layout.layout(flow, listOf(PageBox(it.sourceWidth, it.sourceHeight)), dpi).pages.firstOrNull()?.contentRect?.w }
    flow.paragraphs += FlowPaste.markdown(flow, markdown, null, TableStyle(), ToolSettings.swatches(false).first(), layout, width)
    repeat(4) {
        val extra = frame().extraPagesNeeded
        if (extra <= 0) return
        repeat(extra) { blankPageSize(pages.last()).let { (w, h) -> pages += Page(w, h) } }
    }
}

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
        val copy = dir / when {
            source.isWord() -> "input.docx"
            source.isMarkdown() -> "input.md"
            else -> "input.pdf"
        }
        var received = false
        platform.Foundation.NSFileCoordinator(filePresenter = null)
            .coordinateReadingItemAtURL(url, options = 0uL, error = null) { item ->
                val path = item?.path?.toPath() ?: return@coordinateReadingItemAtURL
                received = runCatching {
                    val info = fs.metadata(path)
                    require(info.isRegularFile && info.symlinkTarget == null)
                    if (source.isWord()) require((info.size ?: 0) <= 128L * 1024 * 1024)
                    if (!source.isNoteSource()) require(fs.read(path) { readUtf8(5) == "%PDF-" })
                    fs.copy(path, copy)
                }.isSuccess
            }
        if (!received) return null
        return importFixedPage(target, source.importStem(), copy)
    } finally {
        runCatching { fs.deleteRecursively(dir) }
    }
}
