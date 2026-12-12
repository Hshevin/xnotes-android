package com.xnotes.iosapp

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerInputChange
import com.xnotes.core.tabs.StripLayout
import androidx.compose.ui.input.pointer.pointerInput
import com.xnotes.iosapp.home.HomeMenu
import com.xnotes.iosapp.home.MenuRow
import com.xnotes.iosapp.home.RenameDialog
import kotlin.math.abs
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import com.xnotes.core.tabs.TabStrip
import com.xnotes.core.util.DocumentKind
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.*
import com.xnotes.kio.KFiles
import com.xnotes.storage.lite.LiteOpen
import com.xnotes.storage.lite.LiteStore
import com.xnotes.storage.ios.IosStorageLocations
import okio.Path
import platform.Foundation.NSUserDefaults

internal data class FileTab(val path: Path, val id: String, val page: Int = 0)

/** Check the actual opened bundle before asking the current viewer to save or leave. */
internal fun FileTab.openForSwitch(store: LiteStore, current: Path?, moved: (String) -> Path?): LiteOpen.Opened? {
    val candidate = try {
        val file = if (KFiles.system.exists(path)) path else moved(id) ?: return null
        if (file == current || store.pendingRecoveries().any { it.original == file }) return null
        store.open(file) as? LiteOpen.Opened ?: return null
    } catch (_: Exception) { return null }
    if (candidate.session.documentId == id) return candidate
    candidate.session.close()
    return null
}

internal fun InkEditor.pageIndex(): Int = session.note?.pages?.indexOf(panels.page)?.coerceAtLeast(0) ?: 0

