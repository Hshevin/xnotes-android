@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.xnotes.iosapp.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.uikit.LocalUIViewController
import androidx.compose.ui.unit.dp
import com.xnotes.core.util.DocumentKind
import com.xnotes.explorer.EntryGroup
import com.xnotes.explorer.EntryKind
import com.xnotes.explorer.ExplorerLayout
import com.xnotes.iosapp.ActiveDocuments
import com.xnotes.iosapp.importBatch
import com.xnotes.iosapp.importFixedPage
import com.xnotes.iosapp.importStem
import com.xnotes.iosapp.isMarkdown
import com.xnotes.iosapp.isWord
import com.xnotes.iosapp.store
import com.xnotes.iosapp.text
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.HomePalette
import com.xnotes.iosapp.ui.theme.HomeSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.kio.KFiles
import com.xnotes.storage.ios.IosDocumentEntry
import com.xnotes.storage.ios.iosDocumentEntry
import com.xnotes.storage.ios.listIosDocuments
import com.xnotes.storage.lite.LiteKind
import com.xnotes.storage.lite.LiteOpen
import com.xnotes.storage.lite.LiteRecovery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.Path
import kotlin.time.Clock

private sealed interface Listing {
    data object Loading : Listing
    data object Failed : Listing
    data class Ready(
        val entries: List<IosDocumentEntry>,
        val opened: Map<Path, Long>? = null,
        val flat: Boolean = false,
        val pinned: List<IosDocumentEntry> = emptyList(),
        /** What was opened lately and when, for Home's shelves; null while they are off. */
        val recents: List<Pair<IosDocumentEntry, Long>>? = null,
    ) : Listing
}

/** What the new-item dialog is making. */
internal enum class Naming(val title: String, val confirm: String, val placeholder: String) {
    NOTE("new_note", "create", "untitled"),
    CANVAS("new_canvas", "create", "untitled"),
    FOLDER("new_folder", "create", "folder_name"),
}

/**
 * The home screen after Android's: a floating sidebar (or its rail), and beside it the folder's files under a
 * header and chip row, with a round button for new things. [opener] shows a document, [restore] its unsaved
 * changes, and [created] takes a document just made; it answers false when the screen has moved on.
 */
