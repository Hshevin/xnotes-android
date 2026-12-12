@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.xnotes.iosapp.audio

import com.xnotes.format.JsonPull
import com.xnotes.format.JsonWrite
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.kio.atomicWrite
import okio.Path
import okio.use
import platform.posix.link

/** A crash journal and its ADTS runs. A new recorder must never open an earlier run for writing. */
internal data class RecordingLog(
    val path: Path,
    val documentId: String,
    val rid: Int,
    val name: String,
    val startedAt: Long,
    val placed: Boolean = false,
    val discardAfter: Long? = null,
) {
    private val fs get() = KFiles.system
    private val dir get() = checkNotNull(path.parent)
    private val stem get() = path.name.removeSuffix(".json")

    fun write() {
        val json = buildString {
            val j = JsonWrite(this).beginObject()
                .name("documentId").value(documentId)
                .name("rid").value(rid)
                .name("name").value(name)
                .name("startedAt").value(startedAt)
                .name("placed").value(placed)
            discardAfter?.let { j.name("discardAfter").value(it) }
            j.endObject()
        }
        atomicWrite(fs, path) { it.writeUtf8(json) }
    }

    fun file(run: Int): Path = dir / if (run == 0) "$stem.aac" else "$stem-$run.aac"

    private fun runs(): List<Path> = generateSequence(0) { it + 1 }.map(::file).takeWhile(fs::exists).toList()

    fun remove() {
        // Delete from the tail so even a failed cleanup leaves the remaining runs discoverable.
        for (run in runs().asReversed()) fs.delete(run)
        fs.delete(path)
    }

    class Part(val file: Path, val bytes: Long, val durationMs: Int)

    fun parts(recovering: Boolean): List<Part> = runs().mapNotNull { file ->
        val meta = fs.metadata(file)
        check(meta.isRegularFile && meta.symlinkTarget == null)
        val size = checkNotNull(meta.size)
        if (size == 0L) return@mapNotNull null
        if (!recovering) return@mapNotNull Part(file, size, 0)
        val adts = AudioFiles.adts(file) ?: return@mapNotNull null
        Part(file, adts.bytes, adts.durationMs)
    }

    /** Link a single run on Stop. Copy to concatenate runs or omit a torn final frame. */
    fun copyTo(target: Path, parts: List<Part>): Path {
        check(parts.isNotEmpty())
        fs.createDirectories(target)
        val out = target / "aud-${Uuids.random()}.aac"
        val one = parts.singleOrNull()
        if (one != null && one.bytes == fs.metadata(one.file).size &&
            link(one.file.toString(), out.toString()) == 0) return out
        atomicWrite(fs, out) { sink ->
            for (part in parts) fs.source(part.file).use { sink.write(it, part.bytes) }
        }
        return out
    }

    companion object {
        fun list(dir: Path, documentId: String): List<RecordingLog> =
            KFiles.system.listOrNull(dir).orEmpty().mapNotNull { file ->
                if (!file.name.endsWith(".json") || !Uuids.isValid(file.name.removeSuffix(".json"))) return@mapNotNull null
                read(file)?.takeIf { it.documentId == documentId }
            }

        fun read(path: Path): RecordingLog? = runCatching {
            val fs = KFiles.system
            val meta = fs.metadata(path)
            check(meta.isRegularFile && meta.symlinkTarget == null && (meta.size ?: 0) in 1..1_048_576)
            val input = JsonPull(fs.read(path) { readUtf8() }, strict = true)
            var id: String? = null
            var rid: Int? = null
            var name: String? = null
            var at: Long? = null
            var placed = false
            var discardAfter: Long? = null
            input.beginObject()
            while (input.hasNext()) when (input.nextName()) {
                "documentId" -> id = input.nextString()
                "rid" -> rid = input.nextInt()
                "name" -> name = input.nextString()
                "startedAt" -> at = input.nextNumberLiteral().toLong()
                "placed" -> placed = input.nextBoolean()
                "discardAfter" -> discardAfter = input.nextNumberLiteral().toLong()
                else -> input.skipValue()
            }
            input.endObject()
            check(input.peek() == JsonPull.Token.END_DOCUMENT)
            RecordingLog(path, checkNotNull(id), checkNotNull(rid), checkNotNull(name), checkNotNull(at), placed, discardAfter)
        }.getOrNull()
    }
}
