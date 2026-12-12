package com.xnotes.iosapp

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.Rgba
import com.xnotes.core.text.*
import com.xnotes.iosapp.home.fmt
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.*
import kotlin.math.abs
import kotlin.math.roundToInt

/** Table chrome over the page: the edit-mode handles and the style sheet. */
@Composable
internal fun TableChrome(surface: TextSurface, palette: ToolbarPalette) {
    surface.editingTable?.let { TableHandles(surface, it, palette) }
    surface.stylingTable?.let { TableDialog(surface, it, palette) { surface.stylingTable = null } }
}

private val BORDERS = listOf(
    TableBorders.ALL to "table_borders_all", TableBorders.OUTER to "table_borders_outer",
    TableBorders.HORIZONTAL to "table_borders_rows", TableBorders.NONE to "table_borders_none",
)

/** Insert a table ([table] null), or change the look of one; a change of look is one undo step, landed on Done. */
@Composable
internal fun TableDialog(surface: TextSurface, table: FlowTable?, palette: ToolbarPalette, dismiss: () -> Unit) {
    val saved = surface.editor.tools.tableDefaults
    var rows by remember { mutableStateOf(saved.rows) }
    var cols by remember { mutableStateOf(saved.cols) }
    var style by remember { mutableStateOf(table?.style ?: saved.style) }
    fun change(next: TableStyle) { style = next.clamped() }
    fun close() { dismiss(); surface.refocus() }
    val rule = if (surface.editor.dark) Rgba(140, 140, 140) else Rgba(100, 100, 100)
    val shape = RoundedCornerShape(MenuSize.corner)
    Dialog(onDismissRequest = ::close) {
        CompositionLocalProvider(LocalPanelPalette provides palette) {
            Column(
                Modifier.width(400.dp).heightIn(max = 800.dp).clip(shape).background(palette.menu).border(MenuSize.hairline, palette.border, shape).padding(Space.s16),
                verticalArrangement = Arrangement.spacedBy(Space.s12),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    PanelText(text(if (table == null) "insert_table" else "table_style"), Modifier.weight(1f).semantics { heading() }, size = TextSize.title, weight = FontWeight.Medium)
                    PanelChip(text("reset")) { TableDefaults().let { rows = it.rows; cols = it.cols; style = it.style } }
                }
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Space.s8)) {
                    TablePreview(if (table == null) rows else 4, if (table == null) cols else 3, style, rule, palette)
                    if (table == null) {
                        Count(text("table_rows"), "$rows", rows > 1, rows < TableDefaults.MAX_ROWS, palette) { rows += it }
                        Count(text("table_columns"), "$cols", cols > 1, cols < TableDefaults.MAX_COLS, palette) { cols += it }
                    }
                    PanelSegmented(BORDERS.map { text(it.second) }, BORDERS.indexOfFirst { it.first == style.borders }) { change(style.copy(borders = BORDERS[it].first)) }
                    Count(text("table_padding"), fmt("table_pt_value", style.paddingPt.roundToInt()), style.paddingPt > 0, style.paddingPt < TableStyle.MAX_PADDING_PT, palette) {
                        change(style.copy(paddingPt = style.paddingPt + it))
                    }
                    Count(text("table_lines"), fmt("table_pt_value", style.lineWidthPt), style.lineWidthPt > TableStyle.MIN_LINE_PT, style.lineWidthPt < TableStyle.MAX_LINE_PT, palette) {
                        change(style.copy(lineWidthPt = style.lineWidthPt + it * LINE_STEP))
                    }
                    PanelCaption(text("table_line_colour"))
                    ColorChoices(ToolSettings.swatches(surface.editor.dark), style.lineColor, text("auto")) { change(style.copy(lineColor = it)) }
                    PanelSwitch(text("table_header_row"), style.headerRow) { change(style.copy(headerRow = it)) }
                    PanelSwitch(text("table_banded_rows"), style.banded) { change(style.copy(banded = it)) }
                    if (style.headerRow || style.banded) {
                        PanelCaption(text("table_tint"))
                        ColorChoices(ToolSettings.swatches(surface.editor.dark), style.tint, text("auto")) { change(style.copy(tint = it)) }
                    }
                    val now = if (table == null) TableDefaults(rows, cols, style) else saved.copy(style = style)
                    if (!now.isFactory || !saved.isFactory) PanelSwitch(text("default_for_new_tables"), now == saved) {
                        surface.editor.tools.setTableDefaults(if (it) now else TableDefaults())
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s8, Alignment.End)) {
                    SheetButton(text("cancel"), false, palette, ::close)
                    SheetButton(text(if (table == null) "insert" else "done"), true, palette) {
                        surface.edit { if (table == null) insertTable(rows, cols, style) else restyleTable(table, style) }
                        close()
                    }
                }
            }
        }
    }
}