@Composable
internal fun HomeScreen(
    state: HomeState,
    dark: Boolean,
    opener: HomeOpener,
    restore: (LiteRecovery) -> Unit,
    created: (LiteOpen.Opened) -> Boolean,
) {
    val p = HomePalette.forTheme(dark)
    val current = state.current
    val pane = state.pane
    val recents = state.recents
    val query = state.query?.trim()?.takeIf { it.isNotEmpty() }
    val color = state.colorFilter
    val scope = rememberCoroutineScope()
    LaunchedEffect(state, current) {
        if (current == state.root) return@LaunchedEffect
        val missing = withContext(Dispatchers.Default) {
            runCatching { KFiles.system.metadataOrNull(current)?.isDirectory != true }.getOrDefault(false)
        }
        if (missing && current == state.current && state.pane == HomePane.FILES) state.go(state.root)
    }
    val actions = remember(state) { HomeActions(state, scope) }
    LaunchedEffect(state.revision) { actions.reload() }
    val pins = actions.notePins
    val open = opener.open
    val listing by key(current, pane, query, color) {
        produceState<Listing>(Listing.Loading, state.revision, recents, pins, state.prefs.homeOpensTo) {
            if (query != null) delay(250)
            value = withContext(Dispatchers.Default) {
                runCatching {
                    when {
                        pane == HomePane.RECENT -> Listing.Ready(recentEntries(recents), recents.associate { it.path to it.opened }, flat = true)
                        query != null -> Listing.Ready(entriesAt(library.search(current, query)), flat = true)
                        color != null -> Listing.Ready(entriesAt(library.findByColor(color)), flat = true)
                        else -> Listing.Ready(listIosDocuments(current), pinned = if (current == state.root) entriesAt(pins) else emptyList(),
                            recents = if (current == state.root && state.prefs.homeOpensTo == "shelves") recentEntries(recents).zipOpened(recents) else null)
                    }
                }.getOrElse { Listing.Failed }
            }
        }
    }
    val recoveries by produceState(emptyList<LiteRecovery>(), state.revision) {
        value = withContext(Dispatchers.Default) { runCatching { store.pendingRecoveries() }.getOrDefault(emptyList()) }
    }
    val creator = remember { Creator() }
    DisposableEffect(creator) {
        onDispose {
            creator.disposed = true
            creator.picker.dispose()
            if (!creator.busy) creator.pending?.cleanUp()
        }
    }
    val sheet = remember { mutableStateOf<HomeSheet?>(null) }
    val drag = remember { HomeDragState() }
    var rootOriginInWindow by remember { mutableStateOf(Offset.Zero) }

    CompositionLocalProvider(
        LocalHome provides p, LocalCreator provides creator, LocalOnCreated provides created,
        LocalActions provides actions, LocalHomeState provides state, LocalSheet provides sheet, LocalDrag provides drag, LocalOpener provides opener,
    ) {
        BoxWithConstraints(
            Modifier.fillMaxSize().background(p.backdrop)
                .onGloballyPositioned { if (it.isAttached) rootOriginInWindow = it.positionInWindow() },
        ) {
            val columns = gridColumns(maxWidth, state.view.tileSize)
            Row(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                if (state.rail) HomeRail(state, recoveries.size) else HomeSidebar(state, recoveries.size)
                BoxWithConstraints(Modifier.weight(1f).fillMaxHeight()) {
                    val wide = maxWidth >= 720.dp
                    Column(Modifier.fillMaxSize()) {
                        if (state.pane != HomePane.AI) HomeHeader(state)
                        when (state.pane) {
                            HomePane.AI -> com.xnotes.iosapp.HomeAiPane(state, dark)
                            HomePane.ZOTERO -> ZoteroPane(state, open, created)
                            HomePane.RECOVERY -> RecoveryPane(state, recoveries, restore)
                            HomePane.TRASH -> TrashPane(state, wide)
                            HomePane.PREFERENCES -> PreferencesPane(state)
                            HomePane.ABOUT -> AboutPane(state)
                            HomePane.FILES, HomePane.RECENT -> Files(state, listing, dark, columns, wide, open)
                        }
                    }
                }
            }
            if (state.pane == HomePane.FILES && state.query == null && state.colorFilter == null && !state.selecting) {
                NewButton(state, Modifier.align(Alignment.BottomEnd).windowInsetsPadding(WindowInsets.safeDrawing))
            }
            DragGhostOverlay(rootOriginInWindow)
            Notice(state, Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.safeDrawing))
            CreateDialogs(state, current, dark)
            HomeSheets(state, dark)
        }
    }
}

