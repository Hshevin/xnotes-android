package com.xnotes.iosapp.home

import com.xnotes.edit.PageOps
import com.xnotes.iosapp.ActiveDocuments
import com.xnotes.iosapp.PagePdf
import com.xnotes.iosapp.store
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.platform.ios.CgTextMeasurer
import com.xnotes.storage.ios.IosStorageLocations
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okio.Path

/** Android's private, content-addressed originals, when available on this device. */
internal fun originalPdf(id: String): Path = IosStorageLocations.noBackup / "ai-pdfs" / "$id.pdf"

internal object NoteMerge {
    sealed interface Result {
        class Made(val path: Path) : Result
        data object Cancelled : Result
        class Failed(val reason: Reason) : Result
    }
    enum class Reason { PENDING_RECOVERY, BUSY, UNREADABLE, WRITE }

    private class Busy : Exception()

    /** Merge in selection order, publishing a new sibling of the first source. Call on a worker. */
    suspend fun merge(notes: List<Path>, name: String, cancelled: () -> Boolean): Result {
        require(notes.size >= 2)
        val work = currentCoroutineContext()
        val checkActive = {
            work.ensureActive()
            if (cancelled()) throw CancellationException()
        }
        var failure = Reason.UNREADABLE
        try {
            checkActive()
            if (library.hasPendingRecovery(notes)) return Result.Failed(Reason.PENDING_RECOVERY)
            if (notes.any(ActiveDocuments::inUse)) return Result.Failed(Reason.BUSY)
            store.NoteSources(notes, checkActive).use { sources ->
                val docs = sources.read(::originalPdf)
                val first = docs.first()
                val indices = first.pages.mapNotNull { it.pdfPage }
                val base = first.pdfFile
                if (base != null) PagePdf.checkBase(base, indices, checkActive) else require(indices.isEmpty())
                var previousJoin: Path? = null
                val merged = PageOps.merge(docs, CgTextMeasurer, nowMillis(), checkActive) { pdf, extra, pages ->
                    val out = sources.directory / "${Uuids.random()}.pdf"
                    val joined = PagePdf.join(pdf, extra, pages, out, checkActive)
                    // Only a previous join is ours to discard. Two sources can share an original.
                    previousJoin?.let { KFiles.system.delete(it) }
                    previousJoin = out
                    joined.file to joined.first
                }
                failure = Reason.WRITE
                val made = library.publishMerge(notes, name, merged, checkActive) {
                    if (!sources.current() || notes.any(ActiveDocuments::inUse)) throw Busy()
                } ?: return Result.Failed(Reason.PENDING_RECOVERY)
                return Result.Made(made)
            }
        } catch (_: CancellationException) {
            return Result.Cancelled
        } catch (_: Busy) {
            return Result.Failed(Reason.BUSY)
        } catch (_: Exception) {
            return Result.Failed(failure)
        }
    }
}
