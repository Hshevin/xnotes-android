@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    kotlin.time.ExperimentalTime::class,
)

package com.xnotes.iosapp.home

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.font.FontWeight
import com.xnotes.core.util.DocumentKind
import com.xnotes.explorer.*
import com.xnotes.iosapp.text
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.HomeSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.kio.KFiles
import com.xnotes.storage.ios.IosDocumentEntry
import com.xnotes.storage.ios.listIosDocuments
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.*
import okio.Path
import kotlin.math.roundToInt

internal const val A4_RATIO = 100f / 141f
internal const val CANVAS_RATIO = 141f / 100f

internal fun pageRatio(img: ImageBitmap?, fallback: Float): Float =
    img?.takeIf { it.height > 0 }?.let { it.width.toFloat() / it.height } ?: fallback

internal fun pageFit(ratio: Float, maxW: Dp, maxH: Dp): DpSize =
    if (maxW / maxH > ratio) DpSize(maxH * ratio, maxH) else DpSize(maxW, maxW / ratio)

internal fun galleryShelf(size: TileSize): Dp = when (size) {
    TileSize.S -> 170.dp; TileSize.M -> 220.dp; TileSize.L -> 290.dp; TileSize.XL -> 380.dp
}

private val GALLERY_GAP = 28.dp

internal fun galleryColumns(width: Dp, size: TileSize): Int {
    val page = (galleryShelf(size) - 14.dp) * A4_RATIO + 8.dp
    return ((width + GALLERY_GAP) / (page + GALLERY_GAP)).toInt().coerceAtLeast(1)
}

internal fun timelineCard(size: TileSize): Dp = when (size) {
    TileSize.S -> 110.dp; TileSize.M -> 140.dp; TileSize.L -> 180.dp; TileSize.XL -> 230.dp
}

/** Pinching two fingers over tile layouts steps [TileSize] up or down. */
@Composable
internal fun Modifier.pinchTileSize(state: HomeState): Modifier {
    val latest by rememberUpdatedState(state)
    return this.pointerInput(Unit) {
        awaitEachGesture {
            var scale = 1f
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.changes.none { it.pressed }) break
                if (event.changes.count { it.pressed } >= 2) {
                    scale *= event.calculateZoom()
                    val sizes = TileSize.entries
                    val cur = latest.view.tileSize.ordinal
                    if (scale > 1.32f && cur < sizes.lastIndex) {
                        latest.setView(latest.view.copy(tileSize = sizes[cur + 1]))
                        scale = 1f
                    } else if (scale < 0.75f && cur > 0) {
                        latest.setView(latest.view.copy(tileSize = sizes[cur - 1]))
                        scale = 1f
                    }
                }
            }
        }
    }
}

/** Tracks drag-to-folder across folder rows, chips, cards and sidebar folders. */
internal class HomeDragState {
    private val targets = LinkedHashMap<Path, Rect>()
    var dragging by mutableStateOf<List<Path>>(emptyList())
        private set
    var pointerInWindow by mutableStateOf(Offset.Zero)
        private set
    var hoveredFolder by mutableStateOf<Path?>(null)
        private set

    val active: Boolean get() = dragging.isNotEmpty()

    fun registerFolder(path: Path, bounds: Rect?) {
        if (bounds == null) targets.remove(path) else targets[path] = bounds
    }

    fun start(items: List<Path>, atWindow: Offset) {
        dragging = items
        pointerInWindow = atWindow
        hoveredFolder = hit(atWindow, items)
    }

    fun move(delta: Offset) {
        if (!active) return
        val next = pointerInWindow + delta
        pointerInWindow = next
        hoveredFolder = hit(next, dragging)
    }

    fun finish(): Pair<List<Path>, Path>? {
        val items = dragging
        val target = hoveredFolder
        cancel()
        return if (items.isNotEmpty() && target != null) items to target else null
    }

    fun cancel() {
        dragging = emptyList()
        hoveredFolder = null
    }