@Composable
private fun Files(state: HomeState, listing: Listing, dark: Boolean, columns: Int, wide: Boolean, open: (Path) -> Unit) {
    val ready = listing as? Listing.Ready
    val now = remember(listing) { Clock.System.now().toEpochMilliseconds() }
    val clock = remember { clock24() }
    val view = state.view
    val kind = { e: IosDocumentEntry -> kindOf(e, if (e.isFolder) null else HomeThumbs.cached(e, dark)) }
    val opened = ready?.opened
    val names = LocalActions.current.colorNames
    val look = EntryLook(view, now, dark, clock, state.prefs.dateStyle, opened, state.root, ready?.flat == true)
    val flatView = state.pane == HomePane.RECENT || state.query != null || state.colorFilter != null

    if (!flatView && view.layout == ExplorerLayout.COLUMNS) {
        ColumnsBody(state, look, { ChipRow(state, null) }, open)
        return
    }
    if (!flatView && view.layout == ExplorerLayout.TIMELINE) {
        TimelineBody(state, look, clock, { ChipRow(state, null) }, open)
        return
    }

    val arranged = ready?.let {
        if (opened == null) arrange(it.entries, view, state.kindFilter, kind, now) { c -> names[c] }
        else Arranged(emptyList(), listOf(EntryGroup("all", "", it.entries.filter { e -> state.kindFilter == null || kind(e) == state.kindFilter })))
    }?.let { a ->
        val pinned = ready.pinned.filter { e -> state.kindFilter == null || kind(e) == state.kindFilter }
        if (pinned.isEmpty() || state.selecting || ready.recents != null) a else Arranged(a.folders, a.groups, pinned)
    }
    val sheet = LocalSheet.current
    val chips: @Composable () -> Unit = { ChipRow(state, arranged) }
    val pick = { e: IosDocumentEntry ->
        if (e.isFolder) state.go(e.path) else if (state.prefs.tapPreviews) sheet.value = HomeSheet.Preview(e) else open(e.path)
    }
    val recents = ready?.recents
    val shelves: (@Composable () -> Unit)? = if (recents == null || state.kindFilter != null) null else ({
        HomeShelves(Shelves(recents, ready.pinned), look, ready.entries.count { it.isFolder }, ready.entries.count { !it.isFolder }, pick)
    })
    when {
        listing == Listing.Loading -> EmptyPane(text("loading"), null)
        listing == Listing.Failed -> EmptyPane(text("list_failed"), null)
        ready!!.entries.isEmpty() && opened != null -> Column(Modifier.padding(horizontal = HomeSize.gutter)) {
            chips()
            EmptyPane(text("recent_empty"), EmptyArt.RECENT)
        }
        ready.entries.isEmpty() && state.query != null -> Column(Modifier.padding(horizontal = HomeSize.gutter)) {
            chips()
            val q = state.query.orEmpty().trim()
            if (q.isEmpty()) EmptyPane(text("search_notes"), EmptyArt.SEARCH) else EmptyPane(fmt("no_notes_match", q), EmptyArt.SEARCH)
        }
        ready.entries.isEmpty() && state.colorFilter != null -> Column(Modifier.padding(horizontal = HomeSize.gutter)) {
            chips()
            EmptyPane(text("nothing_this_colour"), EmptyArt.SEARCH)
        }
        ready.entries.isEmpty() && shelves == null -> Column(Modifier.padding(horizontal = HomeSize.gutter)) {
            chips()
            EmptyPane(text("folder_empty"), EmptyArt.PAGES) { CreateActions(state) }
        }
        arranged!!.isEmpty && shelves == null -> Column(Modifier.padding(horizontal = HomeSize.gutter)) {
            chips()
            EmptyPane(
                text(
                    when (state.kindFilter) {
                        null, EntryKind.SPLIT -> "nothing_to_show"
                        EntryKind.PDF -> "no_pdf_notes_here"
                        EntryKind.FOLDER -> "kind_no_folders"
                        EntryKind.NOTE -> "kind_no_notes"
                        EntryKind.CANVAS -> "kind_no_canvases"
                        EntryKind.MIND_MAP -> "map_no_documents"
                    }
                ),
                EmptyArt.SEARCH,
            )
        }
        view.layout == ExplorerLayout.LIST -> ListBody(arranged, look, state, wide, chips, shelves, pick)
        view.layout == ExplorerLayout.GALLERY -> GalleryBody(arranged, look, state, chips, shelves, pick)
        else -> GridBody(arranged, look, state, columns, chips, shelves, pick)
    }
}

private class Create(val icon: androidx.compose.ui.graphics.vector.ImageVector, val menu: String, val naming: Naming?)

private val creates = listOf(
    Create(XnotesIcons.edit, "new_note_menu", Naming.NOTE),
    Create(XnotesIcons.canvas, "new_canvas_menu", Naming.CANVAS),
    Create(XnotesIcons.importDoc, "import_files", null),
    Create(XnotesIcons.newFolder, "new_folder_menu", Naming.FOLDER),
)

internal class PickedFiles(val folder: Path, val copies: List<Path>) {
    fun cleanUp() = copies.forEach { file -> runCatching { KFiles.system.delete(file) } }
}

internal class Creator {
    val picker = FilePicker()
    var naming by mutableStateOf<Naming?>(null)
    var pending by mutableStateOf<PickedFiles?>(null)
    var disposed = false
    var error by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)
}

internal val LocalCreator = staticCompositionLocalOf { Creator() }

@Composable
private fun RowScope.CreateActions(state: HomeState) {
    val creator = LocalCreator.current
    val controller = LocalUIViewController.current
    val importer = rememberImporter(state)
    creates.filter { it.naming != Naming.FOLDER }.forEach { c ->
        PrimaryButton(c.icon, text(c.menu)) {
            if (c.naming == null) { if (!creator.busy) creator.picker.pickPages(controller, done = importer) } else { creator.error = null; creator.naming = c.naming }
        }
    }
}

