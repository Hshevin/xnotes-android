package com.xnotes.iosapp

import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.xnotes.core.model.*
import com.xnotes.iosapp.home.*
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.*
import com.xnotes.platform.ios.paperRect
import kotlinx.coroutines.delay

private fun Panel.icon(): ImageVector = when (this) {
    Panel.PAGES -> XnotesIcons.thumbnails
    Panel.CONTENTS -> XnotesIcons.contents
    Panel.BOOKMARKS -> XnotesIcons.bookmark
    Panel.ANNOTATIONS -> XnotesIcons.markup
    Panel.LAYERS -> XnotesIcons.layers
}

private fun Panel.label(): String = when (this) {
    Panel.PAGES -> "pages"
    Panel.CONTENTS -> "contents"
    Panel.BOOKMARKS -> "bookmarks"
    Panel.ANNOTATIONS -> "annotations"
    Panel.LAYERS -> "layers"
}

/** The docked panel left of the page: its tabs along the top, and the chosen one below. */
@Composable
internal fun ColumnScope.SidePanel(editor: InkEditor, panel: Panel, dark: Boolean, style: TextStyle, palette: ToolbarPalette) {
    val tabs = editor.panels.tabs()
    if (tabs.size > 1) {
        Row(Modifier.fillMaxWidth().height(PanelSize.tabs).padding(horizontal = Space.s8), verticalAlignment = Alignment.CenterVertically) {
            for (tab in tabs) {
                val chosen = tab == panel
                val name = text(tab.label())
                Box(
                    Modifier.weight(1f).fillMaxHeight()
                        .selectable(chosen, remember { MutableInteractionSource() }, indication = null, role = Role.Tab) { editor.panels.shown = tab }
                        .semantics { contentDescription = name },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier.size(PanelSize.pillWidth, PanelSize.pillHeight).clip(RoundedCornerShape(Space.s8))
                            .background(if (chosen) palette.selectionBackground else Color.Transparent),
                        contentAlignment = Alignment.Center,
                    ) { Image(tab.icon(), null, Modifier.size(20.dp), colorFilter = ColorFilter.tint(if (chosen) palette.selectionForeground else palette.text)) }
                }
            }
        }
        Rule(palette)
    }
    val body = Modifier.weight(1f).fillMaxWidth()
    when (panel) {
        Panel.PAGES -> PagesTab(editor, dark, style, palette, body)
        Panel.CONTENTS -> Column(body.padding(horizontal = Space.s8)) { ContentsPanel(editor, style, palette) }
        Panel.BOOKMARKS -> BookmarksTab(editor, style, palette, body)
        Panel.ANNOTATIONS -> AnnotationsTab(editor, style, palette, body)
        Panel.LAYERS -> key(editor.panels.page) { LayersTab(editor, style, palette, body) }
    }
}

@Composable
private fun Rule(palette: ToolbarPalette) = Spacer(Modifier.fillMaxWidth().height(MenuSize.hairline).background(palette.border))

@Composable
private fun EmptyHint(key: String, style: TextStyle, palette: ToolbarPalette) =
    BasicText(text(key), Modifier.padding(Space.s16), style = style.copy(color = palette.secondary, fontSize = TextSize.bodyLarge))

