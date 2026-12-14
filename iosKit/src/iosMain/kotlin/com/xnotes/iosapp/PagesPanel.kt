package com.xnotes.iosapp

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.uikit.LocalUIViewController
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.xnotes.core.model.*
import com.xnotes.core.template.TemplateCatalog
import com.xnotes.core.template.TemplateKind
import com.xnotes.core.util.DocumentKind
import com.xnotes.iosapp.home.*
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.*
import com.xnotes.platform.ios.FlowCodeProvider
import com.xnotes.platform.ios.paperRect
import com.xnotes.storage.lite.LiteNoteSetup
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Something asked about some pages that needs an answer before it can be done. */
private sealed interface PageAsk {
    data class Link(val page: Page) : PageAsk
    data class Delete(val pages: List<Page>) : PageAsk
    data class Size(val pages: List<Page>, val now: PageSizeChoice) : PageAsk
    data class Extract(val pages: List<Page>, val move: Boolean) : PageAsk
    data object Cover : PageAsk
}

/** Work on pages that takes a while: what it is, and how far it has got. */
private class PageJob(val title: String) {
    var done by mutableStateOf(0)
    var total by mutableStateOf(0)
    var cancelled = false
}

private class PagesActions(
    val editor: InkEditor, val ask: (PageAsk) -> Unit, val insertPdf: (Page) -> Unit, val paste: (Page) -> Unit,
    val send: (pages: List<Page>, image: Boolean, save: Boolean) -> Unit,
) {
    val edits get() = editor.panels.pages
    /** Says why an edit that did nothing did not, when there is a reason worth giving. */
    fun say(done: Boolean, count: Int = 1) { if (!done) edits.refusal?.let { editor.notice = it.message(count) } }
}

private fun PageEdits.Refusal.message(count: Int): String = text(when (this) {
    PageEdits.Refusal.KEEP_ONE_PAGE -> "err_keep_one_page"
    PageEdits.Refusal.ALREADY_EMPTY -> if (count > 1) "pages_already_empty" else "page_already_empty"
    PageEdits.Refusal.PDF_PASSWORD -> "err_pdf_password"
    PageEdits.Refusal.PDF_FAILED -> "err_insert_pdf"
    PageEdits.Refusal.PASTE_FAILED -> "err_paste_pages"
    PageEdits.Refusal.EXTRACT_FAILED -> "err_extract_pages"
    PageEdits.Refusal.CHANGED -> "extract_copy_kept_source_changed"
    PageEdits.Refusal.READ_ONLY -> "read_only_other_pane"
})

