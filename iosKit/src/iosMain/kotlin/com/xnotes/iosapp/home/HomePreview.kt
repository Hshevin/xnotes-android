package com.xnotes.iosapp.home

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.uikit.LocalUIViewController
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.xnotes.core.util.DocumentKind
import com.xnotes.explorer.EntryKind
import com.xnotes.explorer.formatFull
import com.xnotes.explorer.formatSize
import com.xnotes.iosapp.text
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.HomeSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.iosapp.ui.theme.uiShape
import com.xnotes.storage.ios.IosDocumentEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import okio.Path

/** How Home opens documents; [beside], [pair], and [tabs] are null while the window already shows two (or tabs are off). */
internal class HomeOpener(
    val open: (Path) -> Unit,
    val beside: ((Path) -> Unit)? = null,
    val pair: ((Path, Path) -> Unit)? = null,
    val tabs: ((List<Path>) -> Unit)? = null,
)

internal val LocalOpener = staticCompositionLocalOf<HomeOpener> { error("No opener") }

private const val PREVIEW_PAGES = 12
private val sheet = RoundedCornerShape(3.dp)

/**
 * A file up close without opening it: its first page large, what it is, when it was made and changed, where
 * it lives, and a strip of its first pages. Columns shows it beside the columns, everywhere else a dialog does.
 */
@Composable
internal fun FilePreview(e: IosDocumentEntry, dark: Boolean, modifier: Modifier = Modifier, leave: () -> Unit = {}) {
    val p = LocalHome.current
    val state = LocalHomeState.current
    val actions = LocalActions.current
    val sheets = LocalSheet.current
    val opener = LocalOpener.current
    val controller = LocalUIViewController.current
    val preview = rememberPreview(e, dark)
    val kind = kindOf(e, preview)
    val canvas = kind == EntryKind.CANVAS
    val pages = preview?.pages ?: 0
    val clock = remember { clock24() }
    Column(modifier.verticalScroll(rememberScrollState()).padding(Space.s24), verticalArrangement = Arrangement.spacedBy(Space.s24)) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val stacked = maxWidth < 440.dp
            val ratio = pageRatio(preview?.image, if (canvas) CANVAS_RATIO else A4_RATIO)
            val (w, h) = pageFit(ratio, if (ratio > 1f) 293.dp else 208.dp, if (ratio > 1f) 208.dp else 293.dp)
            val page: @Composable () -> Unit = {
                Box(Modifier.size(w, h).clip(sheet).border(HomeSize.hairline, p.border, sheet)
                    .clickable(role = Role.Button, onClickLabel = text("open_doc")) { leave(); opener.open(e.path) }) {
                    Thumb(preview, Modifier.fillMaxSize(), whole = true)
                }
            }
            val details: @Composable () -> Unit = {
                Column(verticalArrangement = Arrangement.spacedBy(Space.s16)) {
                    Column(verticalArrangement = Arrangement.spacedBy(Space.s6)) {
                        Label(shownName(e, state.prefs.showExtensions), p.text, TextSize.heading, Modifier.semantics { heading() }, FontWeight.Medium, lines = 3)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s6)) {
                            Icon(kindIcon(kind), p.textDim, 15.dp)
                            Label(listOfNotNull(kindLabel(kind), if (pages > 0) plural("pages_count", pages) else null).joinToString(" · "), p.textDim, TextSize.body)
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(Space.s8)) {
                        val zone = TimeZone.currentSystemDefault()
                        Detail(text("modified"), formatFull(HomeWords, e.modified, clock, zone))
                        Detail(text("created"), formatFull(HomeWords, e.created, clock, zone))
                        Detail(text("sort_size"), formatSize(e.size))
                        Detail(text("where_label"), (listOf(topFolderName) + e.path.parent!!.relativeTo(state.root).segments.filter { it != "." && it.isNotEmpty() }).joinToString(" / "))
                    }
                    Column(Modifier.widthIn(max = 320.dp), verticalArrangement = Arrangement.spacedBy(Space.s8)) {
                        WideButton(XnotesIcons.edit, text("open_doc"), filled = true) { leave(); opener.open(e.path) }
                        opener.beside?.let { beside -> WideButton(XnotesIcons.split, text("open_side_by_side"), filled = false) { leave(); beside(e.path) } }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.s4)) {
                        HomeIconButton(XnotesIcons.share, text("share")) { IosShare.shareFiles(controller, listOf(e.path)) }
                        if (e.kind == DocumentKind.NOTE || canvas) HomeIconButton(XnotesIcons.pdfFile, text("export_pdf")) { leave(); sheets.value = HomeSheet.ExportPdf(e.path) }
                        var colors by remember { mutableStateOf(false) }
                        Box {
                            HomeIconButton(XnotesIcons.palette, text("colour_code")) { colors = true }
                            if (colors) HomeMenu({ colors = false }, width = HomeSize.colorMenuWidth) { ColorCodeChoices { c -> colors = false; actions.color(listOf(e.path), c) } }
                        }
                    }
                }
            }
            if (stacked) Column(verticalArrangement = Arrangement.spacedBy(Space.s20)) { page(); details() }
            else Row(horizontalArrangement = Arrangement.spacedBy(Space.s24)) { page(); Box(Modifier.weight(1f)) { details() } }
        }
        if (pages > 1) {
            val px = with(LocalDensity.current) { 87.dp.roundToPx() }
            val strip by produceState<List<ImageBitmap>?>(null, e.path, e.modified, HomeThumbs.appearance(dark)) {
                value = withContext(Dispatchers.Default) { PageStrip.load(e.path, PREVIEW_PAGES, px, dark) }
            }
            Column(verticalArrangement = Arrangement.spacedBy(Space.s12)) {
                Label(text("pages"), p.textDim, TextSize.label, weight = FontWeight.Medium)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(Space.s12)) {
                    items(strip?.size ?: minOf(pages, PREVIEW_PAGES)) { i -> StripPage(strip?.getOrNull(i), i) }
                }
            }
        }
    }
}

