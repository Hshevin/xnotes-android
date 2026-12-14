package com.xnotes.format

import com.xnotes.kio.KFiles
import com.xnotes.kio.atomicWrite
import okio.Path
import okio.blackholeSink
import okio.use

/** Android's settings ZIP, using the same checked entries as note bundles. */
object SettingsArchive {
    private const val SETTINGS_ENTRY_MAX = 32L * 1024 * 1024
    private const val JSON = "settings.json"
    private const val THEME = "code-theme.toml"

    fun write(to: Path, json: ByteArray, fonts: List<Path>, theme: ByteArray? = null) = atomicWrite(KFiles.system, to) { sink ->
        bundleWriter(sink).use { zip ->
            require(json.size <= SETTINGS_ENTRY_MAX)
            zip.putDeflated(JSON, json)
            if (theme != null) {
                require(theme.size <= SETTINGS_ENTRY_MAX)
                zip.putDeflated(THEME, theme)
            }
            for (file in fonts) {
                require(checkNotNull(KFiles.system.metadata(file).size) <= SETTINGS_ENTRY_MAX)
                zip.deflated("fonts/" + file.name) { target -> KFiles.system.read(file) { readAll(target) } }
            }
        }
    }

    fun read(from: Path, theme: (ByteArray) -> Unit = {}, font: (String, ByteArray) -> Unit): String = bundleDirectory(from).use { zip ->
        val names = mutableSetOf<String>()
        var json: String? = null
        for (entry in zip.entries) {
            val name = entry.name
            require(names.add(name) && entry.size <= SETTINGS_ENTRY_MAX)
            require('\\' !in name && '\u0000' !in name && !name.startsWith('/') &&
                name.split('/').none { it == "." || it == ".." })
            entry.checkedSource().use { data ->
                when {
                    name == THEME -> theme(data.readByteArray())
                    name == JSON -> json = data.readByteArray().decodeToString(throwOnInvalidSequence = true)
                    name.startsWith("fonts/") && name.length > 6 -> {
                        val leaf = name.removePrefix("fonts/")
                        require('/' !in leaf)
                        font(leaf, data.readByteArray())
                    }
                    else -> data.readAll(blackholeSink())
                }
            }
        }
        requireNotNull(json)
    }
}
