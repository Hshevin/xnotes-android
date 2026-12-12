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

/** The picker copies the selections into the app inbox. No source URL is deleted. */
internal class FixedPagePicker {
    // Each scene may have a different picker, and the controller's delegate is weak.
    private var pending: Delegate? = null
    fun dispose() { pending = null }

    fun pick(from: UIViewController, pdfOnly: Boolean = false, done: (List<Path>) -> Unit) {
        if (from.presentedViewController != null || from.view.window == null) return
        val word = UTType.typeWithIdentifier("org.openxmlformats.wordprocessingml.document")
        val picker = UIDocumentPickerViewController(forOpeningContentTypes = listOfNotNull(UTTypePDF, word.takeUnless { pdfOnly }), asCopy = true)
        picker.allowsMultipleSelection = !pdfOnly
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
