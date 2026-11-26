package com.xnotes.zotero

import com.xnotes.core.util.CoreLock
import com.xnotes.core.util.locked
import com.xnotes.format.JsonWrite
import com.xnotes.kio.atomicWrite
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import kotlin.time.Clock

/** JSON form of [ZoteroConfig]; [decode] rejects anything that is not a version-1 object it wrote. */
object ZoteroConfigCodec {
    const val VERSION = 1
    fun encode(config: ZoteroConfig): String = buildString {
        val out = JsonWrite(this).beginObject().name("version").value(VERSION)
            .name("apiKey").value(config.apiKey).name("userId").value(config.userId)
            .name("username").value(config.username)
        config.webdav?.let {
            out.name("webdav").beginObject().name("url").value(it.url)
                .name("username").value(it.username).name("password").value(it.password).endObject()
        }
        out.endObject()
    }

    fun decode(text: String): ZoteroConfig {
        val obj = parseZoteroJson<JSONObject>(text)
        require(obj.integer("version") == VERSION.toLong())
        require(obj.fields.keys.all { it in setOf("version", "apiKey", "userId", "username", "webdav") })
        val dav = if (obj.has("webdav")) obj.field<JSONObject>("webdav").let {
            require(it.fields.size == 3)
            ZoteroWebDav(it.field("url"), it.field("username"), it.field("password"))
        } else null
        return ZoteroConfig(obj.field("apiKey"), obj.integer("userId"), obj.field("username"), dav)
    }
}

/** Which note a Zotero PDF became: the note is found again through its document UUID, wherever it was moved. */
data class ZoteroLink(val libraryKey: String, val itemKey: String, val attachmentKey: String, val documentId: String, val md5: String?)

/**
 * The links, in one JSON file. Writes go to a sibling temp file and replace [file] only when complete;
 * a failed write leaves the old file. A file that does not parse is kept untouched (renamed aside to
 * `<name>.corrupt-<millis>`) and the store starts empty.
 */
class ZoteroLinkStore(private val fs: FileSystem, private val file: Path,
                      private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() }) {
    private companion object {
        // Independent panes may open separate stores for the same file.
        val lock = CoreLock()
    }

    private fun links(): Map<Pair<String, String>, ZoteroLink> {
        val entries = if (fs.metadataOrNull(file) == null) emptyList() else {
            val bytes = fs.read(file) { readByteArray() }
            try {
                parseZoteroJson<JSONArray>(bytes.decodeToString(throwOnInvalidSequence = true)).mapObjects {
                    ZoteroLink(it.field("libraryKey"), it.field("itemKey"), it.field("attachmentKey"),
                        it.field("documentId"), it.optional("md5"))
                }
            } catch (failure: Exception) {
                if (failure !is JSONException && failure !is CharacterCodingException) throw failure
                var stamp = clock()
                var aside = (file.parent ?: ".".toPath()).resolve("${file.name}.corrupt-$stamp")
                while (fs.exists(aside)) aside = (file.parent ?: ".".toPath()).resolve("${file.name}.corrupt-${++stamp}")
                fs.atomicMove(file, aside)
                emptyList()
            }
        }
        return entries.associateBy { it.libraryKey to it.attachmentKey }
    }

    fun find(libraryKey: String, attachmentKey: String): ZoteroLink? = lock.locked { links()[libraryKey to attachmentKey] }

    /** Replaces any link for the same library + attachment. */
    fun put(link: ZoteroLink) = lock.locked {
        save(links() + ((link.libraryKey to link.attachmentKey) to link))
    }

    fun remove(libraryKey: String, attachmentKey: String) = lock.locked {
        val key = libraryKey to attachmentKey
        val current = links()
        if (key in current) save(current - key)
    }

    /** Item keys of [libraryKey] with at least one link, to mark papers already opened. */
    fun linkedItems(libraryKey: String): Set<String> = lock.locked {
        links().values.filter { it.libraryKey == libraryKey }.mapTo(mutableSetOf()) { it.itemKey }
    }

    private fun save(updated: Map<Pair<String, String>, ZoteroLink>) {
        val json = buildString {
            val out = JsonWrite(this).beginArray()
            for (link in updated.values) {
                out.beginObject().name("libraryKey").value(link.libraryKey).name("itemKey").value(link.itemKey)
                    .name("attachmentKey").value(link.attachmentKey).name("documentId").value(link.documentId)
                link.md5?.let { out.name("md5").value(it) }
                out.endObject()
            }
            out.endArray()
        }
        file.parent?.let(fs::createDirectories)
        atomicWrite(fs, file) { it.writeUtf8(json) }
    }
}