/** Per-window file references. Only the visible panes may own decoded documents. */
internal class DocumentTabs(
    scene: String,
    private val defaults: NSUserDefaults = NSUserDefaults.standardUserDefaults,
    private val root: Path = IosStorageLocations.documents,
) {
    val toolbar = TabToolbarPositions()
    private val key = "scene.$scene.tabs"
    private var serial = 0L
    private var files by mutableStateOf(load().associateBy { ++serial })
    var strip by mutableStateOf(restoreStrip())
        private set
    val open: List<FileTab> get() = strip.order.mapNotNull(files::get)
    var closed by mutableStateOf(emptyList<FileTab>())
        private set
    var hidden by mutableStateOf(defaults.boolForKey("$key.hidden"))
        private set

    operator fun get(id: Long) = files[id]
    fun keyOf(path: Path) = files.entries.firstOrNull { it.value.path == path }?.key

    private fun load(): List<FileTab> = defaults.stringArrayForKey(key).orEmpty().mapNotNull { raw ->
        val parts = (raw as? String)?.split('\t', limit = 3) ?: return@mapNotNull null
        if (parts.size != 3 || parts[0].isBlank() || parts[2].split('/').any { it.isEmpty() || it.startsWith('.') }) return@mapNotNull null
        val file = root / parts[2]
        if (DocumentKind.ofName(file.name) !in listOf(DocumentKind.NOTE, DocumentKind.CANVAS)) return@mapNotNull null
        FileTab(file, parts[0], parts[1].toIntOrNull()?.coerceAtLeast(0) ?: 0)
    }.distinctBy { it.path }

    private fun restoreStrip(): TabStrip {
        val order = files.keys.toList()
        val pairs = mutableMapOf<Long, Long>()
        val joined = defaults.stringArrayForKey("$key.pairs").orEmpty().filterIsInstance<String>().toSet()
        for ((a, b) in order.zipWithNext()) {
            if (a !in pairs.values && pairToken(a, b) in joined) pairs[a] = b
        }
        return TabStrip(order, pairs)
    }

    private fun pairToken(a: Long, b: Long) = "${files.getValue(a).id}\t${files.getValue(b).id}"

    private fun persist() {
        defaults.setObject(open.map { "${it.id}\t${it.page}\t${it.path.relativeTo(root)}" }, key)
        defaults.setObject(strip.pairs.map { (a, b) -> pairToken(a, b) }, "$key.pairs")
    }

    fun toggleHidden() {
        hidden = !hidden
        defaults.setBool(hidden, "$key.hidden")
    }

    fun keepVisible() {
        files = files.filterKeys { it in strip.shown }
        strip = strip.retain { it in files }
        closed = emptyList()
        if (hidden) toggleHidden()
        persist()
    }

    /** Apply a strip command only after every requested document has opened and outgoing saves succeeded. */
    fun apply(next: TabStrip) {
        require(next.order.all { it in files })
        val removed = strip.order.filterNot { it in next }
        val layoutChanged = strip.order != next.order || strip.pairs != next.pairs
        if (removed.isNotEmpty()) {
            closed = (removed.mapNotNull(files::get) + closed).distinctBy { it.path }.take(10)
            files = files - removed.toSet()
        }
        strip = next
        if (layoutChanged) persist()
    }

    private fun register(tab: FileTab): Long {
        val id = keyOf(tab.path) ?: ++serial
        files = files + (id to tab)
        closed = closed.filterNot { it.path == tab.path }
        return id
    }

    fun shown(tab: FileTab) = sync(listOf(tab), tab.path)

    /** Follow panes opened outside the strip as well (Files, Home, links and recovery). */
    fun sync(visible: List<FileTab>, focused: Path?) {
        val valid = visible.distinctBy { it.path }.filter { it.path.toString().startsWith("$root/") }
        val ids = valid.map(::register)
        val left = ids.firstOrNull()
        val right = ids.getOrNull(1)
        var next = strip
        if (left != null) {
            if (left !in next) next = next.open(left)
            if (right == null) {
                next.mateOf(left)?.let { next = next.separate(it) }
            } else if (next.pairs[left] != right) {
                next.mateOf(left)?.let { next = next.separate(it) }
                if (right !in next) next = next.copy(order = next.order + right)
                next = next.copy(a = left, b = null, focusB = false).join(right, right = true)
            }
        }
        strip = next.copy(a = left, b = right, focusB = right != null && files[right]?.path == focused)
        persist()
    }

    fun focus(path: Path) {
        val id = keyOf(path) ?: return
        if (id in strip.shown && strip.current != id) strip = strip.select(id)
    }

    fun rememberPage(path: Path, page: Int) {
        val id = keyOf(path) ?: return
        val current = files.getValue(id)
        if (current.page == page) return
        files = files + (id to current.copy(page = page))
        persist()
    }

    fun discardClosed(tab: FileTab) { closed = closed - tab }

    /** Probe entire groups in proximity order. A stale neighbour cannot trap the closing document. */
    fun afterClosing(ids: Collection<Long>): List<TabStrip> {
        val next = strip.close(ids)
        val start = next.current ?: return listOf(next)
        val index = next.order.indexOf(start)
        return buildList {
            val tried = mutableSetOf<Long>()
            for (distance in next.order.indices) {
                for (slot in listOf(index + distance, index - distance)) {
                    val id = next.order.getOrNull(slot) ?: continue
                    if (!tried.add(id)) continue
                    val candidate = next.select(id)
                    tried.addAll(candidate.shown)
                    add(candidate)
                }
            }
            add(next.copy(a = null, b = null, focusB = false))
        }
    }

    fun neighbour(path: Path): FileTab? {
        val id = keyOf(path) ?: return null
        val i = strip.order.indexOf(id)
        return (strip.mateOf(id) ?: strip.order.getOrNull(i + 1) ?: strip.order.getOrNull(i - 1))?.let(files::get)
    }

    fun close(path: Path) { keyOf(path)?.let { apply(strip.close(listOf(it))) } }

    fun followMove(from: Path, to: Path?) {
        fun moved(tab: FileTab): FileTab? = when {
            tab.path == from -> to?.let { tab.copy(path = it) }
            tab.path.toString().startsWith("$from/") -> to?.let { tab.copy(path = it / tab.path.relativeTo(from)) }
            else -> tab
        }
        val seen = mutableSetOf<Path>()
        files = strip.order.mapNotNull { id ->
            files[id]?.let(::moved)?.takeIf { seen.add(it.path) }?.let { id to it }
        }.toMap()
        strip = strip.retain { it in files }
        closed = closed.mapNotNull(::moved)
        persist()
    }
}

