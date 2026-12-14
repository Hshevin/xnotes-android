@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.xnotes.iosapp

import androidx.compose.foundation.Image
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.uikit.LocalUIViewController
import androidx.compose.ui.unit.dp
import com.xnotes.iosapp.home.HomeMenu
import com.xnotes.iosapp.home.MenuRow
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.*
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.kio.atomicWrite
import com.xnotes.platform.ios.CgImageCodec
import com.xnotes.storage.ios.IosStorageLocations
import kotlinx.cinterop.useContents
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path
import platform.AVFoundation.*
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGSizeMake
import platform.Foundation.NSData
import platform.Foundation.NSDate
import platform.Foundation.NSOperationQueue
import platform.Foundation.timeIntervalSince1970
import platform.UIKit.*
import platform.darwin.NSObject

/** Pictures kept for use again and again, newest last, in the app's own folder. */
internal class StickerShelf(private val fs: FileSystem = KFiles.system, private val dir: Path = IosStorageLocations.`private` / "stickers") {
    var files by mutableStateOf(emptyList<Path>()); private set

    fun refresh() {
        files = runCatching { fs.list(dir).filter { it.name.startsWith(PREFIX) }.sortedBy { it.name } }.getOrDefault(emptyList())
    }

    /** False when [bytes] is not a picture. */
    fun add(bytes: ByteArray): Boolean {
        fs.createDirectories(dir)
        val file = dir / "$PREFIX${(NSDate().timeIntervalSince1970 * 1000).toLong()}-${Uuids.random().take(8)}"
        atomicWrite(fs, file) { it.write(bytes) }
        val size = CgImageCodec.probeFile(file.toString())
        val good = size != null && size.width > 0 && size.height > 0
        if (!good) fs.delete(file)
        refresh()
        return good
    }

    fun read(file: Path): ByteArray? = runCatching { fs.read(file) { readByteArray() } }.getOrNull().also { if (it == null) refresh() }

    fun remove(file: Path) { runCatching { fs.delete(file) }; refresh() }

    private companion object { const val PREFIX = "stamp-" }
}

internal val stickers by lazy { StickerShelf().also(StickerShelf::refresh) }

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun StickerPanel(editor: InkEditor, palette: ToolbarPalette, style: TextStyle, back: () -> Unit) {
    val controller = LocalUIViewController.current
    val scope = rememberCoroutineScope()
    AudioMenuRow(XnotesIcons.prev, text("stickers"), palette, style, onClick = back)
    AudioMenuRow(XnotesIcons.plus, text("add_stickers"), palette, style) {
        IosImageInserter.presentPhotoPicker(controller, several = true) { bytes ->
            if (bytes == null || !stickers.add(bytes)) editor.showNotice(text("insert_image_failed"))
        }
    }
    val files = stickers.files
    if (files.isEmpty()) {
        BasicText(text("no_stickers"), Modifier.padding(Space.s16), style = style.copy(color = palette.secondary, fontSize = TextSize.body))
        return
    }
    val shape = uiShape(Space.s8)
    for (row in files.chunked(3)) Row(Modifier.padding(horizontal = Space.s8, vertical = Space.s4), horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
        for (file in row) key(file) {
            val picture by produceState<ImageBitmap?>(null, file) {
                value = withContext(Dispatchers.Default) { stickers.read(file)?.let(::thumbnail) }
            }
            var menu by remember { mutableStateOf(false) }
            Box(
                Modifier.weight(1f).aspectRatio(1f).clip(shape).background(palette.fill).border(MenuSize.hairline, palette.border, shape)
                    .combinedClickable(role = Role.Button, onLongClickLabel = text("remove"), onLongClick = { menu = true }) {
                        editor.popup = null
                        scope.launch {
                            val bytes = withContext(Dispatchers.Default) { stickers.read(file) }
                            if (bytes == null || !IosImageInserter.insert(editor, bytes)) editor.showNotice(text("insert_image_failed"))
                        }
                    }.semantics { contentDescription = text("sticker") }.padding(Space.s4),
            ) {
                picture?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
                if (menu) HomeMenu({ menu = false }) { MenuRow(text("remove"), XnotesIcons.trash) { menu = false; stickers.remove(file) } }
            }
        }
        repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
    }
    BasicText(text("stickers_hint"), Modifier.padding(horizontal = Space.s16, vertical = Space.s4), style = style.copy(color = palette.secondary, fontSize = TextSize.label))
}

private fun thumbnail(bytes: ByteArray): ImageBitmap? {
    val image = UIImage.imageWithData(bytes.toNSData()) ?: return null
    val (w, h) = image.size.useContents { width to height }
    val scale = minOf(1.0, 240.0 / maxOf(w, h, 1.0))
    val format = UIGraphicsImageRendererFormat.defaultFormat().apply { this.scale = 1.0 }
    return UIGraphicsImageRenderer(CGSizeMake(w * scale, h * scale), format)
        .imageWithActions { image.drawInRect(CGRectMake(0.0, 0.0, w * scale, h * scale)) }.bitmap()
}

/** The system camera. [done] gets the photo as a note keeps it, and is not called when nothing was taken. */
internal object IosCamera {
    private var delegate: Delegate? = null
    val available get() = UIImagePickerController.isSourceTypeAvailable(UIImagePickerControllerSourceType.UIImagePickerControllerSourceTypeCamera)

    fun take(from: UIViewController, denied: () -> Unit, done: (ByteArray) -> Unit) {
        when (AVCaptureDevice.authorizationStatusForMediaType(AVMediaTypeVideo)) {
            AVAuthorizationStatusAuthorized -> present(from, done)
            AVAuthorizationStatusNotDetermined -> AVCaptureDevice.requestAccessForMediaType(AVMediaTypeVideo) { granted ->
                NSOperationQueue.mainQueue.addOperationWithBlock { if (granted) present(from, done) else denied() }
            }
            else -> denied()
        }
    }

    private fun present(from: UIViewController, done: (ByteArray) -> Unit) {
        if (from.presentedViewController != null || from.view.window == null) return
        val picker = UIImagePickerController()
        picker.sourceType = UIImagePickerControllerSourceType.UIImagePickerControllerSourceTypeCamera
        val receiver = Delegate { data -> delegate = null; data?.let { done(it.toByteArray()) } }
        delegate = receiver
        picker.delegate = receiver
        from.presentViewController(picker, animated = true, completion = null)
    }

    private class Delegate(private val done: (NSData?) -> Unit) : NSObject(), UIImagePickerControllerDelegateProtocol, UINavigationControllerDelegateProtocol {
        override fun imagePickerController(picker: UIImagePickerController, didFinishPickingMediaWithInfo: Map<Any?, *>) {
            val photo = didFinishPickingMediaWithInfo[UIImagePickerControllerOriginalImage] as? UIImage
            picker.dismissViewControllerAnimated(true, completion = null)
            done(photo?.let(::stored))
        }

        override fun imagePickerControllerDidCancel(picker: UIImagePickerController) {
            picker.dismissViewControllerAnimated(true, completion = null)
            done(null)
        }
    }
}

/** The picture redrawn without the turn its camera recorded beside it. */
internal fun UIImage.upright(): UIImage {
    if (imageOrientation == UIImageOrientation.UIImageOrientationUp) return this
    val (w, h) = size.useContents { width to height }
    val density = scale
    val format = UIGraphicsImageRendererFormat.defaultFormat().also { it.scale = density }
    return UIGraphicsImageRenderer(CGSizeMake(w, h), format).imageWithActions { drawInRect(CGRectMake(0.0, 0.0, w, h)) }
}