private const val LINE_STEP = 0.25

@Composable
private fun SheetButton(label: String, primary: Boolean, palette: ToolbarPalette, onClick: () -> Unit) {
    Box(
        Modifier.height(MinTouchTarget).clip(RoundedCornerShape(Space.s8)).background(if (primary) palette.selectionBackground else palette.fill)
            .clickable(role = Role.Button, onClick = onClick).padding(horizontal = Space.s16),
        contentAlignment = Alignment.Center,
    ) { PanelText(label, color = if (primary) palette.selectionForeground else palette.text, weight = FontWeight.Medium) }
}

@Composable
private fun Count(label: String, value: String, less: Boolean, more: Boolean, palette: ToolbarPalette, onStep: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        PanelText(label, Modifier.weight(1f))
        @Composable fun Step(icon: ImageVector, name: String, enabled: Boolean, by: Int) = Box(
            Modifier.size(MinTouchTarget).clickable(enabled, role = Role.Button) { onStep(by) }.semantics { contentDescription = "$label $name" },
            contentAlignment = Alignment.Center,
        ) { Image(icon, null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(if (enabled) palette.text else palette.disabled)) }
        Step(XnotesIcons.minus, text("decrease"), less, -1)
        PanelText(value, Modifier.width(72.dp), weight = FontWeight.Medium, align = TextAlign.Center)
        Step(XnotesIcons.plus, text("increase"), more, 1)
    }
}

/** A small live sketch of the table's look: fills and rules. */
@Composable
private fun TablePreview(rows: Int, cols: Int, style: TableStyle, rule: Rgba, palette: ToolbarPalette) {
    val tint = style.tint?.let { Color(it.r, it.g, it.b) } ?: palette.text
    val line = (style.lineColor ?: rule).let { Color(it.r, it.g, it.b) }
    Canvas(Modifier.fillMaxWidth().height(120.dp).clip(RoundedCornerShape(Space.s8)).background(palette.strip)) {
        val r = rows.coerceAtMost(PREVIEW_MAX); val c = cols.coerceAtMost(PREVIEW_MAX)
        val margin = 12.dp.toPx()
        val w = size.width - 2 * margin; val h = size.height - 2 * margin
        val cw = w / c; val rh = h / r
        val lw = (style.lineWidthPt.toFloat() * 0.8f).dp.toPx().coerceAtLeast(1f)
        for (i in 0 until r) {
            val body = i - if (style.headerRow) 1 else 0
            val alpha = when {
                style.headerRow && i == 0 -> FlowLayout.HEADER_ALPHA
                style.banded && body >= 0 && body % 2 == 1 -> FlowLayout.BAND_ALPHA
                else -> continue
            }
            drawRect(tint.copy(alpha = alpha / 255f), Offset(margin, margin + i * rh), Size(w, rh))
        }
        fun across(y: Float) = drawLine(line, Offset(margin, y), Offset(margin + w, y), lw)
        when (style.borders) {
            TableBorders.NONE -> Unit
            TableBorders.OUTER -> drawRect(line, Offset(margin, margin), Size(w, h), style = Stroke(lw))
            TableBorders.HORIZONTAL -> for (i in 0..r) across(margin + i * rh)
            TableBorders.ALL -> {
                for (i in 0..r) across(margin + i * rh)
                for (j in 0..c) drawLine(line, Offset(margin + j * cw, margin), Offset(margin + j * cw, margin + h), lw)
            }
        }
    }
}

private const val PREVIEW_MAX = 8

/** A table's slice on one page, placed on screen in points. */
internal class PlacedTable(val frag: TableFrag, val box: Rect) {
    private val sx = box.w / (frag.right - frag.left)
    val sy = box.h / (frag.bottom - frag.top)
    val cols = frag.colXs.map { (box.left + (it - frag.left) * sx).toFloat() }
    fun y(at: Double) = (box.top + (at - frag.top) * sy).toFloat()
}

private enum class Axis { ROW, COL }
private data class Reorder(val axis: Axis, val slice: Int, val from: Int, val at: Offset)

/**
 * Android's structure editing: a plus at every row and column boundary, grips that drag a row or column to a
 * new place with a cross that deletes it, and handles for the column widths, the table's width and the row heights.
 */
