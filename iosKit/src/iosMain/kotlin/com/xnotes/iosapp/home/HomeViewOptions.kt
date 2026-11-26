package com.xnotes.iosapp.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.xnotes.explorer.*
import com.xnotes.iosapp.text
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.HomeSize
import com.xnotes.iosapp.ui.theme.MenuSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import kotlin.math.roundToInt

internal fun layoutIcon(l: ExplorerLayout): ImageVector = when (l) {
    ExplorerLayout.GRID -> XnotesIcons.layoutGrid
    ExplorerLayout.GALLERY -> XnotesIcons.gallery
    ExplorerLayout.LIST -> XnotesIcons.list
    ExplorerLayout.COLUMNS -> XnotesIcons.columns
    ExplorerLayout.TIMELINE -> XnotesIcons.timeline
}

internal fun layoutLabel(l: ExplorerLayout): String = text(when (l) {
    ExplorerLayout.GRID -> "layout_grid"
    ExplorerLayout.GALLERY -> "layout_gallery"
    ExplorerLayout.LIST -> "layout_list"
    ExplorerLayout.COLUMNS -> "layout_columns"
    ExplorerLayout.TIMELINE -> "layout_timeline"
})

internal fun directionLabel(k: ExplorerSortKey, descending: Boolean): String = text(when (k) {
    ExplorerSortKey.NAME -> if (descending) "sort_z_to_a" else "sort_a_to_z"
    ExplorerSortKey.SIZE -> if (descending) "largest_first" else "smallest_first"
    else -> if (descending) "newest_first" else "oldest_first"
})

internal fun folderPlacementLabel(f: FolderPlacement): String = text(when (f) {
    FolderPlacement.TOP -> "folders_on_top"
    FolderPlacement.MIXED -> "folders_mixed"
    FolderPlacement.HIDDEN -> "folders_hidden"
})

private class RightAlignedBelow(private val edge: Int) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        val x = (anchorBounds.right - popupContentSize.width).coerceIn(edge, (windowSize.width - popupContentSize.width - edge).coerceAtLeast(edge))
        val y = (anchorBounds.bottom + edge / 2).coerceAtMost((windowSize.height - popupContentSize.height - edge).coerceAtLeast(edge))
        return IntOffset(x, y)
    }
}

/**
 * Android's View options popover: layout, tile size, whole-page thumbnails, tile badges, sort,
 * grouping, folder placement and whether one view applies across every folder.
 */
@Composable
internal fun ViewOptionsButton(state: HomeState) {
    var open by remember { mutableStateOf(false) }
    Box {
        HomeIconButton(XnotesIcons.sliders, text("view_options")) { open = !open }
        if (open) ViewOptionsPopup(state) { open = false }
    }
}

