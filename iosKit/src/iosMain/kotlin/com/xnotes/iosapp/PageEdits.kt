@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class, kotlin.time.ExperimentalTime::class)

package com.xnotes.iosapp

import androidx.compose.runtime.*
import com.xnotes.core.audio.RecordingIds
import com.xnotes.core.history.Command
import com.xnotes.core.model.*
import com.xnotes.core.template.TemplateCatalog
import com.xnotes.edit.PageOps
import com.xnotes.iosapp.home.fmt
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.platform.ios.CgTextMeasurer
import com.xnotes.platform.ios.PdfExport
import com.xnotes.platform.ios.paperRect
import kotlinx.cinterop.autoreleasepool
import kotlinx.coroutines.*
import okio.Path
import platform.Foundation.writeToFile
import platform.UIKit.UIImagePNGRepresentation
import kotlin.math.roundToInt
import kotlin.time.Clock

internal class PageEdits(private val editor: InkEditor, private val panels: DocumentPanels) {
    enum class Refusal { KEEP_ONE_PAGE, ALREADY_EMPTY, PDF_PASSWORD, PDF_FAILED, PASTE_FAILED, EXTRACT_FAILED, CHANGED, READ_ONLY }
    sealed interface Result {
        data class Done(val path: Path? = null) : Result
        data object Cancelled : Result
        data class Refused(val why: Refusal) : Result
    }

    private val session get() = editor.session
    private val note get() = session.note
    private val fs get() = KFiles.system
    private val selected = mutableStateMapOf<Page, Unit>()
    val picked: List<Page> get() {
        editor.revision
        return note?.pages.orEmpty().filter { it in selected }
    }
    val selecting get() = picked.isNotEmpty()
    val canPaste get() = PageClip.current != null
    var refusal by mutableStateOf<Refusal?>(null)
        private set

    fun toggle(page: Page) {
        if (page !in note?.pages.orEmpty()) return
        if (selected.remove(page) == null) selected[page] = Unit
    }

    fun pickAll() {
        selected.clear()
        note?.pages?.forEach { selected[it] = Unit }
    }

    fun clear() = selected.clear()

    internal fun prune() {
        if (selected.isNotEmpty()) selected.keys.retainAll(note?.pages.orEmpty().toSet())
    }

    private fun refuse(reason: Refusal): Boolean {
        refusal = reason
        return false
    }

    private fun indices(doc: Document, pages: List<Page>): List<Int> {
        val indices = PageOps.indices(doc, pages)
        return if (indices.size == pages.toSet().size) indices else emptyList()
    }

    private inline fun edit(pages: List<Page>, apply: (Document, List<Int>) -> Command?): Boolean {
        refusal = null
        if (editor.effectiveReadOnly) return refuse(Refusal.READ_ONLY)
        val done = editor.editPanel {
            val doc = note ?: return refuse(Refusal.CHANGED)
            val indices = indices(doc, pages)
            if (indices.isEmpty()) return refuse(Refusal.CHANGED)
            apply(doc, indices) ?: return refuse(Refusal.CHANGED)
        }
        if (!done) return refuse(Refusal.CHANGED)
        editor.search.pagesChanged()
        return true
    }

    fun duplicate(pages: List<Page>): Boolean {
        var first = 0
        val done = edit(pages) { doc, indices ->
            first = indices.last() + 1
            PageOps.duplicate(doc, indices, CgTextMeasurer)
        }
        if (done) {
            clear()
            panels.showPage(checkNotNull(note).pages[first])
        }
        return done
    }

    fun delete(pages: List<Page>) = remove(pages, cut = false)

    fun cut(pages: List<Page>) = remove(pages, cut = true)

    private fun remove(pages: List<Page>, cut: Boolean, expected: Capture? = null): Boolean {
        var first = 0
        val done = edit(pages) { doc, indices ->
            if (expected != null && !expected.unchanged()) return@edit null
            if (indices.size == doc.pages.size) return refuse(Refusal.KEEP_ONE_PAGE)
            first = indices.first()
            if (cut && !put(doc, indices, cut = true)) return false
            PageOps.delete(doc, indices)
        }
        if (done) {
            clear()
            val left = checkNotNull(note).pages
            if (panels.page !in left || pages.size == 1) panels.showPage(left[first.coerceAtMost(left.lastIndex)])
        }
        return done
    }

