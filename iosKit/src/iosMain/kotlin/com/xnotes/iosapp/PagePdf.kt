@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.xnotes.iosapp

import com.xnotes.kio.KFiles
import com.xnotes.platform.ios.IosPdfDocument
import kotlinx.cinterop.autoreleasepool
import okio.Path
import platform.Foundation.NSURL
import platform.PDFKit.*
import kotlin.math.abs

internal class PasswordPdf : Exception()

/** PDFKit assembles a new file. The reader used by the editor must agree before it is adopted. */
internal object PagePdf {
    data class Joined(val file: Path, val first: Int, val sizes: List<Pair<Double, Double>>)

    private fun open(path: Path): PDFDocument {
        val doc = PDFDocument(NSURL.fileURLWithPath(path.toString()))
        if (doc.isEncrypted || doc.isLocked()) throw PasswordPdf()
        check(doc.pageCount != 0uL)
        return doc
    }

    private fun sizes(file: Path, checkActive: () -> Unit) =
        checkNotNull(IosPdfDocument.open(file)).use { pdf ->
            check(pdf.pageCount > 0)
            List(pdf.pageCount) { index ->
                checkActive()
                pdf.pageSize(index)
            }
        }

    /** The first note keeps its entire PDF, even when no later PDF needs joining. */
    fun checkBase(file: Path, indices: List<Int>, checkActive: () -> Unit) = autoreleasepool {
        checkActive()
        val input = open(file)
        val pages = sizes(file, checkActive)
        check(input.pageCount == pages.size.toULong() && indices.all { it in pages.indices })
    }

    fun join(
        base: Path?, extra: Path, indices: List<Int>?, out: Path,
        checkActive: () -> Unit, progress: (Int, Int) -> Unit = { _, _ -> },
    ): Joined = autoreleasepool {
        checkActive()
        val input = open(extra)
        val original = sizes(extra, checkActive)
        check(original.size.toULong() == input.pageCount)
        val picked = indices ?: original.indices.toList()
        val selected = picked.map { original[it] }
        require(selected.isNotEmpty())
        val previous = base?.let { sizes(it, checkActive) }.orEmpty()
        progress(0, picked.size)
        checkActive()
        if (base == null && indices == null) {
            KFiles.system.copy(extra, out)
        } else {
            val output = base?.let(::open) ?: PDFDocument()
            check(output.pageCount == previous.size.toULong())
            for ((index, page) in picked.withIndex()) {
                checkActive()
                val source = checkNotNull(input.pageAtIndex(page.toULong()))
                output.insertPage(source.copyWithZone(null) as PDFPage, output.pageCount)
                if (index + 1 < picked.size) progress(index + 1, picked.size)
            }
            val mapping = picked.withIndex().associate { it.value to previous.size + it.index }
            val transfer = Destinations(input, output, mapping)
            for ((source, target) in mapping) {
                checkActive()
                transfer.links(source, target)
            }
            transfer.outline()
            checkActive()
            check(output.writeToURL(NSURL.fileURLWithPath(out.toString())))
        }
        val expected = previous + selected
        val actual = sizes(out, checkActive)
        check(actual.size == expected.size && actual.indices.all { i ->
            abs(actual[i].first - expected[i].first) <= 0.01 &&
                abs(actual[i].second - expected[i].second) <= 0.01
        })
        progress(picked.size, picked.size)
        checkActive()
        Joined(out, previous.size, selected)
    }

    private class Destinations(
        val input: PDFDocument, val output: PDFDocument, val mapping: Map<Int, Int>,
    ) {
        private fun remap(destination: PDFDestination): PDFDestination? {
            val original = destination.page ?: return null
            val index = mapping[input.indexForPage(original).toInt()] ?: return null
            val page = checkNotNull(output.pageAtIndex(index.toULong()))
            return PDFDestination(page, destination.point).apply { zoom = destination.zoom }
        }

        fun links(source: Int, target: Int) {
            val from = checkNotNull(input.pageAtIndex(source.toULong())).annotations
            val page = checkNotNull(output.pageAtIndex(target.toULong()))
            val copies = page.annotations
            for ((index, annotation) in from.withIndex()) {
                if (annotation !is PDFAnnotation || annotation.type?.removePrefix("/") != "Link") continue
                val destination = (annotation.action as? PDFActionGoTo)?.destination ?: annotation.destination() ?: continue
                val link = copies.getOrNull(index) as? PDFAnnotation ?: continue
                // Reusing the imported annotation can serialize its original /A dictionary.
                page.removeAnnotation(link)
                val mapped = remap(destination) ?: continue
                page.addAnnotation(PDFAnnotation(annotation.bounds, PDFAnnotationSubtypeLink, null).apply {
                    border = annotation.border
                    color = annotation.color
                    shouldDisplay = annotation.shouldDisplay
                    shouldPrint = annotation.shouldPrint
                    action = PDFActionGoTo(mapped)
                })
            }
        }

        fun outline() {
            val root = input.outlineRoot ?: return
            val target = output.outlineRoot ?: PDFOutline().also { output.outlineRoot = it }
            var remaining = 10000
            fun append(parent: PDFOutline, to: PDFOutline, depth: Int) {
                check(depth <= 128)
                for (index in 0uL until parent.numberOfChildren) {
                    check(remaining-- > 0)
                    val child = checkNotNull(parent.childAtIndex(index))
                    val dest = child.destination ?: (child.action as? PDFActionGoTo)?.destination
                    val mapped = dest?.let(::remap)
                    if (dest?.page != null && mapped == null) {
                        // Promote children whose parent pointed at a page left behind.
                        append(child, to, depth + 1)
                        continue
                    }
                    val copy = PDFOutline()
                    copy.label = child.label
                    if (mapped != null) copy.destination = mapped else copy.action = child.action
                    to.insertChild(copy, to.numberOfChildren)
                    append(child, copy, depth + 1)
                    copy.isOpen = child.isOpen
                }
            }
            append(root, target, 0)
        }
    }
}
