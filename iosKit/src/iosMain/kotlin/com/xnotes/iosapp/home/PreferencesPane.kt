@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.xnotes.iosapp.home

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.uikit.LocalUIViewController
import androidx.compose.ui.unit.dp
import com.xnotes.core.model.Orientation
import com.xnotes.core.model.PageSize
import com.xnotes.core.util.DocumentKind
import com.xnotes.core.util.NameTemplate
import com.xnotes.explorer.ExplorerLayout
import com.xnotes.explorer.clockText
import com.xnotes.iosapp.AppIcon
import com.xnotes.iosapp.CodeColors
import com.xnotes.iosapp.FingerAction
import com.xnotes.iosapp.IosPreferencesState
import com.xnotes.iosapp.SettingsTransfer
import com.xnotes.iosapp.UserFonts
import com.xnotes.iosapp.settingsTransfer
import com.xnotes.iosapp.text
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.HomeSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.iosapp.ui.theme.uiShape
import com.xnotes.kio.KFiles
import com.xnotes.settings.CornerStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalTime
import kotlinx.datetime.Month
import platform.UniformTypeIdentifiers.UTType
import platform.UniformTypeIdentifiers.UTTypeFont
import platform.UniformTypeIdentifiers.UTTypePlainText
import platform.UniformTypeIdentifiers.UTTypeZIP

private fun pencilActionLabel(action: String): String = text(when (action) {
    IosPreferencesState.ACTION_SYSTEM -> "pencil_follow_system"
    "toggle_eraser" -> "toggle_eraser"
    "toggle_previous" -> "toggle_previous"
    "pen" -> "pen"
    "highlighter" -> "highlighter"
    "eraser" -> "eraser"
    "select" -> "select"
    "lasso" -> "lasso"
    "undo" -> "undo"
    "redo" -> "redo"
    IosPreferencesState.ACTION_NONE -> "off"
    else -> "pencil_follow_system"
})

