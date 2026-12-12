package com.xnotes.iosapp

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.xnotes.core.model.Page
import com.xnotes.core.model.PageNumbering
import com.xnotes.core.pdf.OutlineNode
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.iosapp.ui.theme.ToolbarPalette
import com.xnotes.iosapp.ui.theme.ToolbarSize
import com.xnotes.platform.ios.IosPdfDocument
import com.xnotes.platform.ios.PdfBookmark
import com.xnotes.storage.lite.*
import kotlinx.coroutines.*
import okio.Path
import okio.use

@Composable
internal fun PanelActions(editor: InkEditor, palette: ToolbarPalette) {
    for (panel in Panel.entries) {
        if (panel == Panel.PAGES && editor.session.note == null) continue
        if (panel == Panel.CONTENTS && !editor.hasPdf) continue
        val shown = editor.panels.shown == panel
        val button = when (panel) {
            Panel.PAGES -> ToolbarButton.PAGES
            Panel.CONTENTS -> ToolbarButton.CONTENTS
            Panel.LAYERS -> ToolbarButton.LAYERS
        }
        ToolbarIcon(button, palette, chosen = shown, enabled = !editor.active) {
            editor.panels.shown = if (shown) null else panel
        }
    }
}

/** Keep the overlay independent of the drawing surface. Very narrow panes still need room to pan. */
internal fun InkEditor.sidebarCover(width: Double): Double {
    if (panels.shown == null) return 0.0
    val minPanel = MinTouchTarget.value * 4.0
    return minOf(Space.sidebar.value.toDouble(), width, maxOf(minPanel, width - MinTouchTarget.value * 2))
}

@Composable
internal fun PanelHost(editor: InkEditor, dark: Boolean, style: TextStyle, surface: @Composable () -> Unit) {
    val palette = ToolbarPalette.forTheme(dark)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val cover = editor.sidebarCover(maxWidth.value.toDouble()).dp
        surface()
        RulerOverlay(editor, palette, cover)
        ZoomControl(editor, palette, style, Modifier.align(Alignment.TopCenter).padding(top = if (editor.readingMode) ToolbarSize.bar + Space.s24 else Space.s12))
        CanvasMinimap(editor, palette, Modifier.align(Alignment.BottomEnd))
        SelectionMenu(editor, palette)
        PdfMarkupChrome(editor, palette)
        CanvasMapChrome(editor, palette)
        editor.croppingImage?.let { img ->
            ImageCropDialog(editor, img, palette) { editor.croppingImage = null }
        }
        val panel = editor.panels.shown ?: return@BoxWithConstraints
        Column(Modifier.align(Alignment.CenterEnd).width(cover).fillMaxHeight().padding(vertical = if (editor.readingMode) ToolbarSize.bar + Space.s12 else Space.s2)
            .background(if (dark) Color.Black else Color.White).border(Dp.Hairline, Color.Gray)
            .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }
            .padding(Space.s12)) {
            editor.revision
            when (panel) {
                Panel.PAGES -> PageSidebar(editor, dark, style, palette)
                Panel.CONTENTS -> ContentsPanel(editor, style, palette)
                Panel.LAYERS -> key(editor.panels.page) { LayerPanel(editor, style) }
            }
        }
    }
}

@Composable
internal fun PagePanel(editor: InkEditor, dark: Boolean, style: TextStyle, palette: ToolbarPalette) {
    val panels = editor.panels; val doc = checkNotNull(editor.session.note)
    val revision = editor.revision
    val rows = remember(doc, revision) { doc.pages.toList() }
    val page = panels.page?.takeIf(rows::contains) ?: rows.first()
    val enabled = editor.canChangePanel
    var deleting by remember(page, revision) { mutableStateOf(false) }
    var confirmEnablePageIds by remember(page, revision) { mutableStateOf(false) }
    val numbering = PageNumbering(rows.size, doc.bodyStartPage ?: 0)
    val byBody = AppPreferences.preferBodyPageNumbers && numbering.hasBodyOffset
    val currentIdx = rows.indexOf(page).coerceAtLeast(0)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        BasicText(
            text("pages") + " · ${numbering.displayLabel(currentIdx, byBody)}/${numbering.displayTotal(currentIdx, byBody)}",
            style = style,
        )
        Row {
            PanelIconAction(text("map2_copy_page_link"), XnotesIcons.link, enabled, palette) {
                copyOpenPageLink(editor, page) { confirmEnablePageIds = true }
            }
            if (!editor.effectiveReadOnly) {
                PanelIconAction(text("rotate_left"), XnotesIcons.rotateLeft, enabled, palette) { panels.turnPage(-1) }
                PanelIconAction(text("rotate_right"), XnotesIcons.rotateRight, enabled, palette) { panels.turnPage(1) }
            }
        }
    }
    if (confirmEnablePageIds) {
        EnablePageIdsDialog(
            palette = palette,
            style = style,
            onDismiss = { confirmEnablePageIds = false },
            onConfirm = {
                confirmEnablePageIds = false
                val idx = rows.indexOf(page).coerceAtLeast(0)
                editor.onRequestEnablePageIds?.invoke(idx)
            },
        )
    }
    if (!editor.effectiveReadOnly) {
        Row {
            Action("add_page", style, enabled = enabled) { panels.add(false) }
            Action("duplicate", style, enabled = enabled) { panels.add(true) }
            Action("delete", style, enabled = enabled && rows.size > 1) { deleting = true }
        }
    }
    if (deleting) ConfirmDelete("delete_page_prompt", style, enabled, { deleting = false }) { panels.deletePage(page); deleting = false }
    val painter = remember(doc, dark, revision) { PageImages(doc, dark) }
    DisposableEffect(painter) { onDispose { painter.close() } }
    val numbers = remember(rows) { rows.withIndex().associate { it.value to it.index } }
    PanelList(rows, Page::uid, page, enabled, style, { text("page_label") + " ${numbering.displayLabel(numbers.getValue(it), byBody)}" }, panels::focus,
        if (editor.effectiveReadOnly) null else panels::movePage) {
        PageThumb(painter, numbers.getValue(it), style)
    }
}