    private fun hit(point: Offset, moving: List<Path>): Path? =
        targets.entries.lastOrNull { (folder, rect) ->
            folder !in moving && moving.none { src -> src.parent == folder || folder.toString().startsWith("$src/") } && rect.contains(point)
        }?.key
}

internal val LocalDrag = staticCompositionLocalOf { HomeDragState() }

@Composable
internal fun Modifier.folderDropTarget(folder: Path): Modifier {
    val drag = LocalDrag.current
    DisposableEffect(folder) { onDispose { drag.registerFolder(folder, null) } }
    return this.onGloballyPositioned { coords ->
        if (coords.isAttached) drag.registerFolder(folder, coords.boundsInWindow())
    }
}

@Composable
internal fun Modifier.draggableEntry(path: Path): Modifier {
    val drag = LocalDrag.current
    val state = LocalHomeState.current
    val actions = LocalActions.current
    var originInWindow by remember { mutableStateOf(Offset.Zero) }
    return this.onGloballyPositioned { if (it.isAttached) originInWindow = it.positionInWindow() }
        .pointerInput(path) {
            detectDragGesturesAfterLongPress(
                onDragStart = { local ->
                    val items = if (path in state.selected && state.selected.isNotEmpty()) state.selected.toList() else listOf(path)
                    drag.start(items, originInWindow + local)
                },
                onDrag = { change, amount ->
                    change.consume()
                    drag.move(amount)
                },
                onDragCancel = { drag.cancel() },
                onDragEnd = {
                    drag.finish()?.let { (items, folder) -> actions.moveInto(items, folder) }
                },
            )
        }
}

@Composable
internal fun DragGhostOverlay(rootOriginInWindow: Offset) {
    val drag = LocalDrag.current
    if (!drag.active) return
    val p = LocalHome.current
    val state = LocalHomeState.current
    val local = drag.pointerInWindow - rootOriginInWindow
    val label = if (drag.dragging.size == 1) shownName(drag.dragging.first(), state.prefs.showExtensions)
    else fmt("n_selected", drag.dragging.size)
    val shape = RoundedCornerShape(HomeSize.chipCorner)
    Row(
        Modifier.offset { IntOffset((local.x + 12f).roundToInt(), (local.y - 24f).roundToInt()) }
            .clip(shape).background(p.selectionBackground).border(HomeSize.hairline, p.border, shape)
            .padding(horizontal = Space.s12, vertical = Space.s8),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.s8),
    ) {
        Icon(if (drag.hoveredFolder != null) XnotesIcons.moveToFolder else XnotesIcons.file, p.selectionForeground, 16.dp)
        Label(label, p.selectionForeground, TextSize.bodyLarge, weight = FontWeight.Medium)
    }
}

/** Gallery: whole first pages standing on shelves, with stacked sheets behind multi-page notes. */
@Composable
internal fun GalleryBody(
    arranged: Arranged,
    look: EntryLook,
    state: HomeState,
    chips: @Composable () -> Unit,
    open: (IosDocumentEntry) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize().pinchTileSize(state)) {
        val innerWidth = (maxWidth - HomeSize.gutter * 2).coerceAtLeast(120.dp)
        val columns = galleryColumns(innerWidth, look.view.tileSize)
        val columnW = (innerWidth - GALLERY_GAP * (columns - 1)) / columns
        val shelf = minOf(galleryShelf(look.view.tileSize) * 1.15f, (columnW - 8.dp) / A4_RATIO + 14.dp)
        LazyVerticalGrid(
            GridCells.Fixed(columns),
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = HomeSize.gutter, end = HomeSize.gutter, bottom = HomeSize.bottomClearance),
            horizontalArrangement = Arrangement.spacedBy(GALLERY_GAP),
            verticalArrangement = Arrangement.spacedBy(Space.s24),
        ) {
            item(key = "chips", span = { GridItemSpan(maxLineSpan) }) { chips() }
            if (arranged.folders.isNotEmpty()) {
                item(key = "folders", span = { GridItemSpan(maxLineSpan) }) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s12), verticalArrangement = Arrangement.spacedBy(Space.s12)) {
                        arranged.folders.forEach { f -> GalleryFolderChip(f, look) { open(f) } }
                    }
                }
            }
            arranged.shown(text("pinned")).forEach { g ->
                if (g.label.isNotEmpty()) {
                    item(key = "group:${g.key}", span = { GridItemSpan(maxLineSpan) }) {
                        GallerySectionHeader(g.label, g.items.size, g.color, look.dark)
                    }
                }
                items(g.items, key = { entryKey(g, it) }) { e ->
                    if (e.isFolder) FolderCardTile(e, look) { open(e) }
                    else GalleryItemTile(e, look, shelf) { open(e) }
                }
            }
        }
    }
}