@Composable
private fun TableHandles(surface: TextSurface, table: FlowTable, palette: ToolbarPalette) {
    val placed = surface.placedTable
    if (placed.isEmpty()) return
    val current by rememberUpdatedState(placed)
    var reorder by remember { mutableStateOf<Reorder?>(null) }
    val density = LocalDensity.current.density
    val ink = palette.text

    fun landing(r: Reorder, p: PlacedTable): Int = if (r.axis == Axis.COL) p.cols.indices.minBy { abs(p.cols[it] - r.at.x) }
        else rowBoundaries(p).minBy { abs(it.second - r.at.y) }.first
    fun drop() {
        val r = reorder ?: return
        reorder = null
        val p = current.getOrNull(r.slice) ?: return
        val at = landing(r, p)
        val to = if (at > r.from) at - 1 else at
        if (to != r.from) surface.reorderTable(table, r.axis == Axis.COL, r.from, to)
    }

    Box(Modifier.fillMaxSize().clipToBounds()) {
        Canvas(Modifier.fillMaxSize()) {
            fun Offset.px() = this * density
            for (p in placed) drawRect(ink, Offset(p.box.left.toFloat(), p.box.top.toFloat()).px(), Size(p.box.w.toFloat(), p.box.h.toFloat()) * density, style = Stroke(2.dp.toPx()))
            val r = reorder ?: return@Canvas
            val p = placed.getOrNull(r.slice) ?: return@Canvas
            val at = landing(r, p)
            val bar = 3.dp.toPx()
            val left = p.box.left.toFloat(); val right = p.box.right.toFloat(); val top = p.box.top.toFloat(); val bottom = p.box.bottom.toFloat()
            if (r.axis == Axis.COL) {
                drawRect(ink.copy(alpha = 0.18f), Offset(p.cols[r.from], top).px(), Size(p.cols[r.from + 1] - p.cols[r.from], bottom - top) * density)
                drawLine(ink, Offset(p.cols[at], top).px(), Offset(p.cols[at], bottom).px(), bar)
            } else {
                p.frag.rows.firstOrNull { it.row == r.from }?.let { row ->
                    drawRect(ink.copy(alpha = 0.18f), Offset(left, p.y(row.top)).px(), Size(right - left, p.y(row.bottom) - p.y(row.top)) * density)
                }
                val y = rowBoundaries(p).first { it.first == at }.second
                drawLine(ink, Offset(left, y).px(), Offset(right, y).px(), bar)
            }
        }
        placed.forEachIndexed { slice, p ->
            val rows = p.frag.rows
            val cols = p.cols.size - 1
            val gripY = p.box.top.toFloat() - 22f
            val plusY = p.box.top.toFloat() - 56f
            val gripX = p.box.left.toFloat() - 34f
            val plusX = p.box.left.toFloat() - 78f
            for (b in 0..cols) key("cp", slice, b) { Plus(p.cols[b], plusY, palette) { surface.edit { insertCol(table, b) } } }
            for (c in 0 until cols) key("cg", slice, c) {
                val center by rememberUpdatedState(Offset((p.cols[c] + p.cols[c + 1]) / 2, gripY))
                Grip(center, false, palette, { surface.edit { deleteCol(table, c) } }, { reorder = Reorder(Axis.COL, slice, c, center) },
                    { d -> reorder = reorder?.let { it.copy(at = it.at + d) } }, ::drop) { reorder = null }
            }
            for ((at, y) in rowBoundaries(p)) key("rp", slice, at) { Plus(plusX, y, palette) { surface.edit { insertRow(table, at) } } }
            for (row in rows) key("rg", slice, row.row) {
                val center by rememberUpdatedState(Offset(gripX, (p.y(row.top) + p.y(row.bottom)) / 2))
                Grip(center, true, palette, { surface.edit { deleteRow(table, row.row) } }, { reorder = Reorder(Axis.ROW, slice, row.row, center) },
                    { d -> reorder = reorder?.let { it.copy(at = it.at + d) } }, ::drop) { reorder = null }
            }
            // Under every inner boundary the neighbours trade width; under the last, the table's own right edge moves.
            val widthY = p.box.bottom.toFloat() + 20f
            for (c in 1..cols) key("cw", slice, c) {
                SizeHandle(surface, table, p.cols[c], widthY, true, p.box.w, palette) { start, grabbed, d ->
                    if (c == cols) start.copy(width = FlowTable.widthAfterDrag(start.width, grabbed, d.x.toDouble()))
                    else {
                        val w = start.widths.toMutableList()
                        val by = (d.x / grabbed).coerceIn(minOf(0.0, MIN_COL - w[c - 1]), maxOf(0.0, w[c] - MIN_COL))
                        w[c - 1] += by; w[c] -= by
                        start.copy(widths = w)
                    }
                }
            }
            val goesOn = placed.getOrNull(slice + 1)?.frag?.rows?.firstOrNull()?.row == rows.last().row
            for (row in rows) if (!(goesOn && row === rows.last())) key("rh", slice, row.row) {
                val scale by rememberUpdatedState(p.sy)
                SizeHandle(surface, table, p.box.right.toFloat() + 20f, p.y(row.bottom), false, row.bottom - row.top, palette) { start, grabbed, d ->
                    val h = MutableList(maxOf(start.minHeights.size, row.row + 1)) { start.minHeights.getOrElse(it) { 0.0 } }
                    h[row.row] = ((grabbed + d.y / scale) / TableStyle.PX_PER_PT).coerceAtLeast(0.0)
                    start.copy(minHeights = h)
                }
            }
            if (slice == 0) Centered(p.box.right.toFloat() + 34f, plusY, MinTouchTarget, MinTouchTarget,
                Modifier.clickable(role = Role.Button) { surface.editingTable = null }.semantics { contentDescription = text("done") }) {
                Dot(XnotesIcons.check, 30.dp, palette)
            }
        }
    }
}