@Composable
internal fun PanelIconAction(label: String, icon: ImageVector, enabled: Boolean, palette: ToolbarPalette, onClick: () -> Unit) {
    Box(
        Modifier.size(MinTouchTarget)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Image(icon, null, Modifier.size(ToolbarSize.icon), colorFilter = ColorFilter.tint(if (enabled) palette.text else palette.disabled))
    }
}

private class VisibleOutlineRow(
    val key: String,
    val node: OutlineNode<PdfBookmark>,
    val depth: Int,
)

@Composable
private fun ContentsPanel(editor: InkEditor, style: TextStyle, palette: ToolbarPalette) {
    val doc = editor.session.note ?: return
    val pdfFile = doc.pdfFile ?: return
    val revision = editor.revision
    val sources = remember(doc, revision) { doc.pages.map { it.pdfPage } }
    var roots by remember(pdfFile, sources) { mutableStateOf<List<OutlineNode<PdfBookmark>>?>(null) }
    val collapsed = remember(pdfFile) { mutableStateMapOf<OutlineNode<PdfBookmark>, Boolean>() }

    LaunchedEffect(pdfFile, sources) {
        roots = withContext(Dispatchers.Default) {
            runCatching {
                IosPdfDocument.open(pdfFile)?.use { it.outlineForNote(sources) } ?: emptyList()
            }.getOrDefault(emptyList())
        }
    }

    BasicText(text("contents"), Modifier.padding(bottom = Space.s8), style = style.copy(fontWeight = FontWeight.Medium))
    val loaded = roots
    if (loaded == null) {
        BasicText(text("loading"), Modifier.padding(vertical = Space.s12), style = style.copy(color = palette.secondary, fontSize = TextSize.bodyLarge))
        return
    }
    if (loaded.isEmpty()) {
        BasicText(text("no_contents"), Modifier.padding(vertical = Space.s16), style = style.copy(color = palette.secondary, fontSize = TextSize.bodyLarge))
        return
    }

    val currentIdx = editor.panels.page?.let { doc.pages.indexOf(it) }?.takeIf { it >= 0 } ?: 0
    val activeNode = remember(loaded, currentIdx) { findActiveOutlineNode(loaded, currentIdx) }
    val rows = buildList {
        fun walk(nodes: List<OutlineNode<PdfBookmark>>, depth: Int, prefix: String) {
            nodes.forEachIndexed { idx, n ->
                val pathKey = "$prefix/$idx"
                add(VisibleOutlineRow(pathKey, n, depth))
                if (n.kids.isNotEmpty() && collapsed[n] != true) walk(n.kids, depth + 1, pathKey)
            }
        }
        walk(loaded, 0, "r")
    }

    LazyColumn(Modifier.fillMaxSize()) {
        items(rows, key = { it.key }) { row ->
            val bookmark = row.node.value
            val chosen = row.node === activeNode
            val canJump = bookmark.pageIndex in doc.pages.indices && editor.canChangePanel
            val shape = RoundedCornerShape(Space.s8)
            Row(
                Modifier.fillMaxWidth().heightIn(min = MinTouchTarget).clip(shape)
                    .background(if (chosen) palette.selectionBackground else Color.Transparent)
                    .clickable(enabled = canJump, role = Role.Button) {
                        if (bookmark.pageIndex in doc.pages.indices) editor.panels.focus(doc.pages[bookmark.pageIndex])
                    }
                    .semantics { selected = chosen }
                    .padding(start = (row.depth * 12).coerceAtMost(72).dp, end = Space.s8),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (row.node.kids.isNotEmpty()) {
                    val isCollapsed = collapsed[row.node] == true
                    Box(
                        Modifier.size(MinTouchTarget)
                            .clickable(role = Role.Button) { collapsed[row.node] = !isCollapsed }
                            .semantics { contentDescription = bookmark.title },
                        contentAlignment = Alignment.Center,
                    ) {
                        Image(
                            if (isCollapsed) XnotesIcons.chevronRight else XnotesIcons.chevronDown,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            colorFilter = ColorFilter.tint(if (chosen) palette.selectionForeground else palette.secondary),
                        )
                    }
                } else {
                    Spacer(Modifier.width(Space.s12))
                }
                BasicText(
                    bookmark.title.ifBlank { text("untitled") },
                    Modifier.weight(1f).padding(vertical = Space.s8),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = style.copy(
                        fontSize = TextSize.bodyLarge,
                        color = if (chosen) palette.selectionForeground else if (canJump) palette.text else palette.secondary,
                    ),
                )
                if (bookmark.pageIndex >= 0) {
                    BasicText(
                        (bookmark.pageIndex + 1).toString(),
                        Modifier.padding(start = Space.s8),
                        style = style.copy(
                            fontSize = TextSize.label,
                            color = if (chosen) palette.selectionForeground else palette.secondary,
                        ),
                    )
                }
            }
        }
    }
}