/** Page thumbnails as a column of sheets: a tap turns to one, a hold picks it or drags it, and its dots hold the rest. */
@Composable
internal fun PagesTab(editor: InkEditor, dark: Boolean, style: TextStyle, palette: ToolbarPalette, modifier: Modifier) {
    val panels = editor.panels
    val edits = panels.pages
    val doc = checkNotNull(editor.session.note)
    val revision = editor.revision
    val rows = remember(doc, revision) { doc.pages.toList() }
    val current = panels.page?.takeIf(rows::contains) ?: rows.first()
    val enabled = editor.canChangePanel
    val numbering = PageNumbering(rows.size, doc.bodyStartPage ?: 0)
    val byBody = AppPreferences.preferBodyPageNumbers && numbering.hasBodyOffset
    val theme = CodeColors.active(dark)
    val painter = remember(doc, dark, theme) {
        PageImages(doc, dark, filterProvider = { editor.view.pdfFilter }, thumbnail = true,
            code = FlowCodeProvider { layout, _ -> editor.codeHighlights.apply(layout, theme) })
    }
    DisposableEffect(painter) { onDispose { painter.close() } }
    val numbers = remember(rows) { rows.withIndex().associate { it.value to it.index } }
    val controller = LocalUIViewController.current
    val scope = rememberCoroutineScope()
    val picker = remember { FilePicker() }
    DisposableEffect(Unit) { onDispose { picker.dispose(); edits.clear() } }
    var ask by remember { mutableStateOf<PageAsk?>(null) }
    var job by remember { mutableStateOf<PageJob?>(null) }

    fun run(title: String, work: suspend (PageJob) -> Unit) {
        if (job != null) return
        val next = PageJob(title)
        job = next
        scope.launch { try { work(next) } finally { job = null } }
    }
    val actions = PagesActions(editor, { ask = it },
        insertPdf = { after ->
            picker.pickPages(controller, pdfOnly = true) { files ->
                val file = files.firstOrNull() ?: return@pickPages
                run(text("insert_pdf")) { job ->
                    val result = edits.insertPdf(after, file, { done, total -> job.done = done; job.total = total }) { job.cancelled }
                    if (result is PageEdits.Result.Refused) editor.notice = result.why.message(1)
                }
            }
        },
        paste = { after ->
            run(text("pasting_pages")) {
                val result = edits.paste(after)
                if (result is PageEdits.Result.Refused) editor.notice = result.why.message(1)
            }
        },
        send = { pages, image, save ->
            run(text("exporting_pages")) { job ->
                val files = edits.export(pages, image, { done, total -> job.done = done; job.total = total }) { job.cancelled }
                if (files != null) if (save) IosShare.saveFiles(controller, files) else IosShare.shareFiles(controller, files)
                else if (!job.cancelled) editor.notice = text("export_pages_failed")
            }
        })

    Box(modifier) {
        PanelList(rows, Page::uid, current, enabled, palette.text, Modifier.fillMaxSize().padding(bottom = if (edits.selecting) 60.dp else 0.dp),
            if (editor.effectiveReadOnly) null else { from, to ->
                val down = rows.indexOf(to) > rows.indexOf(from)
                val moving = if (from in edits.picked) edits.picked else listOf(from)
                if (edits.move(moving, rows.indexOf(to) + if (down) 1 else 0)) edits.clear()
            }, held = if (editor.effectiveReadOnly) null else edits::toggle) { page ->
            val index = numbers[page] ?: return@PanelList
            val paper = page.paperRect(doc)
            val chosen = page == current
            val picked = page in edits.picked
            var menu by remember { mutableStateOf(false) }
            val picture by produceState<ImageBitmap?>(null, painter, index, revision, editor.view, editor.codeHighlights) {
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
                    val edge = if (chosen || picked) 2.dp else MenuSize.hairline
                    Box(
                        Modifier.width(PanelSize.thumb).aspectRatio((paper.w / paper.h).toFloat().coerceIn(0.2f, 5f))
                            .background(if (dark) Color.Black else Color.White)
                            .border(edge, if (chosen || picked) palette.text else palette.border)
                            .clickable(enabled, role = Role.Button) { if (edits.selecting) edits.toggle(page) else panels.focus(page) }
                            .semantics { contentDescription = name; selected = if (edits.selecting) picked else chosen },
                    ) { picture?.let { Image(it, null, Modifier.fillMaxSize().padding(edge)) } }
                    Box(Modifier.align(Alignment.TopEnd)) {
                        if (edits.selecting) Box(Modifier.size(Space.s40), contentAlignment = Alignment.Center) { SelectMark(picked, palette) }
                        else {
                            Box(
                                Modifier.size(Space.s40).clickable(enabled, role = Role.Button) { menu = true }
                                    .semantics { contentDescription = fmt("more_for", name) },
                                contentAlignment = Alignment.Center,
                            ) {
                                Box(Modifier.size(26.dp).clip(CircleShape).background(palette.menu.copy(alpha = 0.8f)), contentAlignment = Alignment.Center) {
                                    Image(XnotesIcons.more, null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(palette.text))
                                }
                            }
                            if (menu) PageMenu(actions, page, index) { menu = false }
                        }
                    }
                }
                BasicText(label, Modifier.padding(top = Space.s4), style = style.copy(fontSize = TextSize.caption, color = if (chosen) palette.text else palette.secondary))
            }
        }
        if (edits.selecting) SelectionBar(actions, palette, Modifier.align(Alignment.BottomCenter))
    }

    job?.let { running -> PageJobDialog(running) { running.cancelled = true } }
    when (val now = ask) {
        null -> Unit
        is PageAsk.Link -> EnablePageIdsDialog(palette, style, { ask = null }) {
            ask = null
            editor.onRequestEnablePageIds?.invoke(doc.pages.indexOf(now.page).coerceAtLeast(0))
        }
        is PageAsk.Delete -> ConfirmDialog(
            text("delete_page_title"),
            if (now.pages.size == 1) text("delete_page_prompt") else fmt("delete_pages_prompt", now.pages.size),
            text("delete"), { ask = null; actions.say(edits.delete(now.pages)) },
        ) { ask = null }
        is PageAsk.Size -> PageSizeDialog(now.now, palette, { ask = null }) { ask = null; actions.say(edits.resize(now.pages, it)) }
        is PageAsk.Extract -> NameDialog(
            text(if (now.move) "move_to_new_note_title" else "extract_to_new_note_title"), remember(now) { edits.extractName(now.pages) },
            text(if (now.move) "move" else "extract"), null, allowEmpty = false, error = null,
            onConfirm = { name ->
                ask = null
                run(text("making_note")) {
                    when (val result = edits.extract(now.pages, name, now.move)) {
                        is PageEdits.Result.Done -> result.path?.let { made ->
                            editor.notice = fmt("pages_now_in", DocumentKind.stripSuffix(made.name), made.parent?.name.orEmpty())
                        }
                        is PageEdits.Result.Refused -> editor.notice = result.why.message(now.pages.size)
                        PageEdits.Result.Cancelled -> Unit
                    }
                }
            }, onDismiss = { ask = null })
        PageAsk.Cover -> CoverDialog(editor, palette) { ask = null }
    }
}

