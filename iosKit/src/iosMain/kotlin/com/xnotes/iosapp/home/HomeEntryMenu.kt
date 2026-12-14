package com.xnotes.iosapp.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.uikit.LocalUIViewController
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.xnotes.core.model.Rgba
import com.xnotes.core.util.DocumentKind
import com.xnotes.iosapp.ActiveDocuments
import com.xnotes.iosapp.text
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.HomeSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.iosapp.ui.theme.uiShape
import com.xnotes.storage.ios.IosDocumentEntry
import com.xnotes.storage.ios.listIosDocuments
import com.xnotes.storage.library.TrashItem
import kotlin.concurrent.Volatile
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.Path

internal val LocalActions = staticCompositionLocalOf<HomeActions> { error("No home actions") }
internal val LocalHomeState = staticCompositionLocalOf<HomeState> { error("No home state") }

/** What the home screen is asking about through a sheet: a name, a folder to move into, a colour's name, PDF export, or permanent deletion. */
internal sealed interface HomeSheet {
    class Rename(val item: Path) : HomeSheet
    class MoveTo(val items: List<Path>) : HomeSheet
    class NameColor(val color: Rgba) : HomeSheet
    data object EmptyTrash : HomeSheet
    class DeleteForever(val item: TrashItem) : HomeSheet
    class DeleteDirect(val items: List<Path>) : HomeSheet
    class ExportPdf(val item: Path) : HomeSheet
    class ExportPdfs(val items: List<Path>) : HomeSheet
    class Preview(val item: IosDocumentEntry) : HomeSheet
    class Merge(val items: List<Path>) : HomeSheet
}

internal val LocalSheet = staticCompositionLocalOf<MutableState<HomeSheet?>> { error("No sheet") }

/** A colour code drawn on the explorer: as stored in the dark theme, deepened in the light one, as Android does. */
internal fun codeTint(c: Rgba, dark: Boolean): Color {
    if (dark) return Color(c.r, c.g, c.b)
    val lum = (0.299 * c.r + 0.587 * c.g + 0.114 * c.b) / 255.0
    val k = if (lum <= 0.35) 1.0 else 0.35 / lum
    return Color((c.r * k).toInt().coerceIn(0, 255), (c.g * k).toInt().coerceIn(0, 255), (c.b * k).toInt().coerceIn(0, 255))
}

/** Android's swatch grid: thirteen hues from pale tint to near-black, then a row of greys. */
internal object SwatchGrid {
    private val hues = (0 until 13).map { it * 360.0 / 13.0 }
    private val shades = listOf(
        0.18 to 1.0, 0.34 to 1.0, 0.52 to 1.0, 0.72 to 1.0, 0.88 to 1.0, 1.0 to 1.0,
        1.0 to 0.86, 1.0 to 0.72, 1.0 to 0.58, 1.0 to 0.44, 1.0 to 0.30, 1.0 to 0.18,
    )
    val rows: List<List<Rgba>> = shades.map { (s, v) -> hues.map { hsv(it, s, v) } } +
        listOf((0..12).map { i -> ((1.0 - i / 12.0) * 255).roundToInt().let { g -> Rgba(g, g, g) } })

    private fun hsv(h: Double, s: Double, v: Double): Rgba {
        val c = v * s
        val x = c * (1 - kotlin.math.abs((h / 60.0) % 2 - 1))
        val m = v - c
        val (r, g, b) = when {
            h < 60 -> Triple(c, x, 0.0); h < 120 -> Triple(x, c, 0.0); h < 180 -> Triple(0.0, c, x)
            h < 240 -> Triple(0.0, x, c); h < 300 -> Triple(x, 0.0, c); else -> Triple(c, 0.0, x)
        }
        fun ch(v0: Double) = ((v0 + m) * 255).toInt().coerceIn(0, 255)
        return Rgba(ch(r), ch(g), ch(b))
    }
}

