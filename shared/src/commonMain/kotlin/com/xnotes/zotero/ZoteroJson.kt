package com.xnotes.zotero

import com.xnotes.format.JsonPull
import com.xnotes.format.JsonPullException

internal typealias JSONException = JsonPullException
internal class JSONObject(val fields: Map<String, Any?>) {
    fun opt(name: String) = fields[name]
    fun has(name: String) = fields.containsKey(name)
}
internal class JSONArray(val elements: List<Any?>) {
    fun length() = elements.size
    fun opt(index: Int) = elements[index]
}
internal inline fun <reified T> JSONObject.field(name: String): T =
    opt(name) as? T ?: throw JSONException("Invalid $name")

internal inline fun <reified T> JSONObject.optional(name: String): T? =
    if (opt(name) == null) null else field<T>(name)

internal fun JSONObject.integer(name: String): Long = field(name)

private fun JsonPull.readValue(): Any? = when (peek()) {
    JsonPull.Token.BEGIN_OBJECT -> {
        beginObject()
        val fields = mutableMapOf<String, Any?>()
        while (hasNext()) {
            val name = nextName()
            if (name in fields) throw JSONException("Duplicate field")
            fields[name] = readValue()
        }
        endObject()
        JSONObject(fields)
    }
    JsonPull.Token.BEGIN_ARRAY -> {
        beginArray()
        JSONArray(buildList { while (hasNext()) add(readValue()) }).also { endArray() }
    }
    JsonPull.Token.STRING -> nextString()
    JsonPull.Token.BOOLEAN -> nextBoolean()
    JsonPull.Token.NUMBER -> nextNumberLiteral().let { it.toLongOrNull() ?: it.toDouble() }
    JsonPull.Token.NULL -> { nextNull(); null }
    else -> throw JSONException("Expected a value")
}

internal inline fun <reified T> parseZoteroJson(text: String): T {
    val parser = JsonPull(text, strict = true)
    val parsed = parser.readValue()
    if (parsed !is T || parser.peek() != JsonPull.Token.END_DOCUMENT) throw JSONException("Unexpected JSON")
    return parsed
}
internal fun <T> JSONArray.mapObjects(parse: (JSONObject) -> T): List<T> =
    elements.map { parse(it as? JSONObject ?: throw JSONException("Expected an object")) }

internal fun parseZoteroItem(obj: JSONObject): ZoteroItem {
    val key = obj.field<String>("key")
    val data = obj.field<JSONObject>("data")
    val meta = obj.optional<JSONObject>("meta")
    val type = data.field<String>("itemType")
    val filename = data.optional<String>("filename").orEmpty()
    val title = data.optional<String>("title").orEmpty().ifBlank {
        if (type == "attachment") filename.ifBlank { key } else key
    }
    val attachment = if (type == "attachment") ZoteroAttachment(
        key, title, filename, data.optional<String>("contentType").orEmpty(),
        data.field("linkMode"), data.optional<String>("md5")?.lowercase()?.ifBlank { null },
    ) else null
    val creators = data.optional<JSONArray>("creators")?.mapObjects {
        it.optional<String>("creatorType") to
            (it.optional<String>("lastName")?.takeIf(String::isNotBlank) ?: it.optional<String>("name"))
    }.orEmpty()
    val authors = creators.filter { it.first == "author" }
    val year = meta?.optional<String>("parsedDate")?.take(4)?.takeIf { it.matches(Regex("[0-9]{4}")) }
    val count = if (meta?.has("numChildren") == true) meta.integer("numChildren") else 0L
    if (count !in 0..Int.MAX_VALUE.toLong()) throw JSONException("Invalid numChildren")
    return ZoteroItem(key, type, title, authors.ifEmpty { creators }.mapNotNull { it.second },
        year, data.optional<String>("dateAdded").orEmpty(), count.toInt(), attachment,
        data.optional<JSONArray>("collections")?.let { keys -> List(keys.length()) { keys.opt(it) as? String ?: throw JSONException("Invalid collections") } }.orEmpty())
}
