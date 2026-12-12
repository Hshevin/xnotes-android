package com.xnotes.ai

import com.xnotes.core.template.TemplateCatalog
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