@Composable
private fun rememberImporter(state: HomeState): (List<Path>) -> Unit {
    val creator = LocalCreator.current
    val folder = state.current
    return { paths ->
        if (paths.isNotEmpty()) {
            val picked = PickedFiles(folder, paths)
            if (creator.disposed || creator.busy || creator.pending != null) picked.cleanUp()
            else {
                creator.error = null
                creator.naming = null
                creator.pending = picked
            }
        }
    }
}

private val LocalOnCreated = staticCompositionLocalOf<(LiteOpen.Opened) -> Boolean> { { false } }

private fun entriesAt(paths: List<Path>): List<IosDocumentEntry> {
    val folders = HashMap<Path, Map<Path, IosDocumentEntry>>()
    return paths.mapNotNull { path ->
        val dir = path.parent ?: return@mapNotNull null
        folders.getOrPut(dir) { runCatching { listIosDocuments(dir) }.getOrDefault(emptyList()).associateBy { it.path } }[path]
    }
}

private fun List<IosDocumentEntry>.zipOpened(recents: List<RecentDoc>): List<Pair<IosDocumentEntry, Long>> {
    val at = recents.associate { it.path to it.opened }
    return map { it to (at[it.path] ?: 0L) }
}

private fun recentEntries(recents: List<RecentDoc>): List<IosDocumentEntry> = recents.mapNotNull { r ->
    val entry = iosDocumentEntry(r.path)?.takeIf { !it.isFolder && it.kind != DocumentKind.MIND_MAP } ?: return@mapNotNull null
    entry.copy(color = r.path.parent?.let { runCatching { library.colors(it)[r.path.name] }.getOrNull() })
}

@Composable
private fun NewButton(state: HomeState, modifier: Modifier) {
    val p = LocalHome.current
    val creator = LocalCreator.current
    var menu by remember { mutableStateOf(false) }
    val controller = LocalUIViewController.current
    val importer = rememberImporter(state)
    Box(modifier.padding(HomeSize.fabMargin)) {
        Box(
            Modifier.size(HomeSize.fab).shadow(6.dp, CircleShape).clip(CircleShape).background(p.selectionBackground)
                .clickable(enabled = !creator.busy, role = Role.Button) { menu = true }
                .semantics { contentDescription = text("create_new") },
            contentAlignment = Alignment.Center,
        ) { Icon(XnotesIcons.edit, p.selectionForeground, 24.dp) }
        if (menu) HomeMenu({ menu = false }, above = true) {
            creates.forEach { c ->
                MenuRow(text(c.menu), c.icon, height = HomeSize.menuRow) {
                    menu = false
                    if (c.naming == null) { if (!creator.busy) creator.picker.pickPages(controller, done = importer) } else { creator.error = null; creator.naming = c.naming }
                }
            }
        }
    }
}

