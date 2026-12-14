@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.xnotes.iosapp.home

import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import com.xnotes.core.util.DocumentKind
import com.xnotes.core.util.NameTemplate
import com.xnotes.iosapp.AppPreferences
import com.xnotes.kio.KFiles
import kotlin.time.Clock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import okio.Path

/** What [template] names a document made at [at] in a folder already holding [taken]. */
internal fun noteStem(template: String, at: LocalDateTime, taken: Set<String>): String {
    val stem = NameTemplate.expand(template, at.year, at.month.number, at.day, at.hour, at.minute, at.second)
    if (!NameTemplate.hasSequence(template)) return stem
    val names = taken.mapTo(HashSet()) { it.lowercase() }
    return generateSequence(1) { it + 1 }.map { NameTemplate.withSequence(stem, it) }
        .first { name -> DocumentKind.entries.none { "${name.lowercase()}${it.suffix}" in names } }
}

/** The name a document made in [folder] now gets when it is given none. */
internal fun nextNoteName(folder: Path, template: String = AppPreferences.noteNameTemplate): String = noteStem(
    template, Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()),
    if (!NameTemplate.hasSequence(template)) emptySet() else runCatching { KFiles.system.list(folder).map { it.name }.toSet() }.getOrDefault(emptySet()),
)

@Composable
internal fun suggestedNoteName(folder: Path, template: String = AppPreferences.noteNameTemplate): String =
    produceState("", folder, template) {
        value = withContext(Dispatchers.Default) { nextNoteName(folder, template) }
    }.value