/** The ⋮ on a tile or row and the menu it opens: Android's entry menu. */
@Composable
internal fun EntryMenuButton(e: IosDocumentEntry, tint: Color, width: androidx.compose.ui.unit.Dp = 32.dp) {
    var open by remember { mutableStateOf(false) }
    val state = LocalHomeState.current
    Box {
        Box(
            Modifier.size(width, 40.dp).clip(uiShape(HomeSize.rowCorner)).clickable(role = Role.Button) { open = true }
                .semantics { contentDescription = fmt("more_for", shownName(e, state.prefs.showExtensions)) },
            contentAlignment = Alignment.Center,
        ) {
            Icon(XnotesIcons.more, tint, 17.dp)
        }
        if (open) EntryMenu(e) { open = false }
    }
}

@Composable
private fun EntryMenu(e: IosDocumentEntry, dismiss: () -> Unit) {
    val state = LocalHomeState.current
    val actions = LocalActions.current
    val sheet = LocalSheet.current
    val controller = LocalUIViewController.current
    var colors by remember { mutableStateOf(false) }
    val notePinned = !e.isFolder && e.path in actions.notePins
    val canExportPdf = !e.isFolder && (e.kind == DocumentKind.NOTE || e.kind == DocumentKind.CANVAS)
    val trashOff = state.prefs.trashDays == 0
    HomeMenu(dismiss, width = if (colors) HomeSize.colorMenuWidth else HomeSize.menuWidth) {
        if (colors) {
            MenuRow(text("colour_code"), XnotesIcons.prev) { colors = false }
            ColorCodeChoices { c -> dismiss(); actions.color(listOf(e.path), c) }
            return@HomeMenu
        }
        if (!e.isFolder) MenuRow(text("preview"), XnotesIcons.eye) { dismiss(); sheet.value = HomeSheet.Preview(e) }
        MenuRow(text("rename"), XnotesIcons.edit) { dismiss(); sheet.value = HomeSheet.Rename(e.path) }
        MenuRow(text("move_to_folder_ellipsis"), XnotesIcons.moveToFolder) { dismiss(); sheet.value = HomeSheet.MoveTo(listOf(e.path)) }
        MenuRow(text("copy"), XnotesIcons.copy) { dismiss(); actions.copy(listOf(e.path), cut = false) }
        MenuRow(text("cut"), XnotesIcons.cut) { dismiss(); actions.copy(listOf(e.path), cut = true) }
        MenuRow(text("colour_code"), XnotesIcons.palette, trailing = XnotesIcons.next) { colors = true }
        e.color?.let { c -> MenuRow(text("name_colour_ellipsis"), XnotesIcons.text) { dismiss(); sheet.value = HomeSheet.NameColor(c) } }
        if (e.isFolder) {
            val pinned = e.path in state.pinnedFolders
            MenuRow(text(if (pinned) "unpin_from_sidebar" else "pin_to_sidebar"), XnotesIcons.pin) { dismiss(); state.togglePinned(e.path) }
        } else {
            MenuRow(text(if (notePinned) "unpin_from_top" else "pin_to_top"), XnotesIcons.pin) { dismiss(); actions.setNotePinned(e.path, !notePinned) }
            if (canExportPdf) {
                MenuRow(text("export_pdf"), XnotesIcons.pdfFile) { dismiss(); sheet.value = HomeSheet.ExportPdf(e.path) }
            }
            MenuRow(text("share"), XnotesIcons.share) { dismiss(); IosShare.shareFiles(controller, listOf(e.path)) }
            MenuRow(text("save_copy_ellipsis"), XnotesIcons.save) { dismiss(); IosShare.saveFiles(controller, listOf(e.path)) }
        }
        MenuRow(text(if (trashOff) "delete_permanently" else "move_to_trash"), XnotesIcons.trash) {
            dismiss()
            if (trashOff) sheet.value = HomeSheet.DeleteDirect(listOf(e.path))
            else actions.trash(listOf(e.path))
        }
    }
}

/** No colour, then Android's swatch grid: thirteen hues in five shades, and a row of greys. */
@Composable
internal fun ColorCodeChoices(pick: (Rgba?) -> Unit) {
    val p = LocalHome.current
    MenuRow(text("none"), null) { pick(null) }
    Column(Modifier.padding(horizontal = Space.s12 + HomeSize.rowInset, vertical = Space.s4), verticalArrangement = Arrangement.spacedBy(Space.s2)) {
        SwatchGrid.rows.forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s2)) {
                row.forEach { c ->
                    Box(
                        Modifier.size(18.dp).clip(RoundedCornerShape(2.dp)).background(Color(c.r, c.g, c.b))
                            .border(0.5.dp, p.border, RoundedCornerShape(2.dp)).clickable(role = Role.Button) { pick(c) }
                    )
                }
            }
        }
    }
}