@Composable
private fun SelectMark(on: Boolean, palette: ToolbarPalette) =
    Box(Modifier.size(24.dp).clip(CircleShape).background(if (on) palette.selectionBackground else palette.menu.copy(alpha = 0.8f))
        .border(MenuSize.hairline, if (on) palette.selectionBackground else palette.secondary, CircleShape), contentAlignment = Alignment.Center) {
        if (on) Image(XnotesIcons.check, null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(palette.selectionForeground))
    }

private enum class PageSub { MAIN, ROTATE, SHARE, SAVE }

/** A menu whose Rotate, Share and Save rows open pages of their own. */
@Composable
private fun PagesMenu(actions: PagesActions, pages: List<Page>, dismiss: () -> Unit, above: Boolean, rows: @Composable ColumnScope.((PageSub) -> Unit) -> Unit) {
    var sub by remember { mutableStateOf(PageSub.MAIN) }
    HomeMenu(dismiss, above = above) {
        if (sub != PageSub.MAIN) {
            MenuRow(text(when (sub) { PageSub.SHARE -> "back_share_as"; PageSub.SAVE -> "back_save_as"; else -> "back" }), XnotesIcons.prev) { sub = PageSub.MAIN }
        }
        when (sub) {
            PageSub.MAIN -> rows { sub = it }
            PageSub.ROTATE -> {
                MenuRow(text("rotate_right"), XnotesIcons.rotateRight) { dismiss(); actions.say(actions.edits.turn(pages, 1)) }
                MenuRow(text("rotate_left"), XnotesIcons.rotateLeft) { dismiss(); actions.say(actions.edits.turn(pages, -1)) }
                MenuRow(text("rotate_upside_down"), XnotesIcons.rotateHalf) { dismiss(); actions.say(actions.edits.turn(pages, 2)) }
            }
            PageSub.SHARE, PageSub.SAVE -> {
                val save = sub == PageSub.SAVE
                MenuRow(text("image_png"), XnotesIcons.image) { dismiss(); actions.send(pages, true, save) }
                MenuRow("PDF", XnotesIcons.pdfFile) { dismiss(); actions.send(pages, false, save) }
            }
        }
    }
}

