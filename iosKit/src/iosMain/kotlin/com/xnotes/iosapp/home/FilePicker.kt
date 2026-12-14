package com.xnotes.iosapp.home

import okio.Path
import okio.Path.Companion.toPath
import platform.Foundation.NSURL
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UIKit.UIViewController
import platform.UniformTypeIdentifiers.UTType
import platform.UniformTypeIdentifiers.UTTypePDF
import platform.darwin.NSObject

/** Files' picker. It copies the selections into the app inbox; no source URL is deleted. */
internal class FilePicker {
    // Each scene may have a different picker, and the controller's delegate is weak.
    private var pending: Delegate? = null
    fun dispose() { pending = null }

    fun pickPages(from: UIViewController, pdfOnly: Boolean = false, done: (List<Path>) -> Unit) {
        val word = UTType.typeWithIdentifier("org.openxmlformats.wordprocessingml.document")
        val markdown = UTType.typeWithFilenameExtension("md")
        pick(from, if (pdfOnly) listOf(UTTypePDF) else listOfNotNull(UTTypePDF, word, markdown), several = !pdfOnly, done)
    }

    /** [done] gets what was picked, and is not called when nothing was. */
    fun pick(from: UIViewController, types: List<UTType>, several: Boolean = false, done: (List<Path>) -> Unit) {
        if (from.presentedViewController != null || from.view.window == null) return
        val picker = UIDocumentPickerViewController(forOpeningContentTypes = types, asCopy = true)
        picker.allowsMultipleSelection = several
        val delegate = Delegate { paths -> pending = null; if (paths.isNotEmpty()) done(paths) }
        pending = delegate
        picker.delegate = delegate
        from.presentViewController(picker, animated = true, completion = null)
    }

    private class Delegate(private val done: (List<Path>) -> Unit) : NSObject(), UIDocumentPickerDelegateProtocol {
        override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) {
            done(didPickDocumentsAtURLs.mapNotNull { (it as? NSURL)?.path?.toPath() })
        }

        override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) {
            done(emptyList())
        }
    }
}
