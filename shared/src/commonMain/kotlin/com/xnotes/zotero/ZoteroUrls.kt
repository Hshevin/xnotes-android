package com.xnotes.zotero

internal fun encoded(value: String): String = buildString {
    for (byte in value.encodeToByteArray()) {
        val n = byte.toInt() and 255
        val c = n.toChar()
        if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "-_.~") append(c)
        else append('%').append("0123456789ABCDEF"[n ushr 4]).append("0123456789ABCDEF"[n and 15])
    }
}

private val scheme = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
private val authority = Regex("""(?:\[[0-9a-fA-F:.]+]|[A-Za-z0-9.-]+)(?::[0-9]+)?""")
private fun badUrl(): Nothing = throw ZoteroException(ZoteroFailure.SERVER)

internal fun validateHttps(url: String) {
    if (!url.startsWith("https://", true) || url.any { it <= ' ' || it == '\\' || it == 127.toChar() }) badUrl()
    if (!authority.matches(url.substring(8).takeWhile { it !in "/?#" })) badUrl()
}

internal fun resolveHttps(base: String, location: String): String {
    val target = when {
        scheme.containsMatchIn(location) -> location
        location.startsWith("//") -> "https:$location"
        else -> {
            val origin = base.take(8) + base.drop(8).takeWhile { it !in "/?#" }
            val path = base.removePrefix(origin).substringBefore('?').substringBefore('#')
            when {
                location.startsWith('#') -> base.substringBefore('#') + location
                location.startsWith('?') -> origin + path + location
                location.startsWith('/') -> origin + location
                else -> origin + path.substringBeforeLast('/', "") + "/" + location
            }
        }
    }
    validateHttps(target)
    val origin = target.take(8) + target.drop(8).takeWhile { it !in "/?#" }
    val tail = target.removePrefix(origin)
    val path = tail.takeWhile { it !in "?#" }
    if (path.isEmpty()) return target
    val segments = mutableListOf<String>()
    val parts = path.drop(1).split('/')
    for ((index, part) in parts.withIndex()) {
        when (part) {
            "." -> if (index == parts.lastIndex) segments.add("")
            ".." -> {
                segments.removeLastOrNull()
                if (index == parts.lastIndex) segments.add("")
            }
            else -> segments.add(part)
        }
    }
    return origin + "/" + segments.joinToString("/") + tail.drop(path.length)
}
