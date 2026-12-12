@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.xnotes.iosapp.home

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import com.xnotes.core.tools.InkPalette
import com.xnotes.core.tools.ToolbarItem
import com.xnotes.core.tools.ToolbarLayout
import com.xnotes.iosapp.IosPreferencesState
import com.xnotes.iosapp.LocalPanelPalette
import com.xnotes.iosapp.PanelSlider
import com.xnotes.iosapp.button
import com.xnotes.iosapp.text
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.HomeSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.iosapp.ui.theme.ToolbarPalette
import com.xnotes.settings.ToolbarPosition
import com.xnotes.settings.ToolbarSize
import kotlinx.coroutines.delay

@Composable
internal fun ToolbarPreference(prefs: IosPreferencesState, scroll: ScrollState) {
    val p = LocalHome.current
    val look = prefs.toolbarLook
    FieldTitle(text("pref_toolbar_style"))
    Choices(listOf(false, true), look.floating, { text(if (it) "toolbar_floating" else "toolbar_docked") }) { prefs.toolbarLook = look.copy(floating = it) }
    FieldTitle(text("pref_toolbar_position"))
    Choices(ToolbarPosition.entries, look.position, { text("edge_${it.id}") }) { prefs.toolbarLook = look.copy(position = it) }
    FieldTitle(text("pref_toolbar_size"))
    Choices(ToolbarSize.entries, look.size, { text("toolbar_size_${it.id}") }) { prefs.toolbarLook = look.copy(size = it) }
    androidx.compose.runtime.CompositionLocalProvider(LocalPanelPalette provides ToolbarPalette.forTheme(p.sheet == Color.Black)) {
        Column(Modifier.widthIn(max = 360.dp)) {
            PanelSlider(text("toolbar_colours"), prefs.toolbarColors, 1..InkPalette.MAX_SWATCHES, { "$it" }) { prefs.toolbarColors = it }
        }
    }
    var canvas by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { Choices(listOf(false, true), canvas, { text(if (it) "kind_canvas" else "kind_note") }) { canvas = it } }
        HomeChip(text("reset"), false) { if (canvas) prefs.canvasToolbar = IosPreferencesState.CANVAS_BAR_DEFAULT else prefs.noteToolbar = IosPreferencesState.NOTE_BAR_DEFAULT }
    }
    Help("pref_toolbar_help")
    key(canvas) {
        ToolbarArranger(if (canvas) prefs.canvasToolbar else prefs.noteToolbar, scroll) { if (canvas) prefs.canvasToolbar = it else prefs.noteToolbar = it }
    }
}

/** What is being carried: a tool, or the whole group it names. */
private sealed interface Carried {
    data class Tool(val item: ToolbarItem) : Carried
    data class Group(val index: Int) : Carried
}

/** Where things sit in the window, read only while something is carried. */
private class Spots {
    val tools = HashMap<ToolbarItem, Rect>()
    val groups = HashMap<Int, Rect>()

    /** The group and place in it a tool let go at [at] lands: before the first tool [at] comes before, in the nearest group. */
    fun slot(layout: ToolbarLayout, at: Offset): Pair<Int, Int>? {
        val group = layout.sections.indices.filter { it in groups }.minByOrNull { groups.getValue(it).distanceTo(at) } ?: return null
        val entries = layout.sections[group].entries
        val index = entries.indexOfFirst { e -> tools[e.item]?.let { at.before(it) } == true }
        return group to if (index < 0) entries.size else index
    }

    fun groupSlot(layout: ToolbarLayout, at: Offset): Int =
        layout.sections.indices.firstOrNull { i -> groups[i]?.let { at.before(it) } == true } ?: layout.sections.size

    private fun Offset.before(r: Rect) = y < r.top || y <= r.bottom && x < r.center.x
    private fun Rect.distanceTo(at: Offset): Float {
        val dx = maxOf(left - at.x, 0f, at.x - right)
        val dy = maxOf(top - at.y, 0f, at.y - bottom)
        return dx * dx + dy * dy
    }
}