@Composable
private fun GallerySectionHeader(label: String, count: Int, color: com.xnotes.core.model.Rgba?, dark: Boolean) {
    val p = LocalHome.current
    Row(Modifier.height(28.dp).semantics(mergeDescendants = true) { heading() }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s12)) {
        if (color != null) Box(Modifier.size(10.dp).clip(CircleShape).background(codeTint(color, dark)))
        Label(label, p.text, TextSize.title, weight = FontWeight.Medium)
        Label("$count", p.textDim, TextSize.body)
        Box(Modifier.weight(1f).padding(start = Space.s6).height(HomeSize.hairline).background(p.border))
    }
}

@Composable
private fun GalleryFolderChip(e: IosDocumentEntry, look: EntryLook, open: () -> Unit) {
    val p = LocalHome.current
    val state = LocalHomeState.current
    val drag = LocalDrag.current
    val active = e.path in state.selected || drag.hoveredFolder == e.path
    val code = e.color?.takeIf { look.view.showColour }?.let { codeTint(it, look.dark) }
    val fg = if (active) p.selectionForeground else p.text
    val shape = RoundedCornerShape(HomeSize.chipCorner)
    Row(
        Modifier.height(44.dp).folderDropTarget(e.path).draggableEntry(e.path)
            .clip(shape).background(if (active) p.selectionBackground else Color.Transparent)
            .border(HomeSize.hairline, if (active) p.text else (code ?: p.border), shape)
            .pick(e, open).semantics(mergeDescendants = true) { selected = active }
            .padding(start = Space.s12, end = Space.s16),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.s12),
    ) {
        Icon(XnotesIcons.folder, if (active) fg else (code ?: p.textDim), 20.dp)
        Label(e.name, fg, TextSize.bodyLarge)
        e.childCount?.let { Label("$it", if (active) fg else p.textDim, TextSize.label) }
    }
}

