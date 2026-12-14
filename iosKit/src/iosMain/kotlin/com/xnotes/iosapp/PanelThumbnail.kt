@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.xnotes.iosapp

import com.xnotes.iosapp.ui.theme.uiShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import com.xnotes.core.model.*
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.platform.ios.CgSurfaceFactory
import com.xnotes.platform.ios.CgTextMeasurer
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import platform.UIKit.UIImage
import platform.UIKit.UIImagePNGRepresentation

internal fun UIImage.bitmap(): ImageBitmap {
    val data = requireNotNull(UIImagePNGRepresentation(this))
    val bytes = requireNotNull(data.bytes).reinterpret<ByteVar>().readBytes(data.length.toInt())
    return org.jetbrains.skia.Image.makeFromEncoded(bytes).toComposeImageBitmap()
}

private val thumbnailWorkers = Semaphore(2)

@Composable
internal fun LayerThumb(editor: InkEditor, preview: LayerPreview, id: String, mode: LayerPreviewMode, style: TextStyle) {
    val result by produceState<Result<ImageBitmap>?>(null, preview, id, mode) {
        delay(120)
        thumbnailWorkers.withPermit {
            if (!editor.tryAttachSurface()) return@withPermit
            try {
                val layer = preview.snapshot(id, CgTextMeasurer)
                value = withContext(Dispatchers.Default) {
                    val frame = requireNotNull(layer.frameFor(mode))
                    val surface = CgSurfaceFactory.create(128, 128)
                    try {
                        surface.fill(Rgba(0, 0, 0, 0))
                        surface.withRenderer { renderer ->
                            val scale = 120.0 / maxOf(frame.w, frame.h)
                            renderer.translate((128 - frame.w * scale) / 2, (128 - frame.h * scale) / 2)
                            renderer.scale(scale, scale); renderer.translate(-frame.x, -frame.y)
                            renderer.clipRect(frame)
                            for (item in layer.items) { ensureActive(); item.paint(renderer) }
                        }
                        Result.success(surface.image().bitmap())
                    } finally { surface.recycle() }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { value = Result.failure(failure) }
            finally { editor.releaseSurface() }
        }
    }
    Thumb(result, style)
}

@Composable
private fun Thumb(result: Result<ImageBitmap>?, style: TextStyle) {
    Box(Modifier.size(Space.thumbnail).clip(uiShape(Space.s4)).background(Color.White).border(Dp.Hairline, Color.Gray, uiShape(Space.s4)), contentAlignment = Alignment.Center) {
        result?.getOrNull()?.let { Image(it, null, Modifier.fillMaxSize()) }
        if (result?.isFailure == true) BasicText(text("preview_failed"), style = style.copy(color = Color.Black))
    }
}
