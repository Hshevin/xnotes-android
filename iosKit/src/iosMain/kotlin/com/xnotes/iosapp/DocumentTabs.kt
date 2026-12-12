package com.xnotes.iosapp

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import com.xnotes.core.tabs.TabStrip
import com.xnotes.core.util.DocumentKind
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
            // Background tabs close first. Reopen unwinds the batch from the last closed tab.
            val recent = removed.sortedBy { it in strip.shown }.asReversed().mapNotNull(files::get)
            closed = (recent + closed).distinctBy { it.path }.take(10)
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
        // A stale tab may still name a destination deleted in Files. Prefer the live document,
        // then the one just moved, regardless of where the stale tab sat in the strip.
        val next = strip.order.mapNotNull { id -> files[id]?.let(::moved)?.let { id to it } }.toMap()
        val owner = mutableMapOf<Path, Long>()
        for ((id, tab) in next) {
            val prior = owner[tab.path]
            if (prior == null || id in strip.shown || prior !in strip.shown && tab.path != files[id]?.path) {
                owner[tab.path] = id
            }
        }
        files = next.filter { (id, tab) -> owner[tab.path] == id }
        strip = strip.retain { it in files }
        closed = closed.mapNotNull(::moved).filterNot { it.path in owner }.distinctBy { it.path }
        persist()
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
