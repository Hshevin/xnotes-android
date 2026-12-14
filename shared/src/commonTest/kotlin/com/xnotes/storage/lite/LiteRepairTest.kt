package com.xnotes.storage.lite

import com.xnotes.core.FakeImageCodec
import com.xnotes.core.FakeTextMeasurer
import com.xnotes.core.model.Stroke
import com.xnotes.core.pal.asAssetFile
import com.xnotes.core.pal.assetPath
import com.xnotes.format.*
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.kio.openRead
import okio.*
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.*

class LiteRepairTest {
    private val fs = KFiles.system
    private val root = KFiles.tempDirectory() / Uuids.random()
    private val docs = root / "Documents"
    private val privateDir = root / "Private"
    private val note = docs / "Book.xnote"
    private val pdf = root / "original.pdf"
    private val bytes = "%PDF-1.7\noriginal\u0000".encodeToByteArray()
    private val id = Buffer().write(bytes).sha256().hex()
    private val identity = BundleIdentity(pdfResource = id, externalPdf = true)
    private val page = Uuids.random()
    private val ink = """{"kind":"stroke","samples":[[1.0001000,2,0.75000],[3,4,0.8]]}"""
    private lateinit var store: LiteStore

    private fun writeNote(to: Path, owner: BundleIdentity, original: ByteArray? = null, extra: String = "") {
        val manifest = """{"format":"xnote","version":1,"has_pdf":true,"pages":[{"reference_id":"$page","pdf_page":0,"items":[$ink$extra]}]}"""
        bundleWriter(fs.sink(to)).use { zip ->
            zip.putDeflated(BundleIdentity.ENTRY, encodeIdentity(owner))
            zip.putDeflated(AnchorMetadata.ENTRY, AnchorMetadata(owner.documentId).bytes())
            zip.putDeflated("manifest.json", manifest.encodeToByteArray())
            zip.putDeflated("future/raw", byteArrayOf(0, -1, 3))
            if (original != null) zip.putDeflated(BundlePdf.ENTRY, original)
        }
    }

    @BeforeTest fun create() {
        fs.createDirectories(docs)
        store = LiteStore(fs, docs, privateDir, FakeImageCodec(), FakeTextMeasurer())
        fs.write(pdf) { write(bytes) }
        writeNote(note, identity)
    }

    @AfterTest fun clean() = fs.deleteRecursively(root)

    private fun read(file: Path) = fs.read(file) { readByteArray() }
    private fun payloads(file: Path) = BundleMigration.fingerprints(file.asAssetFile()) - BundleIdentity.ENTRY
    private fun opened(path: Path) = assertIs<LiteOpen.Opened>(store.open(path)).session

    @Test fun missingOriginalAndWrongPickAreRecoverableAndRelinkChangesOnlyPackaging() {
        val before = read(note)
        val entries = payloads(note)
        assertEquals(LiteOpen.Refused(LiteRefusal.MISSING_PDF), store.open(note))
        assertEquals(id, store.missingPdfId(note))
        val wrong = root / "other.pdf"
        fs.write(wrong) { write(bytes.reversedArray()) }
        assertEquals(LiteRelink.MISMATCH, store.relinkPdf(note, wrong))
        assertContentEquals(before, read(note))
        assertTrue(fs.list(privateDir).isEmpty())
        assertEquals(LiteRelink.RELINKED, store.relinkPdf(note, pdf))
        assertNull(store.missingPdfId(note))
        assertEquals(entries + (BundlePdf.ENTRY to id), payloads(note))
        opened(note).use {
            assertEquals(identity.documentId, it.documentId)
            val doc = it.note!!
            assertFalse(doc.identity.externalPdf)
            assertEquals(page, doc.pages.single().referenceIdentity.id)
            assertIs<Stroke>(doc.pages.single().items.single())
            assertContentEquals(bytes, read(doc.pdfFile!!.assetPath()))
        }
    }

