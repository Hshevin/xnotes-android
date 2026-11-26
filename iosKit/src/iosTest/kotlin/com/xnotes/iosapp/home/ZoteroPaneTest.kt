package com.xnotes.iosapp.home

import com.xnotes.iosapp.text
import com.xnotes.kio.KFiles
import com.xnotes.kio.Md5
import com.xnotes.kio.Uuids
import com.xnotes.platform.ios.CgImageCodec
import com.xnotes.platform.ios.CgTextMeasurer
import com.xnotes.storage.ios.IosDocumentIndex
import com.xnotes.storage.lite.LiteStore
import com.xnotes.zotero.*
import okio.Buffer
import kotlin.test.*

class ZoteroPaneTest {
    private val fs = KFiles.system
    private val root = KFiles.tempDirectory() / "zotero-pane-${Uuids.random()}"
    private val docs = (root / "Documents").also(fs::createDirectories)
    private val priv = (root / "Private").also(fs::createDirectories)
    private val cache = (root / "Cache").also(fs::createDirectories)
    private val noteStore = LiteStore(fs, docs, priv, CgImageCodec, CgTextMeasurer)
    private val index = IosDocumentIndex(fs, docs, priv / "doc-index.json")
    private val links = ZoteroLinkStore(fs, priv / "zotero-links.json")

    @AfterTest fun clean() = fs.deleteRecursively(root)

    private fun makeTinyPdf(): ByteArray {
        val sb = StringBuilder("%PDF-1.4\n")
        val offsets = IntArray(5)
        fun obj(id: Int, body: String) {
            offsets[id] = sb.length
            sb.append("$id 0 obj\n$body\nendobj\n")
        }
        obj(1, "<< /Type /Catalog /Pages 2 0 R >>")
        obj(2, "<< /Type /Pages /Count 1 /Kids [3 0 R] >>")
        obj(3, "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 300] /Contents 4 0 R >>")
        val stream = "0.2 0.2 0.2 rg 20 20 80 40 re f"
        obj(4, "<< /Length ${stream.length} >>\nstream\n$stream\nendstream")
        val xrefPos = sb.length
        sb.append("xref\n0 5\n0000000000 65535 f \n")
        for (i in 1..4) {
            sb.append(offsets[i].toString().padStart(10, '0')).append(" 00000 n \n")
        }
        sb.append("trailer\n<< /Size 5 /Root 1 0 R >>\nstartxref\n$xrefPos\n%%EOF\n")
        return sb.toString().encodeToByteArray()
    }

