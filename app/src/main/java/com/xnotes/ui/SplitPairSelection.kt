package com.xnotes.ui

import com.xnotes.core.util.DocumentKind

internal fun splitPairSelection(entries:Collection<BrowseEntry>,allowNativePairs:Boolean=true):List<String>? {
    val files=entries.filterNot {it.isDir}
    val kinds=files.map {DocumentKind.ofName(it.name)}
    return files.map {it.documentUri}.distinct().takeIf {uris->
        uris.size==2 && files.size==entries.size && allowNativePairs && kinds.all {it==DocumentKind.NOTE || it==DocumentKind.CANVAS}
    }
}

internal fun tabSelection(entries: Collection<BrowseEntry>, allowTabs: Boolean = true): List<BrowseEntry>? {
    if (!allowTabs) return null
    val files = entries.filterNot { it.isDir }
    if (files.size != entries.size) return null
    val kinds = files.map { DocumentKind.ofName(it.name) }
    if (kinds.any { it != DocumentKind.NOTE && it != DocumentKind.CANVAS }) return null
    return files.distinctBy { it.documentUri }.takeIf { it.size >= 2 }
}
