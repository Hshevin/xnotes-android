@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.xnotes.iosapp.home

import com.xnotes.core.util.DocumentKind
import com.xnotes.iosapp.AppPreferences
import com.xnotes.iosapp.CodeColors
import com.xnotes.iosapp.store
import com.xnotes.iosapp.text
import com.xnotes.kio.KFiles
import com.xnotes.platform.ios.PdfExport
import com.xnotes.storage.lite.LiteOpen
import kotlinx.cinterop.useContents
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.Path
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSURL
import platform.UIKit.UIActivityViewController
import platform.UIKit.UIDocumentPickerViewController
import platform.UIKit.UIViewController
import platform.UIKit.popoverPresentationController

/**
 * Presents the iPadOS system share sheet (`UIActivityViewController`), anchored to the center-top
 * of [controller]'s view so iPadOS never crashes for lack of a popover anchor, and runs background
 * CoreGraphics PDF export with progress and cancellation before sharing.
 */
internal object IosShare {
    fun shareFiles(controller: UIViewController, paths: List<Path>, onComplete: () -> Unit = {}) {
        val urls = paths.filter { KFiles.system.exists(it) }.map { NSURL.fileURLWithPath(it.toString()) }
        if (urls.isEmpty()) {
            onComplete()
            return
        }
        val activity = UIActivityViewController(activityItems = urls, applicationActivities = null)
        activity.completionWithItemsHandler = { _, _, _, _ -> onComplete() }
        val hostView = controller.view
        activity.popoverPresentationController?.let { pop ->
            pop.sourceView = hostView
            val bounds = hostView.bounds
            val w = bounds.useContents { size.width }
            val h = bounds.useContents { size.height }
            pop.sourceRect = CGRectMake(w / 2.0, (h * 0.25).coerceAtLeast(1.0), 1.0, 1.0)
        }
        val top = topPresenter(controller)
        top.presentViewController(activity, animated = true, completion = null)
    }

    /** Files' own sheet for choosing where copies of [paths] go. */
    fun saveFiles(controller: UIViewController, paths: List<Path>) {
        val urls = paths.filter { KFiles.system.exists(it) }.map { NSURL.fileURLWithPath(it.toString()) }
        if (urls.isEmpty()) return
        topPresenter(controller).presentViewController(UIDocumentPickerViewController(forExportingURLs = urls, asCopy = true), animated = true, completion = null)
    }

    private fun topPresenter(root: UIViewController): UIViewController {
        var current = root
        while (true) {
            val next = current.presentedViewController ?: break
            if (next.beingDismissed) break
            current = next
        }
        return current
    }

    suspend fun exportPdfToTemp(
        source: Path,
        dark: Boolean,
        onProgress: (done: Int, total: Int) -> Unit,
        isCancelled: () -> Boolean,
    ): Path? = withContext(Dispatchers.Default) {
        val opened = store.open(source) as? LiteOpen.Opened ?: return@withContext null
        val dir = KFiles.tempDirectory() / "pdf-exports"
        KFiles.system.createDirectories(dir)
        val stem = DocumentKind.stripSuffix(source.name).replace('/', '_').ifBlank { text("untitled") }
        val out = dir / "$stem.pdf"
        runCatching { KFiles.system.delete(out) }
        opened.session.use { session ->
            val ok = runCatching { PdfExport.export(session, out, onProgress, isCancelled, AppPreferences.pdfHeadingBookmarks, CodeColors.provider(dark)) }.getOrDefault(false)
            if (ok && KFiles.system.exists(out)) out else {
                runCatching { KFiles.system.delete(out) }
                null
            }
        }
    }
}
