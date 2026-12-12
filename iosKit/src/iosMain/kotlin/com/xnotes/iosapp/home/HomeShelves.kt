@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.xnotes.iosapp.home

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.xnotes.explorer.countsLabel
import com.xnotes.explorer.openedLabel
import com.xnotes.iosapp.text
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.HomeSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.storage.ios.IosDocumentEntry

/** What heads the top folder when Home opens on Recent and Pinned. */
internal class Shelves(val recents: List<Pair<IosDocumentEntry, Long>>, val pinned: List<IosDocumentEntry>)

private const val RECENT_CARDS = 8
private val card = 168.dp

/** Home's shelves: the latest documents, then pinned notes and folders, and last the top folder's own heading. */
@Composable
internal fun HomeShelves(shelves: Shelves, look: EntryLook, folders: Int, files: Int, open: (IosDocumentEntry) -> Unit) {
    val p = LocalHome.current
    val state = LocalHomeState.current
    val pins = state.pinnedFolders
    Column(Modifier.fillMaxWidth().padding(bottom = Space.s4)) {
        if (shelves.recents.isNotEmpty()) {
            ShelfTitle(text("recent"), text("see_all")) { state.show(HomePane.RECENT) }
            LazyRow(horizontalArrangement = Arrangement.spacedBy(Space.s16)) {
                items(shelves.recents.take(RECENT_CARDS), key = { it.first.path.toString() }) { (e, opened) ->
                    ShelfCard(e, look, openedLabel(HomeWords, opened, look.now)) { open(e) }
                }
            }
            Spacer(Modifier.height(Space.s20))
        }
        if (pins.isNotEmpty() || shelves.pinned.isNotEmpty()) ShelfTitle(text("pinned"))
        if (shelves.pinned.isNotEmpty()) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(Space.s16)) {
                items(shelves.pinned, key = { it.path.toString() }) { e -> ShelfCard(e, look, look.whenText(e)) { open(e) } }
            }
            Spacer(Modifier.height(if (pins.isNotEmpty()) Space.s16 else Space.s20))
        }
        if (pins.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s12), verticalArrangement = Arrangement.spacedBy(Space.s12)) {
                pins.forEach { folder ->
                    val shape = RoundedCornerShape(HomeSize.chipCorner)
                    Row(
                        Modifier.height(MinTouchTarget).clip(shape).border(HomeSize.hairline, p.border, shape)
                            .clickable(role = Role.Button) { state.go(folder) }.padding(start = Space.s12, end = Space.s16),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s12),
                    ) {
                        Icon(XnotesIcons.folder, p.textDim, 20.dp)
                        Label(folder.name, p.text, TextSize.bodyLarge)
                    }
                }
            }
            Spacer(Modifier.height(Space.s20))
        }
        Row(Modifier.fillMaxWidth().padding(bottom = Space.s6), verticalAlignment = Alignment.CenterVertically) {
            Label(fmt("in_folder", text("app_name")), p.text, TextSize.title, Modifier.weight(1f).semantics { heading() }, FontWeight.Medium)
            Label(countsLabel(HomeWords, folders, files), p.textDim, TextSize.body)
        }
    }
}

@Composable
private fun ShelfTitle(title: String, action: String? = null, onAction: () -> Unit = {}) {
    val p = LocalHome.current
    Row(Modifier.fillMaxWidth().heightIn(min = 36.dp), verticalAlignment = Alignment.CenterVertically) {
        Label(title, p.text, TextSize.title, Modifier.weight(1f).semantics { heading() }, FontWeight.Medium)
        if (action != null) Box(
            Modifier.heightIn(min = MinTouchTarget).clip(RoundedCornerShape(HomeSize.rowCorner)).clickable(role = Role.Button, onClick = onAction).padding(horizontal = Space.s8),
            contentAlignment = Alignment.Center,
        ) { Label(action, p.text, TextSize.bodyLarge, weight = FontWeight.Medium) }
    }
}

/** One document on a shelf: the top of its first page, its name, [meta], and its folder when that isn't the top one. */
@Composable
private fun ShelfCard(e: IosDocumentEntry, look: EntryLook, meta: String, open: () -> Unit) {
    val p = LocalHome.current
    val state = LocalHomeState.current
    val picked = e.path in state.selected
    val shape = RoundedCornerShape(HomeSize.tileCorner)
    val code = e.color?.takeIf { look.view.showColour }?.let { codeTint(it, look.dark) }
    Column(Modifier.width(card).pick(e, open).semantics(mergeDescendants = true) { selected = picked }, verticalArrangement = Arrangement.spacedBy(Space.s2)) {
        Box(Modifier.size(card).clip(shape).border(if (picked) 2.dp else HomeSize.hairline, if (picked) p.text else (code ?: p.border), shape)) {
            Thumb(rememberPreview(e, look.dark), Modifier.fillMaxSize())
            if (state.selecting) CheckRing(picked, Modifier.align(Alignment.TopStart).padding(Space.s8))
        }
        Spacer(Modifier.height(Space.s4))
        EntryTitle(e, p.text, TextSize.bodyLarge)
        if (meta.isNotEmpty()) Label(meta, p.textDim, TextSize.label)
        e.path.parent?.takeIf { it != state.root }?.let { folder ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s4)) {
                Icon(XnotesIcons.folder, p.textDim, 12.dp)
                Label(folder.name, p.textDim, TextSize.label)
            }
        }
    }
}
