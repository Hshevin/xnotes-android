@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.xnotes.iosapp

import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.storage.ios.IosStorageLocations
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import okio.Path
import okio.Path.Companion.toPath
import platform.UIKit.*
import platform.UniformTypeIdentifiers.UTTypePDF
import platform.darwin.NSObject

/** UIKit lends the file only until the provider callback returns. Keep one private copy until import finishes. */
internal fun snapshotDroppedPdf(source: Path, cache: Path = IosStorageLocations.cache): Path {
    val fs = KFiles.system
    val info = fs.metadata(source)
    require(info.isRegularFile && info.symlinkTarget == null)
    fs.createDirectories(cache)
    val copy = cache / "drop-${Uuids.random()}.pdf"
    try {
        fs.copy(source, copy)
        return copy
    } catch (failure: Throwable) {
        runCatching { fs.delete(copy) }
        throw failure
    }
}

internal class PdfDrop(private val window: WindowWorkspace, private val scope: CoroutineScope) :
    NSObject(), UIDropInteractionDelegateProtocol {
    val interaction = UIDropInteraction(this)

    @ObjCSignatureOverride
    override fun dropInteraction(interaction: UIDropInteraction, canHandleSession: UIDropSessionProtocol) =
        canHandleSession.items.size == 1 && canHandleSession.hasItemsConformingToTypeIdentifiers(listOf(UTTypePDF.identifier))

    @ObjCSignatureOverride
    override fun dropInteraction(interaction: UIDropInteraction, sessionDidUpdate: UIDropSessionProtocol) =
        UIDropProposal(UIDropOperationCopy)

    @ObjCSignatureOverride
    override fun dropInteraction(interaction: UIDropInteraction, performDrop: UIDropSessionProtocol) {
        val provider = (performDrop.items.singleOrNull() as? UIDragItem)?.itemProvider ?: return
        val suggested = provider.suggestedName?.takeIf { it.isNotBlank() }
        provider.loadFileRepresentationForTypeIdentifier(UTTypePDF.identifier) { url, _ ->
            val source = url?.path?.toPath()
            val copy = source?.let { runCatching { snapshotDroppedPdf(it) }.getOrNull() }
            scope.launch {
                if (copy == null) window.focused.say(text("import_pdf_failed"))
                else window.droppedPdf(copy, suggested ?: source.name)
            }.invokeOnCompletion {
                if (copy != null) runCatching { KFiles.system.delete(copy) }
            }
        }
    }
}