    fun move(pages: List<Page>, gap: Int) = edit(pages) { doc, _ -> PageOps.move(doc, pages, gap) }

    fun turn(pages: List<Page>, quarterTurns: Int) = edit(pages) { doc, indices ->
        if (PageTurn.normalize(quarterTurns) == 0) return@edit null
        PageOps.turn(doc, indices.map(doc.pages::get), quarterTurns)
    }

    fun erase(pages: List<Page>): Boolean = edit(pages) { doc, indices ->
        PageOps.erase(indices.map(doc.pages::get)) ?: return refuse(Refusal.ALREADY_EMPTY)
    }

    fun sizeOf(page: Page): PageSizeChoice? {
        editor.revision
        val doc = note ?: return null
        return if (page in doc.pages) PageSizeChoice.of(page.width, page.height, doc.dpi) else null
    }

    fun canResize(page: Page) = !editor.effectiveReadOnly && page.pdfPage == null && sizeOf(page) != null

    fun resize(pages: List<Page>, choice: PageSizeChoice) = edit(pages) { doc, indices ->
        PageOps.resize(doc, indices.map(doc.pages::get), choice)
    }

    private val coverPage get() = note?.pages?.firstOrNull()?.takeIf { it.cover }
    val cover: PageStyle? get() {
        editor.revision
        return coverPage?.style
    }

    fun setCover(style: PageStyle, catalog: TemplateCatalog): Boolean {
        val first = note?.pages?.firstOrNull() ?: return refuse(Refusal.CHANGED)
        val done = edit(listOf(first)) { doc, _ ->
            if (first.cover && first.style == style) return@edit null
            if (!runCatching { catalog.embed(doc, style.template, session.pageAssets) }.getOrDefault(false)) return@edit null
            if (first.cover) SetPageStyleCommand(first, first.style, style).also { it.redo() }
            else PageOps.insert(doc, 0, listOf(PageOps.cover(doc, style)))
        }
        if (done) panels.showPage(checkNotNull(coverPage))
        return done
    }

    fun removeCover(): Boolean = coverPage?.let { delete(listOf(it)) } ?: refuse(Refusal.CHANGED)

    fun copy(pages: List<Page>): Boolean {
        refusal = null
        if (!editor.preparePanelChange()) return refuse(Refusal.CHANGED)
        val doc = note ?: return refuse(Refusal.CHANGED)
        val picked = indices(doc, pages)
        if (picked.isEmpty()) return refuse(Refusal.CHANGED)
        return put(doc, picked, cut = false)
    }

    private fun put(doc: Document, indices: List<Int>, cut: Boolean): Boolean {
        val clip = runCatching { PageClip.make(doc, indices, cut) }.getOrNull() ?: return refuse(Refusal.PASTE_FAILED)
        PageClip.put(clip)
        return true
    }

    private inner class Capture(val doc: Document, after: Page? = null) {
        val path = session.path
        val base = doc.pdfFile
        val dpi = doc.dpi
        val previous = after?.let { Page(it.width, it.height) }
        private val revision = editor.revision
        private val editRevision = session.editRevision
        private val identity = doc.identity
        private val scope = doc.pageReferenceScope

        fun unchanged() = !editor.effectiveReadOnly && !editor.active && editor.textSurface?.composing != true &&
            editor.revision == revision && session.editRevision == editRevision &&
            session.path == path && note === doc && doc.identity == identity && doc.pageReferenceScope === scope && doc.pdfFile == base
    }

    private data class Insertion(
        val pages: List<Page>, val joined: PagePdf.Joined?, val marks: List<Bookmark> = emptyList(),
        val templates: Map<String, String> = emptyMap(), val packages: Map<String, Path> = emptyMap(),
    )