@Composable
private fun ViewOptionsPopup(state: HomeState, onDismiss: () -> Unit) {
    val p = LocalHome.current
    val view = state.view
    val layout = view.layout
    val edge = with(LocalDensity.current) { HomeSize.sheetMargin.roundToPx() }
    val outer = RoundedCornerShape(HomeSize.sheetCorner)
    Popup(popupPositionProvider = remember(edge) { RightAlignedBelow(edge) }, onDismissRequest = onDismiss, properties = PopupProperties(focusable = true)) {
        Column(
            Modifier.width(360.dp).heightIn(max = 580.dp).clip(outer).background(p.sheet).border(HomeSize.hairline, p.border, outer)
                .verticalScroll(rememberScrollState()).padding(Space.s16),
            verticalArrangement = Arrangement.spacedBy(Space.s12),
        ) {
            Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
                Label(text("toolbar_view"), p.text, TextSize.title, Modifier.weight(1f).semantics { heading() }, FontWeight.SemiBold)
                HomeChip(text("reset"), false) { state.resetView() }
            }
            OptionCard {
                PickerRow(text("opt_layout"), layoutLabel(layout), layoutIcon(layout)) { close ->
                    ExplorerLayout.entries.forEach { l ->
                        MenuRow(layoutLabel(l), layoutIcon(l), chosen = l == layout) { close(); state.setView(view.copy(layout = l)) }
                    }
                }
                if (layout != ExplorerLayout.LIST && layout != ExplorerLayout.COLUMNS) {
                    CardDivider()
                    TileSizeRow(view.tileSize) { state.setView(view.copy(tileSize = it)) }
                }
                if (layout == ExplorerLayout.LIST) {
                    CardDivider()
                    OptionSwitch(text("opt_compact_rows"), view.compactRows) { state.setView(view.copy(compactRows = it)) }
                }
                if (layout == ExplorerLayout.TIMELINE) {
                    CardDivider()
                    val createdLabel = text("sort_created")
                    val modifiedLabel = text("sort_modified")
                    PickerRow(text("opt_place_by"), if (view.timelineByCreated) createdLabel else modifiedLabel) { close ->
                        MenuRow(createdLabel, chosen = view.timelineByCreated) { close(); state.setView(view.copy(timelineByCreated = true)) }
                        MenuRow(modifiedLabel, chosen = !view.timelineByCreated) { close(); state.setView(view.copy(timelineByCreated = false)) }
                    }
                }
                if (layout == ExplorerLayout.GRID) {
                    CardDivider()
                    OptionSwitch(text("opt_whole_page_thumbs"), view.thumb == ThumbShape.PAGE) {
                        state.setView(view.copy(thumb = if (it) ThumbShape.PAGE else ThumbShape.TOP))
                    }
                }
                if (layout == ExplorerLayout.GRID || layout == ExplorerLayout.GALLERY || layout == ExplorerLayout.TIMELINE) {
                    CardDivider()
                    val full = layout != ExplorerLayout.TIMELINE
                    val shown = if (full) listOf(view.showKind, view.showPages, view.showTime, view.showSize, view.showColour)
                    else listOf(view.showKind, view.showColour)
                    PickerRow(text("opt_show_on_tiles"), fmt("shown_of", shown.count { it }, shown.size)) {
                        CheckMenuRow(text("group_kind"), view.showKind) { state.setView(view.copy(showKind = !view.showKind)) }
                        if (full) {
                            CheckMenuRow(text("show_page_count"), view.showPages) { state.setView(view.copy(showPages = !view.showPages)) }
                            CheckMenuRow(text("show_time"), view.showTime) { state.setView(view.copy(showTime = !view.showTime)) }
                            CheckMenuRow(text("sort_size"), view.showSize) { state.setView(view.copy(showSize = !view.showSize)) }
                        }
                        CheckMenuRow(text("colour_code"), view.showColour) { state.setView(view.copy(showColour = !view.showColour)) }
                    }
                }
            }
            if (layout != ExplorerLayout.TIMELINE) {
                OptionCard {
                    val shortSort = text(when (view.sortKey) {
                        ExplorerSortKey.NAME -> "sort_name"
                        ExplorerSortKey.MODIFIED -> "modified"
                        ExplorerSortKey.CREATED -> "created"
                        ExplorerSortKey.SIZE -> "sort_size"
                    })
                    Row(Modifier.fillMaxWidth().heightIn(min = MinTouchTarget).padding(horizontal = Space.s12), verticalAlignment = Alignment.CenterVertically) {
                        Label(text("sort_by"), p.text, TextSize.bodyLarge, Modifier.weight(1f))
                        var sortOpen by remember { mutableStateOf(false) }
                        Box {
                            PickerPill(shortSort, null, sortOpen) { sortOpen = !sortOpen }
                            if (sortOpen) HomeMenu({ sortOpen = false }, width = 220.dp) {
                                ExplorerSortKey.entries.forEach { k ->
                                    MenuRow(sortLabel(k), chosen = k == view.sortKey) {
                                        sortOpen = false
                                        if (k != view.sortKey) state.setView(view.copy(sortKey = k, descending = k != ExplorerSortKey.NAME))
                                    }
                                }
                                Box(Modifier.padding(vertical = Space.s4).fillMaxWidth().height(HomeSize.hairline).background(p.border))
                                val orders = if (view.sortKey == ExplorerSortKey.NAME) listOf(false, true) else listOf(true, false)
                                orders.forEach { desc ->
                                    MenuRow(directionLabel(view.sortKey, desc), chosen = desc == view.descending) {
                                        sortOpen = false; state.setView(view.copy(descending = desc))
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.width(Space.s6))
                        Box(
                            Modifier.size(40.dp).clip(RoundedCornerShape(HomeSize.chipCorner)).background(p.sheet)
                                .border(HomeSize.hairline, p.border, RoundedCornerShape(HomeSize.chipCorner))
                                .clickable(role = Role.Button) { state.setView(view.copy(descending = !view.descending)) }
                                .semantics { contentDescription = directionLabel(view.sortKey, view.descending) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(if (view.descending) XnotesIcons.arrowDown else XnotesIcons.arrowUp, p.text, 18.dp)
                        }
                    }
                    if (layout != ExplorerLayout.COLUMNS) {
                        CardDivider()
                        val groupLabelText = text(when (view.groupBy) {
                            GroupBy.NONE -> "none"
                            GroupBy.DATE -> "group_date"
                            GroupBy.KIND -> "group_kind"
                            GroupBy.COLOUR -> "colour"
                        })
                        PickerRow(text("opt_group_by"), groupLabelText) { close ->
                            GroupBy.entries.forEach { g ->
                                val lbl = text(when (g) {
                                    GroupBy.NONE -> "none"; GroupBy.DATE -> "group_date"; GroupBy.KIND -> "group_kind"; GroupBy.COLOUR -> "colour"
                                })
                                MenuRow(lbl, chosen = g == view.groupBy) { close(); state.setView(view.copy(groupBy = g)) }
                            }
                        }
                    }
                    CardDivider()
                    PickerRow(text("kind_folders"), folderPlacementLabel(view.folders)) { close ->
                        FolderPlacement.entries.forEach { f ->
                            MenuRow(folderPlacementLabel(f), chosen = f == view.folders) { close(); state.setView(view.copy(folders = f)) }
                        }
                    }
                }
            }
            OptionCard {
                OptionSwitch(text("view_every_folder"), !state.prefs.perFolderViews) { everyFolder ->
                    state.setEveryFolder(everyFolder)
                }
            }
        }
    }
}

@Composable
private fun OptionCard(content: @Composable ColumnScope.() -> Unit) {
    val p = LocalHome.current
    val shape = RoundedCornerShape(HomeSize.tileCorner)
    Column(Modifier.fillMaxWidth().clip(shape).background(p.surface).border(HomeSize.hairline, p.border, shape), content = content)
}

@Composable
private fun CardDivider() = Box(Modifier.fillMaxWidth().height(HomeSize.hairline).background(LocalHome.current.border))

@Composable
private fun PickerPill(value: String, icon: ImageVector?, open: Boolean, onClick: () -> Unit) {
    val p = LocalHome.current
    val shape = RoundedCornerShape(HomeSize.chipCorner)
    Row(
        Modifier.height(38.dp).widthIn(min = 120.dp, max = 168.dp).clip(shape).background(p.sheet)
            .border(HomeSize.hairline, if (open) p.text else p.border, shape)
            .clickable(role = Role.DropdownList, onClick = onClick).padding(start = Space.s12, end = Space.s8),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.s6),
    ) {
        if (icon != null) Icon(icon, p.text, 16.dp)
        Label(value, p.text, TextSize.body, Modifier.weight(1f))
        Icon(if (open) XnotesIcons.chevronUp else XnotesIcons.chevronDown, p.textDim, 14.dp)
    }
}

@Composable
private fun PickerRow(label: String, value: String, icon: ImageVector? = null, items: @Composable ColumnScope.(close: () -> Unit) -> Unit) {
    val p = LocalHome.current
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().heightIn(min = MinTouchTarget).padding(horizontal = Space.s12), verticalAlignment = Alignment.CenterVertically) {
        Label(label, p.text, TextSize.bodyLarge, Modifier.weight(1f))
        Box {
            PickerPill(value, icon, open) { open = !open }
            if (open) HomeMenu({ open = false }, width = 220.dp) { items { open = false } }
        }
    }
}

@Composable
private fun CheckMenuRow(label: String, checked: Boolean, onClick: () -> Unit) {
    val p = LocalHome.current
    val boxShape = RoundedCornerShape(4.dp)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = HomeSize.rowInset).height(MinTouchTarget).clip(RoundedCornerShape(HomeSize.rowCorner))
            .clickable(role = Role.Checkbox, onClick = onClick).semantics { selected = checked }
            .padding(horizontal = Space.s12),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(18.dp).clip(boxShape).background(if (checked) p.selectionBackground else Color.Transparent)
                .border(1.5.dp, if (checked) p.selectionBackground else p.outline, boxShape),
            contentAlignment = Alignment.Center,
        ) {
            if (checked) Icon(XnotesIcons.check, p.selectionForeground, 12.dp)
        }
        Spacer(Modifier.width(Space.s12))
        Label(label, p.text, TextSize.bodyLarge, Modifier.weight(1f))
    }
}