@Composable
private fun GalleryItemTile(e: IosDocumentEntry, look: EntryLook, shelf: Dp, open: () -> Unit) {
    val p = LocalHome.current
    val state = LocalHomeState.current
    val preview = rememberPreview(e, look.dark)
    val kind = kindOf(e, preview)
    val picked = e.path in state.selected
    val img = preview?.image
    val ratio = pageRatio(img, if (kind == EntryKind.CANVAS) CANVAS_RATIO else A4_RATIO)
    val code = e.color?.takeIf { look.view.showColour }?.let { codeTint(it, look.dark) }
    val edge = if (picked) p.text else (code ?: p.border)
    val pages = preview?.pages ?: 0
    Column(
        Modifier.fillMaxWidth().draggableEntry(e.path).pick(e, open).semantics(mergeDescendants = true) { selected = picked },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth().height(shelf), contentAlignment = Alignment.BottomCenter) {
            val (pageW, pageH) = pageFit(ratio, (maxWidth - 8.dp).coerceAtLeast(32.dp), if (ratio > 1f) shelf * 0.68f else (shelf - 14.dp).coerceAtLeast(32.dp))
            Box(Modifier.size(pageW + 8.dp, pageH + 8.dp)) {
                val sheetShape = RoundedCornerShape(3.dp)
                if (pages > 8) Box(Modifier.offset(8.dp, 0.dp).size(pageW, pageH).clip(sheetShape).background(p.paper).border(HomeSize.hairline, edge, sheetShape))
                if (pages > 1) Box(Modifier.offset(4.dp, 4.dp).size(pageW, pageH).clip(sheetShape).background(p.paper).border(HomeSize.hairline, edge, sheetShape))
                Box(Modifier.offset(0.dp, 8.dp).size(pageW, pageH).clip(sheetShape).border(if (picked) 2.dp else HomeSize.hairline, edge, sheetShape)) {
                    Thumb(preview, Modifier.fillMaxSize(), whole = true)
                    if (picked) Box(Modifier.fillMaxSize().background(p.selectionBackground.copy(alpha = 0.3f)))
                    if (state.selecting) CheckRing(picked, Modifier.align(Alignment.TopStart).padding(Space.s6))
                }
            }
        }
        Spacer(Modifier.height(Space.s8))
        Row(Modifier.fillMaxWidth().padding(horizontal = Space.s4), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
            if (code != null) { Box(Modifier.size(8.dp).clip(CircleShape).background(code)); Spacer(Modifier.width(Space.s6)) }
            Label(shownName(e, state.prefs.showExtensions), p.text, TextSize.bodyLarge, Modifier.weight(1f, fill = false))
            if (!state.selecting) EntryMenuButton(e, p.textDim, 28.dp)
        }
        val countText = when {
            !look.view.showPages -> null
            kind == EntryKind.CANVAS -> text("kind_canvas")
            pages > 0 -> plural("pages_count", pages)
            else -> null
        }
        val meta = listOfNotNull(countText, look.whenText(e).ifEmpty { null }, formatSize(e.size).takeIf { look.view.showSize }).joinToString(" · ")
        if (meta.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s4)) {
                if (look.view.showKind && (kind == EntryKind.PDF || kind == EntryKind.CANVAS)) Icon(kindIcon(kind), p.textDim, 13.dp)
                Label(meta, p.textDim, TextSize.label)
            }
        }
    }
}