/** Everything this iPad lets its user set, in the order Android lists it. */
@Composable
internal fun PreferencesPane(state: HomeState) {
    val p = LocalHome.current
    val prefs = state.prefs
    val actions = LocalActions.current
    val sheet = LocalSheet.current
    val scroll = rememberScrollState()
    var confirmReset by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxSize().verticalScroll(scroll)
            .padding(start = HomeSize.gutter, end = HomeSize.gutter, top = Space.s8, bottom = HomeSize.bottomClearance),
        verticalArrangement = Arrangement.spacedBy(Space.s16),
    ) {
        Label(text("pref_general"), p.text, TextSize.title, Modifier.padding(top = Space.s4).semantics { heading() }, FontWeight.SemiBold)
        FieldTitle(text("pref_ui_theme"))
        Choices(IosPreferencesState.APPEARANCES, prefs.appearance, { text("theme_$it") }) { prefs.appearance = it }
        FieldTitle(text("pref_corners"))
        Choices(CornerStyle.entries, prefs.corners, { text("corners_${it.id}") }) { prefs.corners = it }
        FieldTitle(text("pref_app_icon"))
        AppIconPreference(state)
        FieldTitle(text("pref_new_split_position"))
        Choices(IosPreferencesState.SPLIT_POSITIONS, prefs.splitPosition, { text("split_position_$it") }) { prefs.splitPosition = it }

        SectionTitle(text("pref_input"))
        PrefCard {
            OptionSwitch(text("finger_drawing"), prefs.fingerDrawing) { prefs.updateFingerDrawing(it) }
            PrefDivider()
            GestureRow(text("pencil_double_tap"), prefs.doubleTapAction) { prefs.updateDoubleTap(it) }
            PrefDivider()
            GestureRow(text("pencil_squeeze"), prefs.squeezeAction) { prefs.updateSqueeze(it) }
            for (count in 2..4) {
                PrefDivider()
                GestureRow(text("finger_tap_$count"), prefs.tap(count).name,
                    choices = FingerAction.entries.filter { it != FingerAction.TABS || prefs.tabsEnabled }.map { it.name },
                    describe = { text(FingerAction.valueOf(it).label) },
                ) { prefs.updateTap(count, FingerAction.valueOf(it)) }
            }
            PrefDivider()
            OptionSwitch(text("keep_screen_on"), prefs.keepAwake, prefs::updateKeepAwake)
            PrefDivider()
            OptionSwitch(text("scroll_momentum"), prefs.momentum, prefs::updateMomentum)
            PrefDivider()
            OptionSwitch(text("show_minimap"), prefs.minimap, prefs::updateMinimap)
        }
        FieldTitle(text("pref_zoom_lock_pan"))
        Choices(IosPreferencesState.LOCK_PANS, prefs.zoomLockPan, { pan ->
            when (pan) {
                "single" -> text("pan_single")
                "double" -> text("pan_two")
                else -> text("pan_none")
            }
        }) { prefs.zoomLockPan = it }

        SectionTitle(text("pref_new_notes"))
        NoteNamePreference(state)

        SectionTitle(text("pref_page"))
        FieldTitle(text("pref_default_page_size"))
        PageSizePreference(prefs)
        PrefCard { OptionSwitch(text("pref_hide_page_borders"), prefs.hidePageBorders) { prefs.hidePageBorders = it } }

        SectionTitle(text("ai_label"))
        com.xnotes.iosapp.AiSettingsPreferencesRow(dark = p.sheet == Color.Black)

        SectionTitle(text("pref_home_explorer"))
        FieldTitle(text("pref_default_layout"))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s8), verticalArrangement = Arrangement.spacedBy(Space.s8)) {
            ExplorerLayout.entries.forEach { l ->
                HomeChip(layoutLabel(l), state.defaultView.layout == l, layoutIcon(l)) {
                    state.setDefaultLayout(l)
                }
            }
        }

        FieldTitle(text("pref_switcher_layouts"))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s8), verticalArrangement = Arrangement.spacedBy(Space.s8)) {
            ExplorerLayout.entries.forEach { l ->
                val on = l in prefs.switcherLayouts
                HomeChip(layoutLabel(l), on, if (on) XnotesIcons.check else XnotesIcons.plus) {
                    val next = if (on) prefs.switcherLayouts - l else prefs.switcherLayouts + l
                    if (next.isNotEmpty()) prefs.updateSwitcherLayouts(next)
                }
            }
        }

        FieldTitle(text("pref_sidebar_sections"))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s8), verticalArrangement = Arrangement.spacedBy(Space.s8)) {
            HomeChip(text("recent"), prefs.sidebarRecent, if (prefs.sidebarRecent) XnotesIcons.check else XnotesIcons.plus) {
                prefs.updateSidebarRecent(!prefs.sidebarRecent)
            }
            HomeChip(text("pinned"), prefs.sidebarPinned, if (prefs.sidebarPinned) XnotesIcons.check else XnotesIcons.plus) {
                prefs.updateSidebarPinned(!prefs.sidebarPinned)
            }
            HomeChip(text("toolbar_colours"), prefs.sidebarColours, if (prefs.sidebarColours) XnotesIcons.check else XnotesIcons.plus) {
                prefs.updateSidebarColours(!prefs.sidebarColours)
            }
            if (prefs.trashDays != 0) {
                HomeChip(text("trash"), prefs.sidebarTrash, if (prefs.sidebarTrash) XnotesIcons.check else XnotesIcons.plus) {
                    prefs.updateSidebarTrash(!prefs.sidebarTrash)
                }
            }
        }

        FieldTitle(text("pref_home_opens_to"))
        Choices(IosPreferencesState.HOME_STARTS, prefs.homeOpensTo, { start ->
            when (start) {
                "last" -> text("last_folder")
                "shelves" -> text("recent_and_pinned")
                else -> text("top_folder")
            }
        }) { prefs.homeOpensTo = it }

        FieldTitle(text("pref_dates"))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s8), verticalArrangement = Arrangement.spacedBy(Space.s8)) {
            HomeChip(HomeWords.daysAgo(2), prefs.dateStyle == "relative") { prefs.updateDateStyle("relative") }
            val daySample = "${HomeWords.shortWeekday(DayOfWeek.WEDNESDAY)} ${clockText(HomeWords, LocalTime(17, 30), true)}"
            HomeChip(daySample, prefs.dateStyle == "day") { prefs.updateDateStyle("day") }
            HomeChip(HomeWords.dayMonthYear(16, Month.SEPTEMBER, 2026), prefs.dateStyle == "date") { prefs.updateDateStyle("date") }
        }

        FieldTitle(text("pref_tapping_file"))
        Choices(listOf(false, true), prefs.tapPreviews, { text(if (it) "tap_previews" else "tap_opens") }) { prefs.tapPreviews = it }

        FieldTitle(text("pref_keep_deleted"))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s8), verticalArrangement = Arrangement.spacedBy(Space.s8)) {
            HomeChip(text("off"), prefs.trashDays == 0) { prefs.updateTrashDays(0) }
            HomeChip(plural("days_count", 7), prefs.trashDays == 7) { prefs.updateTrashDays(7); actions.purgeTrash(7) }
            HomeChip(plural("days_count", 30), prefs.trashDays == 30) { prefs.updateTrashDays(30); actions.purgeTrash(30) }
            HomeChip(text("until_emptied"), prefs.trashDays == IosPreferencesState.TRASH_FOREVER) {
                prefs.updateTrashDays(IosPreferencesState.TRASH_FOREVER)
            }
        }

        FieldTitle(text("pref_colour_names"))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s8), verticalArrangement = Arrangement.spacedBy(Space.s8)) {
            actions.colorNames.entries.sortedBy { it.value.lowercase() }.forEach { (c, name) ->
                val chipShape = uiShape(HomeSize.chipCorner)
                Row(
                    Modifier.height(HomeSize.chip).clip(chipShape).background(p.surface)
                        .border(HomeSize.hairline, p.border, chipShape)
                        .clickable(role = Role.Button) { sheet.value = HomeSheet.NameColor(c) }
                        .padding(horizontal = Space.s12),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.s8),
                ) {
                    Box(Modifier.size(10.dp).clip(CircleShape).background(codeTint(c, p.sheet == Color.Black)))
                    Label(name, p.text, TextSize.bodyLarge)
                }
            }
            var picking by remember { mutableStateOf(false) }
            Box {
                HomeChip(text("name_a_colour"), false, XnotesIcons.plus) { picking = true }
                if (picking) HomeMenu({ picking = false }, width = HomeSize.colorMenuWidth) {
                    ColorCodeChoices { c ->
                        picking = false
                        if (c != null) sheet.value = HomeSheet.NameColor(c)
                    }
                }
            }
        }

        PrefCard {
            OptionSwitch(text("pref_per_folder_views"), prefs.perFolderViews) { state.setEveryFolder(!it) }
            PrefDivider()
            OptionSwitch(text("pref_tabs"), prefs.tabsEnabled) { prefs.updateTabs(it) }
            PrefDivider()
            OptionSwitch(text("pref_show_folder_counts"), prefs.showFolderCounts) { prefs.showFolderCounts = it }
            PrefDivider()
            OptionSwitch(text("pref_show_extensions"), prefs.showExtensions) { prefs.updateShowExtensions(it) }
        }

        SectionTitle(text("pref_pdf_export"))
        PrefCard { OptionSwitch(text("pref_pdf_heading_bookmarks"), prefs.pdfHeadingBookmarks) { prefs.pdfHeadingBookmarks = it } }

        SectionTitle(text("pref_code"))
        CodePreference(state)

        SectionTitle(text("pref_fonts"))
        FontPreference(state)

        SectionTitle(text("pref_toolbar"))
        ToolbarPreference(prefs, scroll)

        SectionTitle(text("pref_backup"))
        BackupPreference(state)

        Box(Modifier.padding(top = Space.s8)) {
            HomeChip(text("reset_to_defaults"), false) { confirmReset = true }
        }
    }
    if (confirmReset) {
        ConfirmDialog(
            title = text("reset_defaults_confirm"),
            body = text("reset_defaults_body"),
            confirm = text("reset_to_defaults"),
            onConfirm = {
                confirmReset = false
                prefs.reset()
                state.resetAllViews()
            },
            onDismiss = { confirmReset = false },
        )
    }
}