@Composable
private fun CreateDialogs(state: HomeState, folder: Path, dark: Boolean) {
    val creator = LocalCreator.current
    val created = LocalOnCreated.current
    val scope = rememberCoroutineScope()
    val picked = creator.pending
    if (picked != null) {
        key(picked) {
            val source = picked.copies.singleOrNull()
            if (source == null) BatchImport(state, creator, picked)
            else if (creator.busy) ImportDialog(text("import_title"), listOf(source.name))
            else NameDialog(
                title = text(if (source.isWord()) "import_word" else if (source.isMarkdown()) "import_markdown" else "import_pdf"),
                initial = source.importStem(),
                confirm = text("import_title"),
                placeholder = text("note_name_hint"),
                allowEmpty = false,
                error = creator.error,
                onConfirm = { name ->
                    if (creator.busy) return@NameDialog
                    if (name.isBlank() || name.startsWith('.') || name.any { it == '/' || it == '\\' || it.isISOControl() }) {
                        creator.error = text("err_rename")
                        return@NameDialog
                    }
                    creator.error = null
                    creator.busy = true
                    scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                        var owned: LiteOpen.Opened? = null
                        try {
                            withContext(Dispatchers.Default) { owned = store.importFixedPage(picked.folder, name, source) }
                            val opened = owned
                            if (opened == null) state.say(text(if (source.isWord()) "import_word_failed" else if (source.isMarkdown()) "import_markdown_failed" else "import_pdf_failed"))
                            else {
                                state.revision++
                                ActiveDocuments.notifyChange()
                                if (created(opened)) owned = null
                            }
                        } finally {
                            if (owned != null) ActiveDocuments.notifyChange()
                            owned?.session?.close()
                            picked.cleanUp()
                            creator.pending = null
                            creator.busy = false
                        }
                    }
                },
                onDismiss = {
                    if (!creator.busy) {
                        creator.pending = null
                        creator.error = null
                        picked.cleanUp()
                    }
                },
            )
        }
        return
    }
    val naming = creator.naming ?: return
    if (naming == Naming.NOTE) {
        NewNoteDialog(
            state = state,
            dark = dark,
            error = creator.error,
            busy = creator.busy,
            onCreate = { stem, setup ->
                if (creator.busy) return@NewNoteDialog
                creator.busy = true
                scope.launch {
                    var owned: LiteOpen.Opened? = null
                    try {
                        owned = withContext(Dispatchers.Default) {
                            runCatching { store.create(folder, stem.ifBlank { nextNoteName(folder) }, setup) }.getOrNull()
                        } as? LiteOpen.Opened
                        val made = owned
                        if (made == null) creator.error = text("create_failed")
                        else { creator.naming = null; state.revision++; if (created(made)) owned = null }
                    } finally {
                        owned?.session?.close()
                        creator.busy = false
                    }
                }
            },
            onClose = { if (!creator.busy) creator.naming = null },
        )
        return
    }
    NameDialog(
        text(naming.title), "", text(naming.confirm), if (naming == Naming.CANVAS) suggestedNoteName(folder) else text(naming.placeholder), allowEmpty = naming != Naming.FOLDER, creator.error,
        onConfirm = { name ->
            if (creator.busy) return@NameDialog
            if (naming == Naming.FOLDER) {
                creator.busy = true
                scope.launch {
                    try {
                        val made = withContext(Dispatchers.Default) {
                            runCatching {
                                require(name.isNotEmpty() && '/' !in name && !name.startsWith('.'))
                                KFiles.system.createDirectory(folder / name, mustCreate = true)
                            }.isSuccess
                        }
                        if (made) { creator.naming = null; state.revision++; ActiveDocuments.notifyChange() }
                        else creator.error = text("err_create_folder")
                    } finally { creator.busy = false }
                }
                return@NameDialog
            }
            creator.busy = true
            scope.launch {
                var owned: LiteOpen.Opened? = null
                try {
                    owned = withContext(Dispatchers.Default) { store.create(folder, name.ifBlank { nextNoteName(folder) }, LiteKind.CANVAS, state.prefs.newCanvas) } as? LiteOpen.Opened
                    val made = owned
                    if (made == null) creator.error = text("create_failed")
                    else { creator.naming = null; state.revision++; if (created(made)) owned = null }
                } finally { owned?.session?.close(); creator.busy = false }
            }
        },
        onDismiss = { if (!creator.busy) creator.naming = null },
    )
}

@Composable
private fun RecoveryPane(state: HomeState, recoveries: List<LiteRecovery>, restore: (LiteRecovery) -> Unit) {
    val p = LocalHome.current
    if (recoveries.isEmpty()) { EmptyPane(text("recovery_empty"), EmptyArt.RECENT); return }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = HomeSize.gutter, end = HomeSize.gutter, top = Space.s8, bottom = HomeSize.bottomClearance),
    ) {
        items(recoveries, key = { it.record.toString() }) { r ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = HomeSize.listRow).padding(horizontal = Space.s8),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s8),
            ) {
                Box(Modifier.size(HomeSize.listThumb).clip(RoundedCornerShape(HomeSize.chipCorner)).background(p.surface), contentAlignment = Alignment.Center) {
                    Icon(XnotesIcons.restore, p.textDim, 20.dp)
                }
                Column(Modifier.weight(1f).padding(start = Space.s8)) {
                    Label(shownName(r.original, state.prefs.showExtensions), p.text, TextSize.bodyLarge)
                    Label(text("recovery_unsaved"), p.textDim, TextSize.label)
                }
                HomeChip(text("discard"), false) {
                    if (runCatching { store.discard(r) }.isFailure) state.say(text("discard_failed"))
                    state.revision++
                }
                HomeChip(text("restore"), true) { restore(r) }
            }
            Box(Modifier.fillMaxWidth().height(HomeSize.hairline).background(p.border))
        }
    }
}