private fun findActiveOutlineNode(roots: List<OutlineNode<PdfBookmark>>, pageIndex: Int): OutlineNode<PdfBookmark>? {
    var best: OutlineNode<PdfBookmark>? = null
    var bestPage = -1
    fun scan(nodes: List<OutlineNode<PdfBookmark>>) {
        for (n in nodes) {
            val p = n.value.pageIndex
            if (p in 0..pageIndex && p >= bestPage) {
                bestPage = p
                best = n
            }
            if (n.kids.isNotEmpty()) scan(n.kids)
        }
    }
    scan(roots)
    return best
}

@Composable
private fun LayerPanel(editor: InkEditor, style: TextStyle) {
    val panels = editor.panels; editor.revision
    val layers = panels.layers; val rows = layers.entries.asReversed(); val active = rows.first { it.id == layers.activeId }
    val enabled = editor.canChangePanel
    var rename by remember(active.id) { mutableStateOf<String?>(null) }
    var deleting by remember(active.id) { mutableStateOf(false) }
    val layerName = { id: String -> val at = layers.entries.indexOfFirst { it.id == id }; layers.entries[at].name.ifBlank { text("layer_label") + " ${at + 1}" } }
    BasicText(text("layers") + (panels.page?.let { " · " + text("page_label") + " ${editor.session.note!!.pages.indexOf(it) + 1}" } ?: ""), style = style)
    Row {
        Action("add_layer", style, enabled = enabled) { panels.edit { layers.create("") } }
        Action("rename", style, enabled = enabled) { rename = layerName(active.id) }
        Action("delete", style, enabled = enabled && rows.size > 1) { deleting = true }
    }
    val editedName = rename
    if (editedName != null) {
        BasicTextField(editedName, { rename = it }, Modifier.fillMaxWidth().heightIn(min = MinTouchTarget).border(Dp.Hairline, style.color).padding(Space.s12),
            enabled = enabled, singleLine = true, textStyle = style, cursorBrush = SolidColor(style.color))
        Row {
            Action("confirm", style, enabled = enabled) {
                if (editedName.trim() != active.name) panels.edit { layers.update(active.id) { it.copy(name = editedName.trim()) } }
                rename = null
            }
            Action("cancel", style) { rename = null }
        }
    }
    if (deleting) ConfirmDelete("delete_layer_prompt", style, enabled, { deleting = false }) { panels.deleteLayer(active.id); deleting = false }
    Row {
        Action("layer_visible", style, chosen = active.visible, enabled = enabled) { panels.edit { layers.update(active.id) { it.copy(visible = !it.visible) } } }
        Action("layer_locked", style, chosen = active.locked, enabled = enabled) { panels.edit { layers.update(active.id) { it.copy(locked = !it.locked) } } }
        Action("thumbnails", style, chosen = panels.thumbnails) { panels.thumbnails = !panels.thumbnails }
    }
    PanelList(rows, { it.id }, active, enabled, style, {
        listOfNotNull(layerName(it.id), text("hidden").takeUnless { _ -> it.visible }, text("layer_locked").takeIf { _ -> it.locked }).joinToString(" · ")
    }, { panels.selectLayer(it.id) }, { from, to ->
        panels.edit { layers.move(from.id, rows.indexOf(from) - rows.indexOf(to)) }
    }) { layer -> if (panels.thumbnails) LayerThumb(editor, layer.id, style) }
}

@Composable
private fun ConfirmDelete(prompt: String, style: TextStyle, enabled: Boolean, cancel: () -> Unit, confirm: () -> Unit) {
    BasicText(text(prompt), style = style)
    Row { Action("cancel", style, onPress = cancel); Action("confirm", style, enabled = enabled, onPress = confirm) }
}