@Composable
private fun PrefCard(content: @Composable ColumnScope.() -> Unit) {
    val p = LocalHome.current
    val shape = uiShape(HomeSize.tileCorner)
    Column(Modifier.fillMaxWidth().widthIn(max = 640.dp).clip(shape).background(p.sheet).border(HomeSize.hairline, p.border, shape), content = content)
}

@Composable
private fun PrefDivider() = Box(Modifier.fillMaxWidth().height(HomeSize.hairline).background(LocalHome.current.border))

@Composable
private fun SectionTitle(label: String) =
    Label(label, LocalHome.current.text, TextSize.title, Modifier.padding(top = Space.s8).semantics { heading() }, FontWeight.SemiBold)

@Composable
internal fun FieldTitle(label: String) =
    Label(label, LocalHome.current.textDim, TextSize.body, weight = FontWeight.Medium)

@Composable
private fun GestureRow(
    label: String, current: String, choices: List<String> = IosPreferencesState.PENCIL_ACTIONS.toList(),
    describe: (String) -> String = ::pencilActionLabel, onPick: (String) -> Unit,
) {
    val p = LocalHome.current
    var open by remember { mutableStateOf(false) }
    val shape = uiShape(HomeSize.chipCorner)
    Row(
        Modifier.fillMaxWidth().heightIn(min = MinTouchTarget).clickable(role = Role.DropdownList) { open = !open }
            .padding(horizontal = Space.s12),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Label(label, p.text, TextSize.bodyLarge, Modifier.weight(1f))
        Box {
            Row(
                Modifier.height(38.dp).clip(shape).background(p.sheet).border(HomeSize.hairline, if (open) p.text else p.border, shape)
                    .padding(start = Space.s12, end = Space.s8),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s6),
            ) {
                Label(describe(current), p.text, TextSize.body)
                Icon(if (open) XnotesIcons.chevronUp else XnotesIcons.chevronDown, p.textDim, 14.dp)
            }
            if (open) HomeMenu({ open = false }, width = 260.dp) {
                choices.forEach { option ->
                    MenuRow(describe(option), chosen = option == current) { open = false; onPick(option) }
                }
            }
        }
    }
}