@Composable
private fun Notice(state: HomeState, modifier: Modifier) {
    val p = LocalHome.current
    val notice = state.notice ?: return
    LaunchedEffect(notice) { delay(if (notice.action != null) 10_000 else 4_000); if (state.notice === notice) state.notice = null }
    val shape = RoundedCornerShape(HomeSize.tileCorner)
    Row(
        modifier.padding(bottom = HomeSize.fabMargin).widthIn(max = 560.dp).clip(shape).background(p.selectionBackground)
            .semantics { liveRegion = LiveRegionMode.Polite }.padding(start = Space.s20, end = if (notice.action != null) Space.s8 else Space.s20),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Label(notice.text, p.selectionForeground, TextSize.bodyLarge, Modifier.padding(vertical = Space.s12).weight(1f, fill = false), FontWeight.Medium, lines = 3)
        if (notice.action != null) {
            Spacer(Modifier.width(Space.s12))
            Box(
                Modifier.heightIn(min = MinTouchTarget).clip(RoundedCornerShape(HomeSize.rowCorner))
                    .clickable(role = Role.Button) { state.notice = null; notice.run?.invoke() }.padding(horizontal = Space.s12),
                contentAlignment = Alignment.Center,
            ) { Label(notice.action, p.selectionForeground, TextSize.bodyLarge, weight = FontWeight.Bold) }
        }
    }
}

@Composable
private fun BatchImport(state: HomeState, creator: Creator, picked: PickedFiles) {
    var index by remember { mutableIntStateOf(0) }
    var stop by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<com.xnotes.iosapp.ImportResult?>(null) }
    val files = picked.copies
    LaunchedEffect(picked) {
        creator.busy = true
        try {
            result = withContext(Dispatchers.Default) {
                store.importBatch(picked.folder, files) { current, _ ->
                    withContext(Dispatchers.Main) {
                        if (!stop) index = current
                        !stop
                    }
                }
            }
        } finally {
            picked.cleanUp()
            creator.busy = false
            state.revision++
            ActiveDocuments.notifyChange()
        }
    }
    val finished = result
    if (finished == null) {
        ImportDialog(fmt("import_count", index + 1, files.size), listOf(files[index].name)) {
            if (index < files.lastIndex) DialogButton(text("import_stop"), false, !stop) { stop = true }
        }
    } else {
        val rows = buildList {
            if (finished.skipped > 0) add(fmt("import_skipped", finished.skipped))
            if (finished.failed.isNotEmpty()) {
                add(text("import_failures"))
                addAll(finished.failed)
            }
        }
        ImportDialog(fmt("import_summary", finished.imported, files.size), rows, { creator.pending = null }) {
            DialogButton(text("close"), true, true) { creator.pending = null }
        }
    }
}

@Composable
private fun ImportDialog(
    title: String, lines: List<String>, dismiss: () -> Unit = {}, action: (@Composable () -> Unit)? = null,
) {
    val p = LocalHome.current
    androidx.compose.ui.window.Dialog(onDismissRequest = dismiss) {
        Column(
            Modifier.width(HomeSize.dialogWidth).clip(RoundedCornerShape(HomeSize.sheetCorner))
                .background(p.sheet).border(HomeSize.hairline, p.border, RoundedCornerShape(HomeSize.sheetCorner)).padding(Space.s24),
            verticalArrangement = Arrangement.spacedBy(Space.s16),
        ) {
            Label(title, p.text, TextSize.heading, weight = FontWeight.Medium, lines = 2)
            if (lines.isNotEmpty()) LazyColumn(Modifier.heightIn(max = HomeSize.dialogWidth).weight(1f, fill = false)) {
                items(lines) { Label(it, p.text, TextSize.bodyLarge, Modifier.padding(vertical = Space.s4), lines = 4) }
            }
            if (action != null) Box(Modifier.align(Alignment.End)) { action() }
        }
    }
}
