package com.xnotes.storage.lite

import com.xnotes.core.model.Document
import com.xnotes.edit.PageOps
import com.xnotes.core.pal.AssetFile
import com.xnotes.core.pal.assetPath
import okio.Path
import kotlin.time.Clock

internal class UnreadablePdf : Exception()

/** One size in PDF points per source page. A null entry means that page could not be measured. */
internal expect fun pdfPageSizes(pdf: Path): List<Pair<Double, Double>?>?

internal fun importLitePdf(file: AssetFile): Document {
    val sizes = pdfPageSizes(file.assetPath())
    if (sizes.isNullOrEmpty()) throw UnreadablePdf()
    val doc = Document.blank(count = 0)
    doc.pdfFile = file
    doc.created = Clock.System.now().toEpochMilliseconds()
    doc.pages.addAll(PageOps.pdfPages(sizes, 0, doc.dpi, null))
    return doc
}