/** Columns (Miller columns): one column per folder along the path, then a live preview pane of the picked file. */
@Composable
internal fun ColumnsBody(
    state: HomeState,
    look: EntryLook,
    chips: @Composable () -> Unit,
    open: (Path) -> Unit,
) {
    val p = LocalHome.current
    val levels = remember(state.root, state.folders) { listOf(state.root) + state.folders }
    var picked by remember(state.current) { mutableStateOf<IosDocumentEntry?>(null) }
    val scroll = rememberScrollState()
    LaunchedEffect(levels.size, picked?.path) { scroll.animateScrollTo(scroll.maxValue) }

    Column(Modifier.fillMaxSize()) {
        Box(Modifier.padding(horizontal = HomeSize.gutter)) { chips() }
        Box(Modifier.fillMaxWidth().height(HomeSize.hairline).background(p.border))
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val columnW = 264.dp
            val previewMin = 320.dp
            val columnsW = (maxWidth - previewMin).coerceAtLeast(columnW)
            Row(Modifier.fillMaxSize()) {
                Row(Modifier.width(minOf(columnsW, columnW * levels.size)).fillMaxHeight().horizontalScroll(scroll)) {
                    levels.forEachIndexed { levelIdx, dir ->
                        key(dir.toString()) {
                            val entries by produceState<List<IosDocumentEntry>?>(null, dir, state.revision, state.view, state.kindFilter) {
                                value = withContext(Dispatchers.Default) {
                                    runCatching { listIosDocuments(dir) }.getOrDefault(emptyList())
                                        .filter { e -> !(look.view.folders == FolderPlacement.HIDDEN && e.isFolder) }
                                        .sortedWith(explorerComparator(look.view.sortKey, look.view.descending))
                                        .filter { e -> state.kindFilter == null || kindOf(e, HomeThumbs.cached(e, look.dark)) == state.kindFilter }
                                }
                            }
                            val nextFolder = levels.getOrNull(levelIdx + 1)
                            Column(Modifier.width(columnW).fillMaxHeight().padding(horizontal = Space.s6)) {
                                val title = if (levelIdx == 0) text("app_name") else dir.name
                                Label(
                                    if (entries == null) title else "$title · ${entries!!.size}",
                                    p.textDim, TextSize.label,
                                    Modifier.height(36.dp).padding(start = Space.s12, top = Space.s12),
                                    FontWeight.Medium,
                                )
                                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = HomeSize.bottomClearance)) {
                                    items(entries.orEmpty(), key = { it.path.toString() }) { e ->
                                        val onPath = e.isFolder && nextFolder == e.path
                                        val isPicked = !e.isFolder && picked?.path == e.path
                                        val sel = isPicked || e.path in state.selected || LocalDrag.current.hoveredFolder == e.path
                                        val code = e.color?.takeIf { look.view.showColour }?.let { codeTint(it, look.dark) }
                                        val fg = if (sel) p.selectionForeground else p.text
                                        val rowShape = RoundedCornerShape(HomeSize.rowCorner)
                                        Row(
                                            Modifier.fillMaxWidth().height(44.dp)
                                                .then(if (e.isFolder) Modifier.folderDropTarget(e.path) else Modifier)
                                                .draggableEntry(e.path)
                                                .clip(rowShape)
                                                .background(
                                                    when {
                                                        sel -> p.selectionBackground
                                                        onPath -> p.surface
                                                        else -> Color.Transparent
                                                    }
                                                )
                                                .combinedClickable(
                                                    role = Role.Button,
                                                    onClick = {
                                                        if (state.selecting) {
                                                            state.selected = if (e.path in state.selected) state.selected - e.path else state.selected + e.path
                                                        } else if (e.isFolder) {
                                                            picked = null
                                                            state.go(e.path)
                                                        } else if (picked?.path == e.path) {
                                                            open(e.path)
                                                        } else {
                                                            picked = e
                                                        }
                                                    },
                                                    onLongClick = {
                                                        state.selected = if (e.path in state.selected) state.selected - e.path else state.selected + e.path
                                                    },
                                                )
                                                .padding(start = Space.s12, end = Space.s8),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(Space.s12),
                                        ) {
                                            val preview = if (e.isFolder) null else HomeThumbs.cached(e, look.dark)
                                            Icon(kindIcon(kindOf(e, preview)), if (sel) fg else (code ?: p.textDim), 18.dp)
                                            Label(shownName(e, state.prefs.showExtensions), fg, TextSize.bodyLarge, Modifier.weight(1f))
                                            if (e.isFolder) Icon(XnotesIcons.next, if (sel) fg else p.textDim, 14.dp)
                                        }
                                    }
                                }
                            }
                            Box(Modifier.width(HomeSize.hairline).fillMaxHeight().background(p.border))
                        }
                    }
                }
                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                    val file = picked?.takeIf { KFiles.system.exists(it.path) }
                    if (file == null) Label(text("pick_note_hint"), p.textDim, TextSize.bodyLarge)
                    else ColumnPreviewPane(file, look, state) { open(file.path) }
                }
            }
        }
    }
}

