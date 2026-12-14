package com.xnotes.iosapp

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.xnotes.core.model.*
import com.xnotes.ai.IosTemplateLibrary
import com.xnotes.core.template.TemplateCatalog
import com.xnotes.core.template.TemplateKind
import com.xnotes.iosapp.home.*
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.*
import com.xnotes.storage.lite.LiteNoteSetup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

private enum class NotePage(val depth: Int) { HOME(0), JUMP(1), STYLES(1), MARGINS(1), VIEW(1), LIMITS(1), CUSTOMIZE(2), FILTERS(2) }

/** The note's panel. Margins stay [pin]ned open while pages are turned, so several can be set in one go. */
@Composable
internal fun NoteSettings(editor: InkEditor, pin: (Boolean) -> Unit, close: () -> Unit) {
    var page by remember { mutableStateOf(NotePage.HOME) }
    LaunchedEffect(page) { pin(page == NotePage.MARGINS) }
    var allPages by remember { mutableStateOf(true) }
    // Each template keeps the settings it was given for as long as the panel is open.
    val memory = remember(editor) { TemplateMemory() }
    var libraryVersion by remember { mutableIntStateOf(0) }
    val library = rememberTemplateCatalog(libraryVersion)
    editor.revision
    val note = checkNotNull(editor.session.note)
    val catalog = remember(library, note.templates, note.templatePackages) { library.withCarried(note) }
    PanelPages(page, { it.depth }) { shown ->
        val home = { page = NotePage.HOME }
        when (shown) {
            NotePage.HOME -> NoteHome(editor, { page = it }, close)
            NotePage.JUMP -> JumpPage(editor, home, close)
            NotePage.STYLES -> StylesPage(editor, catalog, memory, allPages, { allPages = it }, { libraryVersion++ }, home) { page = NotePage.CUSTOMIZE }
            NotePage.CUSTOMIZE -> CustomizePage(editor, catalog, allPages) { page = NotePage.STYLES }
            NotePage.MARGINS -> MarginsPage(editor, home)
            NotePage.VIEW -> ViewPage(editor, home) { page = NotePage.FILTERS }
            NotePage.FILTERS -> FiltersPage(editor) { page = NotePage.VIEW }
            NotePage.LIMITS -> LimitsPage(home)
        }
    }
}

private fun InkEditor.currentPage(): Page {
    val doc = checkNotNull(session.note)
    return panels.page?.takeIf(doc.pages::contains) ?: doc.pages.first()
}

