package com.xnotes.storage.lite

import com.xnotes.core.infinite.InfiniteDocument
import com.xnotes.core.model.Document
import com.xnotes.core.pal.asAssetFile
import com.xnotes.core.util.CoreLock
import com.xnotes.core.util.locked
import okio.Path

class LiteSaveJob internal constructor(private val execute: () -> LiteSave) {
    fun run(): LiteSave = execute()
}

class LiteRecoveryJob internal constructor(private val execute: () -> Boolean) {
    fun run(): Boolean = execute()
}

class LiteSession internal constructor(
    private val store: LiteStore,
    path: Path,
    private val assets: Path,
    private val original: Decoded,
    private var base: Stamp,
    private var recovery: LiteRecovery?,
) : AutoCloseable {
    val kind = original.body.kind
    val documentId = original.documentId
    private val lock = CoreLock()
    private var source = path
    val path: Path get() = lock.locked { source }
    private var revision = if (recovery != null) 1L else 0L
    private var savedRevision = 0L
    private var closed = false
    private var writing = false
    // A restored model describes the private copy, not the original file's stored prefix.
    private var savedAssets = if (recovery == null) original.assets else emptyList()
    val dirty get() = lock.locked { refreshDirty() }
    val editRevision get() = lock.locked { revision }

    /** Immutable files here live through outstanding save snapshots and undo, until close. */
    val pageAssets: Path get() = assets

    fun adoptPagePdf(file: Path) = lock.locked {
        check(!closed && file.parent?.parent == assets)
        val doc = requireNotNull((original.body as? LiteBody.Note)?.doc)
        original.registerPdf(file)
        doc.pdfFile = file.asAssetFile()
        doc.identity = com.xnotes.format.BundleIdentity(doc.identity.documentId)
    }

    fun writeExtract(source: Path, name: String, extracted: Document, checkActive: () -> Unit): Path =
        store.extract(source, name, extracted, checkActive)

    /** A candidate opened before awaiting another editor must still represent the same file. */
    fun sourceIsCurrent(): Boolean = lock.locked {
        !closed && !writing && runCatching { fileStamp(path) == base }.getOrDefault(false)
    }
    val note: Document? get() = lock.locked { refreshDirty(); (original.body as? LiteBody.Note)?.doc }
    val canvas: InfiniteDocument? get() = lock.locked { refreshDirty(); (original.body as? LiteBody.Canvas)?.doc }
    val registeredRecoveryCopy: Path? get() = lock.locked { recovery?.record?.parent?.recoveryBody(kind) }

    init {
        refreshDirty()
        setSource(path)
    }

    private fun setSource(file: Path) {
        source = file
        when (val body = original.body) {
            is LiteBody.Note -> body.doc.path = file.toString()
            is LiteBody.Canvas -> body.doc.path = file.toString()
        }
    }

    /** Keep the live editor and its undo history. A reference view can be older than the writer. */
    internal fun renameSource(from: Path, to: Path, reference: LiteSession?, move: () -> Stamp?) = lock.locked {
        check(!closed && !writing && revision == savedRevision && source == from && fileStamp(from) == base)
        fun commit() {
            val copied = move()
            if (copied != null) {
                if (reference?.base == base) reference.base = copied
                base = copied
            }
            setSource(to)
            reference?.setSource(to)
        }
        if (reference == null) commit() else reference.lock.locked {
            check(reference !== this && !reference.closed && !reference.writing && reference.revision == reference.savedRevision)
            check(reference.source == from && reference.documentId == documentId)
            commit()
        }
    }

    private fun refreshDirty(): Boolean {
        val dirty = revision != savedRevision
        when (val model = original.body) {
            is LiteBody.Note -> model.doc.dirty = dirty
            is LiteBody.Canvas -> model.doc.dirty = dirty
        }
        return dirty
    }

    fun markEdited() = lock.locked {
        check(!closed)
        revision++
        refreshDirty()
        Unit
    }

    /** Capture the model on its owning thread. The returned work is single-use. */
    private fun <T> capture(write: (LiteBody, Long) -> T): (() -> T)? = lock.locked {
        check(!closed && !writing)
        if (!refreshDirty()) return@locked null
        val body = original.body.snapshot()
        val version = revision
        writing = true
        var started = false
        val job = {
            lock.locked { check(!started); started = true }
            try { write(body, version) } finally { lock.locked { writing = false } }
        }
        job
    }

    fun beginSave(): LiteSaveJob? = prepareSave(null)

    private fun prepareSave(beforePublish: ((Path) -> Unit)?): LiteSaveJob? =
        capture { body, version ->
            val receipt = try {
                store.publish(path, base, body, original, savedAssets, beforePublish)
            } catch (failure: Exception) {
                val copy = try { protect(body) } catch (protectionFailure: Exception) {
                    throw LiteProtectionException(failure, protectionFailure)
                }
                copy.problem?.let { failure.addSuppressed(it) }
                return@capture if (failure is SourceConflict && copy.problem == null) LiteSave.Conflict(copy.body)
                    else LiteSave.Failed(failure, copy.body)
            }
            lock.locked {
                base = receipt.first
                savedAssets = receipt.second
                savedRevision = version
            }
            replaceRecovery(null)
            LiteSave.Saved
        }?.let(::LiteSaveJob)

    fun save(beforePublish: ((Path) -> Unit)? = null): LiteSave =
        (prepareSave(beforePublish)?.run() ?: LiteSave.Saved).also { lock.locked { refreshDirty() } }

    fun beginRecovery(): LiteRecoveryJob? = capture { body, _ ->
        try { protect(body).recovery != null } catch (_: Exception) { false }
    }?.let(::LiteRecoveryJob)

    fun writeRecovery(): Boolean = beginRecovery()?.run() ?: false

    private fun protect(body: LiteBody): Protected = store.protect(path, base, body, original).also {
        if (it.recovery != null) replaceRecovery(it.recovery)
    }

    private fun replaceRecovery(next: LiteRecovery?) {
        val previous = lock.locked { recovery.also { recovery = next } }
        if (previous != null) runCatching { store.discard(previous) }
    }

    override fun close() = lock.locked {
        check(!writing)
        if (!closed) {
            closed = true
            store.release(assets)
        }
    }

    fun abandonForTest() = close()
}
