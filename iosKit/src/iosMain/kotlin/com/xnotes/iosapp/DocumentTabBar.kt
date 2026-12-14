package com.xnotes.iosapp

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.input.key.*
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.xnotes.core.tabs.StripLayout
import com.xnotes.core.tabs.TabStrip
import com.xnotes.core.util.DocumentKind
import com.xnotes.iosapp.home.HomeMenu
import com.xnotes.iosapp.home.MenuRow
import com.xnotes.iosapp.home.RenameDialog
import com.xnotes.iosapp.home.fmt
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.*
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private const val SWAP_ANIM_MS = 240
private val SWAP_GLIDE = CubicBezierEasing(0.2f, 0.8f, 0.2f, 1f)

private class TabSwapTracker(initial: TabStrip) {
    private var last = initial
    var active by mutableStateOf(emptySet<Long>())
        private set
    var generation by mutableStateOf(0)
        private set

    fun observe(strip: TabStrip): Set<Long> {
        if (strip == last) return active
        val swapped = strip.swappedWith(last)
        last = strip
        if (swapped.isNotEmpty()) {
            active = swapped
            generation++
        } else if (active.isNotEmpty()) {
            active = emptySet()
        }
        return active
    }

    fun finish(gen: Int) {
        if (generation == gen && active.isNotEmpty()) active = emptySet()
    }
}

private val FileTab.title get() = if (AppPreferences.showExtensions) path.name else DocumentKind.stripSuffix(path.name)

/** UIKit's ink and text views handle this shortcut while they own the keyboard. */
@Composable
internal fun Modifier.tabShortcuts(window: WindowWorkspace): Modifier {
    if (!window.canReopenTab) return this
    val keys = onPreviewKeyEvent { event ->
        if (event.key != Key.T || !event.isShiftPressed || !(event.isMetaPressed || event.isCtrlPressed)) false
        else {
            if (event.type == KeyEventType.KeyDown) window.reopen()
            true
        }
    }
    if (window.hasDocument) return keys
    val home = remember { FocusRequester() }
    LaunchedEffect(home) { home.requestFocus() }
    return keys.focusRequester(home).focusTarget()
}

@Composable
internal fun DocumentTabBar(window: WindowWorkspace, palette: ToolbarPalette, state: TabDragState, barWidth: Dp) {
    val tabs = window.tabs
    var renaming by remember { mutableStateOf<FileTab?>(null) }
    renaming?.let { file ->
        RenameDialog(file.path, { renaming = null }) { name, done -> window.renameTab(file, name, done) }
    }
    Row(Modifier.fillMaxWidth().height(MinTouchTarget).background(palette.strip),
        verticalAlignment = Alignment.CenterVertically) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxHeight().clipToBounds()) {
            val density = LocalDensity.current
            val strip = tabs.strip
            val width = constraints.maxWidth.toFloat()
            val track = remember(strip, width, density) {
                with(density) {
                    val regular = width.coerceIn(MinTouchTarget.toPx() * 2, TabSize.regular.toPx())
                    TabTrack(strip, StripLayout(Space.s8.toPx(), Space.s4.toPx(), 0f, TabSize.compact.toPx(), regular), width)
                }
            }
            TabRow(window, palette, state, track, width) { renaming = it }
        }
        if (window.canReopenTab) PanelIconAction(text("reopen_tab"), XnotesIcons.undo, window.canResize, palette, window::reopen)
        val reserved = MinTouchTarget * (if (window.canReopenTab) 4 else 3) + Space.s16
        TrayControls(window, palette, minOf(barWidth * 0.48f, (barWidth - reserved).coerceAtLeast(0.dp)))
    }
}