@Composable
private fun ColumnScope.NoteHome(editor: InkEditor, go: (NotePage) -> Unit, close: () -> Unit) {
    val p = LocalPanelPalette.current
    val doc = checkNotNull(editor.session.note)
    val index = doc.pages.indexOf(editor.currentPage())
    val numbering = PageNumbering(doc.pages.size, doc.bodyStartPage ?: 0)
    val byBody = AppPreferences.preferBodyPageNumbers && numbering.hasBodyOffset
    PanelCard {
        PanelCaption(text("caption_page")) {
            if (numbering.hasBodyOffset) PanelText(
                if (byBody) fmt("number_abs_badge", index + 1, doc.pages.size) else fmt("number_body_badge", numbering.label(index)),
                color = p.secondary, size = TextSize.label)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
            val rows = editor.view.mode.rows(doc.pages.size)
            val row = rows.indexOfFirst { index in it }
            fun turn(to: Int) { rows.getOrNull(to)?.let { editor.panels.focus(doc.pages[it.first]) } }
            RoundButton(XnotesIcons.prev, text("previous_page"), row > 0) { turn(row - 1) }
            Row(
                Modifier.weight(1f).height(44.dp).clip(uiShape(Space.s8)).background(p.strip)
                    .border(MenuSize.hairline, p.border, uiShape(Space.s8))
                    .clickable(role = Role.Button, onClickLabel = text("page_jump_title")) { go(NotePage.JUMP) },
                horizontalArrangement = Arrangement.spacedBy(Space.s8, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically,
            ) {
                PanelText(numbering.displayLabel(index, byBody), size = TextSize.heading, weight = FontWeight.Medium)
                PanelText("/ " + numbering.displayTotal(index, byBody), color = p.secondary)
            }
            RoundButton(XnotesIcons.next, text("next_page"), row < rows.lastIndex) { turn(row + 1) }
        }
        Spacer(Modifier.height(Space.s12))
        Box(Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(50)).background(p.raised)) {
            Spacer(Modifier.fillMaxWidth((index + 1f) / doc.pages.size).fillMaxHeight().background(p.text))
        }
    }
    PanelGap()
    PanelCard {
        PanelCaption(text("title_zoom")) {
            val limited = AppPreferences.minZoom != null || AppPreferences.maxZoom != null
            Row(Modifier.clickable(role = Role.Button) { go(NotePage.LIMITS) }.heightIn(min = 28.dp), verticalAlignment = Alignment.CenterVertically) {
                PanelText(text(if (limited) "limits_on" else "limits_off"), size = TextSize.label, weight = FontWeight.Medium)
                Image(XnotesIcons.chevronRight, null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(p.text))
            }
        }
        ZoomRow(editor)
        Spacer(Modifier.height(Space.s8))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
            val can = !editor.zoomLocked
            FitTile(text("fit_page"), XnotesIcons.fitPage, can, Modifier.weight(1f)) { editor.viewport?.fitAll() }
            FitTile(text("fit_width"), XnotesIcons.fitWidth, can, Modifier.weight(1f)) { editor.viewport?.fitWidth() }
            FitTile(text("fit_height"), XnotesIcons.fitHeight, can, Modifier.weight(1f)) { editor.viewport?.fitHeight() }
        }
    }
    PanelGap()
    Row(horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
        QuickTile(XnotesIcons.edit, text("finger_drawing"), editor.finger) { editor.toggleFinger() }
        QuickTile(XnotesIcons.bookOpen, text("reading_mode"), editor.readingMode, enabled = !editor.readOnly) { close(); editor.toggleReadingMode() }
        QuickTile(XnotesIcons.autoscroll, text("caption_autoscroll"), editor.autoScroll,
            if (editor.autoScroll) speed(AppPreferences.autoScrollSpeed) else text("off")) { editor.autoScroll = !editor.autoScroll }
        val window = LocalWorkspace.current
        if (window != null && AppPreferences.tabsEnabled) HideTabsTile(window)
    }
    PanelGap()
    PanelCard(PaddingValues(0.dp)) {
        if (!editor.effectiveReadOnly) {
            NavRow(text("title_styles"), templateName(doc.style.template, null), { go(NotePage.STYLES) }) {
                val paper = editor.currentPage().resolvedPageColor(doc, if (editor.dark) black else white) ?: white
                Canvas(Modifier.fillMaxSize()) {
                    drawRect(paper.compose()); drawRect(p.border, style = Stroke(1.dp.toPx()))
                }
            }
            CardDivider(60.dp)
            NavRow(text("title_margins"), marginSummary(editor.currentPage().resolvedMargins(doc)), { go(NotePage.MARGINS) }) {
                val margins = editor.currentPage().resolvedMargins(doc)
                Canvas(Modifier.fillMaxSize()) { marginPage(Rect(Offset.Zero, size), 1.35f, margins, p, null) }
            }
            CardDivider(60.dp)
        }
        NavRow(text("title_view"), text(editor.view.mode.label), { go(NotePage.VIEW) }) { ModePicture(editor.view.mode, p.secondary, p.secondary, 32f) }
    }
}

private fun speed(tenths: Int) = fmt("speed_mm_s", "${tenths / 10}.${tenths % 10}")
private fun Rgba.compose() = Color(r, g, b)

