package com.xnotes.iosapp

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.xnotes.core.model.Rgba
import com.xnotes.core.shapes.ConnectorPresets
import com.xnotes.core.shapes.CountKind
import com.xnotes.core.shapes.Head
import com.xnotes.core.shapes.ShapePresets
import com.xnotes.core.tools.ShapeConfig
import com.xnotes.core.tools.ToolConversions
import com.xnotes.iosapp.ui.icons.ShapeIcons
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.*
import kotlin.math.roundToInt

/** The shape tool's chips a page at a time, the connectors below them, then what the chosen chip takes. */
@Composable
internal fun ShapePopupSection(editor: InkEditor, palette: ToolbarPalette) = CompositionLocalProvider(LocalPanelPalette provides palette) {
    val config = editor.tools.shapeConfig
    fun emit(change: ShapeConfig.() -> ShapeConfig) = editor.tools.setShape(editor.tools.shapeConfig.change())
    val chip = config.chip
    val connecting = config.connector != null
    val ink = editor.tools.ink(editor.dark)

    ChipPager(ShapePresets.pages.map { text("shape_page_" + it.key) }, config.shapePage, ShapePresets.ROWS, palette, { emit { copy(shapePage = it) } }) { page ->
        for (row in ShapePresets.pages[page].presets.chunked(ShapePresets.COLUMNS)) Row {
            for (p in row) Chip(ShapeIcons.of(p), shapeName(p.key), p.key == config.preset, palette) { emit { choose(p) } }
        }
    }
    CardDivider(0.dp)
    Spacer(Modifier.height(Space.s8))
    ChipPager(ConnectorPresets.pages.map { text("conn_page_" + it.key) }, config.connectorPage, ConnectorPresets.ROWS, palette, { emit { copy(connectorPage = it) } }) { page ->
        for (row in ConnectorPresets.pages[page].presets.chunked(ConnectorPresets.COLUMNS)) Row {
            for (p in row) Chip(ShapeIcons.connector(p), text(p.key), p.key == config.preset, palette) { emit { choose(p) } }
        }
    }
    CardDivider(0.dp)
    if (!connecting && chip.counted) CountRow(chip.kind.countKind, config.count, checkNotNull(chip.kind.nRange), palette) { emit { copy(n = it) } }
    if (!connecting && !config.placesCorners) {
        PanelSwitch(text("caption_perfect"), config.perfect) { emit { copy(perfect = it) } }
        if (!chip.kind.isEndpointShape) PanelSwitch(text("caption_from_centre"), config.fromCentre) { emit { copy(fromCentre = it) } }
    }
    Inset { PanelSlider(text("caption_width"), config.strokeWidth.roundToInt(), 1..20, Int::toString) { emit { copy(strokeWidth = it.toDouble()) } } }
    if (!connecting && chip.kind.isClosed) {
        PanelSwitch(text("caption_fill"), config.fill) { emit { copy(fill = it) } }
        if (config.fill) Inset {
            PanelCaption(text("caption_fill_colour"))
            FillChoices(editor, ink, config.fillColor, palette) { emit { copy(fillColor = it) } }
            PanelSlider(text("caption_opacity"), (config.fillAlpha * 100).roundToInt(),
                (ShapeConfig.FILL_ALPHA_MIN * 100).roundToInt()..(ShapeConfig.FILL_ALPHA_MAX * 100).roundToInt(), { "$it%" }) { emit { copy(fillAlpha = it / 100.0) } }
        }
    } else Inset {
        HeadRow(text("caption_head_start"), config.headStart, atStart = true, palette) { emit { copy(headStart = it) } }
        Spacer(Modifier.height(Space.s8))
        HeadRow(text("caption_head_end"), config.headEnd, atStart = false, palette) { emit { copy(headEnd = it) } }
    }
    PanelSwitch(text("caption_dashed"), config.dashed) { emit { copy(dashed = it) } }
    if (config.dashed) Inset {
        PanelSlider(text("caption_dash"), config.dashLength.roundToInt(), 2..40, Int::toString) { emit { copy(dashLength = it.toDouble()) } }
        PanelSlider(text("caption_gap"), config.dashGap.roundToInt(), 2..40, Int::toString) { emit { copy(dashGap = it.toDouble()) } }
    }
    PanelSwitch(text("caption_neon"), config.neon) { emit { copy(neon = it) } }
    if (config.neon) Inset {
        PanelSlider(text("caption_glow_intensity"), ToolConversions.neonStrengthToIntensity(config.neonStrength).roundToInt(), 0..100, Int::toString) {
            emit { copy(neonStrength = ToolConversions.intensityToNeonStrength(it.toDouble())) }
        }
    }
}

internal val SHAPE_POPUP_WIDTH = CHIP * ShapePresets.COLUMNS + Space.s16 * 2
private val CHIP get() = 48.dp

@Composable
private fun Inset(content: @Composable ColumnScope.() -> Unit) = Column(Modifier.fillMaxWidth().padding(horizontal = Space.s12, vertical = Space.s8), content = content)

internal fun shapeName(key: String) = text("shape_$key")

