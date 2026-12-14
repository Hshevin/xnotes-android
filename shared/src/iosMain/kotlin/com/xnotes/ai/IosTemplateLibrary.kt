package com.xnotes.ai

import com.xnotes.core.template.TemplateCatalog
import com.xnotes.core.template.TemplateKind
import com.xnotes.format.JsonWrite
import com.xnotes.format.TemplatePackage
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.kio.atomicWrite
import com.xnotes.platform.ios.CgImageCodec
import kotlinx.coroutines.ensureActive
import okio.Path
import okio.use
import kotlin.coroutines.coroutineContext

/** File imports and generated templates use the same reader, content key and atomic publication. */
class IosTemplateLibrary(private val documents: Path) {
    private val fs = KFiles.system

    suspend fun install(path: Path): TemplateCatalog.Entry {
        val job = coroutineContext
        job.ensureActive()
        val entry = TemplateCatalog.read(path, TemplateCatalog.Source.IMPORTED)
        val dir = documents / ".xnote" / "templates"
        fs.createDirectories(dir)
        val dest = dir / (entry.key + TemplateCatalog.EXT)
        atomicWrite(fs, dest) { sink ->
            fs.source(path).use { sink.writeAll(it) }
            job.ensureActive()
        }
        return entry.copy(file = entry.file?.let { dest })
    }

    /** A template that is just this picture, filling the page or the cover. */
    suspend fun fromPicture(bytes: ByteArray, kind: TemplateKind, name: String): TemplateCatalog.Entry {
        val scratch = KFiles.tempDirectory() / ("tpl-" + Uuids.random())
        fs.createDirectory(scratch, mustCreate = true)
        try {
            val image = scratch / "picture"
            fs.write(image) { write(bytes) }
            require(CgImageCodec.probeFile(image.toString()) != null)
            val png = bytes.size > 1 && bytes[0] == 0x89.toByte()
            val src = "images/picture." + if (png) "png" else "jpg"
            val json = buildString {
                JsonWrite(this).beginObject().name("xtemplate").value(1).name("name").value(name)
                    .name("kind").value(if (kind == TemplateKind.COVER) "cover" else "page")
                    .name("items").beginArray().beginObject()
                    .name("type").value("image").name("src").value(src).name("fit").value("cover")
                    .endObject().endArray().endObject()
            }
            val temp = scratch / ("draft" + TemplateCatalog.EXT)
            TemplatePackage.write(temp, json, listOf(src to image))
            return install(temp)
        } finally {
            fs.deleteRecursively(scratch)
        }
    }

    /** Keeps the template [key] that a note carries, for other notes to use. */
    suspend fun keep(text: String?, pkg: Path?): TemplateCatalog.Entry {
        if (pkg != null) return install(pkg)
        val scratch = KFiles.tempDirectory() / ("tpl-" + Uuids.random() + TemplateCatalog.EXT)
        try {
            fs.write(scratch) { writeUtf8(requireNotNull(text)) }
            return install(scratch)
        } finally { fs.delete(scratch) }
    }

    suspend fun install(generated: AiTemplateSpec.Generated): TemplateCatalog.Entry {
        coroutineContext.ensureActive()
        val scratch = KFiles.tempDirectory() / ("tpl-" + Uuids.random())
        fs.createDirectory(scratch, mustCreate = true)
        try {
            val temp = scratch / ("draft" + TemplateCatalog.EXT)
            val picture = generated.picture
            if (picture == null) {
                fs.write(temp) { writeUtf8(generated.json) }
            } else {
                val image = scratch / ("cover." + picture.extension)
                fs.write(image) { write(picture.bytes) }
                if (CgImageCodec.probeFile(image.toString()) == null) throw InvalidCoverImage()
                coroutineContext.ensureActive()
                TemplatePackage.write(temp, generated.json, listOf(generated.src to image))
            }
            return install(temp)
        } finally {
            fs.deleteRecursively(scratch)
        }
    }
}
