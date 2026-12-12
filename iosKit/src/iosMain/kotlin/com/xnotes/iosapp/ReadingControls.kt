package com.xnotes.iosapp

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import com.xnotes.core.model.Bookmark
import com.xnotes.core.model.PageNumbering
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.*
import kotlinx.coroutines.delay

@Composable
internal fun PageSidebar(editor: InkEditor, dark: Boolean, style: TextStyle, palette: ToolbarPalette) {
    val revision = editor.revision
    val hasPdf = editor.hasPdf
    var tab by remember(editor, hasPdf) { mutableStateOf("pages") }
    val doc = checkNotNull(editor.session.note)
    val small = style.copy(fontSize = TextSize.body)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        for (name in listOfNotNull("pages", "bookmarks", "annotations".takeIf { hasPdf })) {
            Action(name, small, chosen = tab == name) { tab = name }
        }
    }
    if (tab == "pages") return PagePanel(editor, dark, style, palette)
    val panels = editor.panels
    val numbering = PageNumbering(doc.pages.size, doc.bodyStartPage ?: 0)
    fun label(index: Int) = numbering.displayLabel(index, AppPreferences.preferBodyPageNumbers)
    val enabled = editor.canChangePanel
    if (tab == "annotations") {
        val rows = remember(editor, revision) {
            doc.pages.flatMapIndexed { index, page -> page.markups.map { index to it } }
        }
        if (rows.isEmpty()) BasicText(text("no_annotations"), Modifier.padding(Space.s12), style = small)
        LazyColumn {
            // Copied pages can have identical markup IDs. Rows are stateless and keyed by position.
            items(rows) { (index, mark) ->
                val target = doc.pages.getOrNull(index) ?: return@items
                Column(Modifier.fillMaxWidth().clickable(enabled, role = Role.Button) { panels.focus(target) }
                    .heightIn(min = MinTouchTarget).padding(Space.s12)) {
                    BasicText(text("page_label") + " " + label(index), style = small.copy(color = palette.secondary))
                    BasicText(mark.text, style = style, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    mark.note?.takeIf { it.isNotBlank() }?.let {
                        BasicText(it, style = small.copy(color = palette.secondary), maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                }
                Spacer(Modifier.fillMaxWidth().height(Dp.Hairline).background(palette.border))
            }
        }
        return
    }
    var editing by remember(revision) { mutableStateOf<Bookmark?>(null) }
    val current = panels.page
    val index = doc.pages.indexOf(current)
    val marked = doc.bookmarks.any { it.page == index }
    if (!editor.effectiveReadOnly && current != null) {
        Action(if (marked) "remove_bookmark" else "add_bookmark", small, enabled = enabled) { panels.toggleBookmark(current) }
    }
    if (doc.bookmarks.isEmpty()) BasicText(text("no_bookmarks"), Modifier.padding(Space.s12), style = small)
    LazyColumn {
        items(doc.bookmarks.sortedBy { it.page }) { mark ->
            val target = doc.pages.getOrNull(mark.page) ?: return@items
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (editing === mark && !editor.effectiveReadOnly) {
                    var name by remember(mark) { mutableStateOf(mark.label) }
                    BasicTextField(name, { name = it }, Modifier.weight(1f).border(Dp.Hairline, palette.border)
                        .heightIn(min = MinTouchTarget).padding(Space.s12),
                        textStyle = style, singleLine = true, cursorBrush = SolidColor(palette.text))
                    PanelIconAction(text("confirm"), XnotesIcons.check, enabled && name.isNotBlank(), palette) {
                        panels.updateBookmark(mark, name)
                        editing = null
                    }
                    PanelIconAction(text("cancel"), XnotesIcons.close, true, palette) { editing = null }
                } else {
                    Column(Modifier.weight(1f).clickable(enabled, role = Role.Button) { panels.focus(target) }
                        .heightIn(min = MinTouchTarget).padding(Space.s8)) {
                        BasicText(mark.label, style = style, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        BasicText(label(mark.page), style = small.copy(color = palette.secondary))
                    }
                    if (!editor.effectiveReadOnly) {
                        PanelIconAction(text("rename"), XnotesIcons.edit, enabled, palette) { editing = mark }
                        PanelIconAction(text("delete"), XnotesIcons.trash, enabled, palette) { panels.updateBookmark(mark, null) }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ZoomControl(editor: InkEditor, palette: ToolbarPalette, style: TextStyle, modifier: Modifier) {
    val locked = editor.zoomLocked
    val tick = editor.zoomTick
    var visible by remember(editor) { mutableStateOf(false) }
    LaunchedEffect(tick, locked) {
        if (tick == 0 || locked) return@LaunchedEffect
        visible = true
        delay(1500)
        visible = false
    }
    if (!visible && !locked) return
    val tint = if (locked) palette.selectionForeground else palette.text
    Row(modifier.clip(RoundedCornerShape(MinTouchTarget)).background(if (locked) palette.selectionBackground else palette.menu)
        .border(Dp.Hairline, palette.border, RoundedCornerShape(MinTouchTarget))
        .clickable(role = Role.Button, onClickLabel = text(if (locked) "unlock_zoom" else "lock_zoom")) { editor.zoomLocked = !locked }
        .height(MinTouchTarget).padding(horizontal = Space.s16),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
        BasicText(editor.zoomPercent.toString() + "%", style = style.copy(color = tint))
        Image(if (locked) XnotesIcons.lock else XnotesIcons.unlock, null, Modifier.size(ToolbarSize.icon), colorFilter = ColorFilter.tint(tint))
    }
}
