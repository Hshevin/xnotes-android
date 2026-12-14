package com.xnotes.iosapp.home

import com.xnotes.iosapp.ui.theme.MinTouchTarget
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.xnotes.iosapp.LocalWorkspace
import com.xnotes.iosapp.text
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.HomeSize
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.iosapp.ui.theme.uiShape
import com.xnotes.storage.ios.listIosDocuments
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.Path

/** A sidebar destination: what it shows and whether this iPad has it yet. */
private class Destination(
    val key: String,
    val icon: ImageVector,
    val ready: Boolean,
    val badge: Int = 0,
    val chosen: Boolean = false,
    val disabledNote: String = "coming_soon",
    val enabled: Boolean = true,
    val showZero: Boolean = false,
    val go: () -> Unit = {},
)

private fun destinations(
    state: HomeState,
    recoveries: Int,
    trash: Int,
    showRestoreTabs: Boolean = false,
    openTabs: Int = 0,
    onRestoreTabs: () -> Unit = {},
): Pair<List<Destination>, List<Destination>> {
    val prefs = state.prefs
    val home = Destination(
        "home", XnotesIcons.home, true,
        chosen = state.pane == HomePane.FILES && state.folders.isEmpty() && state.colorFilter == null && state.query == null,
    ) { state.go(state.root) }
    val top = buildList {
        add(home)
        if (showRestoreTabs) {
            add(Destination("restore_open_tabs", XnotesIcons.tabs, true, openTabs, enabled = openTabs > 0, showZero = true) { onRestoreTabs() })
        }
        add(Destination("ai_label", XnotesIcons.ai, true, chosen = state.pane == HomePane.AI) { state.show(HomePane.AI) })
        add(Destination("zotero_label", XnotesIcons.library, true, chosen = state.pane == HomePane.ZOTERO) { state.show(HomePane.ZOTERO) })
        add(Destination("recovery_materials", XnotesIcons.restore, true, recoveries, state.pane == HomePane.RECOVERY) { state.show(HomePane.RECOVERY) })
        if (prefs.sidebarRecent) {
            add(Destination("recent", XnotesIcons.clock, true, chosen = state.pane == HomePane.RECENT) { state.show(HomePane.RECENT) })
        }
    }
    val bottom = buildList {
        if (prefs.trashDays != 0 && prefs.sidebarTrash) {
            add(Destination("trash", XnotesIcons.trash, true, trash, state.pane == HomePane.TRASH) { state.show(HomePane.TRASH) })
        }
        add(Destination("preferences", XnotesIcons.sliders, true, chosen = state.pane == HomePane.PREFERENCES) { state.show(HomePane.PREFERENCES) })
        add(Destination("about", XnotesIcons.info, true, chosen = state.pane == HomePane.ABOUT) { state.show(HomePane.ABOUT) })
    }
    return top to bottom
}

private fun Destination.press(state: HomeState) = if (ready) go() else state.say(text(disabledNote))

/** Android's floating sidebar: the app's name and a fold button, the places, the folder tree under Home, and the rest below a rule. */
@Composable
internal fun HomeSidebar(state: HomeState, recoveries: Int, modifier: Modifier = Modifier) {
    val p = LocalHome.current
    val actions = LocalActions.current
    val prefs = state.prefs
    val window = LocalWorkspace.current
    val (top, bottom) = destinations(
        state, recoveries, trashCount(state),
        showRestoreTabs = window?.showRestoreTabs == true,
        openTabs = window?.openTabCount ?: 0,
    ) { window?.restoreTabs() }
    SidebarSheet(HomeSize.sidebar, modifier) {
        Row(Modifier.fillMaxWidth().height(HomeSize.header).padding(start = Space.s20, end = Space.s8), verticalAlignment = Alignment.CenterVertically) {
            WorkFolder(state, Modifier.weight(1f))
            HomeIconButton(XnotesIcons.prev, text("collapse_sidebar")) { state.toggleRail() }
        }
        Spacer(Modifier.height(Space.s8))
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            top.forEachIndexed { i, d ->
                SidebarRow(d, state, dropFolder = if (i == 0) state.root else null)
                if (i == 0) FolderTree(state, state.root, 1)
            }
            val colors = actions.colorNames.entries.sortedBy { it.value.lowercase() }
            if (prefs.sidebarColours && colors.isNotEmpty()) {
                SidebarLabel(text("toolbar_colours"))
                colors.forEach { (color, name) ->
                    val chosen = state.pane == HomePane.FILES && state.colorFilter == color
                    PlaceRow(name, chosen, null, { Box(Modifier.size(12.dp).clip(CircleShape).background(codeTint(color, p.sheet == Color.Black))) }) {
                        state.show(HomePane.FILES); state.colorFilter = color
                    }
                }
            }
            if (prefs.sidebarPinned && state.pinnedFolders.isNotEmpty()) {
                SidebarLabel(text("pinned"))
                state.pinnedFolders.forEach { f ->
                    val chosen = state.pane == HomePane.FILES && state.current == f && state.colorFilter == null && state.query == null
                    PlaceRow(f.name, chosen, f, { Icon(XnotesIcons.pin, if (chosen) p.selectionForeground else p.text, HomeSize.navIcon) }) { state.go(f) }
                }
            }
        }
        Box(Modifier.padding(horizontal = HomeSize.rowInset).fillMaxWidth().height(HomeSize.hairline).background(p.border))
        Column(Modifier.padding(vertical = Space.s8)) { bottom.forEach { SidebarRow(it, state) } }
    }
}