@Composable
private fun PageMenu(actions: PagesActions, page: Page, index: Int, dismiss: () -> Unit) {
    val editor = actions.editor
    val edits = actions.edits
    val one = listOf(page)
    fun act(work: () -> Unit): () -> Unit = { dismiss(); work() }
    PagesMenu(actions, one, dismiss, above = false) { open ->
        val edit = !editor.effectiveReadOnly
        if (edit) {
            // The cover is only ever the first page, so only it offers these.
            if (page.cover) {
                MenuRow(text("change_cover"), XnotesIcons.palette, onClick = act { actions.ask(PageAsk.Cover) })
                MenuRow(text("remove_cover"), XnotesIcons.trash, onClick = act { actions.say(edits.removeCover()) })
            } else if (index == 0) MenuRow(text("add_cover_ellipsis"), XnotesIcons.palette, onClick = act { actions.ask(PageAsk.Cover) })
            MenuRow(text("add_page"), XnotesIcons.plus, onClick = act { editor.panels.add(after = page) })
            MenuRow(text("insert_pdf"), XnotesIcons.importDoc, onClick = act { actions.insertPdf(page) })
            MenuRow(text("duplicate"), XnotesIcons.duplicate, onClick = act { actions.say(edits.duplicate(one)) })
        }
        MenuRow(text("copy"), XnotesIcons.copy, onClick = act { actions.say(edits.copy(one)) })
        MenuRow(text("map2_copy_page_link"), XnotesIcons.link, onClick = act { copyOpenPageLink(editor, page) { actions.ask(PageAsk.Link(page)) } })
        if (edit) {
            MenuRow(text("cut"), XnotesIcons.cut, onClick = act { actions.say(edits.cut(one)) })
            if (edits.canPaste) MenuRow(text("paste"), XnotesIcons.paste, onClick = act { actions.paste(page) })
            MenuRow(text("rotate_ellipsis"), XnotesIcons.rotateRight, trailing = XnotesIcons.next) { open(PageSub.ROTATE) }
            if (edits.canResize(page)) MenuRow(text("page_size_ellipsis"), XnotesIcons.pageSize, onClick = act { edits.sizeOf(page)?.let { actions.ask(PageAsk.Size(one, it)) } })
            MenuRow(text("extract_to_new_note"), XnotesIcons.extract, onClick = act { actions.ask(PageAsk.Extract(one, move = false)) })
            MenuRow(text("move_to_new_note"), XnotesIcons.moveToFolder, onClick = act { actions.ask(PageAsk.Extract(one, move = true)) })
            MenuRow(text("erase_page"), XnotesIcons.eraser, onClick = act { actions.say(edits.erase(one)) })
            MenuRow(text("delete"), XnotesIcons.trash, onClick = act { actions.ask(PageAsk.Delete(one)) })
        }
        MenuRow(text("share_ellipsis"), XnotesIcons.share, trailing = XnotesIcons.next) { open(PageSub.SHARE) }
        MenuRow(text("save_as_ellipsis"), XnotesIcons.download, trailing = XnotesIcons.next) { open(PageSub.SAVE) }
    }
}

