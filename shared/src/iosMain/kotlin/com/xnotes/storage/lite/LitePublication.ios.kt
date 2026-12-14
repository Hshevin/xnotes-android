@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.xnotes.storage.lite

import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import okio.IOException
import okio.Path
import platform.Foundation.NSError
import platform.Foundation.NSFileCoordinator
import platform.Foundation.NSURL

internal actual fun coordinateLiteWrite(path: Path, publish: () -> Stamp): Stamp = memScoped {
    val url = NSURL.fileURLWithPath(path.toString())
    val error = alloc<ObjCObjectVar<NSError?>>()
    var result: Result<Stamp>? = null
    NSFileCoordinator(filePresenter = null).coordinateWritingItemAtURL(url, options = 0uL, error = error.ptr) { granted ->
        result = runCatching {
            val grantedPath = granted?.URLByResolvingSymlinksInPath?.path ?: throw SourceConflict()
            if (grantedPath != url.URLByResolvingSymlinksInPath?.path) throw SourceConflict()
            publish()
        }
    }
    result?.getOrThrow() ?: throw IOException(error.value?.localizedDescription ?: "Could not coordinate document update")
}

internal actual fun <T> coordinateLiteRead(path: Path, read: () -> T): T = memScoped {
    val url = NSURL.fileURLWithPath(path.toString())
    val error = alloc<ObjCObjectVar<NSError?>>()
    var result: Result<T>? = null
    NSFileCoordinator(filePresenter = null).coordinateReadingItemAtURL(url, options = 0uL, error = error.ptr) { granted ->
        result = runCatching {
            if (granted?.URLByResolvingSymlinksInPath?.path != url.URLByResolvingSymlinksInPath?.path) throw SourceConflict()
            read()
        }
    }
    (result ?: throw IOException(error.value?.localizedDescription ?: "Could not coordinate document read")).getOrThrow()
}

internal actual fun <T> coordinateLiteMove(from: Path, to: Path, move: () -> T): T = memScoped {
    val source = NSURL.fileURLWithPath(from.toString())
    val target = NSURL.fileURLWithPath(to.toString())
    val error = alloc<ObjCObjectVar<NSError?>>()
    val coordinator = NSFileCoordinator(filePresenter = null)
    var result: Result<T>? = null
    coordinator.coordinateWritingItemAtURL(source, platform.Foundation.NSFileCoordinatorWritingForMoving,
        target, 0uL, error.ptr) { first, second ->
        result = runCatching {
            if (first?.URLByResolvingSymlinksInPath?.path != source.URLByResolvingSymlinksInPath?.path ||
                second?.URLByResolvingSymlinksInPath?.path != target.URLByResolvingSymlinksInPath?.path) throw SourceConflict()
            move().also { coordinator.itemAtURL(source, didMoveToURL = target) }
        }
    }
    (result ?: throw IOException(error.value?.localizedDescription ?: "Could not coordinate move")).getOrThrow()
}
