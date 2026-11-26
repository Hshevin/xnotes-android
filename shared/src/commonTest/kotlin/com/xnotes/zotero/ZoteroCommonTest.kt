package com.xnotes.zotero

import com.xnotes.format.bundleWriter
import com.xnotes.format.putDeflated
import com.xnotes.format.putBytes
import com.xnotes.kio.*
import okio.Buffer
import okio.use
import kotlin.test.*

class ZoteroCommonTest {
    private val library = ZoteroLibrary(false, 7, "个人")
    private val pdf = ZoteroAttachment("ABC", "", "", "application/pdf", "imported_file", null)
    private val dav = ZoteroWebDav("https://dav.example/user", "u", "p")

    @Test fun redirectsDropCredentialsAndResolveRelativePaths() {
        for (storage in listOf(null, dav)) {
            for (stored in listOf(false, true)) {
                val bytes = ByteArray(16827) { (it * 3).toByte() }
                val body = Buffer()
                if (storage == null) body.write(bytes) else bundleWriter(body).use { zip ->
                    zip.putDeflated("sub/", byteArrayOf())
                    zip.entry("sub/file.pdf", null, bytes.size.toLong().takeIf { stored }, Crc32.of(bytes)) { it.putBytes(bytes) }
                    zip.putDeflated("second.pdf", byteArrayOf(2))
                }
                var n = 0
                var closed = 0
                val client = ZoteroClient({ url, headers ->
                    when (n++) {
                        0 -> {
                            if (storage == null) {
                                assertEquals("secret", headers["Zotero-API-Key"])
                                assertEquals("https://api.zotero.org/users/7/items/ABC/file", url)
                            } else {
                                assertEquals(mapOf("Authorization" to "Basic dTpw"), headers)
                                assertEquals("https://dav.example/user/zotero/ABC.zip", url)
                            }
                            ZoteroResponse(302, mapOf("location" to listOf("//files.example/dir/ticket")), Buffer()) { closed++ }
                        }
                        1 -> {
                            assertTrue(headers.isEmpty())
                            assertEquals("https://files.example/dir/ticket", url)
                            ZoteroResponse(307, mapOf("location" to listOf("../paper?sig=123")), Buffer()) { closed++ }
                        }
                        else -> {
                            assertTrue(headers.isEmpty())
                            assertEquals("https://files.example/paper?sig=123", url)
                            ZoteroResponse(200, emptyMap(), body) { closed++ }
                        }
                    }
                }, "secret")
                val out = Buffer()
                client.download(library, pdf.copy(md5 = Md5.hex(bytes)), storage, out)
                assertContentEquals(bytes, out.readByteArray())
                assertEquals(3, closed)
            }
        }
    }

    @Test fun refusesInsecureRedirectAndInterruptsTransfers() {
        var closed = 0
        val redirect = ZoteroClient({ _, _ ->
            ZoteroResponse(302, mapOf("location" to listOf("http://other.example")), Buffer()) { closed++ }
        }, "k")
        assertEquals(ZoteroFailure.SERVER, assertFailsWith<ZoteroException> { redirect.download(library, pdf, dav, Buffer()) }.failure)
        assertEquals(1, closed)
        val client = ZoteroClient({ _, _ -> ZoteroResponse(200, emptyMap(), Buffer().write(ByteArray(100_000))) { closed++ } }, "k")
        val partial = Buffer()
        assertEquals(ZoteroFailure.CANCELLED, assertFailsWith<ZoteroException> {
            client.download(library, pdf, null, partial) { partial.size > 0 }
        }.failure)
        assertTrue(partial.size in 1 until 100_000L)
        assertEquals(ZoteroFailure.CHECKSUM, assertFailsWith<ZoteroException> {
            client.download(library, pdf.copy(md5 = "wrong"), null, Buffer())
        }.failure)
        assertEquals(3, closed)
    }

    @Test fun configRequiresExactSchemaAndIntegerTypes() {
        val config = ZoteroConfig("secret", Long.MAX_VALUE, "林", dav)
        val json = ZoteroConfigCodec.encode(config)
        assertEquals(config, ZoteroConfigCodec.decode(json))
        for (bad in listOf(json + "0", json.replace("\"version\":1", "\"version\":2"),
            json.replace("\"version\":1", "\"version\":1.0"), json.replace("\"apiKey\"", "\"other\""),
            json.dropLast(1) + ",\"extra\":0}", json.replace("\"password\":", "\"other\":"))) {
            assertFails { ZoteroConfigCodec.decode(bad) }
        }
    }

    @Test fun linksPreserveCorruptBytesAndPersistReplacement() {
        val fs = KFiles.system
        val root = KFiles.tempDirectory() / Uuids.random()
        fs.createDirectories(root)
        try {
            val path = root / "links.json"
            fs.write(path) { writeUtf8("invalid") }
            val links = ZoteroLinkStore(fs, path) { 42L }
            assertNull(links.find("u7", "A"))
            assertEquals("invalid", fs.read(root / "links.json.corrupt-42") { readUtf8() })
            val link = ZoteroLink("u7", "P", "A", "document", null)
            links.put(link)
            val reopened = ZoteroLinkStore(fs, path)
            assertEquals(link, reopened.find("u7", "A"))
            reopened.put(link.copy(attachmentKey = "B"))
            links.remove("u7", "A")
            assertEquals("document", links.find("u7", "B")?.documentId)
        } finally { fs.deleteRecursively(root) }
    }

    @Test fun collectionFolderNamesStayOnUnicodeBoundaries() {
        val folders = listOf(ZoteroCollection("A", "类".repeat(39) + "😀", null))
        val item = ZoteroItem("i", "article", "", emptyList(), null, "", 0, null, listOf("A"))
        assertEquals(listOf("类".repeat(39)), zoteroFolderPath(library, folders, item, null))
    }
}