/** The sidebar folded to its icons, with a menu button to open it again. */
@Composable
internal fun HomeRail(state: HomeState, recoveries: Int, modifier: Modifier = Modifier) {
    val window = LocalWorkspace.current
    val (top, bottom) = destinations(
        state, recoveries, trashCount(state),
        showRestoreTabs = window?.showRestoreTabs == true,
        openTabs = window?.openTabCount ?: 0,
    ) { window?.restoreTabs() }
    SidebarSheet(HomeSize.rail, modifier) {
        Box(Modifier.fillMaxWidth().height(HomeSize.header), contentAlignment = Alignment.Center) {
            HomeIconButton(XnotesIcons.menu, text("expand_sidebar")) { state.toggleRail() }
        }
        Spacer(Modifier.height(Space.s8))
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
            top.forEachIndexed { i, d -> RailPill(d, state, dropFolder = if (i == 0) state.root else null) }
        }
        Column(Modifier.fillMaxWidth().padding(vertical = Space.s8), horizontalAlignment = Alignment.CenterHorizontally) {
            bottom.forEach { RailPill(it, state) }
        }
    }
}

@Composable
private fun SidebarSheet(width: Dp, modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
    val p = LocalHome.current
    val shape = uiShape(HomeSize.sheetCorner)
    Column(
        modifier.width(width).fillMaxHeight().padding(HomeSize.sheetMargin).clip(shape).background(p.sheet).border(HomeSize.hairline, p.border, shape),
        content = content,
    )
}

@Composable
private fun SidebarRow(d: Destination, state: HomeState, dropFolder: Path? = null) {
    val p = LocalHome.current
    val hovered = dropFolder != null && LocalDrag.current.hoveredFolder == dropFolder
    val active = d.chosen || hovered
    val fg = if (active) p.selectionForeground else p.text
    Row(
        Modifier.fillMaxWidth()
            .then(if (dropFolder != null) Modifier.folderDropTarget(dropFolder) else Modifier)
            .padding(horizontal = HomeSize.rowInset).height(HomeSize.row + Space.s4).clip(uiShape(HomeSize.rowCorner))
            .background(if (active) p.selectionBackground else Color.Transparent)
            .clickable(enabled = d.enabled, role = Role.Button) { d.press(state) }
            .semantics { if (d.chosen) selected = true }
            .padding(horizontal = Space.s12).alpha(if (d.ready && d.enabled) 1f else 0.4f),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(d.icon, fg, HomeSize.navIcon + 2.dp)
        Spacer(Modifier.width(Space.s20))
        Label(text(d.key), fg, TextSize.title, Modifier.weight(1f), if (active) FontWeight.Medium else null)
        if (d.badge > 0 || d.showZero) Label("${d.badge}", if (active) fg else p.textDim, TextSize.body)
    }
}

@Composable
private fun RailPill(d: Destination, state: HomeState, dropFolder: Path? = null) {
    val p = LocalHome.current
    val hovered = dropFolder != null && LocalDrag.current.hoveredFolder == dropFolder
    val active = d.chosen || hovered
    Box(
        Modifier.size(HomeSize.railPill, MinTouchTarget)
            .then(if (dropFolder != null) Modifier.folderDropTarget(dropFolder) else Modifier)
            .clickable(enabled = d.enabled, role = Role.Button) { d.press(state) }
            .semantics { contentDescription = text(d.key); if (d.chosen) selected = true }
            .alpha(if (d.ready && d.enabled) 1f else 0.4f),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(HomeSize.railPill, HomeSize.railPillHeight).clip(RoundedCornerShape(50))
                .background(if (active) p.selectionBackground else Color.Transparent),
            contentAlignment = Alignment.Center,
        ) { Icon(d.icon, if (active) p.selectionForeground else p.text, HomeSize.navIcon) }
    }
}

