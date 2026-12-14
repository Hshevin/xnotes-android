@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.xnotes.nativelibs

import com.xnotes.nativelibs.interop.*
import kotlinx.cinterop.*
import platform.Foundation.NSLock

object Pdfium {
    private val lock = NSLock()

    internal fun <T> serialized(action: () -> T): T {
        lock.lock()
        try {
            return action()
        } finally {
            lock.unlock()
        }
    }

    fun open(bytes: ByteArray, password: String? = null): PdfiumDocument? {
        if (bytes.isEmpty()) return null
        return serialized {
            bytes.usePinned { xn_pdf_open(it.addressOf(0), bytes.size, password) }?.let(::PdfiumDocument)
        }
    }

    /** Reads on demand. The caller keeps the file stable until the document is closed. */
    fun openFile(path: String, password: String? = null): PdfiumDocument? = serialized {
        xn_pdf_open_file(path, password)?.let(::PdfiumDocument)
    }
}

/** One entry per PDFium character. Boxes are left/top/right/bottom in display points. */
class PdfiumPageText(
    val codepoints: IntArray,
    val boxes: FloatArray,
    val flags: ByteArray,
    val angles: FloatArray?,
)
data class PdfiumLink(val left: Float, val top: Float, val right: Float, val bottom: Float, val destPage: Int, val uri: String?)
data class PdfiumBookmark(val title: String, val pageIndex: Int, val level: Int)

// Native visitors borrow the context only while the serialized call is on the stack.
private inline fun <T : Any> T.withContext(block: (COpaquePointer) -> Unit) {
    val ref = StableRef.create(this)
    try {
        block(ref.asCPointer())
    } finally {
        ref.dispose()
    }
}

private class ImageRectsResult(var value: FloatArray? = null)
private class TextResult(var value: PdfiumPageText? = null)

class PdfiumDocument internal constructor(private var handle: COpaquePointer?) : AutoCloseable {
    private fun document() = checkNotNull(handle) { "Document is closed" }

    val pageCount: Int get() = Pdfium.serialized { xn_pdf_count(document()) }

    fun pageSize(index: Int): Pair<Double, Double> = Pdfium.serialized {
        val doc = document()
        require(index in 0 until xn_pdf_count(doc))
        memScoped {
            val width = alloc<DoubleVar>()
            val height = alloc<DoubleVar>()
            check(xn_pdf_size(doc, index, width.ptr, height.ptr) != 0) { "Could not measure PDF page" }
            width.value to height.value
        }
    }

    fun render(index: Int, width: Int, height: Int): IntArray =
        renderRegion(index, 0, width, height, 0, 0, width, height)

    /** A tile of the full raster, turned clockwise in quarter turns after the page's own rotation. */
    fun renderRegion(index: Int, turn: Int, fullWidth: Int, fullHeight: Int, left: Int, top: Int,
                     width: Int, height: Int): IntArray = Pdfium.serialized {
        val doc = document()
        require(index in 0 until xn_pdf_count(doc))
        require(width > 0 && height > 0 && width <= Int.MAX_VALUE / 4 / height)
        require(fullWidth >= width && fullHeight >= height)
        require(left in 0..fullWidth - width && top in 0..fullHeight - height)
        IntArray(width * height).also { pixels ->
            pixels.usePinned {
                check(xn_pdf_render_region(doc, index, turn, fullWidth, fullHeight, left, top,
                    width, height, it.addressOf(0)) != 0) { "Could not render PDF page" }
            }
        }
    }

    fun pageText(index: Int, turn: Int = 0): PdfiumPageText? = readText(index, turn, true)

    /** Character data for searching, leaving the visible page cache and its ordering intact. */
    fun pageChars(index: Int): Pair<IntArray, ByteArray>? =
        readText(index, 0, false)?.let { it.codepoints to it.flags }

    private fun readText(index: Int, turn: Int, geometry: Boolean): PdfiumPageText? = Pdfium.serialized {
        val result = TextResult()
        result.withContext { context ->
            xn_pdf_text(document(), index, turn, if (geometry) 1 else 0, context,
                staticCFunction { ctx, count, codes, flags, boxes, angles ->
                    ctx!!.asStableRef<TextResult>().get().value = PdfiumPageText(
                        IntArray(count) { codes!![it] },
                        FloatArray(if (boxes == null) 0 else count * 4) { boxes!![it] },
                        flags?.readBytes(count) ?: ByteArray(0),
                        angles?.let { ptr -> FloatArray(count) { ptr[it] } },
                    )
                })
        }
        result.value
    }

    internal fun isPageCached(index: Int) = Pdfium.serialized { xn_pdf_is_cached(document(), index) != 0 }

    /** Embedded images, including forms, as left/top/right/bottom in turned display points. */
    fun imageRects(index: Int, turn: Int = 0): FloatArray? = Pdfium.serialized {
        val result = ImageRectsResult()
        result.withContext { context ->
            xn_pdf_image_rects(document(), index, turn, context, staticCFunction { ctx, rects, length ->
                ctx!!.asStableRef<ImageRectsResult>().get().value = FloatArray(length) { rects!![it] }
            })
        }
        result.value
    }

    fun pageLinks(index: Int, turn: Int = 0): List<PdfiumLink> = Pdfium.serialized {
        buildList {
            withContext { context ->
                xn_pdf_links(document(), index, turn, context, staticCFunction { ctx, box, dest, uri, size ->
                    val links = ctx!!.asStableRef<MutableList<PdfiumLink>>().get()
                    links.add(PdfiumLink(box!![0], box[1], box[2], box[3], dest,
                        if (size == 0) null else uri!!.readBytes(size).decodeToString()))
                    Unit
                })
            }
        }
    }

    fun outline(maxEntries: Int = 4096): List<PdfiumBookmark> = Pdfium.serialized {
        buildList {
            withContext { context ->
                xn_pdf_outline(document(), maxEntries, context, staticCFunction { ctx, title, length, page, level ->
                    val bookmarks = ctx!!.asStableRef<MutableList<PdfiumBookmark>>().get()
                    val name = CharArray(length) { title!![it].toInt().toChar() }.concatToString()
                    bookmarks.add(PdfiumBookmark(name, page, level))
                    Unit
                })
            }
        }
    }

    override fun close() = Pdfium.serialized {
        handle?.let { xn_pdf_close(it) }
        handle = null
    }
}