internal fun templateName(key: String?, entry: TemplateCatalog.Entry?): String = when (key) {
    null, PageTemplates.NONE -> text("pattern_none")
    PagePattern.LINES.id -> text("pattern_lines")
    PagePattern.DOTS.id -> text("pattern_dots")
    PagePattern.GRID.id -> text("pattern_grid")
    else -> entry?.template?.name ?: text("template_custom")
}

private val EDGES = listOf(PageEdge.LEFT to "edge_left", PageEdge.TOP to "edge_top", PageEdge.RIGHT to "edge_right", PageEdge.BOTTOM to "edge_bottom")
private fun PageMargins.percent(edge: PageEdge) = ((edge(edge) ?: 0.0) * 100).roundToInt().coerceIn(0, 100)
private fun marginSummary(margins: PageMargins) = EDGES.filter { margins.percent(it.first) > 0 }
    .joinToString(" · ") { (edge, name) -> text(name) + " ${margins.percent(edge)}%" }.ifEmpty { text("none") }

@Composable
private fun ColumnScope.JumpPage(editor: InkEditor, back: () -> Unit, close: () -> Unit) {
    val p = LocalPanelPalette.current
    val doc = checkNotNull(editor.session.note)
    val index = doc.pages.indexOf(editor.currentPage())
    val numbering = PageNumbering(doc.pages.size, doc.bodyStartPage ?: 0)
    val byBody = AppPreferences.preferBodyPageNumbers && numbering.hasBodyOffset
    var input by remember { mutableStateOf("") }
    var invalid by remember { mutableStateOf(false) }
    fun go() {
        val target = if (byBody) numbering.resolve(input) else numbering.resolveAbsolute(input)
        if (target == null || target !in doc.pages.indices) { invalid = true; return }
        editor.panels.focus(doc.pages[target])
        close()
    }
    PanelHeader("page_jump_title", back)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
        PanelField(input, { input = it; invalid = false }, numbering.validRangeLabel(byBody), Modifier.weight(1f), ::go)
        PanelChip(text("page_jump_go"), true, input.isNotBlank(), ::go)
    }
    if (invalid) PanelText(text("page_jump_invalid"), Modifier.padding(Space.s4), p.secondary, TextSize.label)
    if (numbering.hasBodyOffset) {
        Spacer(Modifier.height(Space.s12))
        PanelCaption(text("number_display_mode"))
        PanelSegmented(listOf(text("page_mode_absolute"), text("page_mode_body")), if (AppPreferences.preferBodyPageNumbers) 1 else 0) {
            AppPreferences.updatePreferBodyPageNumbers(it == 1)
        }
    }
    if (editor.effectiveReadOnly) return
    Spacer(Modifier.height(Space.s12))
    Row(horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
        if (index > 0 && doc.bodyStartPage != index) PanelChip(text("set_body_start_here")) {
            editor.panels.setBodyStartPage(index)
            AppPreferences.updatePreferBodyPageNumbers(true)
        }
        if (doc.bodyStartPage != null) PanelChip(text("clear_body_start")) { editor.panels.setBodyStartPage(null) }
    }
}

@Composable
internal fun PanelField(value: String, onChange: (String) -> Unit, hint: String, modifier: Modifier, done: () -> Unit) {
    val p = LocalPanelPalette.current
    val shape = uiShape(Space.s8)
    Box(modifier.height(40.dp).clip(shape).background(p.strip).border(MenuSize.hairline, p.border, shape).padding(horizontal = Space.s12), contentAlignment = Alignment.CenterStart) {
        if (value.isEmpty()) PanelText(hint, color = p.secondary)
        BasicTextField(value, onChange, Modifier.fillMaxWidth().semantics { contentDescription = hint }, singleLine = true,
            textStyle = TextStyle(color = p.text, fontSize = TextSize.bodyLarge), cursorBrush = SolidColor(p.text),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { done() }))
    }
}

