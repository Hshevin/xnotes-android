package com.xnotes.iosapp

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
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
import com.xnotes.core.util.DocumentKind
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.*
import com.xnotes.kio.KFiles
import com.xnotes.storage.lite.LiteOpen
import com.xnotes.storage.lite.LiteStore
import com.xnotes.storage.ios.IosStorageLocations
import kotlinx.coroutines.flow.first
import okio.Path
import platform.Foundation.NSUserDefaults

internal data class FileTab(val path: Path, val id: String, val page: Int = 0)

/** Check the actual opened bundle before asking the current viewer to save or leave. */
internal fun FileTab.openForSwitch(store: LiteStore, current: Path, moved: (String) -> Path?): LiteOpen.Opened? {
    val candidate = try {
        val file = if (KFiles.system.exists(path)) path else moved(id) ?: return null
        if (file == current || store.pendingRecoveries().any { it.original == file }) return null
        store.open(file) as? LiteOpen.Opened ?: return null
    } catch (_: Exception) { return null }
    if (candidate.session.documentId == id) return candidate
    candidate.session.close()
    return null
}

internal class TabRequest(val target: FileTab?, val close: Boolean, val generation: Long)

internal fun InkEditor.pageIndex(): Int = session.note?.pages?.indexOf(panels.page)?.coerceAtLeast(0) ?: 0

internal suspend fun InkEditor.awaitReplacement(): Boolean {
    while (true) {
        when (prepareReplacement()) {
            InkEditor.Replacement.READY -> return true
            InkEditor.Replacement.FAILED -> return false
            InkEditor.Replacement.WAIT -> snapshotFlow { replacementIdle }.first { it }
        }
    }
}

/** A window remembers file references only. The viewer owns the single live session. */
internal class DocumentTabs(
    scene: String,
    private val defaults: NSUserDefaults = NSUserDefaults.standardUserDefaults,
    private val root: Path = IosStorageLocations.documents,
) {
    val toolbar = TabToolbarPositions()
    private val key = "scene.$scene.tabs"
    var open by mutableStateOf(load())
        private set
    var closed by mutableStateOf(emptyList<FileTab>())
        private set

    private fun load(): List<FileTab> = defaults.stringArrayForKey(key).orEmpty().mapNotNull { raw ->
        val parts = (raw as? String)?.split('\t', limit = 3) ?: return@mapNotNull null
        if (parts.size != 3 || parts[0].isBlank() || parts[2].split('/').any { it.isEmpty() || it.startsWith('.') }) return@mapNotNull null
        val file = root / parts[2]
        if (DocumentKind.ofName(file.name) !in listOf(DocumentKind.NOTE, DocumentKind.CANVAS)) return@mapNotNull null
        FileTab(file, parts[0], parts[1].toIntOrNull()?.coerceAtLeast(0) ?: 0)
    }.distinctBy { it.path }

    private fun replace(next: List<FileTab>) {
        if (next == open) return
        open = next
        defaults.setObject(next.map { "${it.id}\t${it.page}\t${it.path.relativeTo(root)}" }, key)
    }

    fun clear() {
        replace(emptyList())
        closed = emptyList()
    }

    fun shown(tab: FileTab) {
        if (!tab.path.toString().startsWith("$root/")) return
        val slot = open.indexOfFirst { it.path == tab.path }
        replace(if (slot < 0) open + tab else open.toMutableList().also { it[slot] = tab })
        closed = closed.filterNot { it.path == tab.path }
    }

    fun rememberPage(path: Path, page: Int) {
        replace(open.map { if (it.path == path) it.copy(page = page) else it })
    }

    fun neighbour(path: Path): FileTab? {
        val i = open.indexOfFirst { it.path == path }
        if (i < 0) return null
        return open.getOrNull(i + 1) ?: open.getOrNull(i - 1)
    }

    fun close(path: Path) {
        val tab = open.firstOrNull { it.path == path } ?: return
        closed = listOf(tab) + closed
        replace(open - tab)
    }

    fun followMove(from: Path, to: Path?) {
        fun moved(tab: FileTab): FileTab? = when {
            tab.path == from -> to?.let { tab.copy(path = it) }
            tab.path.toString().startsWith("$from/") -> to?.let { tab.copy(path = it / tab.path.relativeTo(from)) }
            else -> tab
        }
        replace(open.mapNotNull(::moved).distinctBy { it.path })
        closed = closed.mapNotNull(::moved)
    }
}

@Composable
internal fun DocumentTabBar(
    tabs: DocumentTabs,
    current: Path,
    palette: ToolbarPalette,
    enabled: Boolean,
    switch: (FileTab?, Boolean) -> Unit,
    home: () -> Unit,
) {
    val list = rememberLazyListState()
    val entries = tabs.open
    LaunchedEffect(current, entries.size) {
        val index = entries.indexOfFirst { it.path == current }
        if (index >= 0 && list.layoutInfo.visibleItemsInfo.none { it.index == index }) list.scrollToItem(index)
    }
    Row(Modifier.fillMaxWidth().height(MinTouchTarget).background(palette.fill),
        verticalAlignment = Alignment.CenterVertically) {
        BoxWithConstraints(Modifier.weight(1f)) {
            val width = ((maxWidth - Space.s2 * (entries.size - 1).coerceAtLeast(0)) / entries.size.coerceAtLeast(1)).coerceIn(MinTouchTarget * 3, MinTouchTarget * 5)
            LazyRow(state = list, horizontalArrangement = Arrangement.spacedBy(Space.s2)) {
                items(entries, key = { it.path.toString() }) { tab ->
                    val active = tab.path == current
                    val title = if (AppPreferences.showExtensions) tab.path.name else DocumentKind.stripSuffix(tab.path.name)
                    val ink = if (active) palette.selectionForeground else palette.text
                    Row(Modifier.width(width).fillMaxHeight().clip(RoundedCornerShape(topStart = Space.s8, topEnd = Space.s8))
                        .background(if (active) palette.selectionBackground else palette.fill)
                        .semantics { selected = active }
                        .clickable(enabled && !active, role = Role.Tab) { switch(tab, false) }
                        .padding(start = Space.s12), verticalAlignment = Alignment.CenterVertically) {
                        BasicText(title, Modifier.weight(1f), style = TextStyle(color = ink, fontSize = TextSize.bodyLarge),
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Box(Modifier.size(MinTouchTarget).clickable(enabled, role = Role.Button) {
                            if (active) switch(tabs.neighbour(current), true) else tabs.close(tab.path)
                        }, contentAlignment = Alignment.Center) {
                            Image(XnotesIcons.close, text("close") + " " + title, Modifier.size(Space.s16), colorFilter = ColorFilter.tint(ink))
                        }
                    }
                }
            }
        }
        val recent = tabs.closed.firstOrNull()
        if (recent != null) PanelIconAction(text("reopen_tab"), XnotesIcons.undo, enabled, palette) { switch(recent, false) }
        PanelIconAction(text("open_another"), XnotesIcons.plus, enabled, palette, home)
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
