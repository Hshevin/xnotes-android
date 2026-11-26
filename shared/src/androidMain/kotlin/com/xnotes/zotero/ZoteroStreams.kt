package com.xnotes.zotero

import com.xnotes.kio.KFiles
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import okio.Path.Companion.toOkioPath
import okio.buffer
import okio.source
import okio.sink

fun ZoteroResponse(status: Int, headers: Map<String, List<String>>, body: InputStream, close: () -> Unit = {}) =
    ZoteroResponse(status, headers, body.source().buffer(), close)

fun ZoteroLinkStore(file: File) = ZoteroLinkStore(KFiles.system, file.absoluteFile.toOkioPath())

actual abstract class ZoteroStreamAdapters actual constructor() {
    fun download(library: ZoteroLibrary, attachment: ZoteroAttachment, webdav: ZoteroWebDav?,
                 sink: OutputStream, isCancelled: () -> Boolean = { false }) {
        val buffered = sink.sink().buffer()
        (this as ZoteroClient).download(library, attachment, webdav, buffered, isCancelled)
        buffered.emit()
    }
}