/** The bar over the files while items are picked: how many, select all, and what to do with them. */
@Composable
internal fun SelectionBar(all: List<Path>) {
    val p = LocalHome.current
    val state = LocalHomeState.current
    val actions = LocalActions.current
    val sheet = LocalSheet.current
    val controller = LocalUIViewController.current
    val picked = state.selected.toList()
    var colors by remember { mutableStateOf(false) }
    val trashOff = state.prefs.trashDays == 0
    val onlyFiles = picked.all { DocumentKind.ofName(it.name) != null }
    val openable = picked.all { DocumentKind.ofName(it.name).let { k -> k == DocumentKind.NOTE || k == DocumentKind.CANVAS } }
    Row(Modifier.fillMaxWidth().height(HomeSize.chipRow).padding(top = Space.s8), verticalAlignment = Alignment.CenterVertically) {
        HomeIconButton(XnotesIcons.close, text("clear_selection")) { state.selected = emptySet() }
        Label(fmt("n_selected", picked.size), p.text, TextSize.bodyLarge, Modifier.padding(horizontal = Space.s8), FontWeight.Medium)
        if (picked.size < all.size) HomeChip(text("select_all"), false) { state.selected = all.toSet() }
        Spacer(Modifier.weight(1f))
        if (onlyFiles) {
            HomeIconButton(XnotesIcons.share, text("share")) {
                state.selected = emptySet()
                IosShare.shareFiles(controller, picked)
            }
        }
        val opener = LocalOpener.current
        val enter = fadeIn(tween(180)) + expandHorizontally(tween(180), expandFrom = Alignment.End)
        val exit = fadeOut(tween(120)) + shrinkHorizontally(tween(180), shrinkTowards = Alignment.End)
        val canSplit = openable && picked.size == 2 && opener.pair != null
        val canTabs = openable && picked.size >= 2 && opener.tabs != null
        AnimatedVisibility(visible = canSplit, enter = enter, exit = exit) {
            HomeIconButton(XnotesIcons.split, text("open_side_by_side")) {
                if (canSplit) {
                    val first = picked[0]
                    val second = picked[1]
                    state.selected = emptySet()
                    opener.pair?.invoke(first, second)
                }
            }
        }
        AnimatedVisibility(visible = canTabs, enter = enter, exit = exit) {
            HomeIconButton(XnotesIcons.tabs, text("open_in_tabs")) {
                if (canTabs) {
                    state.selected = emptySet()
                    opener.tabs?.invoke(picked)
                }
            }
        }
        if (picked.size >= 2 && picked.all { DocumentKind.ofName(it.name) == DocumentKind.NOTE }) {
            HomeIconButton(XnotesIcons.layers, text("merge_ellipsis")) { sheet.value = HomeSheet.Merge(picked) }
        }
        if (picked.any { DocumentKind.ofName(it.name) in listOf(DocumentKind.NOTE, DocumentKind.CANVAS, null) }) {
            HomeIconButton(XnotesIcons.pdfFile, text("export_pdf")) {
                val only = picked.singleOrNull()?.takeIf { DocumentKind.ofName(it.name) != null }
                sheet.value = if (only != null) HomeSheet.ExportPdf(only) else HomeSheet.ExportPdfs(picked)
            }
        }
        if (onlyFiles) HomeIconButton(XnotesIcons.save, text("save_copy_ellipsis")) { state.selected = emptySet(); IosShare.saveFiles(controller, picked) }
        HomeIconButton(XnotesIcons.moveToFolder, text("move_to_folder_ellipsis")) { sheet.value = HomeSheet.MoveTo(picked) }
        HomeIconButton(XnotesIcons.copy, text("copy")) { actions.copy(picked, cut = false) }
        HomeIconButton(XnotesIcons.cut, text("cut")) { actions.copy(picked, cut = true) }
        Box {
            HomeIconButton(XnotesIcons.palette, text("colour_code")) { colors = true }
            if (colors) HomeMenu({ colors = false }, width = HomeSize.colorMenuWidth) { ColorCodeChoices { c -> colors = false; actions.color(picked, c) } }
        }
        HomeIconButton(XnotesIcons.trash, text(if (trashOff) "delete_permanently" else "move_to_trash")) {
            if (trashOff) sheet.value = HomeSheet.DeleteDirect(picked)
            else actions.trash(picked)
        }
    }
}