@Composable
private fun ColumnScope.StylesPage(
    editor: InkEditor, catalog: TemplateCatalog, memory: TemplateMemory, allPages: Boolean, level: (Boolean) -> Unit, onKept: () -> Unit, back: () -> Unit, customize: () -> Unit,
) {
    val doc = checkNotNull(editor.session.note)
    val page = editor.currentPage()
    val style = if (allPages) doc.style else page.style
    PanelHeader("title_styles", back, if (allPages) ({ editor.panels.resetStyle(memory) }) else null)
    PanelSegmented(listOf(text("all_pages"), text("current_page")), if (allPages) 0 else 1) { level(it == 0) }
    Spacer(Modifier.height(Space.s12))
    PanelCaption(text("paper_colour"))
    ColorChoices(PAPERS, style.pageColor, text("default_choice")) { color -> editor.panels.setPageStyle(allPages) { it.copy(pageColor = color) } }
    Spacer(Modifier.height(Space.s12))
    PanelCaption(text("caption_template"))
    val kind = if (!allPages && page.cover) TemplateKind.COVER else TemplateKind.PAGE
    val entries = remember(catalog, kind) { catalog.all().filter { it.template.kind == kind } }
    val size = page.width * 25.4 / doc.dpi to page.height * 25.4 / doc.dpi
    val aspect = (size.first / size.second).coerceIn(0.4, 2.5).toFloat()
    val paper = style.pageColor ?: doc.style.pageColor
    val pick = { key: String? -> editor.panels.pickTemplate(allPages, key, memory, catalog) }
    val scope = rememberCoroutineScope()
    fun keep(entry: TemplateCatalog.Entry) {
        scope.launch {
            val kept = withContext(Dispatchers.Default) {
                runCatching { IosTemplateLibrary(Workspaces.current.root).keep(entry.text, entry.file) }.isSuccess
            }
            if (kept) onKept()
            editor.notice = text(if (kept) "template_kept" else "import_template_failed")
        }
    }
    LazyVerticalGrid(GridCells.Fixed(4), Modifier.fillMaxWidth().height(264.dp), horizontalArrangement = Arrangement.spacedBy(Space.s8), verticalArrangement = Arrangement.spacedBy(Space.s8)) {
        // A page can follow the note; the note itself is either blank or has a template.
        if (!allPages) item(key = "follow") {
            TemplateGalleryTile(text("default_choice"), style.template == null, aspect, { pick(null) }, null) { Box(Modifier.fillMaxSize()) }
        }
        item(key = "none") {
            val blank = style.template == PageTemplates.NONE || allPages && style.template == null
            TemplateGalleryTile(text("pattern_none"), blank, aspect, { pick(PageTemplates.NONE) }, null) {
                Box(Modifier.fillMaxSize().background(paper?.compose() ?: if (editor.dark) Color.Black else Color.White))
            }
        }
        items(entries, key = { it.key }) { entry ->
            val setup = remember(entry.key, size, paper, kind) {
                val look = PageStyle(pageColor = paper, template = entry.key)
                LiteNoteSetup(size.first, size.second, if (kind == TemplateKind.COVER) PageStyle() else look, look.takeIf { kind == TemplateKind.COVER })
            }
            TemplateGalleryTile(templateName(entry.key, entry), style.template == entry.key, aspect, { pick(entry.key) }, null,
                onKeep = if (entry.source == TemplateCatalog.Source.NOTE) ({ keep(entry) }) else null) {
                RenderedSheet(setup, catalog, cover = kind == TemplateKind.COVER, edge = 240, dark = editor.dark, keep = true, Modifier.fillMaxSize())
            }
        }
    }
    val shown = catalog.entry(style.template ?: doc.style.template ?: PageTemplates.NONE)
    if (shown != null && shown.template.params.isNotEmpty()) {
        Spacer(Modifier.height(Space.s8))
        Row(verticalAlignment = Alignment.CenterVertically) {
            PanelText(templateName(shown.key, shown), Modifier.weight(1f).padding(horizontal = Space.s4), weight = FontWeight.Medium)
            PanelChip(text("customize"), onClick = customize)
        }
    }
    if (allPages && (!doc.style.isEmpty || !AppPreferences.newNoteStyle.isEmpty)) {
        Spacer(Modifier.height(Space.s4))
        // Only a template the library keeps can start another note.
        val lasting = doc.style.template.let { it == null || it == PageTemplates.NONE || catalog.entry(it)?.source.let { from -> from != null && from != TemplateCatalog.Source.NOTE } }
        PanelSwitch(text("default_for_new_notes"), !doc.style.isEmpty && doc.style == AppPreferences.newNoteStyle, enabled = lasting) { on ->
            AppPreferences.newNoteStyle = if (on) doc.style else PageStyle()
        }
    }
}