    @Test fun findsAndVerifiesTaggedAndLegacyEmbeddedSourcesWithoutTrustingAClaimedId() {
        val folder = docs / "Other"
        fs.createDirectory(folder)
        val bad = docs / "A.xnote"
        writeNote(bad, BundleIdentity(pdfResource = id), bytes.reversedArray())
        assertNull(store.findOriginalPdf(id))
        assertEquals(LiteRelink.MISMATCH, store.relinkPdf(note, bad))
        val good = folder / "B.XNOTE"
        writeNote(good, BundleIdentity(pdfResource = id), bytes)
        assertEquals(good, store.findOriginalPdf(id))
        writeNote(good, BundleIdentity(), bytes)
        assertEquals(good, store.findOriginalPdf(id))
        assertEquals(LiteRelink.RELINKED, store.relinkPdf(note, good))
        assertEquals(id, payloads(note)[BundlePdf.ENTRY])
    }

    @Test fun findsLoosePdfsButSkipsHiddenFilesLinksAndReplacedCandidates() {
        val hidden = docs / ".trash"
        fs.createDirectory(hidden)
        fs.copy(pdf, hidden / "original.pdf")
        fs.createSymlink(docs / "link.pdf", pdf)
        fs.write(docs / "unreadable.xnote") { writeUtf8("broken") }
        assertNull(store.findOriginalPdf(id))
        val found = docs / "Handout.PDF"
        fs.copy(pdf, found)
        assertEquals(found, store.findOriginalPdf(id))
        fs.write(found) { writeUtf8("changed") }
        assertNull(store.findOriginalPdf(id))
        assertFailsWith<CancellationException> { store.findOriginalPdf(id) { throw CancellationException() } }
    }

    @Test fun aVerifiedSizeRulesOutUnrelatedPdfsAndASecondLookupUsesCachedStamps() {
        val original = docs / "First.pdf"
        fs.copy(pdf, original)
        val reads = mutableListOf<Path>()
        val counting = object : ForwardingFileSystem(fs) {
            override fun source(file: Path): Source {
                reads.add(file)
                return super.source(file)
            }
        }
        val looking = LiteStore(counting, docs, privateDir, FakeImageCodec(), FakeTextMeasurer())
        assertEquals(original, looking.findOriginalPdf(id))
        assertEquals(listOf(original), reads)
        reads.clear()
        assertEquals(original, looking.findOriginalPdf(id))
        assertTrue(reads.isEmpty())
        fs.delete(original)
        fs.write(docs / "Small.pdf") { writeUtf8("%PDF-1.4") }
        val replacement = docs / "Another.pdf"
        fs.copy(pdf, replacement)
        assertEquals(replacement, looking.findOriginalPdf(id))
        assertEquals(listOf(replacement), reads)
    }

    @Test fun conflictingMarkersAndCorruptRetainedPayloadsCannotBeRewritten() {
        writeNote(note, identity, original = bytes)
        assertEquals(LiteOpen.Refused(LiteRefusal.CORRUPT), store.open(note))
        assertNull(store.missingPdfId(note))
        assertEquals(LiteRelink.FAILED, store.relinkPdf(note, pdf))

        writeNote(note, identity)
        val damaged = read(note)
        val record = openRead(note).use { handle ->
            assertNotNull(ZipTail.read(handle)).entries.single { it.name == "future/raw" }.record
        }
        val offset = (0..damaged.size - record.size).single { start ->
            record.indices.all { damaged[start + it] == record[it] }
        }
        damaged[offset + 16] = (damaged[offset + 16].toInt() xor 1).toByte()
        fs.write(note) { write(damaged) }
        assertEquals(LiteRelink.FAILED, store.relinkPdf(note, pdf))
        assertFalse(store.makeIndependent(note))
        assertContentEquals(damaged, read(note))
        assertTrue(fs.list(privateDir).isEmpty())
    }

