package com.xnotes.iosapp.home

import com.xnotes.core.util.DocumentKind
import com.xnotes.core.util.ExportZip
import com.xnotes.format.PdfArchive
import com.xnotes.iosapp.AppPreferences
import com.xnotes.iosapp.store
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.platform.ios.PdfExport
import com.xnotes.storage.ios.IosStorageLocations
import com.xnotes.storage.lite.LiteOpen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okio.Path
import okio.Path.Companion.toPath

internal object PdfBatch {
    class Result(val file: Path?, val written: Int, val found: Int, val cancelled: Boolean)

    private val fs = KFiles.system

    private fun plan(picked: List<Path>, checkActive: () -> Unit): List<ExportZip.Entry> {
        val root = IosStorageLocations.documents
        fun node(path: Path): ExportZip.Node? {
            checkActive()
            if (path.name.startsWith('.')) return null
            val info = fs.metadataOrNull(path) ?: return null
            if (info.symlinkTarget != null) return null
            val children = when {
                info.isDirectory -> fs.listOrNull(path).orEmpty().mapNotNull(::node)
                info.isRegularFile && DocumentKind.ofName(path.name) in listOf(DocumentKind.NOTE, DocumentKind.CANVAS) -> emptyList()
                else -> return null
            }
            return ExportZip.Node(path.name, path.toString(), path.toString(), info.isDirectory, children)
        }
        return ExportZip.plan(picked.distinct().mapNotNull { path ->
            if (path != path.normalized()) return@mapNotNull null
            var parent = path.parent
            while (parent != root) {
                if (parent == null || parent.name.startsWith('.') || fs.metadataOrNull(parent)?.symlinkTarget != null)
                    return@mapNotNull null
                parent = parent.parent
            }
            node(path)
        })
    }

    /** A render failure skips just this source. Archive I/O failures invalidate the whole batch. */
    private fun render(source: Path, out: Path, cancelled: () -> Boolean): Boolean {
        val opened = store.open(source) as? LiteOpen.Opened ?: return false
        return try {
            opened.session.use { session ->
                PdfExport.export(session, out, isCancelled = cancelled, headingBookmarks = AppPreferences.pdfHeadingBookmarks)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            false
        }
    }

    suspend fun export(
        picked: List<Path>,
        onProgress: (done: Int, total: Int, name: String) -> Unit,
        isCancelled: () -> Boolean,
    ): Result {
        val directory = KFiles.tempDirectory() / "pdf-batch-${Uuids.random()}"
        var found = 0
        var keep = false
        try {
            val result = withContext(Dispatchers.Default) {
                val work = coroutineContext
                val checkActive = {
                    work.ensureActive()
                    if (isCancelled()) throw CancellationException()
                }
                checkActive()
                val entries = plan(picked, checkActive)
                found = entries.count { it.source != null }
                if (found == 0) return@withContext Result(null, 0, 0, false)
                fs.createDirectory(directory, mustCreate = true)

                // Like Android, a selected folder keeps its hierarchy even if only one note survives.
                val single = entries.singleOrNull()
                val file = directory / (single?.path ?: "XNotes.zip")
                val scratch = if (single != null) file else directory / "render.pdf"
                var done = 0
                var written = 0
                val zip = if (single == null) PdfArchive(file) else null
                zip.use {
                    for (entry in entries) {
                        checkActive()
                        val source = entry.source
                        if (source == null) {
                            checkNotNull(zip).directory(entry.path)
                            continue
                        }
                        onProgress(done, found, entry.name)
                        checkActive()
                        val ok = render(source.toPath(), scratch) { checkActive(); false }
                        checkActive()
                        if (ok) {
                            zip?.add(entry.path, scratch, checkActive)
                            written++
                        }
                        if (zip != null) fs.delete(scratch)
                        onProgress(++done, found, entry.name)
                    }
                }
                checkActive()
                Result(file.takeIf { written > 0 }, written, found, false)
            }
            keep = result.file != null
            return result
        } catch (cancel: CancellationException) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            return Result(null, 0, found, true)
        } catch (_: Exception) {
            return Result(null, 0, found, isCancelled())
        } finally {
            if (!keep) fs.deleteRecursively(directory)
        }
    }
}