/** Both halves of a pair cross the next unit's midpoint together. */
internal fun TabStrip.dragged(id: Long, distance: Float, pitch: Float): TabStrip {
    if (pitch <= 0f || id !in order) return this
    val layout = StripLayout(0f, 0f, 0f, pitch, pitch)
    val widths = order.associateWith { pitch }
    val units = units()
    val origin = layout.place(units, widths).units.first { id in it.ids }.x
    val slot = layout.insertionIndex(units.filterNot { id in it }, widths, origin + distance)
    return moveUnit(id, slot)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun DocumentTabBar(
    window: WindowWorkspace,
    palette: ToolbarPalette,
    extent: androidx.compose.ui.unit.Constraints,
    onDropPreview: (Boolean?) -> Unit,
) {
    val tabs = window.tabs
    val strip = tabs.strip
    val list = rememberLazyListState()
    val enabled = !window.busy
    val entries = strip.order
    val current = strip.current
    var renaming by remember { mutableStateOf<FileTab?>(null) }
    renaming?.let { file ->
        RenameDialog(file.path, { renaming = null }) { name, done -> window.renameTab(file, name, done) }
    }
    LaunchedEffect(current, entries) {
        val index = entries.indexOf(current)
        if (index >= 0 && list.layoutInfo.visibleItemsInfo.none { it.index == index }) list.scrollToItem(index)
    }
    Row(Modifier.fillMaxWidth().height(MinTouchTarget).background(palette.fill),
        verticalAlignment = Alignment.CenterVertically) {
        BoxWithConstraints(Modifier.weight(1f)) {
            val width = ((maxWidth - Space.s2 * (entries.size - 1).coerceAtLeast(0)) / entries.size.coerceAtLeast(1))
                .coerceIn(MinTouchTarget * 3, MinTouchTarget * 5)
            val density = androidx.compose.ui.platform.LocalDensity.current
            val pitch = with(density) { (width + Space.s2).toPx() }
            val overflow = width * entries.size + Space.s2 * (entries.size - 1).coerceAtLeast(0) > maxWidth
            var moving by remember { mutableStateOf<Long?>(null) }
            var offset by remember { mutableFloatStateOf(0f) }
            LazyRow(state = list, horizontalArrangement = Arrangement.spacedBy(Space.s2)) {
                items(entries, key = { it }) { id ->
                    val tab = tabs[id] ?: return@items
                    val active = id == current
                    val paired = strip.mateOf(id) != null
                    val title = if (AppPreferences.showExtensions) tab.path.name else DocumentKind.stripSuffix(tab.path.name)
                    val ink = if (active) palette.selectionForeground else palette.text
                    var menu by remember { mutableStateOf(false) }
                    val shape = RoundedCornerShape(
                        topStart = if (id in strip.pairs.values) Space.s2 else Space.s8,
                        topEnd = if (id in strip.pairs.keys) Space.s2 else Space.s8,
                    )
                    Box(Modifier.width(width).fillMaxHeight().graphicsLayer {
                        translationX = if (moving == id || paired && strip.mateOf(id) == moving) offset else 0f
                    }) {
                        Row(Modifier.fillMaxSize().clip(shape)
                            .background(if (active) palette.selectionBackground else palette.fill)
                            .then(if (paired) Modifier.border(Space.s2, palette.text, shape) else Modifier)
                            .semantics { selected = active }
                            .combinedClickable(enabled = enabled, role = Role.Tab,
                                onLongClick = if (overflow) null else ({ menu = true }), onClick = { window.changeTabs(strip.select(id)) })
                            .padding(start = Space.s12), verticalAlignment = Alignment.CenterVertically) {
                            BasicText(title, Modifier.weight(1f).fillMaxHeight().pointerInput(id, enabled, strip, extent, pitch, window.stacked, overflow) {
                                if (!enabled) return@pointerInput
                                var drop: Boolean? = null
                                var inside = false
                                var x = 0f
                                var y = 0f
                                var moved = false
                                fun reset() {
                                    if (moving == id) {
                                        moving = null
                                        offset = 0f
                                        drop = null
                                        onDropPreview(null)
                                    }
                                }
                                val start: (Offset) -> Unit = { point ->
                                    moving = id
                                    moved = false
                                    inside = false
                                    x = (list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id }?.offset ?: 0) + point.x
                                    y = point.y
                                }
                                val finish: () -> Unit = {
                                    val side = drop
                                    when {
                                        !moved && overflow -> menu = true
                                        side != null -> window.changeTabs(strip.join(id, side))
                                        inside -> window.changeTabs(strip.dragged(id, offset, pitch))
                                    }
                                    reset()
                                }
                                val drag: (PointerInputChange, Offset) -> Unit = { change, delta ->
                                    change.consume()
                                    x += delta.x
                                    y += delta.y
                                    offset += delta.x
                                    moved = moved || abs(offset) > viewConfiguration.touchSlop || y !in 0f..size.height.toFloat()
                                    inside = y in 0f..size.height.toFloat() && x in 0f..extent.maxWidth.toFloat()
                                    val side = if (window.stacked) y > extent.maxHeight / 2f else x > extent.maxWidth / 2f
                                    drop = side.takeIf { y > size.height && y <= extent.maxHeight &&
                                        x in 0f..extent.maxWidth.toFloat() && strip.join(id, it) != strip }
                                    onDropPreview(drop)
                                }
                                try {
                                    if (overflow) detectDragGesturesAfterLongPress(start, finish, ::reset, drag)
                                    else detectDragGestures(start, finish, ::reset, drag)
                                } finally { reset() }
                            }.wrapContentHeight(), style = TextStyle(color = ink, fontSize = TextSize.bodyLarge),
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Box(Modifier.size(MinTouchTarget).clickable(enabled, role = Role.Button) {
                                window.closeTabs(listOf(id))
                            }, contentAlignment = Alignment.Center) {
                                Image(XnotesIcons.close, text("close") + " " + title, Modifier.size(Space.s16), colorFilter = ColorFilter.tint(ink))
                            }
                        }
                        if (menu) HomeMenu({ menu = false }) {
                            if (paired) MenuRow(text("tab_separate"), XnotesIcons.split) {
                                menu = false
                                window.changeTabs(strip.separate(id))
                            } else if (strip.beside(id) != strip) MenuRow(text("tab_beside"), XnotesIcons.split) {
                                menu = false
                                window.changeTabs(strip.beside(id))
                            }
                            MenuRow(text("tab_show_folder"), XnotesIcons.folder) { menu = false; window.homeAll(tab.path.parent) }
                            MenuRow(text("rename"), XnotesIcons.edit) {
                                menu = false
                                window.requestRename(id) { renaming = it }
                            }
                            if (strip.othersThan(id).isNotEmpty()) MenuRow(text("tab_close_others")) {
                                menu = false
                                window.closeTabs(strip.othersThan(id))
                            }
                            if (strip.rightOf(id).isNotEmpty()) MenuRow(text("tab_close_right")) {
                                menu = false
                                window.closeTabs(strip.rightOf(id))
                            }
                            MenuRow(text("close"), XnotesIcons.close) { menu = false; window.closeTabs(listOf(id)) }
                        }
                    }
                }
            }
        }
        if (tabs.closed.isNotEmpty()) PanelIconAction(text("reopen_tab"), XnotesIcons.undo, enabled, palette, window::reopen)
        val maxTrayWidth = with(androidx.compose.ui.platform.LocalDensity.current) { extent.maxWidth.toDp() * 0.48f }
        TrayControls(window, palette, maxTrayWidth)
    }
}

/** Keep coordinates only. No view or editor from the outgoing session survives a switch. */
internal class TabToolbarPositions {
    val current = mutableMapOf<ToolbarButton, Float>()
    var previous = emptyMap<ToolbarButton, Float>()
    fun capture() { previous = current.toMap() }
}

internal val LocalToolbarMotion = staticCompositionLocalOf<TabToolbarMotion?> { null }

internal class TabToolbarMotion(val positions: TabToolbarPositions) {
    val before = positions.previous
    val fraction = Animatable(if (before.isEmpty()) 1f else 0f)
    var origin = 0f

    fun button(key: ToolbarButton) = Modifier.onGloballyPositioned {
        positions.current[key] = it.positionInRoot().x
    }.graphicsLayer {
        val start = before[key]
        val end = positions.current[key]
        if (start == null) alpha = fraction.value
        else if (end != null) translationX = (start - end) * (1f - fraction.value)
    }
}

@Composable
internal fun TabToolbar(positions: TabToolbarPositions?, palette: ToolbarPalette, content: @Composable () -> Unit) {
    if (positions == null) return content()
    val motion = remember(positions) { TabToolbarMotion(positions) }
    DisposableEffect(positions) {
        positions.previous = emptyMap()
        onDispose { positions.current.clear() }
    }
    var outgoing by remember(motion) { mutableStateOf(emptyMap<ToolbarButton, Float>()) }
    LaunchedEffect(motion) {
        if (motion.before.isEmpty()) return@LaunchedEffect
        withFrameNanos { }
        outgoing = motion.before.filterKeys { it !in positions.current }
        motion.fraction.animateTo(1f, tween(220))
        outgoing = emptyMap()
    }
    Box(Modifier.fillMaxWidth().clipToBounds().onGloballyPositioned { motion.origin = it.positionInRoot().x }) {
        CompositionLocalProvider(LocalToolbarMotion provides motion, content = content)
        for ((button, x) in outgoing) {
            Box(Modifier.size(ToolbarSize.button).align(Alignment.CenterStart).graphicsLayer {
                translationX = x - motion.origin
                alpha = 1f - motion.fraction.value
            }, contentAlignment = Alignment.Center) {
                Image(button.icon, null, Modifier.size(ToolbarSize.icon), colorFilter = ColorFilter.tint(palette.secondary))
            }
        }
    }
}