@Composable
internal fun <T> Choices(options: List<T>, chosen: T, label: (T) -> String, onPick: (T) -> Unit) =
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s8), verticalArrangement = Arrangement.spacedBy(Space.s8)) {
        options.forEach { option -> HomeChip(label(option), option == chosen) { onPick(option) } }
    }

@Composable
internal fun Help(key: String) = Label(text(key), LocalHome.current.textDim, TextSize.body, Modifier.widthIn(max = 640.dp), lines = 8)

private val NAME_TEMPLATES = listOf(NameTemplate.DEFAULT, "note_YYYY-MM-DD", "note_YYYY-MM-DD_HH-mm")

@Composable
private fun NoteNamePreference(state: HomeState) {
    val p = LocalHome.current
    val prefs = state.prefs
    val shape = uiShape(HomeSize.chipCorner)
    FieldTitle(text("pref_filename_template"))
    Help("pref_filename_template_help")
    Box(Modifier.width(320.dp).heightIn(min = MinTouchTarget).clip(shape).background(p.surface).border(HomeSize.hairline, p.border, shape)
        .padding(horizontal = Space.s12), contentAlignment = Alignment.CenterStart) {
        if (prefs.noteNameTemplate.isEmpty()) Label(NameTemplate.DEFAULT, p.textDim, TextSize.title)
        BasicTextField(prefs.noteNameTemplate, { prefs.noteNameTemplate = it }, Modifier.fillMaxWidth().semantics { contentDescription = text("pref_filename_template") },
            singleLine = true, textStyle = TextStyle(color = p.text, fontSize = TextSize.title), cursorBrush = SolidColor(p.text), keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done))
    }
    Choices(NAME_TEMPLATES, prefs.noteNameTemplate, { it }) { prefs.noteNameTemplate = it }
    Label(fmt("pref_next_note_named", suggestedNoteName(state.current, prefs.noteNameTemplate) + DocumentKind.NOTE.suffix), p.textDim, TextSize.body)
}