@Composable
internal fun OptionSwitch(label: String, on: Boolean, onChange: (Boolean) -> Unit) {
    val p = LocalHome.current
    Row(
        Modifier.fillMaxWidth().heightIn(min = MinTouchTarget).toggleable(on, role = Role.Switch, onValueChange = onChange).padding(horizontal = Space.s12),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Label(label, p.text, TextSize.bodyLarge, Modifier.weight(1f).padding(end = Space.s12), lines = 2)
        Box(Modifier.size(MenuSize.switchWidth, MenuSize.switchHeight).drawBehind {
            val r = size.height / 2
            drawRoundRect(if (on) p.selectionBackground else p.sheet, cornerRadius = CornerRadius(r))
            if (!on) drawRoundRect(p.outline, cornerRadius = CornerRadius(r), style = Stroke(MenuSize.hairline.toPx()))
            val inset = Space.s2.toPx() + MenuSize.hairline.toPx()
            drawCircle(if (on) p.selectionForeground else p.textDim, r - inset, Offset(if (on) size.width - r else r, r))
        })
    }
}

@Composable
private fun TileSizeRow(current: TileSize, onPick: (TileSize) -> Unit) {
    val p = LocalHome.current
    val sizes = TileSize.entries
    val latest by rememberUpdatedState(onPick)
    val fraction = current.ordinal.toFloat() / sizes.lastIndex.toFloat()
    Row(Modifier.fillMaxWidth().heightIn(min = MinTouchTarget).padding(horizontal = Space.s12), verticalAlignment = Alignment.CenterVertically) {
        Label(text("opt_tile_size"), p.text, TextSize.bodyLarge, Modifier.weight(1f))
        Box(
            Modifier.width(148.dp).height(MinTouchTarget)
                .pointerInput(Unit) {
                    fun pickAt(x: Float) {
                        val idx = ((x / size.width).coerceIn(0f, 1f) * sizes.lastIndex).roundToInt().coerceIn(0, sizes.lastIndex)
                        latest(sizes[idx])
                    }
                    detectTapGestures { pickAt(it.x) }
                }
                .pointerInput(Unit) {
                    fun pickAt(x: Float) {
                        val idx = ((x / size.width).coerceIn(0f, 1f) * sizes.lastIndex).roundToInt().coerceIn(0, sizes.lastIndex)
                        latest(sizes[idx])
                    }
                    detectHorizontalDragGestures { change, _ -> change.consume(); pickAt(change.position.x) }
                }
                .semantics {
                    contentDescription = text("opt_tile_size")
                    stateDescription = current.name
                    progressBarRangeInfo = ProgressBarRangeInfo(current.ordinal.toFloat(), 0f..sizes.lastIndex.toFloat(), sizes.size - 2)
                    setProgress { v -> latest(sizes[v.roundToInt().coerceIn(0, sizes.lastIndex)]); true }
                }
                .drawBehind {
                    val y = size.height / 2
                    val knob = MenuSize.knob.toPx() / 2
                    val left = knob
                    val right = size.width - knob
                    val x = left + (right - left) * fraction
                    drawLine(p.border, Offset(left, y), Offset(right, y), MenuSize.track.toPx(), StrokeCap.Round)
                    drawLine(p.text, Offset(left, y), Offset(x, y), MenuSize.track.toPx(), StrokeCap.Round)
                    drawCircle(p.text, knob, Offset(x, y))
                },
        )
    }
}