@Composable
private fun TabRow(
    window: WindowWorkspace, palette: ToolbarPalette, state: TabDragState, track: TabTrack, width: Float,
    rename: (FileTab) -> Unit,
) {
    val scroll = rememberScrollState()
    val strip = track.strip
    val enabled = window.canResize
    var menu by remember(strip, enabled) { mutableStateOf<Long?>(null) }
    val density = LocalDensity.current
    val current = track.placed.tabs.firstOrNull { it.id == strip.current }
    // Reveal a newly active tab even if only a few pixels of it were visible before the switch.
    LaunchedEffect(strip.current, current?.x, current?.w, width, scroll.maxValue) {
        if (current != null) {
            val offset = scroll.value.toFloat()
            val target = when {
                current.x < offset -> current.x
                current.x + current.w > offset + width -> current.x + current.w - width
                else -> return@LaunchedEffect
            }
            scroll.scrollTo(target.roundToInt())
        }
    }
    val drag = state.drag
    val swapTracker = remember { TabSwapTracker(strip) }
    val swapping = swapTracker.observe(strip)
    LaunchedEffect(swapTracker.generation) {
        val gen = swapTracker.generation
        if (gen == 0) return@LaunchedEffect
        delay(SWAP_ANIM_MS.toLong())
        swapTracker.finish(gen)
    }
    val swapPair = if (drag == null && swapping.isNotEmpty()) {
        track.placed.units.firstOrNull { it.ids.size == 2 && it.ids.all { id -> id in swapping } }
    } else null
    val next = drag?.order ?: strip
    val preview = remember(track, next) { track.preview(next).tabs.associateBy { it.id } }
    val moving = drag?.let { if (it.detach) listOf(it.id) else strip.unitOf(it.id) }.orEmpty()
    Box(Modifier.fillMaxSize().clipToBounds().horizontalScroll(scroll, overscrollEffect = null)) {
        Box(Modifier.width(with(density) { track.placed.trackW.toDp() }).fillMaxHeight()
            .onGloballyPositioned { state.track = it }
            .tabGestures(window, state, track, LocalHapticFeedback.current, with(density) { Space.s20.toPx() }) { menu = it }) {
            swapPair?.let { pair ->
                val pairW = with(density) { pair.w.toDp() }
                val leftW = track.placed.widths[pair.ids[0]] ?: (pair.w / 2f)
                Box(Modifier.offset { IntOffset(pair.x.roundToInt(), 0) }.width(pairW).fillMaxHeight()) {
                    Box(Modifier.fillMaxSize().padding(top = Space.s4).background(palette.menu, RoundedCornerShape(topStart = Space.s8, topEnd = Space.s8)))
                    Box(Modifier.offset { IntOffset(leftW.roundToInt(), 0) }.align(Alignment.CenterStart).width(MenuSize.hairline).height(Space.s24).background(palette.border))
                }
            }
            for (item in track.placed.tabs) {
                val id = item.id
                val tab = window.tabs[id] ?: continue
                key(id) {
                    val target = preview.getValue(id)
                    val picked = id in moving
                    val isSwapping = swapPair != null && id in swapping
                    val x by animateFloatAsState(
                        target.x,
                        if (isSwapping) tween(SWAP_ANIM_MS, easing = SWAP_GLIDE) else tween(150),
                        label = "tab",
                    )
                    val w = with(density) { item.w.toDp() }
                    val paired = target.half && !(picked && drag?.detach == true)
                    val right = paired && id in next.pairs.values
                    val shown = id in strip.shown
                    val face = when {
                        isSwapping -> Color.Transparent
                        picked && drag?.order != null -> palette.selectionBackground
                        shown -> palette.menu
                        paired -> palette.border.copy(alpha = 0.55f)
                        else -> Color.Transparent
                    }
                    val shape = RoundedCornerShape(
                        topStart = if (right) 0.dp else Space.s8,
                        topEnd = if (paired && !right) 0.dp else Space.s8,
                    )
                    Box(Modifier.offset {
                        IntOffset(if (picked && drag?.order != null) (item.x + drag.distance).roundToInt() else x.roundToInt(), 0)
                    }.width(w).fillMaxHeight().zIndex(if (picked || (isSwapping && id == strip.current)) 1f else 0f)
                        .graphicsLayer { alpha = if (picked && drag?.order == null) 0.4f else 1f }) {
                        Box(Modifier.fillMaxSize().padding(top = Space.s4).background(face, shape))
                        if (!isSwapping && (right || !shown && !paired && id != strip.order.firstOrNull())) {
                            Box(Modifier.align(Alignment.CenterStart).width(MenuSize.hairline).height(Space.s24).background(palette.border))
                        }
                        TabLabel(window, palette, tab, id, w, picked && drag?.order != null) { menu = id }
                        if (menu == id) TabMenu(window, tab, id, { menu = null }, rename)
                    }
                }
            }
        }
    }
}

