package com.xnotes.platform.ios

import com.xnotes.core.pdf.Outline
import com.xnotes.core.pdf.OutlineNode
import com.xnotes.core.pdf.PageText
import com.xnotes.core.util.appendCodePoint
import com.xnotes.nativelibs.Pdfium
import com.xnotes.nativelibs.PdfiumBookmark
import com.xnotes.nativelibs.PdfiumDocument
import com.xnotes.nativelibs.PdfiumLink
import okio.Path

data class PdfBookmark(val title: String, val pageIndex: Int)

class IosPdfDocument private constructor(val raw: PdfiumDocument) : AutoCloseable {
    companion object {
        fun open(path: Path, password: String? = null): IosPdfDocument? =
            Pdfium.openFile(path.toString(), password)?.let(::IosPdfDocument)

        fun open(bytes: ByteArray, password: String? = null): IosPdfDocument? =
            Pdfium.open(bytes, password)?.let(::IosPdfDocument)
    }

    val pageCount: Int get() = raw.pageCount
    fun pageSize(index: Int): Pair<Double, Double> = raw.pageSize(index)

    fun pageText(index: Int, turn: Int = 0): PageText? =
        raw.pageText(index, turn)?.let { PageText(it.codepoints, it.boxes, it.flags, it.angles) }

    /** PageText.text() line endings and hyphens, without loading geometry into the visible page cache. */
    fun searchPageText(index: Int): String? = raw.pageChars(index)?.let { (codes, flags) ->
        buildString(codes.size) {
            for ((i, cp) in codes.withIndex()) {
                val next = codes.getOrNull(i + 1)
                when (cp) {
                    0 -> Unit
                    '\r'.code -> if (next != '\n'.code) append('\n')
                    else -> appendCodePoint(cp)
                }
                if (flags[i].toInt() and PageText.HYPHEN != 0 && next != null &&
                    next != '\r'.code && next != '\n'.code) append('\n')
            }
        }
    }

    fun pageLinks(index: Int, turn: Int = 0): List<PdfiumLink> = raw.pageLinks(index, turn)

    /** Original source-page destinations. A heading without a destination has pageIndex -1. */
    fun outline(maxEntries: Int = 4096): List<OutlineNode<PdfBookmark>> = outline(maxEntries) { it }

    /** Keeps every heading. Missing source pages become -1, duplicates resolve to their first note page. */
    fun outlineForNote(sources: List<Int?>, maxEntries: Int = 4096): List<OutlineNode<PdfBookmark>> {
        val map = Outline.pageMap(sources)
        return outline(maxEntries) { map[it] ?: -1 }
    }

    private fun outline(limit: Int, page: (Int) -> Int): List<OutlineNode<PdfBookmark>> =
        Outline.remap(Outline.nest(raw.outline(limit), PdfiumBookmark::level)) {
            PdfBookmark(it.title, if (it.pageIndex >= 0) page(it.pageIndex) else -1)
        }

    override fun close() = raw.close()
}
