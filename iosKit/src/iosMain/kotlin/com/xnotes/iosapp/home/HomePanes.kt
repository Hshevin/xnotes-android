@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.xnotes.iosapp.home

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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.xnotes.core.model.Rgba
import com.xnotes.explorer.ExplorerLayout
import com.xnotes.explorer.clockText
import com.xnotes.iosapp.IosPreferencesState
import com.xnotes.iosapp.FingerAction
import com.xnotes.iosapp.text
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.HomeSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalTime
import kotlinx.datetime.Month
import platform.Foundation.NSBundle
import platform.Foundation.NSCharacterSet
import platform.Foundation.NSString
import platform.Foundation.NSURL
import platform.Foundation.URLQueryAllowedCharacterSet
import platform.Foundation.stringByAddingPercentEncodingWithAllowedCharacters
import platform.UIKit.UIApplication
import platform.UIKit.UIDevice
import platform.UIKit.UIPasteboard

private const val REPO_URL = "https://github.com/Hshevin/xnotes-android"
private const val RELEASES_URL = "$REPO_URL/releases"
private const val ISSUES_URL = "$REPO_URL/issues/new"
private const val LICENSE_URL = "$REPO_URL/blob/master/LICENSE"
private const val UPSTREAM_URL = "https://github.com/shardulvs/xnotes-android"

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

/**
 * Preferences pane on iPad: exposes only the preferences this iPad uses (finger drawing, Apple
 * Pencil double-tap & squeeze bindings, explorer layouts, sidebar sections, date style, Trash
 * retention, named colours, per-folder view memory, and file extensions).
 */
@Composable
internal fun PreferencesPane(state: HomeState) {
    val p = LocalHome.current
    val prefs = state.prefs
    val actions = LocalActions.current
    val sheet = LocalSheet.current
    var confirmReset by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(start = HomeSize.gutter, end = HomeSize.gutter, top = Space.s8, bottom = HomeSize.bottomClearance),
        verticalArrangement = Arrangement.spacedBy(Space.s16),
    ) {
        Label(text("pref_input"), p.text, TextSize.title, Modifier.padding(top = Space.s4).semantics { heading() }, FontWeight.SemiBold)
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

        FieldTitle(text("pref_dates"))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s8), verticalArrangement = Arrangement.spacedBy(Space.s8)) {
            HomeChip(HomeWords.daysAgo(2), prefs.dateStyle == "relative") { prefs.updateDateStyle("relative") }
            val daySample = "${HomeWords.shortWeekday(DayOfWeek.WEDNESDAY)} ${clockText(HomeWords, LocalTime(17, 30), true)}"
            HomeChip(daySample, prefs.dateStyle == "day") { prefs.updateDateStyle("day") }
            HomeChip(HomeWords.dayMonthYear(16, Month.SEPTEMBER, 2026), prefs.dateStyle == "date") { prefs.updateDateStyle("date") }
        }

        FieldTitle(text("pref_keep_deleted"))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s8), verticalArrangement = Arrangement.spacedBy(Space.s8)) {
            HomeChip(text("off"), prefs.trashDays == 0) { prefs.updateTrashDays(0) }
            HomeChip(plural("days_count", 7), prefs.trashDays == 7) { prefs.updateTrashDays(7); actions.purgeTrash(7) }
            HomeChip(plural("days_count", 30), prefs.trashDays == 30) { prefs.updateTrashDays(30); actions.purgeTrash(30) }
            HomeChip(text("until_emptied"), prefs.trashDays == IosPreferencesState.TRASH_FOREVER) {
                prefs.updateTrashDays(IosPreferencesState.TRASH_FOREVER)
            }
        }

        FieldTitle(text("name_a_colour"))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s8), verticalArrangement = Arrangement.spacedBy(Space.s8)) {
            actions.colorNames.entries.sortedBy { it.value.lowercase() }.forEach { (c, name) ->
                val chipShape = RoundedCornerShape(HomeSize.chipCorner)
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
            OptionSwitch(text("pref_show_extensions"), prefs.showExtensions) { prefs.updateShowExtensions(it) }
        }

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
    val shape = RoundedCornerShape(HomeSize.tileCorner)
    Column(Modifier.fillMaxWidth().widthIn(max = 640.dp).clip(shape).background(p.surface).border(HomeSize.hairline, p.border, shape), content = content)
}

@Composable
private fun PrefDivider() = Box(Modifier.fillMaxWidth().height(HomeSize.hairline).background(LocalHome.current.border))

@Composable
private fun SectionTitle(label: String) =
    Label(label, LocalHome.current.text, TextSize.title, Modifier.padding(top = Space.s8).semantics { heading() }, FontWeight.SemiBold)

@Composable
private fun FieldTitle(label: String) =
    Label(label, LocalHome.current.textDim, TextSize.body, weight = FontWeight.Medium)