@Composable
private fun TabLabel(
    window: WindowWorkspace, palette: ToolbarPalette, tab: FileTab, id: Long, width: Dp, moving: Boolean, menu: () -> Unit,
) {
    val strip = window.tabs.strip
    val active = strip.current == id
    val shown = id in strip.shown
    val title = tab.title
    val mate = strip.mateOf(id)?.let(window.tabs::get)
    val ink = when {
        moving -> palette.selectionForeground
        shown -> palette.text
        else -> palette.secondary
    }
    val enabled = window.canResize
    val editor = if (shown) window.panes.firstOrNull { it.path == tab.path && it.lease?.writable == true }?.editor else null
    val dirty = editor != null && remember(editor, editor.revision, ActiveDocuments.revision) { editor.session.dirty }
    val label = when {
        active -> fmt("tab_current", title)
        shown -> fmt("tab_other_pane", title)
        mate != null -> fmt("tab_paired", title, mate.title)
        else -> title
    }
    val close = active || width >= MinTouchTarget * 2 + Space.s24
    Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).fillMaxHeight().clearAndSetSemantics {
            role = Role.Tab
            selected = active
            contentDescription = label
            if (dirty) stateDescription = text("recovery_unsaved")
            if (!enabled) disabled()
            else {
                onClick { window.changeTabs(strip.select(id)); true }
                onLongClick { menu(); true }
            }
        }.padding(start = Space.s8, end = if (close) Space.s2 else Space.s8, top = Space.s4),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s6)) {
            if (width >= MinTouchTarget * 2 + Space.s24) {
                val icon = if (DocumentKind.ofName(tab.path.name) == DocumentKind.CANVAS) XnotesIcons.canvas else XnotesIcons.file
                Image(icon, null, Modifier.size(Space.s16), colorFilter = ColorFilter.tint(ink))
            }
            BasicText(title, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = TextStyle(color = ink, fontSize = TextSize.bodyLarge, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium))
            if (dirty) Box(Modifier.size(Space.s6).background(ink, CircleShape))
        }
        if (close) Box(Modifier.size(MinTouchTarget).clickable(enabled, role = Role.Button) {
            window.closeTabs(listOf(id))
        }.padding(top = Space.s4), contentAlignment = Alignment.Center) {
            Image(XnotesIcons.close, fmt("tab_close_named", title), Modifier.size(Space.s16), colorFilter = ColorFilter.tint(ink))
        }
    }
}

@Composable
private fun TabMenu(window: WindowWorkspace, tab: FileTab, id: Long, dismiss: () -> Unit, rename: (FileTab) -> Unit) {
    val strip = window.tabs.strip
    HomeMenu(dismiss) {
        if (strip.mateOf(id) != null) MenuRow(text("tab_separate"), XnotesIcons.split) {
            dismiss()
            window.changeTabs(strip.separate(id))
        } else if (strip.beside(id) != strip) MenuRow(text("tab_beside"), XnotesIcons.split) {
            dismiss()
            window.changeTabs(strip.beside(id))
        }
        MenuRow(text("tab_show_folder"), XnotesIcons.folder) { dismiss(); window.homeAll(tab.path.parent) }
        MenuRow(text("rename"), XnotesIcons.edit) { dismiss(); window.requestRename(id, rename) }
        if (strip.othersThan(id).isNotEmpty()) MenuRow(text("tab_close_others")) {
            dismiss()
            window.closeTabs(strip.othersThan(id))
        }
        if (strip.rightOf(id).isNotEmpty()) MenuRow(text("tab_close_right")) {
            dismiss()
            window.closeTabs(strip.rightOf(id))
        }
        MenuRow(text("close"), XnotesIcons.close) { dismiss(); window.closeTabs(listOf(id)) }
    }
}

@Composable
internal fun BoxScope.TabDragOverlay(window: WindowWorkspace, palette: ToolbarPalette, state: TabDragState) {
    val drag = state.drag ?: return
    if (drag.order != null || !window.showTabs) return
    drag.landing?.let { landing ->
        val alignment = when {
            window.stacked -> if (landing.sideB) Alignment.BottomCenter else Alignment.TopCenter
            landing.sideB -> Alignment.CenterEnd
            else -> Alignment.CenterStart
        }
        val size = if (window.stacked) Modifier.fillMaxWidth().fillMaxHeight(landing.fraction)
            else Modifier.fillMaxHeight().fillMaxWidth(landing.fraction)
        val label = when (landing.action) {
            TabDrop.OPEN -> "tab_beside"
            TabDrop.REPLACE -> "tab_show_here"
            TabDrop.SWAP -> "swap_panes"
        }
        val shape = uiShape(Space.s8)
        Box(size.align(alignment).padding(Space.s8).background(palette.text.copy(alpha = 0.12f), shape)
            .border(Space.s2, palette.text, shape), contentAlignment = Alignment.Center) {
            BasicText(text(label), Modifier.background(palette.menu, shape).padding(Space.s12),
                style = TextStyle(palette.text, fontSize = TextSize.title))
        }
    }
    val point = drag.point - state.panes.topLeft
    val ids = if (drag.detach) listOf(drag.id) else window.tabs.strip.unitOf(drag.id)
    val title = ids.mapNotNull { window.tabs[it]?.title }.joinToString(" · ")
    val density = LocalDensity.current
    val width = with(density) { minOf(TabSize.regular, state.panes.width.toDp()) }
    BasicText(title, Modifier.offset {
        val x = (point.x - width.toPx() / 2f).coerceIn(0f, (state.panes.width - width.toPx()).coerceAtLeast(0f))
        IntOffset(x.roundToInt(), (point.y - MinTouchTarget.toPx()).roundToInt())
    }.width(width).background(palette.selectionBackground, uiShape(Space.s8)).padding(Space.s8),
        style = TextStyle(color = palette.selectionForeground, fontSize = TextSize.bodyLarge),
        maxLines = 1, overflow = TextOverflow.Ellipsis)
}
