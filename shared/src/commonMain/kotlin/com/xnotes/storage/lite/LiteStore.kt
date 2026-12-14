package com.xnotes.storage.lite

import com.xnotes.core.infinite.CanvasBackground
import com.xnotes.core.model.Document
import com.xnotes.core.model.enableReferenceAnchors
import com.xnotes.edit.PageOps
import com.xnotes.kio.fileIdentity
import com.xnotes.kio.openRead
import com.xnotes.format.ZipTail
import com.xnotes.core.pal.ImageCodec
import com.xnotes.core.pal.TextMeasurer
import com.xnotes.core.pal.asAssetFile
import com.xnotes.core.pal.assetPath
import com.xnotes.core.template.TemplateCatalog
import com.xnotes.core.util.DocumentKind
import com.xnotes.core.util.CoreLock
import com.xnotes.core.util.locked
import com.xnotes.format.BundleAnchors
import com.xnotes.format.BundleHeader
import com.xnotes.format.BundleIdentity
import com.xnotes.map.source.SourceCatalog
import com.xnotes.format.BundleMigration
import com.xnotes.format.BundlePdf
import com.xnotes.kio.Uuids
import com.xnotes.kio.atomicWrite
import com.xnotes.storage.library.LibraryFiles
import com.xnotes.storage.library.validName
import okio.FileSystem
import okio.IOException
import okio.Path
import kotlin.coroutines.cancellation.CancellationException

enum class LiteKind(internal val extension: String) {
    NOTE(DocumentKind.NOTE.extension), CANVAS(DocumentKind.CANVAS.extension);

    internal companion object {
        fun of(path: Path) = entries.find { path.name.endsWith(".${it.extension}", ignoreCase = true) }
    }
}

enum class LiteRefusal { NOT_FOUND, UNSUPPORTED_KIND, FUTURE_VERSION, CORRUPT, PDF_UNREADABLE, MISSING_PDF }
enum class LiteRelink { RELINKED, MISMATCH, FAILED }
class LiteInkCopy(val path: Path, val omitted: Int)

sealed interface LiteOpen {
    data class Opened(val session: LiteSession) : LiteOpen
    data class Refused(val reason: LiteRefusal) : LiteOpen
}

class LiteTab internal constructor(val opened: LiteOpen.Opened, internal val directory: ZipTail.Directory) : AutoCloseable {
    override fun close() = opened.session.close()
}

sealed interface LiteSave {
    data object Saved : LiteSave
    data class Failed(val cause: Throwable, val protectedCopy: Path) : LiteSave
    data class Conflict(val protectedCopy: Path) : LiteSave
}

class LiteProtectionException internal constructor(saveFailure: Exception, protectionFailure: Exception) :
    IOException("Document was not saved and its private copy could not be written", protectionFailure) {
    init { addSuppressed(saveFailure) }
}

internal class SourceConflict : Exception()
internal expect fun coordinateLiteWrite(path: Path, publish: () -> Stamp): Stamp
internal expect fun bundledTemplateDirectory(): Path?

// Stores opened by separate windows may refer to the same private recovery directory.
private val recoveryLock = CoreLock()