@Composable
private fun PageSizePreference(prefs: IosPreferencesState) {
    val page = prefs.newPage
    val range = PageSize.CUSTOM_MIN_MM..PageSize.CUSTOM_MAX_MM
    var w by remember { mutableStateOf(mmText(page.customWidthMm)) }
    var h by remember { mutableStateOf(mmText(page.customHeightMm)) }
    val portrait = if (page.size == PageSize.CUSTOM) page.customWidthMm <= page.customHeightMm else page.orientation == Orientation.PORTRAIT
    fun custom(nextW: String, nextH: String) {
        w = nextW; h = nextH
        val x = nextW.toDoubleOrNull()?.takeIf { it in range } ?: return
        val y = nextH.toDoubleOrNull()?.takeIf { it in range } ?: return
        prefs.newPage = prefs.newPage.copy(customWidthMm = x, customHeightMm = y)
    }
    SizeControls(
        size = page.size, portrait = portrait,
        pageMm = if (portrait) page.size.shortMm to page.size.longMm else page.size.longMm to page.size.shortMm,
        customW = w, customH = h, range = range,
        onSize = { prefs.newPage = page.copy(size = it) },
        onOrientation = { next ->
            if (page.size != PageSize.CUSTOM) prefs.newPage = page.copy(orientation = next)
            else if ((next == Orientation.PORTRAIT) != portrait) custom(h, w)
        },
        onCustomW = { custom(it, h) }, onCustomH = { custom(w, it) },
    )
}

@Composable
private fun AppIconPreference(state: HomeState) {
    val p = LocalHome.current
    var now by remember { mutableStateOf(AppIcon.current) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s12), verticalArrangement = Arrangement.spacedBy(Space.s12)) {
        AppIcon.entries.forEach { icon ->
            val on = icon == now
            val picture = remember(icon) { icon.picture() } ?: return@forEach
            Box(
                Modifier.size(72.dp).border(if (on) 2.dp else 0.dp, if (on) p.text else Color.Transparent, RoundedCornerShape(18.dp)).padding(Space.s4)
                    .clip(RoundedCornerShape(14.dp)).border(HomeSize.hairline, p.border, RoundedCornerShape(14.dp))
                    .clickable(role = Role.RadioButton) { icon.use { done -> if (done) now = icon else state.say(text("app_icon_failed")) } }
                    .semantics { contentDescription = text(icon.label); selected = on },
            ) { Image(picture, null, Modifier.fillMaxSize()) }
        }
    }
}

@Composable
private fun CodePreference(state: HomeState) {
    val controller = LocalUIViewController.current
    val scope = rememberCoroutineScope()
    val picker = remember { FilePicker() }
    PrefCard { OptionSwitch(text("pref_code_highlighting"), CodeColors.enabled) { CodeColors.enabled = it } }
    FieldTitle(text("pref_code_theme"))
    Help("pref_code_theme_help")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s8), verticalArrangement = Arrangement.spacedBy(Space.s8)) {
        HomeChip(text("default_choice"), CodeColors.themeName == null) { CodeColors.resetTheme() }
        CodeColors.themeName?.let { HomeChip(it, true) {} }
        HomeChip(text("import_theme"), false, XnotesIcons.plus) {
            picker.pick(controller, listOfNotNull(UTType.typeWithFilenameExtension("toml"), UTTypePlainText)) { paths ->
                val file = paths.firstOrNull() ?: return@pick
                scope.launch {
                    val bytes = withContext(Dispatchers.Default) { runCatching { KFiles.system.read(file) { readByteArray() } }.getOrNull().also { runCatching { KFiles.system.delete(file) } } }
                    val done = bytes != null && CodeColors.importTheme(bytes, file.name.substringBeforeLast('.'))
                    state.say(text(if (done) "code_theme_imported" else "code_theme_failed"))
                }
            }
        }
    }
}