    suspend fun paste(after: Page): Result {
        val clip = PageClip.current ?: return Result.Refused(Refusal.PASTE_FAILED)
        clip.acquire()
        try {
            return insert(after, Refusal.PASTE_FAILED) { source, dir, checkActive ->
                val cargo = clip.cargo
                val home = clip.isHome(source.doc)
                val target = Document(dpi = source.dpi)
                val joined = if (home || clip.source == null) null else
                    PagePdf.join(source.base, clip.source, cargo.pdfIndices, dir / "source.pdf", checkActive)
                val pages = if (home) cargo.unpackHome(target, CgTextMeasurer)
                    else cargo.unpack(target, joined?.first, CgTextMeasurer)
                val packages = if (home) emptyMap() else clip.retain(pages, target.templatePackages, dir)
                Insertion(pages, joined, if (home && !clip.cut) emptyList() else cargo.bookmarks, target.templates, packages)
            }
        } finally { clip.release() }
    }

    suspend fun insertPdf(
        after: Page, file: Path, onProgress: (Int, Int) -> Unit = { _, _ -> }, cancelled: () -> Boolean = { false },
    ): Result = insert(after, Refusal.PDF_FAILED, cancelled) { source, dir, checkActive ->
        val joined = PagePdf.join(source.base, file, null, dir / "source.pdf", checkActive, onProgress)
        Insertion(PageOps.pdfPages(joined.sizes, joined.first, source.dpi, source.previous), joined)
    }

    private suspend fun insert(
        after: Page, failure: Refusal, cancelled: () -> Boolean = { false },
        prepare: (Capture, Path, () -> Unit) -> Insertion,
    ): Result {
        if (editor.effectiveReadOnly) return Result.Refused(Refusal.READ_ONLY)
        val doc = note ?: return Result.Refused(Refusal.CHANGED)
        if (!editor.preparePanelChange() || after !in doc.pages || !editor.tryAttachSurface()) return Result.Refused(Refusal.CHANGED)
        val dir = session.pageAssets / "insert-${Uuids.random()}"
        var adopted = false
        try {
            val source = Capture(doc, after)
            val work = currentCoroutineContext()
            val checkActive = {
                work.ensureActive()
                if (cancelled()) throw CancellationException()
            }
            val insertion = withContext(Dispatchers.Default) {
                checkActive()
                fs.createDirectory(dir, mustCreate = true)
                prepare(source, dir, checkActive)
            }
            checkActive()
            if (!source.unchanged()) return Result.Refused(Refusal.CHANGED)
            val done = edit(listOf(after)) { current, indices ->
                if (!source.unchanged()) return@edit null
                val pages = insertion.pages
                if (pages.any { it.items.isNotEmpty() }) {
                    RecordingIds.adopt(pages.flatMap { it.items }, current.pages.flatMap { it.items }, moves = true)
                }
                val command = PageOps.insert(current, indices.single() + 1, pages, insertion.marks)
                try {
                    insertion.joined?.let { session.adoptPagePdf(it.file) }
                } catch (e: Exception) {
                    command.undo()
                    throw e
                }
                if (insertion.templates.isNotEmpty()) current.templates = insertion.templates + current.templates
                if (insertion.packages.isNotEmpty()) current.templatePackages = insertion.packages + current.templatePackages
                adopted = true
                command
            }
            if (!done) return Result.Refused(Refusal.CHANGED)
            panels.showPage(insertion.pages.first())
            return Result.Done()
        } catch (_: CancellationException) {
            return Result.Cancelled
        } catch (_: PasswordPdf) {
            return Result.Refused(Refusal.PDF_PASSWORD)
        } catch (_: Exception) {
            return Result.Refused(failure)
        } finally {
            if (!adopted) runCatching { fs.deleteRecursively(dir) }
            editor.releaseSurface()
        }
    }

    fun extractName(pages: List<Page>): String {
        val doc = note ?: return ""
        return PageOps.extractName(indices(doc, pages),
            page = { fmt("extract_name_page", doc.title, it) },
            range = { first, last -> fmt("extract_name_run", doc.title, first, last) },
            count = { fmt("extract_name_count", doc.title, it) })
    }

