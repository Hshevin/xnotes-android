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
internal object FixedPagePicker {
    // Each scene may have a different picker, and the controller's delegate is weak.
    private val pending = mutableSetOf<Delegate>()

    fun pick(from: UIViewController, done: (List<Path>) -> Unit) {
        val word = UTType.typeWithIdentifier("org.openxmlformats.wordprocessingml.document")
        val picker = UIDocumentPickerViewController(forOpeningContentTypes = listOfNotNull(UTTypePDF, word), asCopy = true)
        picker.allowsMultipleSelection = true
        val delegate = Delegate(done)
        pending += delegate
        picker.delegate = delegate
        from.presentViewController(picker, animated = true, completion = null)
    }

    private class Delegate(private val done: (List<Path>) -> Unit) : NSObject(), UIDocumentPickerDelegateProtocol {
        override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) {
            pending.remove(this)
            done(didPickDocumentsAtURLs.mapNotNull { (it as? NSURL)?.path?.toPath() })
        }

        override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) {
            pending.remove(this)
        }
    }
}