/** The ring a tile or row shows in select mode, filled with a check once picked. */
@Composable
internal fun CheckRing(on: Boolean, modifier: Modifier = Modifier) {
    val p = LocalHome.current
    Box(
        modifier.size(24.dp).clip(CircleShape).background(if (on) p.selectionBackground else p.sheet.copy(alpha = 0.9f))
            .border(1.5.dp, if (on) p.selectionBackground else p.outline, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (on) Icon(XnotesIcons.check, p.selectionForeground, 16.dp)
    }
}

@Composable
internal fun RenameDialog(item: Path, dismiss: () -> Unit, rename: (String, (String?) -> Unit) -> Unit) = key(item) {
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val shown = DocumentKind.stripSuffix(item.name)
    NameDialog(text("rename"), shown, text("rename"), null, allowEmpty = false, error,
        onConfirm = { name ->
            if (!saving) {
                val full = name + item.name.removePrefix(shown)
                if (full == item.name) dismiss()
                else {
                    saving = true
                    rename(full) { problem ->
                        saving = false
                        if (problem == null) dismiss() else error = problem
                    }
                }
            }
        },
        onDismiss = { if (!saving) dismiss() },
    )
}

/** The sheets the explorer opens: rename, move to a folder, name a colour, PDF export, empty Trash, or delete permanently. */
@Composable
internal fun HomeSheets(state: HomeState, dark: Boolean) {
    val sheet = LocalSheet.current
    val actions = LocalActions.current
    val controller = LocalUIViewController.current
    val opener = LocalOpener.current
    when (val s = sheet.value) {
        null -> Unit
        is HomeSheet.Rename -> RenameDialog(s.item, { sheet.value = null }) { full, done ->
            actions.rename(s.item, full, done)
        }
        is HomeSheet.NameColor -> NameDialog(
            text("name_this_colour"), actions.colorNames[s.color].orEmpty(), text("save"), null, allowEmpty = true, null,
            onConfirm = { name -> sheet.value = null; actions.nameColor(s.color, name.ifBlank { null }) },
            onDismiss = { sheet.value = null },
        )
        is HomeSheet.MoveTo -> MoveDialog(state, s.items, onMove = { target -> sheet.value = null; actions.moveInto(s.items, target) }) { sheet.value = null }
        HomeSheet.EmptyTrash -> ConfirmDialog(
            text("empty_trash_confirm"), text("empty_trash_body"), text("empty_trash"),
            onConfirm = { sheet.value = null; actions.emptyTrash() },
        ) { sheet.value = null }
        is HomeSheet.DeleteForever -> ConfirmDialog(
            text("delete_permanently_confirm"),
            fmt("delete_permanently_body", shownName(s.item.path, state.prefs.showExtensions)),
            text("delete"),
            onConfirm = { sheet.value = null; actions.deleteForever(s.item) },
        ) { sheet.value = null }
        is HomeSheet.DeleteDirect -> {
            val body = if (s.items.size == 1) fmt("delete_permanently_body", shownName(s.items.first(), state.prefs.showExtensions))
            else fmt("delete_permanently_body", fmt("n_selected", s.items.size))
            ConfirmDialog(
                text("delete_permanently_confirm"), body, text("delete"),
                onConfirm = { sheet.value = null; actions.deleteDirect(s.items) },
            ) { sheet.value = null }
        }
        is HomeSheet.Preview -> FilePreviewDialog(s.item, dark) { if (sheet.value === s) sheet.value = null }
        is HomeSheet.Merge -> MergeDialog(s.items, done = { result ->
            sheet.value = null
            when (result) {
                is NoteMerge.Result.Made -> {
                    state.selected = emptySet()
                    state.revision++
                    ActiveDocuments.notifyChange()
                    state.say(fmt("merged_into", shownName(result.path, state.prefs.showExtensions)), text("open_doc")) { opener.open(result.path) }
                }
                is NoteMerge.Result.Failed -> state.say(text(when (result.reason) {
                    NoteMerge.Reason.PENDING_RECOVERY -> "err_pending_recovery"
                    NoteMerge.Reason.BUSY -> "file_busy"
                    else -> "err_merge_notes"
                }))
                NoteMerge.Result.Cancelled -> Unit
            }
        }) { sheet.value = null }
        is HomeSheet.ExportPdf -> ExportPdfDialog(
            dark = dark,
            source = s.item,
            onFinished = { out ->
                sheet.value = null
                if (out != null) IosShare.shareFiles(controller, listOf(out))
                else state.say(text("export_pdf_failed"))
            },
            onCancel = { sheet.value = null },
        )
        is HomeSheet.ExportPdfs -> {
            var progress by remember(s) { mutableStateOf<Triple<Int, Int, String>?>(null) }
            val flag = remember(s) { CancelFlag() }
            LaunchedEffect(s) {
                val result = PdfBatch.export(s.items, dark, { done, total, name -> progress = Triple(done, total, name) }) { flag.cancelled }
                if (flag.cancelled) return@LaunchedEffect
                sheet.value = null
                val file = result.file
                if (file != null) {
                    state.selected = emptySet()
                    IosShare.shareFiles(controller, listOf(file))
                }
                if (result.found == 0) state.say(text("export_pdfs_none"))
                else if (file == null) state.say(text("export_pdf_failed"))
                else if (result.written < result.found) state.say(fmt("export_pdfs_partly", result.written, result.found - result.written))
            }
            ExportProgress(progress?.let { DocumentKind.stripSuffix(it.third) }, progress?.first ?: 0, progress?.second ?: 0) { flag.cancelled = true; sheet.value = null }
        }
    }
}

private class CancelFlag {
    @Volatile
    var cancelled: Boolean = false
}

@Composable
private fun ExportPdfDialog(source: Path, dark: Boolean, onFinished: (Path?) -> Unit, onCancel: () -> Unit) {
    var done by remember(source) { mutableIntStateOf(0) }
    var total by remember(source) { mutableIntStateOf(0) }
    val flag = remember(source) { CancelFlag() }
    LaunchedEffect(source) {
        val exported = IosShare.exportPdfToTemp(
            dark = dark,
            source = source,
            onProgress = { d, t -> done = d; total = t },
            isCancelled = { flag.cancelled },
        )
        if (!flag.cancelled) onFinished(exported)
    }
    ExportProgress(if (total > 0) null else shownName(source), done, total) { flag.cancelled = true; onCancel() }
}

@Composable
private fun ExportProgress(name: String?, done: Int, total: Int, cancel: () -> Unit) {
    val p = LocalHome.current
    val shape = uiShape(HomeSize.sheetCorner)
    Dialog(onDismissRequest = cancel) {
        Column(Modifier.width(HomeSize.dialogWidth).clip(shape).background(p.sheet).border(HomeSize.hairline, p.border, shape).padding(Space.s24)) {
            Label(text("exporting_pdf"), p.text, TextSize.heading, Modifier.semantics { heading() }, FontWeight.Medium)
            Spacer(Modifier.height(Space.s12))
            val detail = listOfNotNull("$done / $total".takeIf { total > 0 }, name).joinToString(" · ")
            Label(detail, p.textDim, TextSize.bodyLarge)
            if (total > 0) {
                Spacer(Modifier.height(Space.s12))
                val fraction = (done.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                Box(Modifier.fillMaxWidth().height(4.dp).clip(CircleShape).background(p.border)) {
                    Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(p.text))
                }
            }
            Spacer(Modifier.height(Space.s24))
            Row(Modifier.align(Alignment.End)) {
                DialogButton(text("cancel"), primary = false, enabled = true, onClick = cancel)
            }
        }
    }
}

/** Android's Move to folder: the folder tree from the top, the folders being moved left out, and Move here. */
@Composable
private fun MoveDialog(state: HomeState, items: List<Path>, onMove: (Path) -> Unit, onDismiss: () -> Unit) {
    val p = LocalHome.current
    var target by remember { mutableStateOf(state.current) }
    var open by remember { mutableStateOf(setOf(state.root)) }
    val shape = uiShape(HomeSize.sheetCorner)
    Dialog(onDismissRequest = onDismiss) {
        Column(Modifier.width(HomeSize.dialogWidth + 80.dp).heightIn(max = 560.dp).clip(shape).background(p.sheet).border(HomeSize.hairline, p.border, shape).padding(vertical = Space.s20)) {
            Label(plural("move_items_to", items.size), p.text, TextSize.heading, Modifier.padding(horizontal = Space.s24).semantics { heading() }, FontWeight.Medium)
            Spacer(Modifier.height(Space.s12))
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                MoveRow(topFolderName, 0, state.root == target, null) { target = state.root }
                MoveTree(state.root, 1, items, open, target, { d -> open = if (d in open) open - d else open + d }) { target = it }
            }
            Spacer(Modifier.height(Space.s16))
            Row(Modifier.align(Alignment.End).padding(horizontal = Space.s24), horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
                DialogButton(text("cancel"), primary = false, enabled = true, onClick = onDismiss)
                DialogButton(text("move_here"), primary = true, enabled = true) { onMove(target) }
            }
        }
    }
}