@Composable
private fun ColumnScope.CustomizePage(editor: InkEditor, catalog: TemplateCatalog, allPages: Boolean, back: () -> Unit) {
    val doc = checkNotNull(editor.session.note)
    val style = if (allPages) doc.style else editor.currentPage().style
    val entry = catalog.entry(style.template ?: doc.style.template ?: PageTemplates.NONE)
    PanelHeader("customize", back) { editor.panels.setPageStyle(allPages) { it.withSettings(TemplateSettings()) } }
    entry?.template?.params?.forEach { param ->
        ParamControl(param, style.settings) { next -> editor.panels.setPageStyle(allPages) { it.withSettings(next) } }
    }
}

@Composable
private fun ColumnScope.MarginsPage(editor: InkEditor, back: () -> Unit) {
    val doc = checkNotNull(editor.session.note)
    val page = editor.currentPage()
    val p = LocalPanelPalette.current
    var allPages by remember { mutableStateOf(true) }
    var edge by remember { mutableStateOf(PageEdge.LEFT) }
    val own = if (allPages) doc.margins else page.margins
    val shown = if (allPages) doc.margins else page.resolvedMargins(doc)
    var moving by remember(edge, allPages, page) { mutableStateOf<Int?>(null) }
    val preview = moving?.let { shown.withEdge(edge, it / 100.0) } ?: shown
    PanelHeader("title_margins", back) { editor.panels.setMargins(allPages, PageMargins()) }
    PanelSegmented(listOf(text("all_pages"), text("current_page")), if (allPages) 0 else 1) { allPages = it == 0 }
    Spacer(Modifier.height(Space.s12))
    // The page with its margins; tapping near an edge, or its label, picks that edge.
    Box(
        Modifier.fillMaxWidth().height(206.dp).clip(uiShape(12.dp)).background(p.strip)
            .border(MenuSize.hairline, p.border, uiShape(12.dp))
            .pointerInput(Unit) {
                detectTapGestures { at ->
                    val dx = at.x / size.width - 0.5f; val dy = at.y / size.height - 0.5f
                    edge = if (abs(dx) > abs(dy)) (if (dx < 0) PageEdge.LEFT else PageEdge.RIGHT) else if (dy < 0) PageEdge.TOP else PageEdge.BOTTOM
                }
            },
    ) {
        Canvas(Modifier.matchParentSize()) {
            marginPage(Rect(84.dp.toPx(), 34.dp.toPx(), size.width - 84.dp.toPx(), size.height - 34.dp.toPx()), (page.height / page.width).toFloat(), preview, p, edge)
        }
        for ((which, name) in EDGES) {
            val chosen = which == edge
            val at = when (which) {
                PageEdge.LEFT -> Alignment.CenterStart; PageEdge.RIGHT -> Alignment.CenterEnd
                PageEdge.TOP -> Alignment.TopCenter; PageEdge.BOTTOM -> Alignment.BottomCenter
            }
            Box(Modifier.align(at).padding(Space.s4).height(26.dp).clip(uiShape(Space.s6))
                .background(if (chosen) p.selectionBackground else Color.Transparent)
                .selectable(chosen, role = Role.RadioButton) { edge = which }.padding(horizontal = Space.s8), contentAlignment = Alignment.Center) {
                PanelText(text(name) + " ${preview.percent(which)}%", color = if (chosen) p.selectionForeground else p.secondary, size = TextSize.label)
            }
        }
    }
    Spacer(Modifier.height(Space.s12))
    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(Space.s12)) {
        if (!allPages) PanelChip(text("default_choice"), own.edge(edge) == null) { editor.panels.setMargins(false, own.withEdge(edge, null)) }
        Column(Modifier.weight(1f)) {
            key(edge, allPages) {
                PanelSlider(text(EDGES.first { it.first == edge }.second), preview.percent(edge), 0..100, { "$it%" }, held = true, moving = { moving = it }) {
                    editor.panels.setMargins(allPages, own.withEdge(edge, it / 100.0))
                }
            }
        }
    }
}