@Composable
private fun ColumnPreviewPane(e: IosDocumentEntry, look: EntryLook, state: HomeState, onOpen: () -> Unit) {
    val p = LocalHome.current
    val preview = rememberPreview(e, look.dark)
    val kind = kindOf(e, preview)
    val sheet = LocalSheet.current
    val controller = androidx.compose.ui.uikit.LocalUIViewController.current
    Column(
        Modifier.fillMaxSize().padding(Space.s24),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        val ratio = pageRatio(preview?.image, if (kind == EntryKind.CANVAS) CANVAS_RATIO else A4_RATIO)
        val (w, h) = pageFit(ratio, 260.dp, 320.dp)
        val frameShape = RoundedCornerShape(HomeSize.chipCorner)
        Box(
            Modifier.size(w, h).clip(frameShape).border(HomeSize.hairline, p.border, frameShape)
                .clickable(role = Role.Button, onClick = onOpen),
        ) {
            Thumb(preview, Modifier.fillMaxSize(), whole = true)
        }
        Spacer(Modifier.height(Space.s16))
        Label(shownName(e, state.prefs.showExtensions), p.text, TextSize.heading, weight = FontWeight.SemiBold)
        Spacer(Modifier.height(Space.s4))
        val pages = preview?.pages?.takeIf { it > 0 }?.let { plural("pages_count", it) }
        val meta = listOfNotNull(kindLabel(kind), pages, formatSize(e.size), look.whenText(e).ifEmpty { null }).joinToString(" · ")
        Label(meta, p.textDim, TextSize.body)
        Spacer(Modifier.height(Space.s20))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s8), verticalAlignment = Alignment.CenterVertically) {
            HomeChip(text("open_doc"), true, XnotesIcons.edit) { onOpen() }
            HomeChip(text("export_pdf"), false, XnotesIcons.pdfFile) { sheet.value = HomeSheet.ExportPdf(e.path) }
            HomeChip(text("share"), false, XnotesIcons.share) { IosShare.shareFiles(controller, listOf(e.path)) }
            EntryMenuButton(e, p.textDim, 36.dp)
        }
    }
}

private fun collectRecursiveFiles(dir: Path): List<IosDocumentEntry> {
    val out = ArrayList<IosDocumentEntry>()
    fun walk(at: Path) {
        val list = runCatching { listIosDocuments(at) }.getOrDefault(emptyList())
        for (e in list) {
            if (e.isFolder) walk(e.path) else out.add(e)
        }
    }
    walk(dir)
    return out
}

private fun ExplorerView.timelineMillis(e: IosDocumentEntry): Long =
    if (timelineByCreated && e.created > 0) e.created else e.modified

