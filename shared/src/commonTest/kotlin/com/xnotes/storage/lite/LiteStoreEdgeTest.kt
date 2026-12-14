package com.xnotes.storage.lite

import com.xnotes.core.FakeImageCodec
import com.xnotes.core.FakeTextMeasurer
import com.xnotes.core.infinite.Waypoint
import com.xnotes.core.pal.asAssetFile
import com.xnotes.edit.PageOps
import com.xnotes.format.ZipTail
import com.xnotes.kio.openRead
import com.xnotes.core.pal.assetPath
import com.xnotes.format.BundleIdentity
import com.xnotes.format.MapJson
import com.xnotes.format.bundleReader
import com.xnotes.format.bundleWriter
import com.xnotes.format.interop.BundleInterop
import com.xnotes.format.interop.interopFixture
import com.xnotes.format.putDeflated
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.kio.atomicWrite
import com.xnotes.kio.fileIdentity
import com.xnotes.storage.library.Library
import okio.Buffer
import okio.ForwardingFileSystem
import okio.IOException
import okio.Path
import okio.use
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiteStoreEdgeTest {
    private val fs = KFiles.system
    private val root = KFiles.tempDirectory() / Uuids.random()
    private val docs = (root / "Docs").also { fs.createDirectories(it) }
    private val privateDir = root / "Private"
    private fun store() = LiteStore(fs, docs, privateDir, FakeImageCodec(), FakeTextMeasurer())
    private val store = store()
    private val note = "note-ink-text-pages.xnote"

    @AfterTest fun cleanup() = fs.deleteRecursively(root)

    private fun place(name: String) = (docs / name).also { fs.write(it) { write(interopFixture(name)) } }
    private fun bytes(path: Path) = fs.read(path) { readByteArray() }
    private fun opened(path: Path) = assertIs<LiteOpen.Opened>(store.open(path)).session

    @Test fun androidNoteFixturesMergeIntoAnIndependentReadableBundle() {
        val paths = listOf(place("note-pdf-annotated.xnote"), place(note), place("note-layers.xnote"))
        val library = Library(fs, docs, store)
        val before = fs.list(privateDir)
        val made = store.NoteSources(paths) {}.use { sources ->
            val originals = sources.read { error("embedded") }
            val ids = originals.map { it.identity.documentId }
            val pages = originals.flatMap { it.pages }.map { it.referenceIdentity.id }
            val merged = PageOps.merge(originals, FakeTextMeasurer(), 1234000L, {}) { _, _, _ -> error("one PDF") }
            assertTrue(merged.identity.documentId !in ids)
            assertTrue(merged.pages.none { it.referenceIdentity.id in pages })
            assertNotNull(library.publishMerge(paths, "joined", merged, {}) { assertTrue(sources.current()) })
        }
        assertEquals(before, fs.list(privateDir))
        val summary = BundleInterop.summarize(made.name, bytes(made))
        assertEquals(4, summary.pageIds.toSet().size)
        assertEquals(summary.canonical(), BundleInterop.summarize(made.name, BundleInterop.reencode(made.name, bytes(made))).canonical())
        opened(made).use { saved ->
            val doc = saved.note!!
            assertEquals(1234000L, doc.created)
            assertEquals(0, doc.pages.first().pdfPage)
            assertEquals("margin", doc.pages.first().markups.single().note)
            assertEquals("ページ <一> & two", doc.flow.paragraphs.single().plainText())
            assertEquals(1, doc.flow.paragraphs.single().breakToPage)
            assertEquals("upper", doc.pages.last().layers.activeId)
            assertTrue(doc.pages.last().layers.entries.last().locked)
        }
        for (path in paths) assertContentEquals(interopFixture(path.name), bytes(path))
    }

    @Test fun recoveryCreatedAfterReadingStillBlocksPublication() {
        val paths = listOf(place(note), place("note-layers.xnote"))
        val library = Library(fs, docs, store)
        assertFalse(library.hasPendingRecovery(paths))
        store.NoteSources(paths) {}.use { sources ->
            val originals = sources.read { error("plain") }
            val merged = PageOps.merge(originals, FakeTextMeasurer(), 1234000L, {}) { _, _, _ -> error("plain") }
            opened(paths.last()).use {
                it.markEdited()
                assertTrue(it.writeRecovery())
            }
            assertTrue(library.hasPendingRecovery(paths))
            assertNull(library.publishMerge(paths, "joined", merged, {}) { error("protected") })
        }
        assertEquals(paths.toSet(), fs.list(docs).toSet())
        assertEquals(listOf(privateDir / "recoveries"), fs.list(privateDir))
        assertEquals(paths.last(), store.pendingRecoveries().single().original)
    }

    @Test fun extractionCancelsBeforePublicationAndRetriesAnOccupiedName() {
        val source = place(note)
        val taken = docs / "Section.xnote"
        fs.write(taken) { writeUtf8("existing") }
        opened(source).use { session ->
            val doc = session.note!!
            val text = FakeTextMeasurer()
            val cargo = com.xnotes.core.model.PageCargo.pack(doc, listOf(0), text)
            val extracted = cargo.extract(doc, null, text, 1L)
            val before = fs.list(privateDir)
            assertFailsWith<IOException> {
                session.writeExtract(source, "Section", extracted) {
                    if (fs.list(privateDir).any { it.name.startsWith("extract-") }) throw IOException("stopped")
                }
            }
            assertEquals(before, fs.list(privateDir))
            assertEquals(setOf(source, taken), fs.list(docs).toSet())
            val result = session.writeExtract(source, "Section", extracted) {}
            assertEquals(docs / "Section_1.xnote", result)
            opened(result).use { copy ->
                assertEquals(1, copy.note!!.pages.size)
                assertNotEquals(session.documentId, copy.documentId)
            }
            assertContentEquals(interopFixture(note), bytes(source))
            assertEquals("existing", bytes(taken).decodeToString())
        }
    }

    private fun entries(bundle: ByteArray): Map<String, ByteArray> = buildMap {
        bundleReader(Buffer().write(bundle)).use { archive ->
            while (true) {
                val entry = archive.next() ?: break
                put(entry.name, entry.data.readByteArray())
            }
        }
    }

    @Test fun canvasSavesKeepImagesMapsAndRawSamples() {
        for (name in listOf("canvas-ink-image.xcanvas", "canvas-mind-map.xcanvas")) {
            val path = place(name)
            val before = BundleInterop.summarize(name, bytes(path))
            val point = Waypoint("saved view", 23.0, 31.0, 1.5)
            opened(path).use { session ->
                session.canvas!!.waypoints.add(point)
                session.markEdited()
                assertEquals(LiteSave.Saved, session.save())
            }
            val after = BundleInterop.summarize(name, bytes(path))
            assertEquals(before.documentId, after.documentId)
            assertEquals(before.inkDigest, after.inkDigest)
            assertEquals(before.entryContentCrc - "manifest.json", after.entryContentCrc - "manifest.json")
            opened(path).use { assertEquals(point, it.canvas!!.waypoints.last()) }
        }
    }

    @Test fun annotatedPdfBytesAndMarkupsSurviveAnEdit() {
        val path = place("note-pdf-annotated.xnote")
        val before = entries(bytes(path))
        opened(path).use { session ->
            session.note!!.pages.first().width += 10.0
            session.markEdited()
            assertEquals(LiteSave.Saved, session.save())
        }
        val after = entries(bytes(path))
        for (entry in listOf("assets/source.pdf", "markups.xfdf")) assertContentEquals(before.getValue(entry), after.getValue(entry))
    }

    @Test fun identicalReplacementDuringSaveConflictsByInode() {
        val path = place(note)
        val original = bytes(path)
        val identity = fileIdentity(path)
        opened(path).use { session ->
            session.markEdited()
            assertIs<LiteSave.Conflict>(session.save { atomicWrite(fs, path) { it.write(original) } })
            assertNotEquals(identity, fileIdentity(path))
            assertContentEquals(original, bytes(path))
        }
    }

    @Test fun validStageWithOriginalIdAndPageIdsButWrongContentIsRefused() {
        val path = place(note)
        val original = bytes(path)
        opened(path).use { session ->
            val width = session.note!!.pages.first().width + 10.0
            session.note!!.pages.first().width = width
            session.markEdited()
            val failed = assertIs<LiteSave.Failed>(session.save { stage -> fs.write(stage) { write(original) } })
            assertContentEquals(original, bytes(path))
            assertTrue(fs.exists(failed.protectedCopy))
            val restore = assertIs<LiteOpen.Opened>(store.restore(store.pendingRecoveries().single())).session
            restore.use { assertEquals(width, it.note!!.pages.first().width) }
        }
    }

    @Test fun subsequentEditDuringPublicationStaysDirtyAndCanBeSaved() {
        val path = place(note)
        opened(path).use { session ->
            val page = session.note!!.pages.first()
            val captured = page.width + 20.0
            page.width = captured
            session.markEdited()
            assertEquals(LiteSave.Saved, session.save {
                page.width++
                session.markEdited()
            })
            assertTrue(session.dirty)
            opened(path).use { assertEquals(captured, it.note!!.pages.first().width) }
            assertEquals(LiteSave.Saved, session.save())
            assertFalse(session.dirty)
            opened(path).use { assertEquals(captured + 1.0, it.note!!.pages.first().width) }
        }
    }

    @Test fun coldRestoreDoesNotAcquireAuthorityOverAReplacedOriginal() {
        val path = place(note)
        opened(path).use { session ->
            session.markEdited()
            assertTrue(session.writeRecovery())
            assertTrue(session.writeRecovery())
        }
        val restarted = store()
        val pending = restarted.pendingRecoveries().single()
        val foreign = interopFixture("note-layers.xnote")
        atomicWrite(fs, path) { it.write(foreign) }
        val session = assertIs<LiteOpen.Opened>(restarted.restore(pending)).session
        session.use {
            assertIs<LiteSave.Conflict>(it.save())
            assertContentEquals(foreign, bytes(path))
        }
        assertEquals(1, restarted.pendingRecoveries().size)
    }

    @Test fun futureManifestIdentityOrMapVersionAndMixedSplitAreRefusedUntouched() {
        for ((name, target) in listOf(note to "manifest.json", note to BundleIdentity.ENTRY,
                "canvas-mind-map.xcanvas" to MapJson.ENTRY)) {
            val path = place(name)
            val modified = Buffer()
            bundleWriter(modified).use { archive ->
                for ((entry, raw) in entries(bytes(path))) {
                    val data = if (entry != target) raw else raw.decodeToString().replace("\"version\":1", "\"version\":9").encodeToByteArray()
                    if (entry == target) assertFalse(data.contentEquals(raw))
                    archive.putDeflated(entry, data)
                }
            }
            val future = modified.readByteArray()
            fs.write(path) { write(future) }
            assertEquals(LiteOpen.Refused(LiteRefusal.FUTURE_VERSION), store.open(path), target)
            assertContentEquals(future, bytes(path))
        }
        for (extension in listOf("xsplit", "XSPLIT")) {
            assertNull(com.xnotes.core.util.DocumentKind.ofName("saved.$extension"))
        }
        val split = docs / "mixed.xsplit"
        val original = """{"format":"xsplit","version":3}""".encodeToByteArray()
        fs.write(split) { write(original) }
        assertEquals(LiteOpen.Refused(LiteRefusal.UNSUPPORTED_KIND), store.open(split))
        assertContentEquals(original, bytes(split))
    }

    @Test fun preloadedTabRequiresBudgetMatchingIdentityAndTheSameFileVersion() {
        val path = place(note)
        val original = bytes(path)
        val id = opened(path).use { it.documentId }
        val expanded = entries(original).values.sumOf { it.size.toLong() }
        assertNull(store.preload(path, id, expanded - 1))
        assertNull(store.preload(path, Uuids.random(), expanded))
        assertNotNull(store.preload(path, id, expanded)).use { tab ->
            assertTrue(store.stillCurrent(tab))
            atomicWrite(fs, path) { it.write(original) }
            assertFalse(store.stillCurrent(tab), "An independent copy with the same UUID and bytes is a different file")
        }
        assertNotNull(store.preload(path, id, expanded)).use { tab ->
            opened(path).use { session ->
                session.note!!.pages.first().width += 20.0
                session.markEdited()
                assertEquals(LiteSave.Saved, session.save())
            }
            assertFalse(store.stillCurrent(tab))
        }
        assertTrue(fs.list(privateDir).none { it.name.startsWith("assets-") })
    }

    @Test fun cleanSaveDoesNotEvenReplaceTheInode() {
        val path = place(note)
        val identity = fileIdentity(path)
        opened(path).use { assertEquals(LiteSave.Saved, it.save { error("should never stage") }) }
        assertEquals(identity, fileIdentity(path))
    }

    @Test fun privateWriteFailureDoesNotClaimANewCopyOrRemoveThePreviousOne() {
        val path = place(note)
        var denyPrivateWrite = false
        val fault = object : ForwardingFileSystem(fs) {
            override fun atomicMove(source: Path, target: Path) {
                if (target == path || denyPrivateWrite && target.name == "body.xnote") throw IOException("disk full")
                super.atomicMove(source, target)
            }
        }
        val failing = LiteStore(fault, docs, privateDir, FakeImageCodec(), FakeTextMeasurer())
        assertIs<LiteOpen.Opened>(failing.open(path)).session.use { session ->
            session.markEdited()
            val failure = assertIs<LiteSave.Failed>(session.save())
            val recovery = failing.pendingRecoveries().single()
            session.note!!.pages.first().width++
            session.markEdited()
            denyPrivateWrite = true
            assertFalse(session.writeRecovery())
            assertFailsWith<LiteProtectionException> { session.save() }
            assertTrue(session.dirty && fs.exists(failure.protectedCopy))
            assertEquals(listOf(recovery), failing.pendingRecoveries())
            assertContentEquals(interopFixture(note), bytes(path))
            assertEquals(listOf(path), fs.list(docs))
        }
    }

    @Test fun damagedWorkingPdfCannotReplaceTheOriginalOrItsLastGoodRecovery() {
        val path = place("note-pdf-annotated.xnote")
        opened(path).use { session ->
            session.markEdited()
            assertTrue(session.writeRecovery())
            val previous = store.pendingRecoveries().single()
            fs.write(session.note!!.pdfFile!!.assetPath()) { writeUtf8("wrong original") }
            val failed = assertIs<LiteSave.Failed>(session.save())
            assertTrue(fs.exists(failed.protectedCopy))
            assertEquals(listOf(previous), store.pendingRecoveries())
            assertContentEquals(interopFixture(path.name), bytes(path))
        }
    }

    @Test fun outsideDocumentsAndSymlinkedDocumentsAreNotEditable() {
        val outside = root / "outside.xnote"
        val link = docs / "link.xnote"
        fs.write(outside) { write(interopFixture(note)) }
        fs.createSymlink(link, outside)
        for (path in listOf(outside, link)) assertEquals(LiteOpen.Refused(LiteRefusal.UNSUPPORTED_KIND), store.open(path))
        assertContentEquals(interopFixture(note), bytes(outside))
    }

    @Test fun movingTheOriginalFolderDuringSaveLeavesNoStageInEitherLocation() {
        val folder = docs / "notes"
        val moved = docs / "renamed"
        fs.createDirectory(folder)
        val path = folder / note
        fs.write(path) { write(interopFixture(note)) }
        opened(path).use { session ->
            session.markEdited()
            assertIs<LiteSave.Conflict>(session.save { fs.atomicMove(folder, moved) })
            assertEquals(listOf(moved), fs.list(docs))
            assertEquals(listOf(moved / note), fs.list(moved))
            assertContentEquals(interopFixture(note), bytes(moved / note))
        }
    }

    @Test fun corruptAndFutureRecoveryRecordsAreNeverDeletedByDiscoveryOrRestore() {
        val path = place(note)
        opened(path).use { session ->
            session.markEdited()
            assertTrue(session.writeRecovery())
        }
        val entry = store.pendingRecoveries().single()
        val records = listOf("broken".encodeToByteArray() to LiteRefusal.CORRUPT,
            Buffer().writeUtf8("XNotesLite\n").writeInt(99).readByteArray() to LiteRefusal.FUTURE_VERSION)
        for ((raw, reason) in records) {
            fs.write(entry.record) { write(raw) }
            assertTrue(store.pendingRecoveries().isEmpty())
            assertEquals(LiteOpen.Refused(reason), store.restore(entry))
            assertContentEquals(raw, bytes(entry.record))
            assertTrue(fs.exists(entry.record.parent!! / "body.xnote"))
        }
        assertContentEquals(interopFixture(note), bytes(path))
    }

    @Test fun cacheReusesTheExtractedPdfAndOpenRetainsNoBundleCopy() {
        val path = place("note-pdf-annotated.xnote")
        val first = opened(path).use { session ->
            val pdf = session.note!!.pdfFile!!.assetPath()
            assertEquals(listOf(pdf), fs.list(pdf.parent!!))
            requireNotNull(fileStamp(pdf))
        }
        opened(path).use { assertEquals(first, fileStamp(it.note!!.pdfFile!!.assetPath())) }
    }

    @Test fun largePrefixSurvivesSpliceAndImageChangesForceReplacement() {
        val path = place(note)
        val pdf = root / "large.pdf"
        fs.write(pdf) { write(ByteArray(1024 * 1024 + 32) { (it * 17).toByte() }) }
        opened(path).use { session ->
            session.note!!.pdfFile = pdf.asAssetFile()
            session.markEdited()
            assertEquals(LiteSave.Saved, session.save())
        }
        val offset = openRead(path).use { ZipTail.read(it)!!.entries.first { e -> e.method != 0 }.localOffset.toInt() }
        assertTrue(offset >= 1024 * 1024)
        val prefix = bytes(path).copyOf(offset)
        val original = fileIdentity(path)
        val sample = com.xnotes.core.stroke.Sample(17.0, 11.0, 0.6)
        opened(path).use { session ->
            val tool = com.xnotes.core.tools.Tool.PEN
            val stroke = com.xnotes.core.model.Stroke(tool, com.xnotes.core.tools.ToolDefaults.configFor(tool), listOf(sample))
            session.note!!.pages.first().items.add(stroke)
            session.markEdited()
            assertEquals(LiteSave.Saved, session.save())
        }
        assertEquals(original, fileIdentity(path))
        assertContentEquals(prefix, bytes(path).copyOf(offset))
        opened(path).use { session ->
            val page = session.note!!.pages.first()
            assertEquals(sample.x, (page.items.last() as com.xnotes.core.model.Stroke).samples.single().x)
            page.items.add(com.xnotes.core.model.ImageItem(com.xnotes.core.model.ImageData(pdf.asAssetFile(), 16, 16),
                com.xnotes.core.geometry.Rect(0.0, 0.0, 16.0, 16.0)))
            session.markEdited()
            assertEquals(LiteSave.Saved, session.save())
        }
        val withImage = fileIdentity(path)
        assertNotEquals(original, withImage)
        opened(path).use { session ->
            assertIs<com.xnotes.core.model.ImageItem>(session.note!!.pages.first().items.removeAt(session.note!!.pages.first().items.lastIndex))
            session.markEdited()
            assertEquals(LiteSave.Saved, session.save())
        }
        assertNotEquals(withImage, fileIdentity(path))
        opened(path).use { assertIs<com.xnotes.core.model.Stroke>(it.note!!.pages.first().items.last()) }
    }

    @Test fun capturedJobsRunOffThreadAndLeaveNewerEditsDirty() {
        val path = place(note)
        opened(path).use { session ->
            val page = session.note!!.pages.first()
            page.width++
            session.markEdited()
            val width = page.width
            val job = requireNotNull(session.beginSave())
            page.width++
            session.markEdited()
            assertFailsWith<IllegalStateException> { session.beginSave() }
            assertEquals(LiteSave.Saved, runOffThread { job.run() })
            assertFailsWith<IllegalStateException> { job.run() }
            assertTrue(session.dirty)
            opened(path).use { assertEquals(width, it.note!!.pages.first().width) }
            val recovery = requireNotNull(session.beginRecovery())
            assertTrue(runOffThread { recovery.run() })
            fs.read(store.pendingRecoveries().single().record) {
                skip(11)
                assertEquals(3, readInt())
                assertEquals(path.toString(), readUtf8(readInt().toLong()))
            }
            val restored = assertIs<LiteOpen.Opened>(store.restore(store.pendingRecoveries().single())).session
            restored.use { assertEquals(width + 1, it.note!!.pages.first().width) }
        }
    }

    @Test fun sameSizeExternalWriteConflictsAndKeepsPrivateCopy() {
        val path = place(note)
        val before = requireNotNull(fileStamp(path))
        val changed = bytes(path).also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        opened(path).use { session ->
            fs.write(path) { write(changed) }
            val after = requireNotNull(fileStamp(path))
            assertEquals(before.identity, after.identity)
            assertEquals(before.size, after.size)
            assertNotEquals(before.modifiedNanos, after.modifiedNanos)
            session.markEdited()
            val conflict = assertIs<LiteSave.Conflict>(session.save())
            assertTrue(fs.exists(conflict.protectedCopy))
            assertContentEquals(changed, bytes(path))
        }
    }

    @Test fun v1RecordListsRestoresAndDiscards() {
        val path = place(note)
        val id = opened(path).use { it.documentId }
        val token = privateDir / "recoveries" / Uuids.random()
        fs.createDirectories(token)
        val identity = requireNotNull(fileIdentity(path))
        val hash = com.xnotes.format.BundleMigration.hash(path.asAssetFile())
        fs.copy(path, token / "body.xnote")
        fs.write(token / "record") {
            writeUtf8("XNotesLite\n").writeInt(1)
            fun field(s: String) { writeInt(s.length); writeUtf8(s) }
            field(path.name); field(id)
            writeLong(identity.device).writeLong(identity.inode)
            field(hash); field(hash)
        }
        val record = store.pendingRecoveries().single()
        assertIs<LiteOpen.Opened>(store.restore(record)).session.use {
            assertTrue(it.dirty)
            assertEquals(id, it.documentId)
        }
        store.discard(record)
        assertTrue(store.pendingRecoveries().isEmpty())
    }
}

internal expect fun <T> runOffThread(work: () -> T): T