@Composable
private fun GestureRow(
    label: String, current: String, choices: List<String> = IosPreferencesState.PENCIL_ACTIONS.toList(),
    describe: (String) -> String = ::pencilActionLabel, onPick: (String) -> Unit,
) {
    val p = LocalHome.current
    var open by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(HomeSize.chipCorner)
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

/**
 * About pane matching Android's `AboutPane`: app mark, tagline, tappable version string,
 * feedback links, and upstream MIT license credit.
 */
@Composable
internal fun AboutPane(state: HomeState) {
    val p = LocalHome.current
    val version = remember {
        val info = NSBundle.mainBundle.infoDictionary
        val short = (info?.get("CFBundleShortVersionString") as? String).orEmpty()
        val build = (info?.get("CFBundleVersion") as? String).orEmpty()
        when {
            short.isNotEmpty() && build.isNotEmpty() -> "$short ($build)"
            short.isNotEmpty() -> short
            else -> "0.9.9"
        }
    }
    fun openUrl(raw: String) {
        val url = NSURL.URLWithString(raw) ?: return
        UIApplication.sharedApplication.openURL(url, options = emptyMap<Any?, Any>(), completionHandler = null)
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = HomeSize.gutter, vertical = Space.s24),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.widthIn(max = 440.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            val markShape = RoundedCornerShape(18.dp)
            Box(
                Modifier.size(72.dp).clip(markShape).background(p.selectionBackground),
                contentAlignment = Alignment.Center,
            ) {
                Icon(XnotesIcons.edit, p.selectionForeground, 34.dp)
            }
            Spacer(Modifier.height(Space.s16))
            Label("xnotes", p.text, TextSize.display, weight = FontWeight.Bold)
            Spacer(Modifier.height(Space.s4))
            Label(text("ipad_tagline"), p.textDim, TextSize.body, lines = 2, align = TextAlign.Center)
            Spacer(Modifier.height(Space.s8))
            Row(
                Modifier.heightIn(min = MinTouchTarget).clip(RoundedCornerShape(HomeSize.chipCorner))
                    .clickable(role = Role.Button) {
                        UIPasteboard.generalPasteboard.string = "xnotes $version"
                        state.say(text("version_copied"))
                    }
                    .padding(horizontal = Space.s12),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s6),
            ) {
                Label(fmt("version_n", version), p.textDim, TextSize.label)
                Icon(XnotesIcons.copy, p.textDim, 13.dp)
            }

            Spacer(Modifier.height(Space.s32))
            Label(text("help_make_better"), p.text, TextSize.title, Modifier.semantics { heading() }, FontWeight.Bold)
            Spacer(Modifier.height(Space.s16))
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
                AboutCard(XnotesIcons.bug, text("report_bug")) { openUrl(bugUrl(version)) }
                AboutCard(XnotesIcons.idea, text("request_feature")) { openUrl(featureUrl()) }
                AboutCard(XnotesIcons.download, text("releases")) { openUrl(RELEASES_URL) }
            }

            Spacer(Modifier.height(Space.s24))
            Row(
                Modifier.heightIn(min = MinTouchTarget).clip(RoundedCornerShape(HomeSize.chipCorner))
                    .clickable(role = Role.Button) { openUrl(REPO_URL) }.padding(horizontal = Space.s12),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Label(text("enjoying_xnotes"), p.textDim, TextSize.label)
                Spacer(Modifier.width(Space.s4))
                Label(text("star_on_github"), p.text, TextSize.label, weight = FontWeight.Medium)
            }

            Spacer(Modifier.height(Space.s8))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.heightIn(min = MinTouchTarget).clickable(role = Role.Button) { openUrl(LICENSE_URL) }.padding(horizontal = Space.s8), contentAlignment = Alignment.Center) {
                    Label(text("mit_license"), p.textDim, TextSize.caption)
                }
                Label("·", p.textDim, TextSize.caption)
                Box(Modifier.heightIn(min = MinTouchTarget).clickable(role = Role.Button) { openUrl(UPSTREAM_URL) }.padding(horizontal = Space.s8), contentAlignment = Alignment.Center) {
                    Label(text("upstream_project"), p.textDim, TextSize.caption)
                }
            }
        }
    }
}

@Composable
private fun RowScope.AboutCard(icon: ImageVector, label: String, onClick: () -> Unit) {
    val p = LocalHome.current
    val shape = RoundedCornerShape(HomeSize.tileCorner)
    Column(
        Modifier.weight(1f).fillMaxHeight().heightIn(min = 84.dp).clip(shape).background(p.surface)
            .border(HomeSize.hairline, p.border, shape).clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = Space.s16, horizontal = Space.s8),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, p.text, 22.dp)
        Spacer(Modifier.height(Space.s8))
        Label(label, p.text, TextSize.label, lines = 2, align = TextAlign.Center)
    }
}

private fun encodeQuery(value: String): String =
    (value as NSString).stringByAddingPercentEncodingWithAllowedCharacters(NSCharacterSet.URLQueryAllowedCharacterSet) ?: value

private fun bugUrl(version: String): String {
    val dev = UIDevice.currentDevice
    val body = "**What happened?**\n\n\n**Steps to reproduce**\n1.\n2.\n\n**What did you expect instead?**\n\n\n---\nxnotes $version\n${dev.model} (${dev.systemName} ${dev.systemVersion})"
    return "$ISSUES_URL?title=${encodeQuery("[Bug] ")}&body=${encodeQuery(body)}"
}

private fun featureUrl(): String {
    val body = "**What would you like xnotes to do?**\n\n"
    return "$ISSUES_URL?title=${encodeQuery("[Feature] ")}&body=${encodeQuery(body)}"
}