class LiteStore(private val fs: FileSystem, private val documents: Path, private val privateDir: Path,
                imageCodec: ImageCodec, textMeasurer: TextMeasurer, bundledTemplates: Path? = bundledTemplateDirectory(),
                legacyDocuments: Path = documents) {
    private val codec = LiteCodec(fs, imageCodec, textMeasurer)
    private val originals = LiteOriginals(fs, documents)
    private val recoveries = LiteRecoveryFiles(fs, privateDir / "recoveries", documents, legacyDocuments)
    private val bundled by lazy { bundledTemplates?.let(TemplateCatalog::bundled).orEmpty() }

    init {
        require(documents.isAbsolute && privateDir.isAbsolute)
        fs.createDirectories(privateDir)
        val docs = fs.canonicalize(documents)
        require(generateSequence(fs.canonicalize(privateDir)) { it.parent }.none { it == docs })
    }

    fun create(directory: Path, baseName: String, kind: LiteKind, background: CanvasBackground? = null): LiteOpen =
        create(directory, baseName, kind, pdf = null, background = background)

    fun templates(): TemplateCatalog = TemplateCatalog(bundled + TemplateCatalog.imported(documents))

    /** [fill] puts the new note's first content in, before anything is written. */
    fun create(directory: Path, baseName: String, setup: LiteNoteSetup, fill: (Document) -> Unit = {}): LiteOpen =
        create(directory, baseName, LiteKind.NOTE, pdf = null, setup = setup, fill = fill)

    fun importPdf(directory: Path, baseName: String, pdf: Path): LiteOpen =
        create(directory, baseName, LiteKind.NOTE, pdf)

    /**
     * Imports an external `.xnote` or `.xcanvas` bundle into [directory] as an independent copy with
     * a new document UUID, preserving original stroke and resource bytes. Call on an IO thread.
     */
    fun importBundle(directory: Path, source: Path): Path? {
        val kind = LiteKind.of(source) ?: return null
        if (directory != documents && !inDocuments(directory)) return null
        fs.createDirectories(directory)
        val ext = ".${kind.extension}"
        val stem = DocumentKind.stripSuffix(source.name).replace('/', '_').trimStart('.').ifBlank { "Untitled" }
        val prepared = try {
            coordinateLiteRead(source) {
                require(fs.metadata(source).isRegularFile)
                BundleMigration.prepare(source.asAssetFile(), privateDir.asAssetFile(), copy = true)
            }
        } catch (_: Throwable) {
            return null
        }
        val staged = prepared.file.assetPath()
        return try {
            val parent = requireNotNull(fileIdentity(directory))
            var n = 1
            publishNewLiteFile(fs, staged, directory, {
                fileIdentity(directory) == parent && (directory == documents || inDocuments(directory))
            }) {
                val name = if (n == 1) "$stem$ext" else "$stem ($n)$ext"
                n++
                name
            }.first
        } catch (_: Exception) { null }
        finally { runCatching { fs.delete(staged) } }
    }

    private fun create(directory: Path, baseName: String, kind: LiteKind, pdf: Path?, setup: LiteNoteSetup? = null,
                       background: CanvasBackground? = null, fill: (Document) -> Unit = {}): LiteOpen = opening {
        require(directory == documents || inDocuments(directory))
        openWithAssets { assets ->
            createLiteDocument(this, fs, codec, documents, directory, baseName, kind, pdf, setup, background, fill, assets, ::inDocuments)
        }
    }

    internal fun extract(
        source: Path, raw: String, note: Document, checkActive: () -> Unit,
        link: (Path, Path) -> Boolean = fs::linkOrCopy,
    ): Path {
        require(inDocuments(source))
        val directory = requireNotNull(source.parent)
        val parent = requireNotNull(fileIdentity(directory))
        val stage = privateDir / "extract-${Uuids.random()}.xnote"
        try {
            checkActive()
            codec.write(LiteBody.Note(note), stage, checkActive)
            val catalog = readLiteCatalog(fs, stage)
            require(catalog.documentId == note.identity.documentId && catalog.kind == SourceCatalog.Kind.NOTE)
            if (note.hasReferenceAnchors) require(catalog.pageIds == note.pages.map { it.referenceIdentity.id })
            val taken = fs.list(directory).mapTo(HashSet()) { it.name.lowercase() }
            return publishNewLiteFile(fs, stage, directory, {
                checkActive()
                fileIdentity(directory) == parent && inDocuments(source)
            }, link) {
                PageOps.uniqueName(raw, DocumentKind.NOTE, taken) { error("Missing note name") }
                    .also { taken.add(it.lowercase()) }
            }.first
        } finally { fs.delete(stage) }
    }

    /** One scratch directory owns the files used by a preview or merge, including any PDF joins. */
    inner class NoteSources(private val paths: List<Path>, private val checkActive: () -> Unit) : AutoCloseable {
        val directory = assets()
        private val stamps = mutableMapOf<Path, Stamp>()

        fun current() = stamps.all { (path, stamp) -> inDocuments(path) && fileStamp(path) == stamp }

        fun read(external: (String) -> Path): List<Document> {
            val headers = paths.map { path ->
                checkActive()
                require(LiteKind.of(path) == LiteKind.NOTE && inDocuments(path))
                coordinateLiteRead(path) {
                    require(fs.metadata(path).isRegularFile)
                    stamps.getOrPut(path) { requireNotNull(fileStamp(path)) }
                    BundleHeader.read(path.asAssetFile())
                }
            }
            val originals = mutableMapOf<String, Path>()
            fun digest(path: Path) = BundleMigration.hash(path.asAssetFile()) { checkActive(); false }
            fun resolve(id: String) = originals.getOrPut(id) {
                val file = external(id)
                require(fs.metadata(file).isRegularFile)
                val held = directory / "$id.pdf"
                check(fs.linkOrCopy(file, held) && digest(held) == id)
                held
            }
            // A portable copy among the selected notes can supply another's original in either order.
            val references = headers.any { it.identity?.externalPdf == true }
            val docs = arrayOfNulls<Document>(paths.size)
            for (i in paths.indices.sortedBy { headers[it].identity?.externalPdf }) {
                checkActive()
                val doc = coordinateLiteRead(paths[i]) {
                    codec.readSource(paths[i], headers[i], directory, ::resolve, checkActive)
                }
                if (references && !doc.identity.externalPdf) doc.pdfFile?.assetPath()?.let { originals[digest(it)] = it }
                docs[i] = doc
            }
            check(current())
            return docs.map { requireNotNull(it) }
        }

        override fun close() = release(directory)
    }

    fun open(path: Path): LiteOpen = open(path, null)

    /** A private decode, without an editor, lease, or recovery adoption. */
    fun preload(path: Path, id: String, limitBytes: Long): LiteTab? {
        if (limitBytes <= 0) return null
        var version: ZipTail.Directory? = null
        val opened = open(path) { directory ->
            require(directory.entries.sumOf { it.size } <= limitBytes)
            version = directory
        } as? LiteOpen.Opened ?: return null
        if (opened.session.documentId == id) return LiteTab(opened, checkNotNull(version))
        opened.session.close()
        return null
    }

    fun stillCurrent(tab: LiteTab): Boolean {
        val path = tab.opened.session.path
        return inDocuments(path) && coordinateLiteRead(path) {
            openRead(path).use { input ->
                val directory = ZipTail.read(input, allowComment = true) ?: return@use false
                tab.directory.sameAs(directory) &&
                    BundleHeader.read(input, directory)?.identity?.documentId == tab.opened.session.documentId &&
                    tab.opened.session.sourceIsCurrent()
            }
        }
    }

    fun documentId(path: Path): String? {
        if (LiteKind.of(path) == null || !inDocuments(path)) return null
        return runCatching {
            coordinateLiteRead(path) {
                openRead(path).use { input ->
                    val directory = ZipTail.read(input, allowComment = true)
                    directory?.let { BundleHeader.read(input, it) }
                }?.identity?.documentId ?: BundleHeader.read(path.asAssetFile()).identity?.documentId
            }
        }.getOrNull()
    }

    private fun open(path: Path, inspect: ((ZipTail.Directory) -> Unit)?): LiteOpen = opening {
        val kind = LiteKind.of(path) ?: return@opening LiteOpen.Refused(LiteRefusal.UNSUPPORTED_KIND)
        if (!inDocuments(path)) return@opening LiteOpen.Refused(LiteRefusal.UNSUPPORTED_KIND)
        coordinateLiteRead(path) {
            val stamp = fileStamp(path) ?: return@coordinateLiteRead LiteOpen.Refused(LiteRefusal.NOT_FOUND)
            require(fs.metadata(path).isRegularFile)
            openWithAssets { assets ->
                val decoded = codec.read(path, kind, assets, inspect)
                checkSource(path, stamp)
                LiteSession(this, path, assets, decoded, stamp, null)
            }
        }
    }

    private fun repairSource(path: Path, kind: LiteKind? = null): Stamp {
        require(inDocuments(path) && fs.metadata(path).isRegularFile)
        val actual = requireNotNull(LiteKind.of(path))
        require(kind == null || kind == actual)
        return requireNotNull(fileStamp(path))
    }

    fun missingPdfId(path: Path): String? = try {
        val base = repairSource(path, LiteKind.NOTE)
        codec.missingPdf(path)?.pdfResource.also { checkSource(path, base) }
    } catch (_: Exception) { null }

    fun findOriginalPdf(id: String, checkActive: () -> Unit = {}): Path? = originals.find(id, checkActive)

    /** Keep the recovery index stable through the final stamp check and atomic replacement. */
    private fun replaceBundle(path: Path, base: Stamp, id: String, stage: Path, checkActive: () -> Unit = {}) {
        val ready = requireNotNull(fileStamp(stage))
        coordinateLiteWrite(path) {
            checkActive()
            withRecoveryIndex { pending ->
                val files = LibraryFiles(fs, documents)
                require(pending.none { it.documentId == id || files.withinEntry(it.original, path) })
                check(fileStamp(stage) == ready)
                checkSource(path, base)
                try {
                    fs.atomicMove(stage, path)
                    ready
                } catch (failure: Exception) {
                    if (!failure.unsupportedMove()) throw failure
                    // A chosen work folder can be on another volume than the private stage.
                    writeLiteFile(fs, path) { out -> fs.read(stage) { out.writeAll(this) } }
                    requireNotNull(fileStamp(path))
                }
            }
        }
    }

    /** Only the verified private snapshot is embedded, even if the picker URL changes during the rewrite. */
    fun relinkPdf(path: Path, source: Path, checkActive: () -> Unit = {}): LiteRelink {
        try {
            checkActive()
            val base = repairSource(path, LiteKind.NOTE)
            val identity = codec.missingPdf(path) ?: return LiteRelink.FAILED
            val id = requireNotNull(identity.pdfResource)
            val scratch = assets()
            try {
                val pdf = scratch / "original.pdf"
                if (!originals.snapshot(source, id, pdf, checkActive)) return LiteRelink.MISMATCH
                val verified = requireNotNull(fileStamp(pdf))
                val stage = scratch / path.name
                atomicWrite(fs, stage) { sink ->
                    BundlePdf.write(path.asAssetFile(), sink, identity, pdf.asAssetFile(), external = false) {
                        checkActive()
                        false
                    }
                }
                check(fileStamp(pdf) == verified)
                codec.verifyRewrite(path, stage, BundleIdentity(identity.documentId, id), verified.size)
                replaceBundle(path, base, identity.documentId, stage, checkActive)
                return LiteRelink.RELINKED
            } finally { release(scratch) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return LiteRelink.FAILED
        }
    }

    fun inkCopy(path: Path, baseName: String): LiteInkCopy? = try {
        val base = repairSource(path, LiteKind.NOTE)
        require(validName(baseName))
        val directory = requireNotNull(path.parent)
        val scratch = assets()
        try {
            val note = codec.inkCopy(path, scratch)
            if (!note.hasReferenceAnchors) note.enableReferenceAnchors()
            val stage = scratch / "ink.xnote"
            codec.write(LiteBody.Note(note), stage)
            val taken = fs.list(directory).mapTo(hashSetOf()) { it.name.lowercase() }
            var number = 1
            val (copy, _) = publishNewLiteFile(fs, stage, directory, { inDocuments(path) && fileStamp(path) == base }) {
                var name: String
                do {
                    name = if (number == 1) "$baseName.xnote" else "$baseName ($number).xnote"
                    number++
                } while (!taken.add(name.lowercase()))
                name
            }
            LiteInkCopy(copy, note.omittedOnCopy)
        } finally { release(scratch) }
    } catch (_: Exception) { null }

    fun makeIndependent(path: Path): Boolean = try {
        val base = repairSource(path)
        codec.checkVersions(path)
        val old = requireNotNull(BundleHeader.read(path.asAssetFile()).identity)
        val copy = BundleMigration.prepare(path.asAssetFile(), privateDir.asAssetFile(), copy = true)
        val stage = copy.file.assetPath()
        try {
            codec.verifyRewrite(path, stage, copy.identity)
            replaceBundle(path, base, old.documentId, stage)
            true
        } finally { fs.delete(stage) }
    } catch (_: Exception) { false }

    /** Called after confirmation. Existing sessions must reopen the note after a successful upgrade. */
    fun enablePageIds(path: Path): Boolean = try {
        require(inDocuments(path) && LiteKind.of(path) == LiteKind.NOTE)
        val base = requireNotNull(fileStamp(path))
        val catalog = readLiteCatalog(fs, path)
        require(catalog.kind == SourceCatalog.Kind.NOTE)
        if (catalog.pageIds != null) checkSource(path, base) else {
            val candidate = BundleAnchors.prepare(path.asAssetFile(), requireNotNull(path.parent).asAssetFile())
            try {
                coordinateLiteWrite(path) {
                    checkSource(path, base)
                    BundleAnchors.publish(candidate, path.asAssetFile())
                    requireNotNull(fileStamp(path))
                }
            } finally {
                fs.delete(candidate.file.assetPath())
            }
        }
        true
    } catch (_: Exception) {
        false
    }

    fun pendingRecoveries(): List<LiteRecovery> = recoveries.pending()

    internal fun manages(fileSystem: FileSystem, root: Path) = fs === fileSystem && documents == root

    internal fun <T> withRecoveryIndex(action: (List<LiteRecovery>) -> T): T = recoveryLock.locked {
        action(recoveries.pending(requireComplete = true))
    }

    fun restore(recovery: LiteRecovery): LiteOpen = opening {
        val entry = recoveries.lookup(recovery)
        openWithAssets { assets ->
            entry.legacyBodyHash?.let { require(BundleMigration.hash(entry.body.asAssetFile()) == it) }
            val decoded = codec.read(entry.body, requireNotNull(LiteKind.of(recovery.original)), assets)
            require(decoded.documentId == recovery.documentId)
            var stamp = entry.stamp
            if (entry.legacySourceHash != null && inDocuments(recovery.original)) {
                val current = fileStamp(recovery.original)
                if (current?.identity == stamp.identity && runCatching {
                    BundleMigration.hash(recovery.original.asAssetFile()) == entry.legacySourceHash &&
                        fileStamp(recovery.original) == current
                }.getOrDefault(false)) stamp = current
            }
            LiteSession(this, recovery.original, assets, decoded, stamp, recovery)
        }
    }

    fun discard(recovery: LiteRecovery) = recoveryLock.locked { recoveries.discard(recovery) }

    private inline fun opening(block: () -> LiteOpen): LiteOpen = try {
        block()
    } catch (_: MissingPdf) {
        LiteOpen.Refused(LiteRefusal.MISSING_PDF)
    } catch (_: UnreadablePdf) {
        LiteOpen.Refused(LiteRefusal.PDF_UNREADABLE)
    } catch (_: FutureVersion) {
        LiteOpen.Refused(LiteRefusal.FUTURE_VERSION)
    } catch (_: Exception) {
        LiteOpen.Refused(LiteRefusal.CORRUPT)
    }

    private fun openWithAssets(open: (Path) -> LiteSession): LiteOpen.Opened {
        val assets = assets()
        try {
            return LiteOpen.Opened(open(assets))
        } catch (failure: Throwable) {
            release(assets)
            throw failure
        }
    }

    private fun assets() = (privateDir / "assets-${Uuids.random()}").also { fs.createDirectory(it, mustCreate = true) }

    internal fun release(assets: Path) = fs.deleteRecursively(assets)

    private fun inDocuments(path: Path): Boolean {
        if (!path.isAbsolute || path == documents || path != path.normalized()) return false
        var current = path
        while (current != documents) {
            if (current.name.startsWith('.') || fs.metadataOrNull(current)?.symlinkTarget != null) return false
            current = current.parent ?: return false
        }
        return true
    }

    private fun checkSource(path: Path, stamp: Stamp) {
        if (!inDocuments(path) || fileStamp(path) != stamp) throw SourceConflict()
    }

    internal fun publish(path: Path, base: Stamp, body: LiteBody, original: Decoded,
                         previous: List<StoredAsset>, beforePublish: ((Path) -> Unit)?): Pair<Stamp, List<StoredAsset>> {
        checkSource(path, base)
        original.checkPdf(body)
        val current = codec.stored(body)
        val probe = beforePublish?.let { privateDir / "candidate-${Uuids.random()}" }
        try {
            if (probe != null) {
                codec.write(body, probe)
                val stamp = requireNotNull(fileStamp(probe))
                beforePublish(probe)
                require(fileStamp(probe) == stamp)
            }
            val receipt = coordinateLiteWrite(path) {
                checkSource(path, base)
                val patched = current == previous && try { codec.splice(path, privateDir, body, current) } catch (_: Exception) { false }
                if (!patched) codec.write(body, path)
                requireNotNull(fileStamp(path))
            }
            return receipt to current
        } finally { probe?.let { fs.delete(it) } }
    }

    internal fun protect(path: Path, base: Stamp, body: LiteBody, original: Decoded): Protected = recoveryLock.locked {
        recoveries.write(path, original.documentId, base, { codec.write(body, it) }, { original.checkPdf(body) })
    }
}
