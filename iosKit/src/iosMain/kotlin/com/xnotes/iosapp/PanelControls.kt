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
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.xnotes.core.pdf.OutlineNode
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.MenuSize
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

/** One button for the whole side panel; a canvas shows it as its layers. */
@Composable
internal fun PanelActions(editor: InkEditor, palette: ToolbarPalette) {
    val isCanvas = editor.session.note == null
    val button = if (isCanvas) ToolbarButton.LAYERS else ToolbarButton.PAGES
    val key = if (isCanvas) "layers" else "pages"
    GlideIcon(button, key, palette, chosen = editor.panels.shown != null, enabled = !editor.active) {
        editor.panels.toggle()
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
        editor.textSurface?.let { TableChrome(it, palette); TypingMenu(it, palette) }
        PdfMarkupChrome(editor, palette)
        CanvasMapChrome(editor, palette)
        editor.croppingImage?.let { img ->
            ImageCropDialog(editor, img, palette) { editor.croppingImage = null }
        }
        val panel = editor.panels.shown ?: return@BoxWithConstraints
        val floating = editor.readingMode
        val shape = RoundedCornerShape(if (floating) MenuSize.corner else 0.dp)
        Column(Modifier.align(Alignment.CenterStart).width(cover).fillMaxHeight()
            .padding(vertical = if (floating) ToolbarSize.bar + Space.s12 else 0.dp)
            .clip(shape).background(palette.menu)
            .then(if (floating) Modifier.border(MenuSize.hairline, palette.border, shape) else Modifier.drawBehind {
                val line = MenuSize.hairline.toPx()
                drawRect(palette.border, Offset(size.width - line, 0f), Size(line, size.height))
            })
            .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }) {
            editor.revision
            SidePanel(editor, panel, dark, style, palette)
        }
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
internal fun ContentsPanel(editor: InkEditor, style: TextStyle, palette: ToolbarPalette) {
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