/** Narrowest a column can be dragged, as a fraction of the table. */
private const val MIN_COL = 0.04

/** Insertion points on a slice: the row index a boundary inserts before, and its height on screen. */
private fun rowBoundaries(p: PlacedTable): List<Pair<Int, Float>> = buildList {
    val rows = p.frag.rows
    add(rows.first().row to p.y(rows.first().top))
    rows.forEachIndexed { k, row -> if (rows.getOrNull(k + 1)?.row != row.row) add(row.row + 1 to p.y(row.bottom)) }
}

@Composable
private fun Centered(x: Float, y: Float, w: Dp, h: Dp, modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) =
    Box(Modifier.offset(x.dp - w / 2, y.dp - h / 2).size(w, h).then(modifier), contentAlignment = Alignment.Center, content = content)

@Composable
private fun Dot(icon: ImageVector, size: Dp, palette: ToolbarPalette) =
    Box(Modifier.size(size).clip(CircleShape).background(palette.selectionBackground), contentAlignment = Alignment.Center) {
        Image(icon, null, Modifier.size(size * 0.65f), colorFilter = ColorFilter.tint(palette.selectionForeground))
    }

@Composable
private fun Plus(x: Float, y: Float, palette: ToolbarPalette, onClick: () -> Unit) =
    Centered(x, y, 40.dp, 40.dp, Modifier.clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = text("insert") }) { Dot(XnotesIcons.plus, 22.dp, palette) }

/** A row or column's pill: a grip to move it by and a cross to delete it. */
@Composable
private fun Grip(center: Offset, vertical: Boolean, palette: ToolbarPalette, delete: () -> Unit, start: () -> Unit, move: (Offset) -> Unit, end: () -> Unit, cancel: () -> Unit) {
    val begin by rememberUpdatedState(start); val drag by rememberUpdatedState(move)
    val finish by rememberUpdatedState(end); val drop by rememberUpdatedState(cancel)
    val shape = RoundedCornerShape(Space.s12)
    Centered(center.x, center.y, 60.dp, 28.dp, Modifier.clip(shape).background(palette.menu).border(MenuSize.hairline, palette.border, shape)) {
        Row {
            Box(Modifier.size(30.dp, 28.dp).semantics { contentDescription = text("move") }.pointerInput(Unit) {
                detectDragGestures({ begin() }, { finish() }, { drop() }) { change, by -> change.consume(); drag(by / density) }
            }, contentAlignment = Alignment.Center) {
                Image(XnotesIcons.grip, null, Modifier.size(16.dp).rotate(if (vertical) 0f else 90f), colorFilter = ColorFilter.tint(palette.secondary))
            }
            Box(Modifier.size(30.dp, 28.dp).clickable(role = Role.Button, onClick = delete).semantics { contentDescription = text("delete") }, contentAlignment = Alignment.Center) {
                Image(XnotesIcons.close, null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(palette.text))
            }
        }
    }
}

/** Drags one size of the table live and lands as one undo step. [size] is measured at the grab: the drag moves it. */
@Composable
private fun SizeHandle(surface: TextSurface, table: FlowTable, x: Float, y: Float, vertical: Boolean, size: Double, palette: ToolbarPalette,
                       next: (TableSnapshot, Double, Offset) -> TableSnapshot) {
    val change by rememberUpdatedState(next)
    val measured by rememberUpdatedState(size)
    Centered(x, y, if (vertical) 32.dp else MinTouchTarget, if (vertical) MinTouchTarget else 32.dp, Modifier.pointerInput(table) {
        var drag: TableDrag? = null
        var grabbed = 0.0
        var moved = Offset.Zero
        detectDragGestures({ drag = surface.dragTable(table); grabbed = measured; moved = Offset.Zero }, { drag?.finish(true) }, { drag?.finish(false) }) { event, by ->
            event.consume()
            moved += by / density
            drag?.let { it.show(change(it.before, grabbed, moved)) }
        }
    }) { Box(Modifier.size(if (vertical) 8.dp else 24.dp, if (vertical) 24.dp else 8.dp).clip(CircleShape).background(palette.selectionBackground)) }
}