@Composable
private fun MoveTree(dir: Path, depth: Int, moving: List<Path>, open: Set<Path>, target: Path, toggle: (Path) -> Unit, pick: (Path) -> Unit) {
    val folders by produceState(emptyList<IosDocumentEntry>(), dir) {
        value = withContext(Dispatchers.Default) { runCatching { listIosDocuments(dir).filter { it.isFolder } }.getOrDefault(emptyList()) }
    }
    folders.filter { it.path !in moving }.forEach { f ->
        val expanded = f.path in open
        MoveRow(f.name, depth, f.path == target, if ((f.childCount ?: 0) > 0) expanded else null, { toggle(f.path) }) { pick(f.path) }
        if (expanded) MoveTree(f.path, depth + 1, moving, open, target, toggle, pick)
    }
}

@Composable
private fun MoveRow(name: String, depth: Int, chosen: Boolean, expanded: Boolean?, toggle: () -> Unit = {}, pick: () -> Unit) {
    val p = LocalHome.current
    val fg = if (chosen) p.selectionForeground else p.text
    Row(
        Modifier.fillMaxWidth().padding(horizontal = HomeSize.rowInset).height(HomeSize.row).clip(uiShape(HomeSize.rowCorner))
            .background(if (chosen) p.selectionBackground else Color.Transparent).clickable(role = Role.Button, onClick = pick)
            .semantics { if (chosen) selected = true }.padding(start = Space.s20 * depth),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(HomeSize.row).then(
                if (expanded != null) Modifier.clickable(role = Role.Button, onClick = toggle)
                    .semantics { contentDescription = fmt(if (expanded) "folder_tree_collapse" else "folder_tree_expand", name) }
                else Modifier
            ),
            contentAlignment = Alignment.Center,
        ) {
            if (expanded != null) Icon(if (expanded) XnotesIcons.chevronDown else XnotesIcons.next, if (chosen) fg else p.textDim, 14.dp)
        }
        Icon(if (depth == 0) XnotesIcons.home else XnotesIcons.folder, fg, HomeSize.navIcon)
        Spacer(Modifier.width(Space.s12))
        Label(name, fg, TextSize.title, Modifier.weight(1f).padding(end = Space.s12))
    }
}

/** A question with Cancel and one answer that cannot be taken back. */
@Composable
internal fun ConfirmDialog(title: String, body: String, confirm: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val p = LocalHome.current
    val shape = uiShape(HomeSize.sheetCorner)
    Dialog(onDismissRequest = onDismiss) {
        Column(Modifier.width(HomeSize.dialogWidth).clip(shape).background(p.sheet).border(HomeSize.hairline, p.border, shape).padding(Space.s24)) {
            Label(title, p.text, TextSize.heading, Modifier.semantics { heading() }, FontWeight.Medium)
            Spacer(Modifier.height(Space.s12))
            Label(body, p.textDim, TextSize.bodyLarge, lines = 6)
            Spacer(Modifier.height(Space.s24))
            Row(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
                DialogButton(text("cancel"), primary = false, enabled = true, onClick = onDismiss)
                DialogButton(confirm, primary = true, enabled = true, onClick = onConfirm)
            }
        }
    }
}