/** Timeline: every file under the current folder placed on the day it was created or saved, month by month. */
@Composable
internal fun TimelineBody(
    state: HomeState,
    look: EntryLook,
    clock24: Boolean,
    chips: @Composable () -> Unit,
    open: (Path) -> Unit,
) {
    val p = LocalHome.current
    val zone = remember { TimeZone.currentSystemDefault() }
    val today = remember(look.now) { Instant.fromEpochMilliseconds(look.now).toLocalDateTime(zone).date }
    var year by remember { mutableIntStateOf(today.year) }
    var monthNum by remember { mutableIntStateOf(today.monthNumber) }
    val allFiles by produceState(emptyList<IosDocumentEntry>(), state.current, state.revision) {
        value = withContext(Dispatchers.Default) { collectRecursiveFiles(state.current) }
    }
    val filtered = remember(allFiles, state.kindFilter, look.dark) {
        allFiles.filter { e -> state.kindFilter == null || kindOf(e, HomeThumbs.cached(e, look.dark)) == state.kindFilter }
    }
    val view = state.view
    val counts = remember(filtered, view.timelineByCreated, zone) {
        filtered.filter { view.timelineMillis(it) > 0 }
            .groupingBy { Instant.fromEpochMilliseconds(view.timelineMillis(it)).toLocalDateTime(zone).date }
            .eachCount()
    }
    val byDay = remember(filtered, year, monthNum, view.timelineByCreated, zone) {
        filtered.filter { view.timelineMillis(it) > 0 }
            .groupBy { Instant.fromEpochMilliseconds(view.timelineMillis(it)).toLocalDateTime(zone).date }
            .filterKeys { it.year == year && it.monthNumber == monthNum }
            .entries.sortedByDescending { it.key }
    }
    val daysInMonth = remember(year, monthNum) {
        val start = LocalDate(year, monthNum, 1)
        val next = start.plus(1, DateTimeUnit.MONTH)
        start.daysUntil(next)
    }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val card = timelineCard(view.tileSize)
    val monthEnum = Month(monthNum)
    val canNext = year < today.year || (year == today.year && monthNum < today.monthNumber)

    fun shiftMonth(delta: Int) {
        val shifted = LocalDate(year, monthNum, 1).plus(delta, DateTimeUnit.MONTH)
        year = shifted.year
        monthNum = shifted.monthNumber
    }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize().pinchTileSize(state),
        contentPadding = PaddingValues(start = HomeSize.gutter, end = HomeSize.gutter, bottom = HomeSize.bottomClearance),
    ) {
        item(key = "chips") { chips() }
        item(key = "month") {
            Row(Modifier.fillMaxWidth().height(70.dp).padding(top = Space.s4, bottom = Space.s16), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.width(176.dp), verticalAlignment = Alignment.CenterVertically) {
                    HomeIconButton(XnotesIcons.prev, text("previous_month"), p.textDim) { shiftMonth(-1) }
                    Label(
                        if (year == today.year) HomeWords.month(monthEnum) else HomeWords.monthYear(monthEnum, year),
                        p.text, TextSize.title, Modifier.weight(1f), FontWeight.Medium,
                        align = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                    HomeIconButton(XnotesIcons.next, text("next_month"), p.textDim, enabled = canNext) { shiftMonth(1) }
                }
                Spacer(Modifier.width(Space.s16))
                Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Space.s4)) {
                    for (d in 1..daysInMonth) {
                        val date = LocalDate(year, monthNum, d)
                        val ahead = date > today
                        val n = counts[date] ?: 0
                        val cellShape = RoundedCornerShape(3.dp)
                        val fill = when {
                            ahead -> Color.Transparent
                            n == 0 -> p.surface
                            n <= 2 -> p.selectionBackground.copy(alpha = 0.22f)
                            n == 3 -> p.selectionBackground.copy(alpha = 0.50f)
                            else -> p.selectionBackground
                        }
                        Box(
                            Modifier.size(26.dp)
                                .then(if (date == today) Modifier.border(1.5.dp, p.text, cellShape) else Modifier)
                                .clip(cellShape).background(fill)
                                .then(if (ahead) Modifier.border(HomeSize.hairline, p.border, cellShape) else Modifier)
                                .clickable(enabled = n > 0, role = Role.Button) {
                                    val idx = byDay.indexOfFirst { it.key == date }
                                    if (idx >= 0) scope.launch { listState.animateScrollToItem(2 + idx) }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Label(
                                "$d",
                                when {
                                    ahead -> p.textDim
                                    n >= 4 -> p.selectionForeground
                                    else -> p.text
                                },
                                TextSize.caption,
                            )
                        }
                    }
                }
            }
        }
        if (byDay.isEmpty()) {
            item(key = "empty") {
                Box(Modifier.fillMaxWidth().heightIn(min = 180.dp), contentAlignment = Alignment.Center) {
                    Label(fmt(if (view.timelineByCreated) "nothing_created_in" else "nothing_saved_in", HomeWords.month(monthEnum)), p.textDim, TextSize.bodyLarge)
                }
            }
        } else {
            byDay.forEach { (date, files) ->
                item(key = date.toString()) {
                    TimelineDayRow(date, today, files, card, look, state, zone, clock24, open)
                }
            }
        }
    }
}

@Composable
private fun TimelineDayRow(
    date: LocalDate,
    today: LocalDate,
    files: List<IosDocumentEntry>,
    card: Dp,
    look: EntryLook,
    state: HomeState,
    zone: TimeZone,
    clock24: Boolean,
    open: (Path) -> Unit,
) {
    val p = LocalHome.current
    val yesterday = remember(today) { today.minus(1, DateTimeUnit.DAY) }
    Row(Modifier.fillMaxWidth().height(card + 68.dp)) {
        Column(Modifier.width(84.dp)) {
            Label("${date.dayOfMonth}", p.text, TextSize.display, weight = FontWeight.Medium)
            Spacer(Modifier.height(Space.s4))
            Label(HomeWords.shortWeekday(date.dayOfWeek), p.textDim, TextSize.label)
            val rel = when (date) {
                today -> HomeWords.today
                yesterday -> HomeWords.yesterday
                else -> null
            }
            if (rel != null) Label(rel, p.textDim, TextSize.label)
        }
        Box(Modifier.width(28.dp).fillMaxHeight()) {
            Box(Modifier.offset(x = 4.dp, y = 12.dp).width(HomeSize.hairline).fillMaxHeight().background(p.border))
            Box(Modifier.offset(y = 8.dp).size(9.dp).clip(CircleShape).background(p.selectionBackground))
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(Space.s16), modifier = Modifier.weight(1f)) {
            items(files.sortedByDescending { state.view.timelineMillis(it) }, key = { it.path.toString() }) { e ->
                TimelineFileCard(e, card, look, state, zone, clock24) { open(e.path) }
            }
        }
    }
}