    @Test fun cancellationAndPublicationFailureDiscardAllPrivateStaging() {
        val before = read(note)
        assertFailsWith<CancellationException> {
            store.relinkPdf(note, pdf) {
                if (fs.list(privateDir).any { fs.exists(it / note.name) }) throw CancellationException()
            }
        }
        assertContentEquals(before, read(note))
        assertTrue(fs.list(privateDir).isEmpty())
        var attempted = false
        val fault = object : ForwardingFileSystem(fs) {
            override fun atomicMove(source: Path, target: Path) {
                if (target == note) {
                    attempted = true
                    throw IOException("disk full")
                }
                super.atomicMove(source, target)
            }
        }
        val failing = LiteStore(fault, docs, privateDir, FakeImageCodec(), FakeTextMeasurer())
        assertEquals(LiteRelink.FAILED, failing.relinkPdf(note, pdf))
        assertTrue(attempted)
        assertContentEquals(before, read(note))
        assertTrue(fs.list(privateDir).isEmpty())
        assertEquals(listOf(note), fs.list(docs))
    }

    @Test fun aConcurrentReplacementCannotBeOverwritten() {
        val newer = root / "other.xnote"
        writeNote(newer, BundleIdentity(pdfResource = id, externalPdf = true))
        val before = read(newer)
        var changed = false
        assertEquals(LiteRelink.FAILED, store.relinkPdf(note, pdf) {
            if (!changed && fs.list(privateDir).isNotEmpty()) {
                fs.atomicMove(newer, note)
                changed = true
            }
        })
        assertTrue(changed)
        assertContentEquals(before, read(note))
        assertTrue(fs.list(privateDir).isEmpty())
    }

    @Test fun inkCopyIsIndependentKeepsGoodInkAndCountsOmissions() {
        writeNote(note, identity, extra = """,{"kind":"future"},{"kind":"image","asset":"assets/image-gone.png"}""")
        val before = read(note)
        val copy = assertNotNull(store.inkCopy(note, "Book"))
        assertEquals(docs / "Book (2).xnote", copy.path)
        assertEquals(2, copy.omitted)
        opened(copy.path).use {
            assertNotEquals(identity.documentId, it.documentId)
            val doc = it.note!!
            assertNull(doc.pdfFile)
            assertNull(doc.identity.pdfResource)
            val blank = doc.pages.single()
            assertNull(blank.pdfPage)
            assertNotEquals(page, assertNotNull(blank.referenceIdentity.id))
            assertIs<Stroke>(blank.items.single())
        }
        assertContentEquals(before, read(note))
        assertTrue(fs.list(privateDir).isEmpty())
    }

    @Test fun independentCopyOnlyReplacesDocumentAndPageIdsAndProtectsPendingRecovery() {
        val copy = docs / "Copy.xnote"
        fs.copy(note, copy)
        val before = read(note)
        val entries = payloads(note)
        fun manifest(file: Path) = bundleDirectory(file.asAssetFile()).use { it.open("manifest.json").buffer().use { it.readUtf8() } }
        assertTrue(store.makeIndependent(copy))
        val catalog = readLiteCatalog(fs, copy)
        assertNotEquals(identity.documentId, catalog.documentId)
        val fresh = catalog.pageIds!!.single()
        assertNotEquals(page, fresh)
        assertEquals(manifest(note).replace(page, fresh), manifest(copy))
        assertEquals(entries["future/raw"], payloads(copy)["future/raw"])
        assertEquals(id, store.missingPdfId(copy))
        assertContentEquals(before, read(note))

        val canvas = assertIs<LiteOpen.Opened>(store.create(docs, "Board", LiteKind.CANVAS)).session
        val path = canvas.path
        val original = read(path)
        canvas.use { it.markEdited(); assertTrue(it.writeRecovery()) }
        assertFalse(store.makeIndependent(path))
        assertContentEquals(original, read(path))
        store.discard(store.pendingRecoveries().single())
        val content = payloads(path)
        assertTrue(store.makeIndependent(path))
        assertEquals(content, payloads(path))
        opened(path).use { assertNotEquals(canvas.documentId, it.documentId) }
    }
}
