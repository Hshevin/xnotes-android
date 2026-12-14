package com.xnotes.storage.lite

import com.xnotes.core.infinite.InfiniteDocument
import com.xnotes.core.model.Document
import com.xnotes.core.model.fixedWriteSnapshot
import com.xnotes.core.pal.ImageCodec
import com.xnotes.core.pal.TextMeasurer
import com.xnotes.core.pal.asAssetFile
import com.xnotes.core.pal.assetPath
import com.xnotes.core.util.CoreLock
import com.xnotes.core.util.locked
import com.xnotes.format.*
import com.xnotes.kio.Uuids
import com.xnotes.kio.atomicWrite
import com.xnotes.kio.openRead
import com.xnotes.kio.openReadWrite
import okio.FileSystem
import okio.Path
import okio.Source
import okio.buffer
import okio.use

internal class FutureVersion : Exception()
internal class MissingPdf : Exception()

internal sealed class LiteBody {
    abstract val documentId: String
    abstract val kind: LiteKind
    abstract fun snapshot(): LiteBody

    class Note(val doc: Document) : LiteBody() {
        override val documentId get() = doc.identity.documentId
        override val kind get() = LiteKind.NOTE
        override fun snapshot() = Note(doc.fixedWriteSnapshot())
    }

    class Canvas(val doc: InfiniteDocument) : LiteBody() {
        override val documentId get() = doc.identity.documentId
        override val kind get() = LiteKind.CANVAS
        override fun snapshot() = Canvas(doc.snapshotForWrite(fixedItems = true))
    }
}

internal data class StoredAsset(val name: String, val file: Path, val stamp: Stamp)
internal class Decoded(val body: LiteBody, val assets: List<StoredAsset>) {
    val documentId = body.documentId
    @kotlin.concurrent.Volatile
    private var pdfStamps = assets.filter { it.name == BundlePdf.ENTRY }.associate { it.file to it.stamp }

    fun registerPdf(file: Path) {
        pdfStamps = pdfStamps + (file to requireNotNull(fileStamp(file)))
    }

    fun checkPdf(snapshot: LiteBody) {
        val file = (snapshot as? LiteBody.Note)?.doc?.pdfFile?.assetPath() ?: return
        val expected = pdfStamps[file] ?: return
        require(fileStamp(file) == expected) { "Embedded PDF changed" }
    }
}

// Hard links in session directories keep open assets alive when old cache entries are evicted.
private val pdfCacheLock = CoreLock()
internal expect fun pdfCacheDirectory(privateDir: Path): Path

internal class LiteCodec(private val fs: FileSystem, private val images: ImageCodec, private val text: TextMeasurer) {
    private val notes = DocumentCodec(images, text)
    private val canvases = CanvasCodec(images, text)

    fun inkCopy(file: Path, assets: Path): Document {
        checkVersions(file)
        return fs.source(file).use { notes.readInkCopy(it, assets.asAssetFile()) }
    }

    fun missingPdf(file: Path): BundleIdentity? {
        checkVersions(file)
        val identity = BundleHeader.read(file.asAssetFile()).identity?.takeIf { it.externalPdf } ?: return null
        bundleDirectory(file.asAssetFile()).use(::checkExternalPdf)
        return identity
    }

    // The writer puts both flags before the pages. Don't scan every ink sample just to offer recovery.
    private fun checkExternalPdf(directory: BundleDirectory) {
        require(directory.entry(BundlePdf.ENTRY) == null)
        directory.entries.single { it.name == "manifest.json" }.open().use { input ->
            val reader = JsonPull(jsonChars(input, strict = true), strict = true)
            var note = false
            var hasPdf = false
            reader.beginObject()
            while (!(note && hasPdf) && reader.hasNext()) {
                when (reader.nextName()) {
                    "format" -> note = reader.nextString() == DocumentCodec.FORMAT
                    "has_pdf" -> hasPdf = reader.nextBoolean()
                    else -> reader.skipValue()
                }
            }
            require(note && hasPdf)
        }
    }

    /** Check the retained payloads by their directory records, without reinflating large assets. */
    fun verifyRewrite(source: Path, stage: Path, expected: BundleIdentity, addedPdfSize: Long? = null) {
        val header = BundleHeader.read(stage.asAssetFile())
        require(header.identity == expected)
        val edited = mutableSetOf(BundleIdentity.ENTRY)
        if (addedPdfSize != null) edited.add(BundlePdf.ENTRY)
        else if (header.anchors != null) edited.addAll(listOf(AnchorMetadata.ENTRY, "manifest.json"))
        fun retained(file: Path) = bundleDirectory(file.asAssetFile()).use { directory ->
            if (file == stage && addedPdfSize != null) require(directory.entry(BundlePdf.ENTRY)?.size == addedPdfSize)
            directory.entries.filterNot { it.name in edited }.associate { it.name to (it.size to it.crc) }
        }
        require(retained(source) == retained(stage))
    }