    suspend fun extract(pages: List<Page>, name: String, remove: Boolean): Result {
        if (remove && editor.effectiveReadOnly) return Result.Refused(Refusal.READ_ONLY)
        val doc = note ?: return Result.Refused(Refusal.CHANGED)
        if (!editor.preparePanelChange()) return Result.Refused(Refusal.CHANGED)
        val indices = indices(doc, pages)
        if (remove && indices.size == doc.pages.size) return Result.Refused(Refusal.KEEP_ONE_PAGE)
        if (indices.isEmpty() || !editor.tryAttachSurface()) return Result.Refused(Refusal.CHANGED)
        val dir = session.pageAssets / "extract-${Uuids.random()}"
        try {
            val from = doc.copyWriteSnapshot(fixedItems = true)
            val source = Capture(doc)
            val leaving = indices.map(doc.pages::get)
            val raw = name.trim().ifBlank { text("untitled") }
            val made = withContext(Dispatchers.Default) {
                val checkActive = { ensureActive() }
                val cargo = PageCargo.pack(from, indices, CgTextMeasurer)
                val pdf = if (cargo.pdfIndices.isEmpty()) null else {
                    fs.createDirectory(dir, mustCreate = true)
                    PagePdf.join(null, checkNotNull(source.base), cargo.pdfIndices, dir / "source.pdf", checkActive).file
                }
                val extracted = cargo.extract(from, pdf, CgTextMeasurer, Clock.System.now().toEpochMilliseconds())
                session.writeExtract(source.path, raw, extracted, checkActive)
            }
            // A successful copy remains usable if the source changed during the write.
            if (remove && (!source.unchanged() || !remove(leaving, cut = false, expected = source))) {
                return Result.Refused(Refusal.CHANGED)
            }
            return Result.Done(made)
        } catch (_: CancellationException) {
            return Result.Cancelled
        } catch (_: PasswordPdf) {
            return Result.Refused(Refusal.PDF_PASSWORD)
        } catch (_: Exception) {
            return Result.Refused(Refusal.EXTRACT_FAILED)
        } finally {
            runCatching { fs.deleteRecursively(dir) }
            editor.releaseSurface()
        }
    }

    suspend fun export(
        pages: List<Page>, image: Boolean, onProgress: (Int, Int) -> Unit, cancelled: () -> Boolean,
    ): List<Path>? {
        val doc = note ?: return null
        if (cancelled() || !editor.preparePanelChange()) return null
        val indices = indices(doc, pages)
        if (indices.isEmpty() || !editor.tryAttachSurface()) return null
        val dir = KFiles.tempDirectory() / "export-${Uuids.random()}"
        var complete = false
        try {
            val frozen = doc.copyWriteSnapshot(fixedItems = true)
            val code = CodeColors.provider(editor.dark)
            val paths = withContext(Dispatchers.Default) {
                val stop = { !isActive || cancelled() }
                fs.createDirectory(dir, mustCreate = true)
                val snapshot = frozen.deepCopy(CgTextMeasurer)
                if (image) {
                    onProgress(0, indices.size)
                    PageImages(snapshot, dark = false, forExport = true, code = code).use { painter ->
                        indices.mapIndexed { done, index ->
                            if (stop()) throw CancellationException()
                            val out = dir / "${snapshot.title}-p${(index + 1).toString().padStart(2, '0')}.png"
                            autoreleasepool {
                                val rect = snapshot.pages[index].paperRect(snapshot)
                                val edge = maxOf(rect.w, rect.h).roundToInt().coerceAtLeast(1)
                                val png = checkNotNull(UIImagePNGRepresentation(painter.page(index, edge)))
                                check(png.writeToFile(out.toString(), atomically = true))
                            }
                            onProgress(done + 1, indices.size)
                            out
                        }
                    }
                } else {
                    val out = dir / "${snapshot.title}.pdf"
                    if (!PdfExport.exportPages(snapshot, indices, out, onProgress, stop, AppPreferences.pdfHeadingBookmarks, code)) throw CancellationException()
                    listOf(out)
                }
            }
            if (cancelled()) return null
            complete = true
            return paths
        } catch (_: Exception) {
            return null
        } finally {
            if (!complete) runCatching { fs.deleteRecursively(dir) }
            editor.releaseSurface()
        }
    }
}