@Composable
private fun TimelineFileCard(
    e: IosDocumentEntry,
    side: Dp,
    look: EntryLook,
    state: HomeState,
    zone: TimeZone,
    clock24: Boolean,
    open: () -> Unit,
) {
    val p = LocalHome.current
    val preview = rememberPreview(e, look.dark)
    val kind = kindOf(e, preview)
    val picked = e.path in state.selected
    val code = e.color?.takeIf { look.view.showColour }?.let { codeTint(it, look.dark) }
    val shape = RoundedCornerShape(HomeSize.tileCorner)
    val stamp = state.view.timelineMillis(e)
    val timeText = remember(stamp, clock24, zone) {
        if (stamp <= 0) "" else clockText(HomeWords, Instant.fromEpochMilliseconds(stamp).toLocalDateTime(zone).time, clock24)
    }
    val folderName = e.path.parent?.takeIf { it != state.current }?.let { if (it == state.root) text("app_name") else it.name }

    Column(
        Modifier.width(side).draggableEntry(e.path).pick(e, open).semantics(mergeDescendants = true) { selected = picked },
        verticalArrangement = Arrangement.spacedBy(Space.s6),
    ) {
        Box(Modifier.size(side).clip(shape).border(if (picked) 2.dp else HomeSize.hairline, if (picked) p.text else (code ?: p.border), shape)) {
            Thumb(preview, Modifier.fillMaxSize(), whole = false)
            if (picked) Box(Modifier.fillMaxSize().background(p.selectionBackground.copy(alpha = 0.3f)))
            if (look.view.showKind && (kind == EntryKind.PDF || kind == EntryKind.CANVAS)) {
                Box(Modifier.fillMaxSize().padding(Space.s6)) {
                    TimelineKindBadge(kindIcon(kind), if (kind == EntryKind.PDF) "PDF" else text("kind_canvas"), Modifier.align(Alignment.BottomStart))
                }
            }
            if (state.selecting) CheckRing(picked, Modifier.align(Alignment.TopStart).padding(Space.s6))
        }
        Column(verticalArrangement = Arrangement.spacedBy(Space.s2)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Label(shownName(e, state.prefs.showExtensions), p.text, TextSize.body, Modifier.weight(1f))
                if (!state.selecting) EntryMenuButton(e, p.textDim, 28.dp)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s4)) {
                if (timeText.isNotEmpty()) Label(timeText, p.textDim, TextSize.label)
                if (folderName != null) {
                    Icon(XnotesIcons.folder, p.textDim, 12.dp)
                    Label(folderName, p.textDim, TextSize.label)
                }
            }
        }
    }
}

@Composable
private fun TimelineKindBadge(icon: ImageVector, label: String, modifier: Modifier) {
    val p = LocalHome.current
    val shape = RoundedCornerShape(HomeSize.tileCorner)
    Row(
        modifier.height(22.dp).clip(shape).background(p.sheet.copy(alpha = if (p.sheet == Color.Black) 0.78f else 0.92f))
            .border(HomeSize.hairline, p.border, shape).padding(start = Space.s6, end = Space.s8),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.s4),
    ) {
        Icon(icon, p.textDim, 13.dp)
        Label(label, p.text, TextSize.caption, weight = FontWeight.Medium)
    }
}