    /** Transient reads own their extracted files and never populate the editor's PDF cache. */
    fun readSource(file: Path, header: BundleHeader, assets: Path, resolve: (String) -> Path, checkActive: () -> Unit): Document {
        checkVersions(file)
        val identity = requireNotNull(header.identity)
        var original: Path? = null
        val reader = if (!identity.externalPdf) notes else DocumentCodec(images, text).apply {
            resolvePdf = { id -> resolve(id).also { original = it }.asAssetFile() }
        }
        val dir = assets.asAssetFile()
        val doc = fs.source(file).cancellable { checkActive(); false }.use {
            reader.readComplete(it, dir, dir, preserveInkSamples = true).document
        }
        require(doc.identity == identity && doc.hasReferenceAnchors == (header.anchors != null))
        if (identity.externalPdf) requireNotNull(original)
        return doc
    }

    fun read(file: Path, kind: LiteKind, assets: Path, inspect: ((ZipTail.Directory) -> Unit)? = null): Decoded {
        checkVersions(file, inspect)
        val header = BundleHeader.read(file.asAssetFile())
        val identity = requireNotNull(header.identity)
        val dir = assets.asAssetFile()
        val body = when (kind) {
            LiteKind.NOTE -> {
                bundleDirectory(file.asAssetFile()).use { directory ->
                    if (identity.externalPdf) {
                        checkExternalPdf(directory)
                        throw MissingPdf()
                    }
                    val pdf = directory.entry(BundlePdf.ENTRY)
                    val note = if (pdf != null) {
                        notes.readNote(directory, dir) { input ->
                            cachedPdf(identity.documentId, pdf, assets, input).asAssetFile()
                        }
                    } else fs.source(file).use { notes.readComplete(it, dir, dir, preserveInkSamples = true).document }
                    require(note.hasReferenceAnchors == (header.anchors != null))
                    LiteBody.Note(note)
                }
            }
            LiteKind.CANVAS -> LiteBody.Canvas(fs.source(file).use { canvases.readComplete(it, dir).document })
        }
        require(body.documentId == identity.documentId)
        return decoded(body)
    }

    fun warmPdfCache(id: String, zipFile: Path, sourceFile: Path) {
        runCatching {
            val entry = bundleDirectory(zipFile.asAssetFile()).use { it.entry(BundlePdf.ENTRY) } ?: return
            val cache = pdfCacheDirectory(sourceFile.parent!!.parent!!)
            pdfCacheLock.locked {
                fs.createDirectories(cache)
                val file = cache / "$id-${entry.crc}-${entry.size}.pdf"
                val tag = cache / "${file.name}.stamp"
                if (fileStamp(file)?.size == entry.size) return@locked
                runCatching { fs.delete(file) }
                if (linkNewFile(sourceFile, file)) {
                    val written = fileStamp(file) ?: return@locked
                    atomicWrite(fs, tag) { it.writeLong(written.identity.device).writeLong(written.identity.inode).writeLong(written.modifiedNanos) }
                    val others = fs.list(cache).filter { it != file && !it.name.startsWith(".") && it.name.endsWith(".pdf") }
                        .sortedByDescending { fs.metadataOrNull(it)?.lastModifiedAtMillis ?: 0L }
                    others.drop(7).forEach { runCatching { fs.delete(it) }; runCatching { fs.delete(cache / "${it.name}.stamp") } }
                }
            }
        }
    }

    private fun cachedPdf(id: String, entry: DirectoryEntry, assets: Path, input: Source): Path {
        val cache = pdfCacheDirectory(assets.parent!!)
        val file = cache / "$id-${entry.crc}-${entry.size}.pdf"
        val tag = cache / "${file.name}.stamp"
        val sessionFile = assets / "source.pdf"

        // Fast path: check under lock whether the cache entry is already valid.
        val hit = pdfCacheLock.locked {
            fs.createDirectories(cache)
            val stamp = fileStamp(file)
            val valid = stamp?.size == entry.size && runCatching {
                fs.read(tag) { readLong() == stamp.identity.device && readLong() == stamp.identity.inode && readLong() == stamp.modifiedNanos }
            }.getOrDefault(false)
            if (valid) {
                check(linkNewFile(file, sessionFile))
                true
            } else false
        }
        if (hit) return sessionFile

        // Slow path: stream & verify CRC outside pdfCacheLock so other PDF opens/thumbs never stall.
        val staged = cache / ".extract-${Uuids.random()}.pdf"
        try {
            atomicWrite(fs, staged) { out ->
                val crc = com.xnotes.kio.Crc32()
                val bytes = ByteArray(65536)
                val source = input.buffer()
                var size = 0L
                while (true) {
                    val n = source.read(bytes)
                    if (n < 0) break
                    size += n
                    require(size <= entry.size)
                    crc.update(bytes, 0, n)
                    out.write(bytes, 0, n)
                }
                require(size == entry.size && crc.value == entry.crc)
            }
            return pdfCacheLock.locked {
                val stamp = fileStamp(file)
                val validNow = stamp?.size == entry.size && runCatching {
                    fs.read(tag) { readLong() == stamp.identity.device && readLong() == stamp.identity.inode && readLong() == stamp.modifiedNanos }
                }.getOrDefault(false)
                if (validNow) {
                    runCatching { fs.delete(staged) }
                } else {
                    fs.atomicMove(staged, file)
                    val written = requireNotNull(fileStamp(file))
                    atomicWrite(fs, tag) { it.writeLong(written.identity.device).writeLong(written.identity.inode).writeLong(written.modifiedNanos) }
                }
                check(linkNewFile(file, sessionFile))
                val others = fs.list(cache).filter { it != file && !it.name.startsWith(".") && it.name.endsWith(".pdf") }
                    .sortedByDescending { fs.metadataOrNull(it)?.lastModifiedAtMillis ?: 0L }
                others.drop(7).forEach { runCatching { fs.delete(it) }; runCatching { fs.delete(cache / "${it.name}.stamp") } }
                sessionFile
            }
        } catch (t: Throwable) {
            runCatching { fs.delete(staged) }
            throw t
        }
    }