/** Page thumbnails as a column of sheets; a tap turns to one, a hold drags it, and its dots hold the rest. */
@Composable
private fun PagesTab(editor: InkEditor, dark: Boolean, style: TextStyle, palette: ToolbarPalette, modifier: Modifier) {
    val panels = editor.panels
    val doc = checkNotNull(editor.session.note)
    val revision = editor.revision
    val rows = remember(doc, revision) { doc.pages.toList() }
    val current = panels.page?.takeIf(rows::contains) ?: rows.first()
    val enabled = editor.canChangePanel
    val numbering = PageNumbering(rows.size, doc.bodyStartPage ?: 0)
    val byBody = AppPreferences.preferBodyPageNumbers && numbering.hasBodyOffset
    val painter = remember(doc, dark) { PageImages(doc, dark, filterProvider = { editor.view.pdfFilter }, thumbnail = true) }
    DisposableEffect(painter) { onDispose { painter.close() } }
    val numbers = remember(rows) { rows.withIndex().associate { it.value to it.index } }
    var linking by remember { mutableStateOf<Page?>(null) }
    var deleting by remember { mutableStateOf<Page?>(null) }
    PanelList(rows, Page::uid, current, enabled, palette.text, modifier,
        if (editor.effectiveReadOnly) null else { from, to ->
            val gap = rows.indexOf(to) + if (rows.indexOf(from) < rows.indexOf(to)) 1 else 0
            panels.pages.move(listOf(from), gap)
        }) { page ->
        val index = numbers[page] ?: return@PanelList
        val paper = page.paperRect(doc)
        val chosen = page == current
        var menu by remember { mutableStateOf(false) }
        val picture by produceState<ImageBitmap?>(null, painter, index, revision, editor.view) {
            // Wait out a run of strokes; the last picture stays up until the new one is drawn.
            if (value != null) delay(400)
            while (editor.active) delay(200)
            painter.invalidateFlow()
            value = runCatching { painter.page(index, PanelSize.THUMB_EDGE).bitmap() }.getOrNull()
        }
        val label = numbering.displayLabel(index, byBody)
        Column(Modifier.fillMaxWidth().padding(top = Space.s12), horizontalAlignment = Alignment.CenterHorizontally) {
            Box {
                val name = text("page_label") + " " + label
                Box(
                    Modifier.width(PanelSize.thumb).aspectRatio((paper.w / paper.h).toFloat().coerceIn(0.2f, 5f))
                        .background(if (dark) Color.Black else Color.White)
                        .border(if (chosen) 2.dp else MenuSize.hairline, if (chosen) palette.text else palette.border)
                        .clickable(enabled, role = Role.Button) { panels.focus(page) }
                        .semantics { contentDescription = name; selected = chosen },
                ) { picture?.let { Image(it, null, Modifier.fillMaxSize().padding(if (chosen) 2.dp else MenuSize.hairline)) } }
                Box(Modifier.align(Alignment.TopEnd)) {
                    Box(
                        Modifier.size(Space.s40).clickable(enabled, role = Role.Button) { menu = true }
                            .semantics { contentDescription = fmt("more_for", name) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(Modifier.size(26.dp).clip(CircleShape).background(palette.menu.copy(alpha = 0.8f)), contentAlignment = Alignment.Center) {
                            Image(XnotesIcons.more, null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(palette.text))
                        }
                    }
                    if (menu) PageMenu(editor, page, { menu = false }, { linking = page }, { deleting = page })
                }
            }
            BasicText(label, Modifier.padding(top = Space.s4), style = style.copy(fontSize = TextSize.caption, color = if (chosen) palette.text else palette.secondary))
        }
    }
    linking?.let { page ->
        EnablePageIdsDialog(palette, style, { linking = null }) {
            linking = null
            editor.onRequestEnablePageIds?.invoke(doc.pages.indexOf(page).coerceAtLeast(0))
        }
    }
    deleting?.let { page ->
        ConfirmDialog(text("delete_page_title"), text("delete_page_prompt"), text("delete"), { deleting = null; panels.pages.delete(listOf(page)) }) { deleting = null }
    }
}

@Composable
private fun PageMenu(editor: InkEditor, page: Page, dismiss: () -> Unit, link: () -> Unit, delete: () -> Unit) {
    val panels = editor.panels
    HomeMenu(dismiss) {
        if (!editor.effectiveReadOnly) {
            MenuRow(text("add_page"), XnotesIcons.plus) { dismiss(); panels.add(after = page) }
            MenuRow(text("duplicate"), XnotesIcons.duplicate) { dismiss(); panels.pages.duplicate(listOf(page)) }
        }
        MenuRow(text("map2_copy_page_link"), XnotesIcons.link) { dismiss(); copyOpenPageLink(editor, page, link) }
        if (!editor.effectiveReadOnly) {
            MenuRow(text("rotate_left"), XnotesIcons.rotateLeft) { dismiss(); panels.pages.turn(listOf(page), -1) }
            MenuRow(text("rotate_right"), XnotesIcons.rotateRight) { dismiss(); panels.pages.turn(listOf(page), 1) }
            if (editor.session.note!!.pages.size > 1) MenuRow(text("delete"), XnotesIcons.trash) { dismiss(); delete() }
        }
    }
}

@Composable
private fun pageName(editor: InkEditor, index: Int): String {
    val doc = checkNotNull(editor.session.note)
    return text("page_label") + " " + PageNumbering(doc.pages.size, doc.bodyStartPage ?: 0).displayLabel(index, AppPreferences.preferBodyPageNumbers)
}

@Composable
private fun AnnotationsTab(editor: InkEditor, style: TextStyle, palette: ToolbarPalette, modifier: Modifier) {
    val doc = checkNotNull(editor.session.note)
    val small = style.copy(fontSize = TextSize.body, color = palette.secondary)
    val rows = remember(editor, editor.revision) { doc.pages.flatMapIndexed { index, page -> page.markups.map { index to it } } }
    if (rows.isEmpty()) return EmptyHint("no_annotations", style, palette)
    LazyColumn(modifier) {
        // Copied pages can have identical markup IDs. Rows are stateless and keyed by position.
        items(rows) { (index, mark) ->
            val target = doc.pages.getOrNull(index) ?: return@items
            Column(Modifier.fillMaxWidth().clickable(editor.canChangePanel, role = Role.Button) { editor.panels.focus(target) }
                .heightIn(min = MinTouchTarget).padding(horizontal = Space.s16, vertical = Space.s12), verticalArrangement = Arrangement.spacedBy(Space.s4)) {
                BasicText(pageName(editor, index), style = small)
                BasicText(mark.text, style = style.copy(fontSize = TextSize.bodyLarge), maxLines = 3, overflow = TextOverflow.Ellipsis)
                mark.note?.takeIf { it.isNotBlank() }?.let { BasicText(it, style = small, maxLines = 3, overflow = TextOverflow.Ellipsis) }
            }
            Rule(palette)
        }
    }
}

@Composable
private fun BookmarksTab(editor: InkEditor, style: TextStyle, palette: ToolbarPalette, modifier: Modifier) {
    val panels = editor.panels
    val doc = checkNotNull(editor.session.note)
    val revision = editor.revision
    val enabled = editor.canChangePanel
    var renaming by remember(revision) { mutableStateOf<Bookmark?>(null) }
    val current = panels.page
    val index = doc.pages.indexOf(current)
    val marked = remember(revision, index) { doc.bookmarks.any { it.page == index } }
    Column(modifier) {
        if (!editor.effectiveReadOnly && current != null) {
            Row(Modifier.fillMaxWidth().height(MinTouchTarget).clickable(enabled, role = Role.Button) { panels.toggleBookmark(current) }
                .padding(horizontal = Space.s16), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s12)) {
                Image(if (marked) XnotesIcons.minus else XnotesIcons.plus, null, Modifier.size(20.dp), colorFilter = ColorFilter.tint(palette.text))
                BasicText(text(if (marked) "remove_bookmark" else "add_bookmark"), style = style.copy(fontSize = TextSize.bodyLarge))
            }
            Rule(palette)
        }
        val marks = remember(revision) { doc.bookmarks.sortedBy { it.page } }
        if (marks.isEmpty()) EmptyHint("no_bookmarks", style, palette)
        LazyColumn(Modifier.weight(1f)) {
            items(marks) { mark ->
                val target = doc.pages.getOrNull(mark.page) ?: return@items
                var menu by remember { mutableStateOf(false) }
                Row(Modifier.fillMaxWidth().clickable(enabled, role = Role.Button) { panels.focus(target) }.padding(start = Space.s16, end = Space.s4),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s12)) {
                    Image(XnotesIcons.bookmark, null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(palette.text))
                    Column(Modifier.weight(1f).heightIn(min = MinTouchTarget).padding(vertical = Space.s8), verticalArrangement = Arrangement.Center) {
                        BasicText(mark.label, style = style.copy(fontSize = TextSize.bodyLarge), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        // An untouched bookmark is already named after its page.
                        val page = pageName(editor, mark.page)
                        if (mark.label != page) BasicText(page, style = style.copy(fontSize = TextSize.label, color = palette.secondary))
                    }
                    if (!editor.effectiveReadOnly) Box {
                        PanelIconAction(fmt("more_for", mark.label), XnotesIcons.more, enabled, palette) { menu = true }
                        if (menu) HomeMenu({ menu = false }) {
                            MenuRow(text("rename"), XnotesIcons.edit) { menu = false; renaming = mark }
                            MenuRow(text("delete"), XnotesIcons.trash) { menu = false; panels.updateBookmark(mark, null) }
                        }
                    }
                }
            }
        }
    }
    renaming?.let { mark ->
        NameDialog(text("rename"), mark.label, text("save"), null, allowEmpty = false, error = null,
            onConfirm = { renaming = null; panels.updateBookmark(mark, it) }, onDismiss = { renaming = null })
    }
}