/** A sheet [aspect] times as tall as wide, with [margins] laid outside it, fitted into [area]. */
private fun DrawScope.marginPage(area: Rect, aspect: Float, margins: PageMargins, p: ToolbarPalette, chosen: PageEdge?) {
    fun of(edge: PageEdge) = (margins.edge(edge) ?: 0.0).toFloat().coerceIn(0f, 1f)
    val l = of(PageEdge.LEFT); val t = of(PageEdge.TOP); val r = of(PageEdge.RIGHT); val b = of(PageEdge.BOTTOM)
    val line = 1.dp.toPx()
    val scale = minOf(area.width / (1 + l + r), area.height / (aspect * (1 + t + b)))
    val outer = Size((1 + l + r) * scale, aspect * (1 + t + b) * scale).let { Rect(Offset(area.center.x - it.width / 2, area.center.y - it.height / 2), it) }
    val sheet = Rect(outer.left + l * scale, outer.top + t * aspect * scale, outer.right - r * scale, outer.bottom - b * aspect * scale)
    drawRect(p.menu, outer.topLeft, outer.size)
    val step = maxOf(sheet.height / 14, 3 * line)
    var y = sheet.top + step
    while (y < sheet.bottom - step / 2) {
        drawLine(p.border, Offset(sheet.left + step / 2, y), Offset(sheet.right - step / 2, y), line); y += step
    }
    if (l + t + r + b > 0) drawRect(p.secondary, sheet.topLeft, sheet.size, style = Stroke(line, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4 * line, 3 * line))))
    drawRect(p.border, outer.topLeft, outer.size, style = Stroke(line))
    if (chosen == null) return
    val band = when (chosen) {
        PageEdge.LEFT -> Rect(outer.left, outer.top, sheet.left, outer.bottom)
        PageEdge.RIGHT -> Rect(sheet.right, outer.top, outer.right, outer.bottom)
        PageEdge.TOP -> Rect(outer.left, outer.top, outer.right, sheet.top)
        PageEdge.BOTTOM -> Rect(outer.left, sheet.bottom, outer.right, outer.bottom)
    }
    drawRect(p.text.copy(alpha = 0.2f), band.topLeft, band.size)
    drawRect(p.text, band.topLeft, band.size, style = Stroke(2 * line))
}

