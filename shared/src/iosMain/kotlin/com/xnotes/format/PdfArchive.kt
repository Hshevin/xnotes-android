package com.xnotes.format

import com.xnotes.kio.KFiles
import okio.Path

/** Narrow iOS bridge to the bundle writer. PDFs are already compressed, so store them verbatim. */
class PdfArchive(target: Path) : AutoCloseable {
    private val zip = bundleWriter(KFiles.system.sink(target, mustCreate = true))

    fun directory(name: String) = zip.entry(name, null, 0L, 0L) {}
    fun add(name: String, pdf: Path, checkActive: () -> Unit) = zip.stored(name, pdf, checkActive)
    override fun close() = zip.close()
}