/** Chips swiped sideways a page at a time, every page as tall as the fullest so a swipe never makes the popup jump. */
@Composable
private fun ChipPager(captions: List<String>, page: Int, rows: Int, palette: ToolbarPalette, onPage: (Int) -> Unit, content: @Composable ColumnScope.(Int) -> Unit) {
    val state = rememberPagerState(page.coerceIn(captions.indices)) { captions.size }
    LaunchedEffect(state.settledPage) { if (state.settledPage != page) onPage(state.settledPage) }
    PanelCaption(captions[state.currentPage]) {
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s6)) {
            for (i in captions.indices) Spacer(Modifier.size(Space.s6).clip(CircleShape).background(if (i == state.currentPage) palette.text else palette.border))
        }
    }
    HorizontalPager(state, Modifier.fillMaxWidth().height(CHIP * rows), verticalAlignment = Alignment.Top) { Column(Modifier.fillMaxWidth()) { content(it) } }
}

@Composable
private fun Chip(icon: ImageVector, label: String, chosen: Boolean, palette: ToolbarPalette, onClick: () -> Unit) {
    Box(
        Modifier.size(CHIP).clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = label; selected = chosen },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(40.dp).clip(RoundedCornerShape(Space.s8)).background(if (chosen) palette.selectionBackground else Color.Transparent), contentAlignment = Alignment.Center) {
            Image(icon, null, Modifier.size(24.dp), colorFilter = ColorFilter.tint(if (chosen) palette.selectionForeground else palette.text))
        }
    }
}

/** A star's points or a polygon's sides, a step at a time within what the kind can draw. */
@Composable
internal fun CountRow(kind: CountKind, count: Int, range: IntRange, palette: ToolbarPalette, onChange: (Int) -> Unit) {
    val shown = count.coerceIn(range)
    Row(Modifier.fillMaxWidth().height(52.dp).padding(start = Space.s12), verticalAlignment = Alignment.CenterVertically) {
        PanelText(text("caption_" + kind.name.lowercase()), Modifier.weight(1f))
        @Composable fun Step(icon: ImageVector, label: String, enabled: Boolean, next: Int) = Box(
            Modifier.size(MinTouchTarget).clickable(enabled, role = Role.Button) { onChange(next) }.semantics { contentDescription = label },
            contentAlignment = Alignment.Center,
        ) { Image(icon, null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(if (enabled) palette.text else palette.disabled)) }
        Step(XnotesIcons.minus, text("count_fewer"), shown > range.first, shown - 1)
        PanelText("$shown", Modifier.width(32.dp), weight = FontWeight.Medium, align = TextAlign.Center)
        Step(XnotesIcons.plus, text("count_more"), shown < range.last, shown + 1)
    }
}

/** The outline's own colour, marked with a link, or one of the toolbar's swatches. */
@Composable
internal fun FillChoices(editor: InkEditor, outline: Rgba?, chosen: Rgba?, palette: ToolbarPalette, onPick: (Rgba?) -> Unit) {
    ColorFlow {
        if (outline != null) ColorDot(outline, chosen == null, text("fill_match_outline"), palette, mark = true) { onPick(null) }
        SwatchDots(editor, chosen, palette, onPick)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ColorFlow(content: @Composable () -> Unit) = FlowRow { content() }

/** The toolbar's swatches, with the pen's own custom colour after them when it has one. */
@Composable
internal fun SwatchDots(editor: InkEditor, chosen: Rgba?, palette: ToolbarPalette, onPick: (Rgba) -> Unit) {
    val swatches = ToolSettings.swatches(editor.dark)
    (swatches + listOfNotNull(editor.tools.customColor, chosen?.withAlpha(255))).distinct().forEachIndexed { index, color ->
        ColorDot(color, chosen?.withAlpha(255) == color, text("ink_color") + " ${index + 1}", palette) { onPick(color) }
    }
}

@Composable
private fun ColorDot(color: Rgba, chosen: Boolean, label: String, palette: ToolbarPalette, mark: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier.size(MinTouchTarget).clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = label; selected = chosen },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(32.dp).then(if (chosen) Modifier.border(ToolbarSize.swatchRing, palette.text, CircleShape) else Modifier).padding(Space.s4)
                .clip(CircleShape).background(Color(color.r, color.g, color.b)).border(MenuSize.hairline, palette.border, CircleShape),
            contentAlignment = Alignment.Center,
        ) { if (mark) Image(XnotesIcons.link, null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(if (color.luminance() > 0.55) Color.Black else Color.White)) }
    }
}

/** One end's head: a segment for each, drawn on a short line. */
@Composable
private fun HeadRow(caption: String, chosen: Head, atStart: Boolean, palette: ToolbarPalette, onPick: (Head) -> Unit) {
    PanelCaption(caption)
    Row(Modifier.fillMaxWidth().height(MinTouchTarget).clip(RoundedCornerShape(Space.s8)).background(palette.strip)
        .border(MenuSize.hairline, palette.border, RoundedCornerShape(Space.s8)).padding(Space.s4)) {
        for (head in Head.entries) {
            val on = head == chosen
            val label = text("head_" + head.name.lowercase())
            Box(
                Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(Space.s6)).background(if (on) palette.selectionBackground else Color.Transparent)
                    .clickable(role = Role.Button) { onPick(head) }.semantics { contentDescription = label; selected = on },
                contentAlignment = Alignment.Center,
            ) { Image(ShapeIcons.head(head, atStart), null, Modifier.size(24.dp), colorFilter = ColorFilter.tint(if (on) palette.selectionForeground else palette.text)) }
        }
    }
}