/** The bar's groups as cards: a tap shows or hides a tool, and after a long press tools and whole groups can be dragged. */
@Composable
private fun ToolbarArranger(layout: ToolbarLayout, scroll: ScrollState, change: (ToolbarLayout) -> Unit) {
    val p = LocalHome.current
    val spots = remember { Spots() }
    var carried by remember { mutableStateOf<Carried?>(null) }
    var finger by remember { mutableStateOf(Offset.Zero) }
    val now by rememberUpdatedState(layout)
    val apply by rememberUpdatedState(change)
    val slot = (carried as? Carried.Tool)?.let { spots.slot(layout, finger) }
    val groupSlot = (carried as? Carried.Group)?.let { spots.groupSlot(layout, finger) }
    val height = LocalWindowInfo.current.containerSize.height

    fun drop() {
        when (val c = carried) {
            is Carried.Tool -> spots.slot(now, finger)?.let { (group, index) ->
                val from = now.sections.indexOfFirst { s -> s.entries.any { it.item == c.item } }
                if (from >= 0) apply(now.moveItem(from, now.sections[from].entries.indexOfFirst { it.item == c.item }, group, index))
            }
            is Carried.Group -> {
                val to = spots.groupSlot(now, finger).let { if (it > c.index) it - 1 else it }
                apply(now.moveSection(c.index, to.coerceIn(now.sections.indices)))
            }
            null -> Unit
        }
        carried = null
    }

    @Composable
    fun Modifier.carry(what: Carried, at: () -> Rect?): Modifier = pointerInput(what) {
        detectDragGesturesAfterLongPress(
            onDragStart = { local -> at()?.let { carried = what; finger = it.topLeft + local } },
            onDragEnd = ::drop, onDragCancel = { carried = null },
        ) { event, by -> event.consume(); finger += by }
    }

    // Near the window's top or bottom the page scrolls along under the finger.
    LaunchedEffect(carried != null) {
        while (carried != null) {
            val band = height / 8f
            if (finger.y < band) scroll.scrollBy(-(band - finger.y) / 8f) else if (finger.y > height - band) scroll.scrollBy((finger.y - height + band) / 8f)
            delay(16)
        }
    }

    val caret = @Composable { tall: Boolean -> Box(Modifier.width(3.dp).height(if (tall) 72.dp else 36.dp).clip(CircleShape).background(p.text)) }
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s8), verticalArrangement = Arrangement.spacedBy(Space.s8)) {
        layout.sections.forEachIndexed { g, section ->
            if (groupSlot == g) caret(true)
            val shape = RoundedCornerShape(HomeSize.tileCorner)
            Column(
                Modifier.width(IntrinsicSize.Max).alpha(if (carried == Carried.Group(g)) 0.35f else 1f)
                    .onGloballyPositioned { spots.groups[g] = it.boundsInWindow() }
                    .clip(shape).border(if (slot?.first == g) 2.dp else HomeSize.hairline, if (slot?.first == g) p.text else p.border, shape)
                    .padding(start = Space.s6, end = Space.s6, bottom = Space.s6),
            ) {
                Row(Modifier.fillMaxWidth().height(36.dp).carry(Carried.Group(g)) { spots.groups[g] }, verticalAlignment = Alignment.CenterVertically) {
                    Icon(XnotesIcons.grip, p.textDim, 16.dp, Modifier.padding(start = Space.s4))
                    Box(Modifier.weight(1f))
                    if (layout.sections.size > 1) Box(
                        Modifier.size(36.dp).clip(CircleShape).clickable(role = Role.Button) { change(layout.removeSection(g)) }.semantics { contentDescription = text("delete_section") },
                        contentAlignment = Alignment.Center,
                    ) { Icon(XnotesIcons.close, p.textDim, 14.dp) }
                }
                if (section.entries.isEmpty()) Box(Modifier.height(MinTouchTarget).padding(horizontal = Space.s12), contentAlignment = Alignment.Center) {
                    Label(text("drop_here"), p.textDim, TextSize.label)
                }
                else FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s4), verticalArrangement = Arrangement.spacedBy(Space.s4)) {
                    section.entries.forEachIndexed { i, entry ->
                        if (slot == g to i) caret(false)
                        key(entry.item) {
                            val name = entry.item.button?.let { text(it.labelKey) } ?: text("toolbar_colours")
                            val chip = RoundedCornerShape(HomeSize.chipCorner)
                            Box(
                                Modifier.size(MinTouchTarget).alpha(if (carried == Carried.Tool(entry.item)) 0.35f else 1f)
                                    .onGloballyPositioned { spots.tools[entry.item] = it.boundsInWindow() }
                                    .clip(chip).background(if (entry.visible) p.surface else Color.Transparent).border(HomeSize.hairline, p.border, chip)
                                    .carry(Carried.Tool(entry.item)) { spots.tools[entry.item] }
                                    .clickable(role = Role.Checkbox) { change(layout.toggleVisible(g, i)) }
                                    .semantics { contentDescription = name; toggleableState = if (entry.visible) ToggleableState.On else ToggleableState.Off },
                                contentAlignment = Alignment.Center,
                            ) { Icon(entry.item.button?.icon ?: XnotesIcons.palette, if (entry.visible) p.text else p.textDim.copy(alpha = 0.45f), 20.dp) }
                        }
                    }
                    if (slot == g to section.entries.size) caret(false)
                }
            }
        }
        if (groupSlot == layout.sections.size) caret(true)
        HomeChip(text("add_section"), false, XnotesIcons.plus) { change(layout.addSection()) }
    }
}