/** Over the panel's foot while pages are picked: how many, the common actions, and the rest behind its dots. */
@Composable
private fun SelectionBar(actions: PagesActions, palette: ToolbarPalette, modifier: Modifier) {
    val edits = actions.edits
    val picked = edits.picked
    var menu by remember { mutableStateOf(false) }
    Column(modifier.fillMaxWidth().background(palette.menu)) {
        Spacer(Modifier.fillMaxWidth().height(MenuSize.hairline).background(palette.border))
        Row(Modifier.fillMaxWidth().padding(horizontal = Space.s4, vertical = Space.s6), verticalAlignment = Alignment.CenterVertically) {
            PanelIconAction(text("clear_selection"), XnotesIcons.close, true, palette, edits::clear)
            BasicText("${picked.size}", style = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum"))
            Spacer(Modifier.weight(1f))
            PanelIconAction(text("select_all"), XnotesIcons.selectAll, true, palette, edits::pickAll)
            PanelIconAction(text("copy"), XnotesIcons.copy, true, palette) { actions.say(edits.copy(picked)) }
            PanelIconAction(text("delete"), XnotesIcons.trash, true, palette) { actions.ask(PageAsk.Delete(picked)) }
            Box {
                PanelIconAction(text("more"), XnotesIcons.more, true, palette) { menu = true }
                if (menu) PagesMenu(actions, picked, { menu = false }, above = true) { open ->
                    fun act(work: () -> Unit): () -> Unit = { menu = false; work() }
                    MenuRow(text("cut"), XnotesIcons.cut, onClick = act { actions.say(edits.cut(picked)) })
                    MenuRow(text("duplicate"), XnotesIcons.duplicate, onClick = act { actions.say(edits.duplicate(picked)) })
                    MenuRow(text("rotate_ellipsis"), XnotesIcons.rotateRight, trailing = XnotesIcons.next) { open(PageSub.ROTATE) }
                    val plain = picked.firstOrNull(edits::canResize)
                    if (plain != null) MenuRow(text("page_size_ellipsis"), XnotesIcons.pageSize, onClick = act { edits.sizeOf(plain)?.let { actions.ask(PageAsk.Size(picked, it)) } })
                    MenuRow(text("erase"), XnotesIcons.eraser, onClick = act { actions.say(edits.erase(picked), picked.size) })
                    MenuRow(text("extract_to_new_note"), XnotesIcons.extract, onClick = act { actions.ask(PageAsk.Extract(picked, move = false)) })
                    MenuRow(text("move_to_new_note"), XnotesIcons.moveToFolder, onClick = act { actions.ask(PageAsk.Extract(picked, move = true)) })
                    MenuRow(text("save_as_ellipsis"), XnotesIcons.download, trailing = XnotesIcons.next) { open(PageSub.SAVE) }
                    MenuRow(text("share_ellipsis"), XnotesIcons.share, trailing = XnotesIcons.next) { open(PageSub.SHARE) }
                }
            }
        }
    }
}

@Composable
private fun PageJobDialog(job: PageJob, cancel: () -> Unit) = PageSheet(job.title, cancel) {
    if (job.total > 0) Label("${job.done} / ${job.total}", LocalHome.current.textDim, TextSize.bodyLarge)
    Row(Modifier.align(Alignment.End).padding(top = Space.s16)) { DialogButton(text("cancel"), primary = false, enabled = true, onClick = cancel) }
}

@Composable
private fun PageSheet(title: String, dismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val p = LocalHome.current
    val shape = RoundedCornerShape(HomeSize.sheetCorner)
    Dialog(onDismissRequest = dismiss) {
        Column(Modifier.width(HomeSize.dialogWidth).clip(shape).background(p.sheet).border(HomeSize.hairline, p.border, shape).padding(Space.s24)) {
            Label(title, p.text, TextSize.heading, Modifier.semantics { heading() }, FontWeight.Medium)
            Spacer(Modifier.height(Space.s12))
            content()
        }
    }
}

private fun sizeName(size: PageSize): String = when (size) {
    PageSize.CUSTOM -> text("page_size_custom")
    PageSize.LETTER -> text("page_size_letter")
    PageSize.LEGAL -> text("page_size_legal")
    PageSize.SLIDE_16_9 -> text("page_size_slide_16_9")
    PageSize.SLIDE_4_3 -> text("page_size_slide_4_3")
    else -> size.displayName
}

/** A named size turned either way, or sides of its own, for the pages it was opened on. */
@Composable
private fun PageSizeDialog(initial: PageSizeChoice, palette: ToolbarPalette, dismiss: () -> Unit, apply: (PageSizeChoice) -> Unit) {
    var choice by remember { mutableStateOf(initial) }
    var sizes by remember { mutableStateOf(false) }
    val range = PageSize.CUSTOM_MIN_MM.toInt()..PageSize.CUSTOM_MAX_MM.toInt()
    PageSheet(text("page_size"), dismiss) {
        CompositionLocalProvider(LocalPanelPalette provides palette) {
            Box {
                Row(Modifier.fillMaxWidth().height(MinTouchTarget).clickable(role = Role.Button) { sizes = true }, verticalAlignment = Alignment.CenterVertically) {
                    PanelText(text("caption_size"), Modifier.weight(1f))
                    PanelText(sizeName(choice.size), weight = FontWeight.Medium)
                    Image(XnotesIcons.chevronDown, null, Modifier.padding(start = Space.s8).size(16.dp), colorFilter = ColorFilter.tint(palette.secondary))
                }
                if (sizes) HomeMenu({ sizes = false }) {
                    for (size in PageSize.entries) MenuRow(sizeName(size), chosen = size == choice.size) { sizes = false; choice = choice.copy(size = size) }
                }
            }
            if (choice.size == PageSize.CUSTOM) {
                PanelSlider(text("width_mm"), choice.customWidthMm.toInt().coerceIn(range), range, Int::toString) { choice = choice.copy(customWidthMm = it.toDouble()) }
                PanelSlider(text("height_mm"), choice.customHeightMm.toInt().coerceIn(range), range, Int::toString) { choice = choice.copy(customHeightMm = it.toDouble()) }
            } else PanelSegmented(listOf(text("orientation_portrait"), text("orientation_landscape")), if (choice.orientation == Orientation.PORTRAIT) 0 else 1) {
                choice = choice.copy(orientation = if (it == 0) Orientation.PORTRAIT else Orientation.LANDSCAPE)
            }
        }
        Row(Modifier.align(Alignment.End).padding(top = Space.s20), horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
            DialogButton(text("cancel"), primary = false, enabled = true, onClick = dismiss)
            DialogButton(text("apply"), primary = true, enabled = true) { apply(choice) }
        }
    }
}

/** The covers at the note's own page size; a tap puts one on. */
@Composable
private fun CoverDialog(editor: InkEditor, palette: ToolbarPalette, dismiss: () -> Unit) {
    val doc = checkNotNull(editor.session.note)
    val catalog = rememberTemplateCatalog()
    val edits = editor.panels.pages
    val first = doc.pages.first()
    val size = first.width * 25.4 / doc.dpi to first.height * 25.4 / doc.dpi
    val covers = remember(catalog) { catalog.all().filter { it.template.kind == TemplateKind.COVER } }
    val p = LocalHome.current
    val shape = RoundedCornerShape(HomeSize.sheetCorner)
    Dialog(onDismissRequest = dismiss) {
        Column(Modifier.width(560.dp).clip(shape).background(p.sheet).border(HomeSize.hairline, p.border, shape).padding(Space.s24)) {
            Label(text(if (edits.cover != null) "change_cover" else "add_cover_ellipsis").trimEnd('…', '.'), p.text, TextSize.heading, Modifier.semantics { heading() }, FontWeight.Medium)
            Spacer(Modifier.height(Space.s16))
            CompositionLocalProvider(LocalPanelPalette provides palette) {
                LazyVerticalGrid(GridCells.Fixed(4), Modifier.fillMaxWidth().heightIn(max = 520.dp), horizontalArrangement = Arrangement.spacedBy(Space.s12), verticalArrangement = Arrangement.spacedBy(Space.s12)) {
                    items(covers, key = { it.key }) { entry ->
                        val look = remember(entry.key) { PageStyle(template = entry.key) }
                        val setup = remember(look, size) { LiteNoteSetup(size.first, size.second, PageStyle(), look) }
                        TemplateGalleryTile(templateName(entry.key, entry), edits.cover?.template == entry.key, (size.first / size.second).coerceIn(0.4, 2.5).toFloat(),
                            { dismiss(); edits.setCover(look, catalog) }, null) {
                            RenderedSheet(setup, catalog, cover = true, edge = 240, dark = editor.dark, keep = true, Modifier.fillMaxSize())
                        }
                    }
                }
            }
        }
    }
}