    @Test fun zoteroImportDownloadsBeforeCreatingFoldersReusesMovedNoteAndReimportsAfterTrash() {
        val pdfBytes = makeTinyPdf()
        val md5 = Md5().apply { update(pdfBytes, 0, pdfBytes.size) }.hex()
        var downloads = 0
        val http = ZoteroHttp { url, headers ->
            assertEquals("secret-key", headers["Zotero-API-Key"])
            assertTrue(url.endsWith("/users/42/items/ATT1/file"))
            downloads++
            val buf = Buffer().write(pdfBytes)
            ZoteroResponse(200, emptyMap(), buf)
        }
        val client = ZoteroClient(http, "secret-key")
        val lib = ZoteroLibrary(group = false, id = 42L, name = "empathless")
        val collections = listOf(
            ZoteroCollection("COL_ROOT", "ML", null),
            ZoteroCollection("COL_SUB", "Vision", "COL_ROOT"),
        )
        val item = ZoteroItem(
            key = "ITEM1",
            itemType = "journalArticle",
            title = "Attention Is All You Need",
            creators = listOf("Vaswani", "Shazeer", "Parmar"),
            year = "2017",
            dateAdded = "2026-01-01",
            childCount = 1,
            attachment = null,
            collections = listOf("COL_SUB"),
        )
        val linkedFileAtt = ZoteroAttachment("LINK1", "Local PDF", "paper.pdf", "application/pdf", "linked_file", null)

        // 1. Linked file fails BEFORE creating Zotero/ folder!
        val err = assertFailsWith<ZoteroException> {
            resolveOrImportZoteroPaper(
                fs, docs, cache, noteStore, index, links, client,
                lib, collections, item, linkedFileAtt, null, "COL_SUB", "Zotero paper",
            )
        }
        assertEquals(ZoteroFailure.NOT_STORED, err.failure)
        assertEquals("zotero_err_not_stored", zoteroErrorKey(err))
        assertFalse(fs.exists(docs / "Zotero"), "no folder created when download fails")

        // 2. Stored PDF downloads, verifies MD5, creates Zotero/ML/Vision/, imports note, and records link.
        val storedAtt = ZoteroAttachment("ATT1", "Full Text", "attention.pdf", "application/pdf", "imported_file", md5)
        val firstOutcome = assertIs<ZoteroOpenOutcome.Imported>(
            resolveOrImportZoteroPaper(
                fs, docs, cache, noteStore, index, links, client,
                lib, collections, item, storedAtt, null, "COL_SUB", "Zotero paper",
            ),
        )
        val importedPath = firstOutcome.opened.session.path
        firstOutcome.opened.session.close()
        assertEquals(1, downloads)
        assertEquals(docs / "Zotero" / "ML" / "Vision" / "Attention Is All You Need.xnote", importedPath)
        assertTrue(item.key in links.linkedItems(lib.key))

        // 3. Move & rename the note to another folder -> second open finds it by UUID without re-downloading!
        val archiveDir = (docs / "Reading").also(fs::createDirectories)
        val renamedPath = archiveDir / "Vaswani 2017.xnote"
        fs.atomicMove(importedPath, renamedPath)
        val secondOutcome = assertIs<ZoteroOpenOutcome.Existing>(
            resolveOrImportZoteroPaper(
                fs, docs, cache, noteStore, index, links, client,
                lib, collections, item, storedAtt, null, "COL_SUB", "Zotero paper",
            ),
        )
        assertEquals(renamedPath, secondOutcome.path)
        assertEquals(1, downloads, "reused existing note without network request")

        // 4. Move the note to .Trash -> opening again re-imports a fresh note!
        val trashDir = (docs / ".Trash").also(fs::createDirectories)
        fs.atomicMove(renamedPath, trashDir / renamedPath.name)
        val thirdOutcome = assertIs<ZoteroOpenOutcome.Imported>(
            resolveOrImportZoteroPaper(
                fs, docs, cache, noteStore, index, links, client,
                lib, collections, item, storedAtt, null, "COL_SUB", "Zotero paper",
            ),
        )
        thirdOutcome.opened.session.close()
        assertEquals(2, downloads, "trashed note triggers fresh import")
    }

    @Test fun everyZoteroFailureMapsToDistinctLocalizedErrorKey() {
        val expected = mapOf(
            ZoteroFailure.BAD_KEY to "zotero_err_bad_key",
            ZoteroFailure.NO_FILE_ACCESS to "zotero_err_no_file_access",
            ZoteroFailure.NOT_STORED to "zotero_err_not_stored",
            ZoteroFailure.FILE_MISSING to "zotero_err_file_missing",
            ZoteroFailure.WEBDAV_AUTH to "zotero_err_webdav_auth",
            ZoteroFailure.WEBDAV_MISSING to "zotero_err_webdav_missing",
            ZoteroFailure.CHECKSUM to "zotero_err_checksum",
            ZoteroFailure.RATE_LIMITED to "zotero_err_rate_limited",
            ZoteroFailure.NETWORK to "zotero_err_network",
            ZoteroFailure.SERVER to "zotero_err_server",
            ZoteroFailure.CANCELLED to "zotero_err_server",
        )
        for (f in ZoteroFailure.entries) {
            val key = zoteroErrorKey(ZoteroException(f), group = false)
            assertEquals(expected.getValue(f), key)
            assertTrue(text(key).isNotBlank())
        }
        assertEquals(
            "zotero_err_file_missing_group",
            zoteroErrorKey(ZoteroException(ZoteroFailure.FILE_MISSING), group = true),
        )
    }
}