/** How many items wait in Trash, for the sidebar's count. */
@Composable
private fun trashCount(state: HomeState): Int = produceState(0, state.revision, state.prefs.trashDays) {
    value = if (state.prefs.trashDays == 0) 0 else withContext(Dispatchers.Default) { runCatching { library.listTrash().size }.getOrDefault(0) }
}.value

@Composable
private fun SidebarLabel(label: String) =
    Label(label, LocalHome.current.textDim, TextSize.label, Modifier.padding(start = Space.s20, top = Space.s16, bottom = Space.s6), FontWeight.Medium)

/** A colour or a pinned folder in the sidebar. */
@Composable
private fun PlaceRow(name: String, chosen: Boolean, dropFolder: Path?, lead: @Composable () -> Unit, onClick: () -> Unit) {
    val p = LocalHome.current
    val hovered = dropFolder != null && LocalDrag.current.hoveredFolder == dropFolder
    val active = chosen || hovered
    val fg = if (active) p.selectionForeground else p.text
    Row(
        Modifier.fillMaxWidth()
            .then(if (dropFolder != null) Modifier.folderDropTarget(dropFolder) else Modifier)
            .padding(horizontal = HomeSize.rowInset).height(HomeSize.row).clip(uiShape(HomeSize.rowCorner))
            .background(if (active) p.selectionBackground else Color.Transparent).clickable(role = Role.Button, onClick = onClick)
            .semantics { if (chosen) selected = true }.padding(horizontal = Space.s12),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(HomeSize.navIcon + 2.dp), contentAlignment = Alignment.Center) { lead() }
        Spacer(Modifier.width(Space.s20))
        Label(name, fg, TextSize.title, Modifier.weight(1f))
    }
}

/** The folders inside [dir], each opening its own folders under it when expanded. */
@Composable
private fun FolderTree(state: HomeState, dir: Path, depth: Int) {
    val folders by produceState(emptyList<com.xnotes.storage.ios.IosDocumentEntry>(), dir, state.revision) {
        value = withContext(Dispatchers.Default) { runCatching { listIosDocuments(dir).filter { it.isFolder } }.getOrDefault(emptyList()) }
    }
    folders.forEach { f ->
        val open = f.path in state.expanded
        val chosen = state.pane == HomePane.FILES && state.current == f.path && state.colorFilter == null && state.query == null
        FolderRow(
            f.path, f.name, depth, open, (f.childCount ?: 0) > 0, chosen,
            onToggle = { state.expanded = if (open) state.expanded - f.path else state.expanded + f.path },
        ) { state.go(f.path) }
        if (open) FolderTree(state, f.path, depth + 1)
    }
}

@Composable
private fun FolderRow(folder: Path, name: String, depth: Int, open: Boolean, hasChildren: Boolean, chosen: Boolean, onToggle: () -> Unit, onOpen: () -> Unit) {
    val p = LocalHome.current
    val hovered = LocalDrag.current.hoveredFolder == folder
    val active = chosen || hovered
    val fg = if (active) p.selectionForeground else p.text
    Row(
        Modifier.fillMaxWidth().folderDropTarget(folder).padding(horizontal = HomeSize.rowInset).height(HomeSize.row).clip(uiShape(HomeSize.rowCorner))
            .background(if (active) p.selectionBackground else Color.Transparent)
            .clickable(role = Role.Button, onClick = onOpen).semantics { if (chosen) selected = true }
            .padding(start = Space.s20 * depth),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(HomeSize.row).then(
                if (hasChildren) Modifier.clickable(role = Role.Button, onClick = onToggle)
                    .semantics { contentDescription = fmt(if (open) "folder_tree_collapse" else "folder_tree_expand", name) }
                else Modifier
            ),
            contentAlignment = Alignment.Center,
        ) {
            if (hasChildren) Icon(if (open) XnotesIcons.chevronDown else XnotesIcons.next, if (active) fg else p.textDim, 14.dp)
        }
        Icon(XnotesIcons.folder, fg, HomeSize.navIcon)
        Spacer(Modifier.width(Space.s12))
        Label(name, fg, TextSize.title, Modifier.weight(1f).padding(end = Space.s12))
    }
}