@Composable
private fun FontPreference(state: HomeState) {
    val p = LocalHome.current
    val controller = LocalUIViewController.current
    val scope = rememberCoroutineScope()
    val picker = remember { FilePicker() }
    Help("pref_fonts_help")
    HomeChip(text("import_font"), false, XnotesIcons.plus) {
        picker.pick(controller, listOfNotNull(UTTypeFont)) { paths ->
            val file = paths.firstOrNull() ?: return@pick
            scope.launch {
                val bytes = withContext(Dispatchers.Default) { runCatching { KFiles.system.read(file) { readByteArray() } }.getOrNull().also { runCatching { KFiles.system.delete(file) } } }
                val result = bytes?.let { UserFonts.import(it, file.name) }
                state.say(when (result) {
                    is UserFonts.Result.Added -> fmt("font_imported", result.font.face.id)
                    is UserFonts.Result.Refused -> when (result.problem) {
                        UserFonts.Problem.UNNAMED -> text("font_err_unnamed")
                        UserFonts.Problem.BUILT_IN -> fmt("font_err_built_in", result.name)
                        UserFonts.Problem.UNREADABLE -> text("font_err_unreadable")
                    }
                    null -> text("font_err_unreadable")
                })
            }
        }
    }
    if (UserFonts.all.isNotEmpty()) PrefCard {
        UserFonts.all.forEachIndexed { i, font ->
            if (i > 0) PrefDivider()
            Row(Modifier.fillMaxWidth().heightIn(min = MinTouchTarget).padding(start = Space.s12, end = Space.s4), verticalAlignment = Alignment.CenterVertically) {
                Label(font.face.id + if (font.mono) text("mono_suffix") else "", p.text, TextSize.bodyLarge, Modifier.weight(1f))
                HomeIconButton(XnotesIcons.trash, text("remove") + " " + font.face.id) { UserFonts.remove(font.face) }
            }
        }
    }
}

@Composable
private fun BackupPreference(state: HomeState) {
    val controller = LocalUIViewController.current
    val scope = rememberCoroutineScope()
    val picker = remember { FilePicker() }
    var incoming by remember { mutableStateOf<SettingsTransfer.Backup?>(null) }
    Help("pref_backup_help_ipad")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s8), verticalArrangement = Arrangement.spacedBy(Space.s8)) {
        HomeChip(text("export_settings"), false, XnotesIcons.share) {
            scope.launch {
                val file = KFiles.tempDirectory() / "xnotes-settings.zip"
                val made = withContext(Dispatchers.Default) { runCatching { settingsTransfer.export(file) }.isSuccess }
                if (made) IosShare.saveFiles(controller, listOf(file)) else state.say(text("err_export_settings"))
            }
        }
        HomeChip(text("import_settings"), false, XnotesIcons.importDoc) {
            picker.pick(controller, listOf(UTTypeZIP)) { paths ->
                val file = paths.firstOrNull() ?: return@pick
                scope.launch {
                    val read = withContext(Dispatchers.Default) { settingsTransfer.read(file).also { runCatching { KFiles.system.delete(file) } } }
                    if (read == null) state.say(text("err_import_settings")) else incoming = read
                }
            }
        }
    }
    incoming?.let { backup ->
        ConfirmDialog(text("import_settings_title"), text("import_settings_confirm"), text("import_title"), onConfirm = {
            incoming = null
            if (runCatching { settingsTransfer.apply(backup) }.isSuccess) {
                state.prefs.reload()
                state.say(text("settings_imported"))
            } else state.say(text("err_import_settings"))
        }) { incoming = null }
    }
}