    fun decoded(body: LiteBody) = Decoded(body, stored(body))

    fun stored(body: LiteBody): List<StoredAsset> {
        val doc = (body as? LiteBody.Note)?.doc ?: return emptyList()
        return notes.storedEntries(doc, notes.imageAssets(doc)).map { (name, file) ->
            val path = file.assetPath()
            StoredAsset(name, path, requireNotNull(fileStamp(path)))
        }
    }

    fun splice(path: Path, privateDir: Path, body: LiteBody, current: List<StoredAsset>): Boolean {
        val doc = (body as? LiteBody.Note)?.doc ?: return false
        if (current.isEmpty()) return false
        openReadWrite(path).use { dest ->
            val entries = ZipTail.read(dest)?.entries?.sortedBy { it.localOffset } ?: return false
            if (entries.size <= current.size) return false
            val keep = entries.take(current.size)
            if (!keep.zip(current).all { (e, a) -> e.method == 0 && e.name == a.name && e.size == a.stamp.size }) return false
            val suffix = entries.drop(current.size)
            val start = suffix.first().localOffset
            if (start < 1024L * 1024 || suffix.any { it.method == 0 }) return false
            val tail = privateDir / "tail-${Uuids.random()}.zip"
            try {
                fs.sink(tail, mustCreate = true).use { sink ->
                    bundleWriter(sink).use { notes.writeTail(it, doc, notes.imageAssets(doc)) }
                }
                return openRead(tail).use { extra ->
                    val directory = ZipTail.read(extra) ?: return false
                    if (ZipTail.splice(dest, start, keep, extra, directory) < 0) return false
                    dest.sync()
                    true
                }
            } finally { fs.delete(tail) }
        }
    }

    fun checkVersions(file: Path, inspect: ((ZipTail.Directory) -> Unit)? = null) {
        val versions = mapOf("manifest.json" to DocumentCodec.VERSION, BundleIdentity.ENTRY to 2,
            AnchorMetadata.ENTRY to 1, MapJson.ENTRY to MapJson.VERSION)
        fun checkVersion(input: Source, max: Int) {
            val parser = JsonPull(jsonChars(input, strict = true), strict = true)
            parser.beginObject()
            while (parser.hasNext()) {
                if (parser.nextName() == "version") {
                    val version = parser.nextInt()
                    if (version > max) throw FutureVersion()
                    require(version >= 1)
                    return
                }
                parser.skipValue()
            }
            error("Missing entry version")
        }
        openRead(file).use { handle ->
            val directory = ZipTail.read(handle, allowComment = true)
            if (directory != null) {
                inspect?.invoke(directory)
                for (entry in directory.entries) {
                    val max = versions[entry.name] ?: continue
                    requireNotNull(ZipTail.readEntry(handle, entry) { checkVersion(it, max) })
                }
                return
            }
        }
        require(inspect == null) // No speculative decoding without a bounded directory.
        // ZIP64 archives remain readable through the platform directory reader.
        bundleDirectory(file.asAssetFile()).use { directory ->
            for ((name, max) in versions) directory.entry(name)?.open()?.use { checkVersion(it, max) }
        }
    }

    fun write(body: LiteBody, path: Path, checkActive: () -> Unit = {}) = writeLiteFile(fs, path) { sink ->
        when (body) {
            is LiteBody.Note -> notes.write(body.doc, sink, isCancelled = { checkActive(); false })
            is LiteBody.Canvas -> canvases.write(body.doc, sink)
        }
    }
}