@Composable
private fun StripPage(image: ImageBitmap?, index: Int) {
    val p = LocalHome.current
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Space.s6)) {
        val (w, h) = pageFit(pageRatio(image, A4_RATIO), 120.dp, 87.dp)
        Box(Modifier.size(w, h).clip(sheet).background(p.paper).border(HomeSize.hairline, p.border, sheet)) {
            if (image != null) Image(image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        }
        Label("${index + 1}", p.textDim, TextSize.caption)
    }
}

@Composable
private fun Detail(label: String, value: String) {
    val p = LocalHome.current
    Row(Modifier.semantics(mergeDescendants = true) {}) {
        Label(label, p.textDim, TextSize.body, Modifier.width(84.dp))
        Label(value, p.text, TextSize.body, Modifier.weight(1f), lines = 2)
    }
}

@Composable
private fun WideButton(icon: ImageVector, label: String, filled: Boolean, onClick: () -> Unit) {
    val p = LocalHome.current
    val shape = uiShape(HomeSize.chipCorner)
    val fg = if (filled) p.selectionForeground else p.text
    Row(
        Modifier.fillMaxWidth().heightIn(min = MinTouchTarget).clip(shape).background(if (filled) p.selectionBackground else Color.Transparent)
            .border(HomeSize.hairline, if (filled) p.selectionBackground else p.border, shape).clickable(role = Role.Button, onClick = onClick),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, fg, 18.dp)
        Spacer(Modifier.width(Space.s8))
        Label(label, fg, TextSize.bodyLarge, weight = FontWeight.Medium)
    }
}

@Composable
internal fun FilePreviewDialog(e: IosDocumentEntry, dark: Boolean, dismiss: () -> Unit) {
    val p = LocalHome.current
    val shape = uiShape(HomeSize.sheetCorner)
    Dialog(dismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.padding(Space.s24).widthIn(max = 680.dp).fillMaxWidth().clip(shape).background(p.sheet).border(HomeSize.hairline, p.border, shape)) {
            FilePreview(e, dark, leave = dismiss)
            Box(Modifier.align(Alignment.TopEnd).padding(Space.s8)) { HomeIconButton(XnotesIcons.close, text("close"), onClick = dismiss) }
        }
    }
}