/** The layer stack, top first: show or hide, lock and reorder in the row, the rest behind its dots. */
@Composable
private fun LayersTab(editor: InkEditor, style: TextStyle, palette: ToolbarPalette, modifier: Modifier) {
    val panels = editor.panels
    editor.revision
    val layers = panels.layers
    val rows = layers.entries.asReversed()
    val active = rows.first { it.id == layers.activeId }
    val enabled = editor.canChangePanel
    var renaming by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<String?>(null) }
    var modes by remember { mutableStateOf(false) }
    val paged = panels.page != null
    fun nameOf(id: String) = layers.entries.indexOfFirst { it.id == id }.let { at ->
        layers.entries.getOrNull(at)?.name?.ifBlank { null } ?: (text("layer_label") + " ${at + 1}")
    }
    fun canDelete(layer: DrawingLayer) = rows.size > 1 && layer.visible && !layer.locked
    Column(modifier) {
        Row(Modifier.fillMaxWidth().height(MinTouchTarget).padding(start = Space.s16, end = Space.s4), verticalAlignment = Alignment.CenterVertically) {
            BasicText(text("layers"), Modifier.weight(1f), style = style.copy(fontWeight = FontWeight.Medium))
            Box {
                PanelIconAction(text("layers_preview_mode"), XnotesIcons.thumbnails, true, palette) { modes = true }
                if (modes) HomeMenu({ modes = false }) {
                    for (mode in LayerPreviewMode.entries) {
                        if (mode == LayerPreviewMode.PAGE && !paged) continue
                        MenuRow(text("layers_preview_" + mode.name.lowercase()), chosen = panels.layerPreview == mode) { modes = false; panels.layerPreview = mode }
                    }
                }
            }
        }
        val mode = panels.layerPreview.takeIf { it != LayerPreviewMode.PAGE || paged } ?: LayerPreviewMode.CONTENT
        PanelList(rows, { it.id }, active, enabled, palette.text, Modifier.weight(1f).padding(horizontal = Space.s8), { from, to ->
            panels.edit { layers.move(from.id, rows.indexOf(from) - rows.indexOf(to)) }
        }) { layer ->
            val chosen = layer.id == active.id
            val ink = if (chosen) palette.selectionForeground else palette.text
            val quiet = if (chosen) ink.copy(alpha = 0.6f) else palette.secondary
            var menu by remember { mutableStateOf(false) }
            @Composable fun Control(icon: ImageVector, label: String, tint: Color, press: () -> Unit) = Box(
                Modifier.size(Space.s40, MinTouchTarget).clickable(enabled, role = Role.Button, onClick = press).semantics { contentDescription = label },
                contentAlignment = Alignment.Center,
            ) { Image(icon, null, Modifier.size(20.dp), colorFilter = ColorFilter.tint(tint)) }
            Row(
                Modifier.fillMaxWidth().padding(vertical = Space.s2).clip(RoundedCornerShape(Space.s8))
                    .background(if (chosen) palette.selectionBackground else Color.Transparent)
                    .selectable(chosen, enabled = enabled, role = Role.Button) { panels.selectLayer(layer.id) },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Control(if (layer.visible) XnotesIcons.eye else XnotesIcons.eyeOff, text(if (layer.visible) "layers_hide" else "layers_show"), if (layer.visible) quiet else ink) {
                    panels.edit { layers.update(layer.id) { it.copy(visible = !it.visible) } }
                }
                Row(Modifier.weight(1f).alpha(if (layer.visible) 1f else 0.4f).heightIn(min = MinTouchTarget).padding(vertical = Space.s4),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
                    if (mode != LayerPreviewMode.NONE) LayerThumb(editor, layer.id, mode, style)
                    BasicText(nameOf(layer.id), maxLines = 2, overflow = TextOverflow.Ellipsis, style = style.copy(color = ink, fontSize = TextSize.bodyLarge))
                }
                Control(if (layer.locked) XnotesIcons.lock else XnotesIcons.unlock, text(if (layer.locked) "layers_unlock" else "layers_lock"), if (layer.locked) ink else quiet) {
                    panels.edit { layers.update(layer.id) { it.copy(locked = !it.locked) } }
                }
                Box {
                    Control(XnotesIcons.more, fmt("more_for", nameOf(layer.id)), quiet) { menu = true }
                    if (menu) HomeMenu({ menu = false }) {
                        MenuRow(text("rename"), XnotesIcons.edit) { menu = false; renaming = layer.id }
                        if (editor.selection?.members?.isNotEmpty() == true && layer.visible && !layer.locked && layer !== active) {
                            MenuRow(text("layers_move_selection"), XnotesIcons.layers) { menu = false; editor.selection?.edits?.moveToLayer(layer.id) }
                        }
                        if (layer !== rows.first()) MenuRow(text("layers_up"), XnotesIcons.arrowUp) { menu = false; panels.edit { layers.move(layer.id, 1) } }
                        if (layer !== rows.last()) MenuRow(text("layers_down"), XnotesIcons.arrowDown) { menu = false; panels.edit { layers.move(layer.id, -1) } }
                        if (canDelete(layer)) MenuRow(text("delete"), XnotesIcons.trash) { menu = false; deleting = layer.id }
                    }
                }
            }
        }
        Rule(palette)
        Row(Modifier.fillMaxWidth().padding(horizontal = Space.s4), verticalAlignment = Alignment.CenterVertically) {
            PanelIconAction(text("add_layer"), XnotesIcons.plus, enabled, palette) { panels.edit { layers.create("") } }
            PanelIconAction(text("layers_up"), XnotesIcons.arrowUp, enabled && active !== rows.first(), palette) { panels.edit { layers.move(active.id, 1) } }
            PanelIconAction(text("layers_down"), XnotesIcons.arrowDown, enabled && active !== rows.last(), palette) { panels.edit { layers.move(active.id, -1) } }
            Spacer(Modifier.weight(1f))
            PanelIconAction(text("delete"), XnotesIcons.trash, enabled && canDelete(active), palette) { deleting = active.id }
        }
    }
    renaming?.let { id ->
        NameDialog(text("rename"), nameOf(id), text("save"), null, allowEmpty = false, error = null, onConfirm = { name ->
            renaming = null
            if (name != nameOf(id)) panels.edit { layers.update(id) { it.copy(name = name) } }
        }, onDismiss = { renaming = null })
    }
    deleting?.let { id ->
        ConfirmDialog(text("delete_layer_title"), text("delete_layer_prompt"), text("delete"), { deleting = null; panels.deleteLayer(id) }) { deleting = null }
    }
}
