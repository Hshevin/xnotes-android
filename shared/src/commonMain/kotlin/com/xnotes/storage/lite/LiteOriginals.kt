package com.xnotes.storage.lite

import com.xnotes.core.pal.asAssetFile
import com.xnotes.core.util.CoreLock
import com.xnotes.core.util.locked
import com.xnotes.format.BundleHeader
import com.xnotes.format.BundlePdf
import com.xnotes.format.bundleDirectory
import com.xnotes.format.cancellable
import com.xnotes.format.checkedSource
import okio.FileSystem
import okio.HashingSink
import okio.Path
import okio.Source
import okio.blackholeSink
import okio.buffer
import okio.use
import kotlin.coroutines.cancellation.CancellationException

/** A lookup is only a hint. Publication always hashes again while taking its private snapshot. */
internal class LiteOriginals(private val fs: FileSystem, private val documents: Path) {
    private val lock = CoreLock()
    private class Verified(val id: String, val size: Long)
    private val hashes = linkedMapOf<Stamp, Verified>()

    fun snapshot(source: Path, id: String, pdf: Path, checkActive: () -> Unit): Boolean {
        require(fs.metadata(source).isRegularFile)
        val zip = fs.read(source) { request(2) && readShort().toInt() == 0x504b }
        return digest(source, zip, pdf, checkActive) == id
    }

    private fun digest(path: Path, zip: Boolean, copy: Path?, checkActive: () -> Unit): String? {
        fun hash(input: Source): String? = input.use {
            val output = HashingSink.sha256(if (copy != null) fs.sink(copy, mustCreate = true) else blackholeSink())
            output.use {
                val size = input.cancellable { checkActive(); false }.buffer().readAll(output)
                if (size > 0) output.hash.hex() else null
            }
        }
        return if (!zip) hash(fs.source(path)) else bundleDirectory(path.asAssetFile()).use { bundle ->
            val pdf = bundle.entries.singleOrNull { it.name == BundlePdf.ENTRY } ?: return null
            hash(pdf.checkedSource())
        }
    }

    private class Candidate(val path: Path, val stamp: Stamp, val size: Long, val zip: Boolean, val tagged: Boolean)

    private fun candidate(path: Path, id: String): Candidate? {
        val zip = LiteKind.of(path) == LiteKind.NOTE
        if (!zip && !path.name.endsWith(".pdf", ignoreCase = true)) return null
        val stamp = fileStamp(path) ?: return null
        if (stamp.size <= 0) return null
        if (!zip) return Candidate(path, stamp, stamp.size, false, false)
        val file = path.asAssetFile()
        val pdf = bundleDirectory(file).use { bundle ->
            bundle.entries.singleOrNull { it.name == BundlePdf.ENTRY }
        } ?: return null
        if (pdf.size <= 0 || pdf.compressedSize !in 1..stamp.size) return null
        val identity = BundleHeader.read(file).identity
        if (identity?.externalPdf == true || identity?.pdfResource?.let { it != id } == true) return null
        return Candidate(path, stamp, pdf.size, true, identity?.pdfResource == id)
    }

    fun find(id: String, checkActive: () -> Unit): Path? {
        if (!id.matches(Regex("[a-f0-9]{64}"))) return null
        val knownSize = lock.locked { hashes.values.firstOrNull { it.id == id }?.size }
        val candidates = mutableListOf<Candidate>()
        val directories = ArrayDeque<Path>()
        directories.add(documents)
        while (directories.isNotEmpty()) {
            checkActive()
            for (path in fs.listOrNull(directories.removeFirst()).orEmpty()) {
                checkActive()
                if (path.name.startsWith('.')) continue
                val info = fs.metadataOrNull(path) ?: continue
                if (info.symlinkTarget != null) continue
                if (info.isDirectory) directories.add(path)
                else if (info.isRegularFile) {
                    val candidate = try { candidate(path, id) } catch (_: Exception) { null } ?: continue
                    if (knownSize == null || knownSize == candidate.size) candidates.add(candidate)
                }
            }
        }

        // Reference-only bundles don't record a byte count. A tagged sibling supplies a size hint,
        // never grounds to reject another original if that sibling is itself corrupt.
        val sizes = candidates.filter { it.tagged }.mapTo(hashSetOf()) { it.size }
        candidates.sortWith(compareByDescending<Candidate> { it.tagged || it.path.name == "$id.pdf" }.thenByDescending { it.size in sizes }
            .thenBy { it.zip }.thenBy { it.size })
        for (candidate in candidates) {
            checkActive()
            val path = candidate.path
            val stamp = candidate.stamp
            try {
                if (fileStamp(path) != stamp) continue
                val hash = lock.locked { hashes[stamp]?.takeIf { it.size == candidate.size }?.id }
                    ?: digest(path, candidate.zip, null, checkActive) ?: continue
                if (fileStamp(path) != stamp) continue
                lock.locked {
                    hashes[stamp] = Verified(hash, candidate.size)
                    if (hashes.size > 512) hashes.remove(hashes.keys.first())
                }
                if (hash == id) return path
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                checkActive()
            }
        }
        return null
    }
}