@Composable
private fun ColumnScope.ViewPage(editor: InkEditor, back: () -> Unit, filters: () -> Unit) {
    val p = LocalPanelPalette.current
    val view = editor.view
    PanelHeader("title_view", back, editor::resetView)
    PanelCaption(text("caption_viewing_mode"))
    Row(horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
        for (mode in ViewingMode.entries) {
            val on = mode == view.mode
            val ink = if (on) p.selectionForeground else p.text
            Column(
                Modifier.weight(1f).height(92.dp).clip(uiShape(12.dp)).background(if (on) p.selectionBackground else if (editor.dark) p.fill else p.strip)
                    .selectable(on, role = Role.RadioButton) { editor.changeView(view.copy(mode = mode)) },
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Space.s8, Alignment.CenterVertically),
            ) {
                ModePicture(mode, ink, if (on) ink else p.secondary, 56f)
                PanelText(text(mode.label), color = ink, size = TextSize.body, weight = if (on) FontWeight.Medium else null)
            }
        }
    }
    Spacer(Modifier.height(Space.s12))
    PanelSegmented(listOf(text("scroll_up_down"), text("turn_sideways")), if (view.verticalScroll) 0 else 1) { editor.changeView(view.copy(verticalScroll = it == 0)) }
    Spacer(Modifier.height(Space.s12))
    PanelCard(PaddingValues(0.dp)) {
        PanelSwitch(text("caption_free_movement"), view.freeMovement) { editor.changeView(view.copy(freeMovement = it)) }
        CardDivider()
        PanelSwitch(text("caption_scrollbar"), view.scrollbar) { editor.changeView(view.copy(scrollbar = it)) }
        CardDivider()
        if (view.verticalScroll) PanelSwitch(text("caption_autoscroll"), editor.autoScroll) { editor.autoScroll = it }
        if (editor.autoScroll) Column(Modifier.padding(horizontal = Space.s12)) {
            PanelSlider(text("caption_autoscroll_speed"), AppPreferences.autoScrollSpeed, IosPreferencesState.AUTOSCROLL_RANGE, ::speed, onChange = AppPreferences::updateAutoScrollSpeed)
        }
        if (editor.hasPdf) {
            CardDivider()
            NavRow(text("pdf_color_filter"), filterSummary(view), filters) { Image(XnotesIcons.contrast, null, Modifier.size(22.dp), colorFilter = ColorFilter.tint(p.text)) }
        }
    }
    Spacer(Modifier.height(Space.s12))
    PanelCaption(text("caption_turn_view"))
    PanelSegmented(NoteView.ROTATIONS.map { "$it°" }, NoteView.ROTATIONS.indexOf(view.rotation)) { editor.changeView(view.copy(rotation = NoteView.ROTATIONS[it])) }
    val asDefault = view == noteViews.defaults
    // Offered once this note differs from the rest; taking it makes the two agree.
    if (!asDefault) {
        Spacer(Modifier.height(Space.s8))
        PanelChip(text("default_for_all_notes")) { noteViews.defaults = view; editor.defaultsChanged() }
    }
}

/** Sheets as the mode lays them out, [span] points across; a cover's missing half is dashed. */
@Composable
private fun ModePicture(mode: ViewingMode, ink: Color, line: Color, span: Float) = Canvas(Modifier.size(span.dp, (span * 36 / 56).dp)) {
    val unit = size.width / 56f
    fun sheet(x: Float, there: Boolean) {
        val at = Offset(x * unit, 2 * unit); val box = Size(18 * unit, 32 * unit); val round = CornerRadius(2 * unit)
        if (there) drawRoundRect(ink.copy(alpha = 0.25f), at, box, round)
        drawRoundRect(line, at, box, round, style = Stroke(1.4f * unit, pathEffect = if (there) null else PathEffect.dashPathEffect(floatArrayOf(2.5f * unit, 2.5f * unit))))
    }
    when (mode) {
        ViewingMode.SINGLE -> sheet(19f, true)
        ViewingMode.DOUBLE -> { sheet(9f, true); sheet(29f, true) }
        ViewingMode.COVER -> { sheet(9f, false); sheet(29f, true) }
    }
}

private fun filterSummary(view: NoteView) = buildList {
    if (view.contrast != 100) add(text("filter_contrast") + " ${view.contrast}%")
    if (view.invert != 0) add(text("filter_invert") + " ${view.invert}%")
    if (view.brightness != 100) add(text("filter_brightness") + " ${view.brightness}%")
    if (view.sepia != 0) add(text("filter_sepia") + " ${view.sepia}%")
    if (view.multiply != NoteView.MULTIPLY_OFF) add(text("filter_multiply"))
    if (view.screen != NoteView.SCREEN_OFF) add(text("filter_screen"))
}.joinToString(" · ").ifEmpty { text("off") }

