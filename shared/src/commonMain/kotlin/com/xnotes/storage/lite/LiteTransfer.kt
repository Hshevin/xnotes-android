package com.xnotes.storage.lite

import com.xnotes.kio.FileIdentity
import com.xnotes.kio.KFiles
import com.xnotes.kio.fileIdentity
import com.xnotes.kio.openWritable
import com.xnotes.kio.stagedWrite
import okio.*

internal expect fun <T> coordinateLiteRead(path: Path, read: () -> T): T

/** A virtual file system must be able to decline hard links without bypassing its file operations. */
internal fun interface LiteLinks {
    fun link(source: Path, target: Path): Boolean
}

/** False only for an occupied name. A copy gets its own stamp, unlike a hard link. */
internal fun FileSystem.linkOrCopy(source: Path, target: Path): Boolean {
    try {
        return if (this is LiteLinks) link(source, target) else linkNewFile(source, target)
    } catch (failure: Exception) {
        if (failure !is IOException && failure !is UnsupportedOperationException) throw failure
        return verifiedCopy(source, target) != null
    }
}

/** Exclusively create, flush, and check the bytes read back before allowing the caller to unlink anything. */
internal fun FileSystem.verifiedCopy(source: Path, target: Path): Stamp? {
    require(metadata(source).isRegularFile)
    val original = requireNotNull(fileStamp(source))
    if (metadataOrNull(target) != null) return null
    val output = try {
        if (this === KFiles.system) openWritable(target, exclusive = true) else openReadWrite(target, mustCreate = true)
    } catch (failure: IOException) {
        if (metadataOrNull(target) != null) return null
        throw failure
    }
    var created: FileIdentity? = null
    try {
        val input = output.use { file ->
            created = requireNotNull(fileIdentity(target))
            val bytes = HashingSource.sha256(this.source(source))
            bytes.use { file.sink().buffer().use { sink -> check(sink.writeAll(bytes) == original.size) } }
            file.flush()
            bytes.hash
        }
        val receipt = requireNotNull(fileStamp(target))
        check(metadata(target).isRegularFile && receipt.identity == created && receipt.size == original.size)
        val verify = HashingSink.sha256(blackholeSink())
        source(target).buffer().use { it.readAll(verify) }
        check(input == verify.hash && fileStamp(source) == original && fileStamp(target) == receipt)
        return receipt
    } catch (failure: Throwable) {
        try {
            if (created != null && metadataOrNull(target)?.isRegularFile == true && fileIdentity(target) == created) delete(target)
        } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
        throw failure
    }
}

internal expect fun <T> coordinateLiteMove(from: Path, to: Path, move: () -> T): T

internal fun Exception.unsupportedMove(): Boolean = this is UnsupportedOperationException ||
    this is IOException && listOf("EXDEV", "cross-device", "cross device", "not supported", "unsupported", "ENOTSUP", "EOPNOTSUPP")
        .any { message.orEmpty().contains(it, ignoreCase = true) }

/** A provider without rename can still publish a new stage or sidecar. Never truncate an existing document. */
internal fun writeLiteFile(fs: FileSystem, target: Path, write: (BufferedSink) -> Unit) {
    stagedWrite(fs, target, { temp, path ->
        try {
            fs.atomicMove(temp, path)
        } catch (failure: Exception) {
            if (!failure.unsupportedMove() || fs.verifiedCopy(temp, path) == null) throw failure
            fs.delete(temp)
        }
    }, write)
}