@Composable
private fun ColumnScope.FiltersPage(editor: InkEditor, back: () -> Unit) {
    val view = editor.view
    PanelHeader("pdf_color_filter", back) {
        val plain = NoteView()
        editor.changeView(view.copy(contrast = plain.contrast, invert = plain.invert, brightness = plain.brightness, sepia = plain.sepia,
            multiply = plain.multiply, screen = plain.screen, keepImages = plain.keepImages))
    }
    // Applied as the finger lifts: every change draws the PDF again.
    @Composable fun Filter(key: String, value: Int, max: Int, change: (Int) -> NoteView) =
        PanelSlider(text(key), value, 0..max, { "$it%" }, held = true) { editor.changeView(change(it)) }
    Filter("filter_contrast", view.contrast, 200) { view.copy(contrast = it) }
    Filter("filter_invert", view.invert, 100) { view.copy(invert = it) }
    Filter("filter_brightness", view.brightness, 200) { view.copy(brightness = it) }
    Filter("filter_sepia", view.sepia, 200) { view.copy(sepia = it) }
    BlendRow("filter_multiply", view.multiply, NoteView.MULTIPLY_OFF) { editor.changeView(view.copy(multiply = it)) }
    CardDivider(Space.s4)
    BlendRow("filter_screen", view.screen, NoteView.SCREEN_OFF) { editor.changeView(view.copy(screen = it)) }
    CardDivider(Space.s4)
    PanelSwitch(text("keep_images"), view.keepImages) { editor.changeView(view.copy(keepImages = it)) }
}

/** A blend filter. Off is the blend's own identity colour, so it needs no switch. */
@Composable
private fun BlendRow(label: String, value: Rgba, off: Rgba, onChange: (Rgba) -> Unit) {
    val p = LocalPanelPalette.current
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().height(MinTouchTarget).clickable(role = Role.Button) { open = true }.padding(horizontal = Space.s4), verticalAlignment = Alignment.CenterVertically) {
        PanelText(text(label), Modifier.weight(1f))
        Box {
            if (value == off) PanelText(text("off"), color = p.secondary)
            else Spacer(Modifier.size(28.dp).clip(RoundedCornerShape(50)).background(value.compose()).border(MenuSize.hairline, p.border, RoundedCornerShape(50)))
            if (open) HomeMenu({ open = false }, width = HomeSize.colorMenuWidth) { ColorCodeChoices { open = false; onChange(it ?: off) } }
        }
    }
}

@Composable
private fun ColumnScope.LimitsPage(back: () -> Unit) {
    val prefs = AppPreferences
    PanelHeader("title_zoom_limits", back)
    @Composable fun Limit(label: String, value: Int?, start: Int, change: (Int?) -> Unit) {
        PanelSwitch(text(label), value != null) { change(if (it) start else null) }
        if (value != null) Row(Modifier.fillMaxWidth().padding(horizontal = Space.s12), verticalAlignment = Alignment.CenterVertically) {
            RoundButton(XnotesIcons.minus, text("decrease")) { change(value - 10) }
            PanelText("$value%", Modifier.weight(1f), size = TextSize.title, weight = FontWeight.Medium, align = androidx.compose.ui.text.style.TextAlign.Center)
            RoundButton(XnotesIcons.plus, text("increase")) { change(value + 10) }
        }
    }
    Limit("caption_min_zoom", prefs.minZoom, 50) { prefs.updateZoomLimits(it, prefs.maxZoom, minMoved = true) }
    CardDivider()
    Limit("caption_max_zoom", prefs.maxZoom, 400) { prefs.updateZoomLimits(prefs.minZoom, it, minMoved = false) }
}

/** The bundled and imported templates, read off the main thread; empty until they are in. */
@Composable
internal fun rememberTemplateCatalog(version: Int = 0): TemplateCatalog {
    val catalog by produceState(TemplateCatalog(emptyList()), version) {
        value = withContext(Dispatchers.Default) { runCatching { store.templates() }.getOrElse { TemplateCatalog(emptyList()) } }
    }
    return catalog
}
