@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.xnotes.iosapp

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.Page
import com.xnotes.core.model.Rgba
import com.xnotes.core.tools.InkPalette
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.MenuSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.iosapp.ui.theme.ToolbarPalette
import com.xnotes.iosapp.ui.theme.ToolbarSize
import com.xnotes.kio.Uuids
import com.xnotes.map.LayoutKind
import com.xnotes.map.NodeShape
import com.xnotes.map.RelationArrow
import com.xnotes.map.SourceKind
import com.xnotes.map.SourceRef
import com.xnotes.map.source.*
import com.xnotes.map.ui.MapController
import com.xnotes.map.ui.MapPasteboard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.UIKit.UIPasteboard
import kotlin.math.roundToInt

private enum class MapSubmenu { LAYOUT, STYLE, SOURCES, MORE, ARROWS, COLOR, LABEL }

private val MAP_NODE_COLORS: List<Rgba> = (
    listOf(Rgba(0, 0, 0), Rgba(255, 255, 255), Rgba(240, 240, 240), Rgba(48, 48, 48)) +
        InkPalette.light.take(5)
    ).distinct()

@Composable
internal fun CanvasMapChrome(editor: InkEditor, palette: ToolbarPalette) {
    val session = editor.mapSession ?: return
    session.mapVersion
    val view = editor.liveCanvasView ?: return
    val density = LocalDensity.current.density.toDouble().coerceAtLeast(1.0)
    val zoomDp = (view.scale / density).coerceAtLeast(1e-4)

    fun toViewRect(r: Rect): Rect = Rect(
        (r.x - view.originX) * zoomDp,
        (r.y - view.originY) * zoomDp,
        r.w * zoomDp,
        r.h * zoomDp,
    )

    // 1. Live title editing field over the active node.
    val field = session.controller.titleField
    if (field != null && !editor.readOnly) {
        MapTitleFieldOverlay(session, field, view.originX, view.originY, zoomDp, palette)
        return
    }

    if (editor.readOnly || editor.active || session.controller.gestureActive) return
    val map = session.controller
    val targetContent = map.selectedRect ?: map.selectedRelationRect ?: return
    val anchor = toViewRect(targetContent)
    val isNode = map.selected != null

    var submenu by remember(map.selected, map.selectedRelation) { mutableStateOf<MapSubmenu?>(null) }
    if (session.openSourcesRequested && isNode) {
        session.openSourcesRequested = false
        submenu = MapSubmenu.SOURCES
    }

    val style = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge)
    val shape = RoundedCornerShape(MenuSize.corner)

    Layout({
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Row(
                Modifier.clip(shape).background(palette.menu).border(MenuSize.hairline, palette.border, shape)
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (isNode) {
                    MapBarIcon(text("map2_edit_text"), XnotesIcons.edit, false, palette) {
                        submenu = null
                        map.selected?.let(map::editTitle)
                    }
                    MapBarIcon(text("map2_add_child"), XnotesIcons.plus, false, palette) {
                        submenu = null
                        map.commitAndAdd(MapController.HandleKind.CHILD)
                    }
                    if (map.selectedHasChildren) {
                        val collapsed = map.selectedCollapsed
                        MapBarIcon(
                            text(if (collapsed) "map2_expand" else "map2_collapse"),
                            if (collapsed) XnotesIcons.chevronDown else XnotesIcons.chevronUp,
                            false,
                            palette,
                        ) { map.toggleCollapsed() }
                    }
                    MapBarIcon(text("map2_layout"), XnotesIcons.layoutGrid, submenu == MapSubmenu.LAYOUT, palette) {
                        submenu = if (submenu == MapSubmenu.LAYOUT) null else MapSubmenu.LAYOUT
                    }
                    MapBarIcon(text("map2_sources"), XnotesIcons.link, submenu == MapSubmenu.SOURCES, palette) {
                        submenu = if (submenu == MapSubmenu.SOURCES) null else MapSubmenu.SOURCES
                    }
                    MapBarIcon(text("map2_style"), XnotesIcons.palette, submenu == MapSubmenu.STYLE, palette) {
                        submenu = if (submenu == MapSubmenu.STYLE) null else MapSubmenu.STYLE
                    }
                    MapBarIcon(text("delete"), XnotesIcons.trash, false, palette) {
                        submenu = null
                        map.deleteSelected()
                    }
                    MapBarIcon(text("more"), XnotesIcons.more, submenu == MapSubmenu.MORE, palette) {
                        submenu = if (submenu == MapSubmenu.MORE) null else MapSubmenu.MORE
                    }
                } else {
                    MapBarIcon(text("map2_arrows"), XnotesIcons.arrowUp, submenu == MapSubmenu.ARROWS, palette) {
                        submenu = if (submenu == MapSubmenu.ARROWS) null else MapSubmenu.ARROWS
                    }
                    MapBarIcon(text("map2_relation_reverse"), XnotesIcons.rotateRight, false, palette) {
                        map.reverseRelation()
                    }
                    MapBarIcon(text("map2_relation_label"), XnotesIcons.text, submenu == MapSubmenu.LABEL, palette) {
                        submenu = MapSubmenu.LABEL
                    }
                    MapBarIcon(text("map2_color"), XnotesIcons.palette, submenu == MapSubmenu.COLOR, palette) {
                        submenu = if (submenu == MapSubmenu.COLOR) null else MapSubmenu.COLOR
                    }
                    MapBarIcon(text("delete"), XnotesIcons.trash, false, palette) {
                        submenu = null
                        map.deleteSelected()
                    }
                }
            }

            when (submenu) {
                MapSubmenu.LAYOUT -> MapDropdownCard(palette) {
                    val current = map.selectedLayout
                    val choices = listOf(
                        LayoutKind.RIGHT to "map2_layout_right",
                        LayoutKind.BALANCED to "map2_layout_balanced",
                        LayoutKind.ORG to "map2_layout_org",
                        LayoutKind.INDENT to "map2_layout_indent",
                    )
                    for ((kind, key) in choices) {
                        MapDropdownRow(text(key), chosen = kind == current, enabled = true, palette = palette, style = style) {
                            submenu = null
                            map.setLayout(kind)
                        }
                    }
                }
                MapSubmenu.STYLE -> MapStyleCard(map, palette, style)
                MapSubmenu.SOURCES -> MapSourcesCard(editor, session, palette, style) { submenu = null }
                MapSubmenu.MORE -> MapDropdownCard(palette) {
                    if (!map.selectedIsRoot) {
                        MapDropdownRow(text("map2_add_sibling"), false, true, palette, style) {
                            submenu = null
                            map.commitAndAdd(MapController.HandleKind.SIBLING)
                        }
                    }
                    MapDropdownRow(text("map2_connect_topic"), session.relatingMode, true, palette, style) {
                        submenu = null
                        session.relatingMode = !session.relatingMode
                    }
                    MapDropdownRow(text("copy"), false, true, palette, style) {
                        submenu = null
                        session.copySelection(cut = false)
                    }
                    MapDropdownRow(text("cut"), false, true, palette, style) {
                        submenu = null
                        session.copySelection(cut = true)
                    }
                    if (MapPasteboard.fragment != null) {
                        MapDropdownRow(text("selection_paste"), false, true, palette, style) {
                            submenu = null
                            session.pasteAt(Pt(targetContent.right + 48.0, targetContent.top))
                        }
                    }
                    Box(Modifier.fillMaxWidth().height(MenuSize.hairline).background(palette.border))
                    MapDropdownRow(text("map2_reset_node"), false, map.selectedHasOffset, palette, style) {
                        submenu = null
                        map.resetPosition()
                    }
                    MapDropdownRow(text("map2_reset_tree"), false, map.selectedTreeHasOffsets, palette, style) {
                        submenu = null
                        map.resetTree()
                    }
                    if (!map.selectedIsRoot) {
                        MapDropdownRow(text("map2_detach"), false, true, palette, style) {
                            submenu = null
                            map.detachSelected()
                        }
                    }
                }
                MapSubmenu.ARROWS -> MapDropdownCard(palette) {
                    val current = map.selectedArrow
                    val arrows = listOf(
                        RelationArrow.NONE to "map2_arrow_none",
                        RelationArrow.FORWARD to "map2_arrow_forward",
                        RelationArrow.BACKWARD to "map2_arrow_backward",
                        RelationArrow.BOTH to "map2_arrow_both",
                    )
                    for ((arrow, key) in arrows) {
                        MapDropdownRow(text(key), chosen = arrow == current, enabled = true, palette = palette, style = style) {
                            submenu = null
                            map.setArrow(arrow)
                        }
                    }
                }
                MapSubmenu.COLOR -> MapDropdownCard(palette) {
                    MapColorSwatches(current = null, allowNone = false, palette = palette, style = style) { picked ->
                        picked?.let(map::setRelationColor)
                        submenu = null
                    }
                }
                else -> Unit
            }
        }
    }, Modifier.fillMaxSize()) { measurables, constraints ->
        val bar = measurables.single().measure(constraints.copy(minWidth = 0, minHeight = 0))
        val gap = MenuSize.gap.roundToPx(); val edge = MenuSize.edge.roundToPx()
        fun px(points: Double) = points.toFloat().dp.toPx().roundToInt()
        val x = (px(anchor.x + anchor.w / 2) - bar.width / 2).coerceIn(edge, maxOf(edge, constraints.maxWidth - bar.width - edge))
        val above = px(anchor.y) - gap - bar.height
        val y = if (above >= edge) above else minOf(px(anchor.y + anchor.h) + gap, maxOf(edge, constraints.maxHeight - bar.height - edge))
        layout(constraints.maxWidth, constraints.maxHeight) { bar.place(x, y) }
    }

    if (submenu == MapSubmenu.LABEL) {
        RelationLabelDialog(
            initial = map.selectedRelationLabel.orEmpty(),
            palette = palette,
            style = style,
            onDismiss = { submenu = null },
            onSave = { updated ->
                map.setRelationLabel(updated)
                submenu = null
            },
        )
    }
}

@Composable
private fun MapTitleFieldOverlay(
    session: CanvasMapSession,
    field: MapController.TitleField,
    originX: Double,
    originY: Double,
    zoomDp: Double,
    palette: ToolbarPalette,
) {
    val map = session.controller
    val density = LocalDensity.current
    key(field.node) {
        var value by remember { mutableStateOf(TextFieldValue(field.text, TextRange(field.text.length))) }
        val focus = remember { FocusRequester() }
        LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
        val z = zoomDp.toFloat()
        val minW = field.rect.w.coerceAtLeast(field.style.textSize).toFloat().dp
        val maxW = field.wrap.coerceAtLeast(field.rect.w).toFloat().dp
        val fontSp = with(density) { field.style.textSize.toFloat().dp.toSp() }
        val textColor = Color(field.style.text.r, field.style.text.g, field.style.text.b)
        val xPx = with(density) { ((field.rect.x - originX) * zoomDp).toFloat().dp.roundToPx() }
        val yPx = with(density) { ((field.rect.y - originY) * zoomDp).toFloat().dp.roundToPx() }

        Layout(content = {
            Box(Modifier.widthIn(min = minW, max = maxW)) {
                if (value.text.isEmpty()) {
                    BasicText(
                        text("map2_title_hint"),
                        modifier = Modifier.graphicsLayer(scaleX = z, scaleY = z, transformOrigin = TransformOrigin(0f, 0f)),
                        style = TextStyle(
                            color = palette.secondary,
                            fontSize = fontSp,
                            fontWeight = if (field.style.bold) FontWeight.Bold else FontWeight.Normal,
                        ),
                    )
                }
                BasicTextField(
                    value = value,
                    onValueChange = { next ->
                        value = next
                        map.typing(next.text)
                    },
                    modifier = Modifier
                        .graphicsLayer(scaleX = z, scaleY = z, transformOrigin = TransformOrigin(0f, 0f))
                        .widthIn(min = minW, max = maxW)
                        .focusRequester(focus)
                        .onPreviewKeyEvent { e ->
                            if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                            when {
                                e.key == Key.Tab -> { map.commitAndAdd(MapController.HandleKind.CHILD); true }
                                (e.key == Key.Enter || e.key == Key.NumPadEnter) && !e.isShiftPressed -> { map.commitTitle(); true }
                                e.key == Key.Escape -> { map.cancelTitle(); true }
                                else -> false
                            }
                        },
                    textStyle = TextStyle(
                        color = textColor,
                        fontSize = fontSp,
                        fontWeight = if (field.style.bold) FontWeight.Bold else FontWeight.Normal,
                    ),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { map.commitTitle() }),
                    cursorBrush = SolidColor(palette.text),
                )
            }
        }, modifier = Modifier.fillMaxSize()) { measurables, constraints ->
            val placeable = measurables[0].measure(Constraints())
            layout(constraints.maxWidth, constraints.maxHeight) {
                placeable.place(xPx, yPx)
            }
        }
    }
}

@Composable
private fun MapBarIcon(label: String, icon: ImageVector, chosen: Boolean, palette: ToolbarPalette, onClick: () -> Unit) {
    Box(
        Modifier.size(MinTouchTarget)
            .background(if (chosen) palette.selectionBackground else Color.Transparent)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label; selected = chosen },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            icon, contentDescription = null,
            modifier = Modifier.size(ToolbarSize.icon),
            colorFilter = ColorFilter.tint(if (chosen) palette.selectionForeground else palette.text),
        )
    }
}

@Composable
private fun MapDropdownCard(palette: ToolbarPalette, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(MenuSize.corner)
    Column(
        Modifier.padding(top = Space.s8).widthIn(min = 220.dp, max = 320.dp)
            .clip(shape).background(palette.menu).border(MenuSize.hairline, palette.border, shape)
            .padding(vertical = Space.s4),
        content = content,
    )
}

@Composable
private fun MapDropdownRow(
    label: String,
    chosen: Boolean,
    enabled: Boolean,
    palette: ToolbarPalette,
    style: TextStyle,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = MinTouchTarget)
            .background(if (chosen) palette.selectionBackground else Color.Transparent)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { selected = chosen }
            .padding(horizontal = Space.s16),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        BasicText(
            label,
            style = style.copy(
                fontSize = TextSize.body,
                color = if (chosen) palette.selectionForeground else if (enabled) palette.text else palette.disabled,
            ),
        )
        if (chosen) {
            Image(
                XnotesIcons.check, contentDescription = null,
                modifier = Modifier.size(18.dp),
                colorFilter = ColorFilter.tint(palette.selectionForeground),
            )
        }
    }
}

@Composable
private fun MapStyleCard(map: MapController, palette: ToolbarPalette, style: TextStyle) {
    val nodeStyle = map.selectedStyle ?: return
    val shape = RoundedCornerShape(MenuSize.corner)
    Column(
        Modifier.padding(top = Space.s8).width(300.dp)
            .clip(shape).background(palette.menu).border(MenuSize.hairline, palette.border, shape)
            .padding(Space.s12),
        verticalArrangement = Arrangement.spacedBy(Space.s6),
    ) {
        BasicText(text("map2_shape"), style = style.copy(color = palette.secondary, fontSize = TextSize.label))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s6), verticalArrangement = Arrangement.spacedBy(Space.s6)) {
            val shapes = listOf(
                NodeShape.ROUNDED to "map2_shape_rounded",
                NodeShape.ELLIPSE to "map2_shape_ellipse",
                NodeShape.UNDERLINE to "map2_shape_underline",
            )
            for ((s, key) in shapes) {
                MapStyleChip(text(key), nodeStyle.shape == s, palette, style) { map.setShape(s) }
            }
        }
        BasicText(text("map2_border"), style = style.copy(color = palette.secondary, fontSize = TextSize.label))
        MapColorSwatches(nodeStyle.border, allowNone = false, palette = palette, style = style) { c -> c?.let(map::setBorder) }

        BasicText(text("map2_fill"), style = style.copy(color = palette.secondary, fontSize = TextSize.label))
        MapColorSwatches(nodeStyle.fill, allowNone = true, palette = palette, style = style) { map.setFill(it) }

        BasicText(text("map2_text_color"), style = style.copy(color = palette.secondary, fontSize = TextSize.label))
        MapColorSwatches(nodeStyle.text, allowNone = false, palette = palette, style = style) { c -> c?.let(map::setTextColor) }

        BasicText(text("map2_text_size"), style = style.copy(color = palette.secondary, fontSize = TextSize.label))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s6), verticalArrangement = Arrangement.spacedBy(Space.s6)) {
            val sizes = listOf(20.0 to "map2_size_small", 27.0 to "map2_size_medium", 36.0 to "map2_size_large")
            for ((sz, key) in sizes) {
                MapStyleChip(text(key), nodeStyle.textSize == sz, palette, style) { map.setTextSize(sz) }
            }
            MapStyleChip(text("map2_bold"), nodeStyle.bold, palette, style) { map.setBold(!nodeStyle.bold) }
        }
    }
}

@Composable
private fun MapStyleChip(label: String, chosen: Boolean, palette: ToolbarPalette, style: TextStyle, onClick: () -> Unit) {
    val shape = RoundedCornerShape(Space.s6)
    Box(
        Modifier.heightIn(min = MinTouchTarget).clip(shape)
            .background(if (chosen) palette.selectionBackground else palette.fill)
            .border(MenuSize.hairline, if (chosen) palette.selectionBackground else palette.border, shape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { selected = chosen }
            .padding(horizontal = Space.s12),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            label,
            style = style.copy(
                fontSize = TextSize.body,
                fontWeight = FontWeight.Medium,
                color = if (chosen) palette.selectionForeground else palette.text,
            ),
        )
    }
}

@Composable
private fun MapColorSwatches(current: Rgba?, allowNone: Boolean, palette: ToolbarPalette, style: TextStyle, onPick: (Rgba?) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s4), verticalArrangement = Arrangement.spacedBy(Space.s4)) {
        if (allowNone) {
            MapStyleChip(text("map2_no_fill"), current == null, palette, style) { onPick(null) }
        }
        MAP_NODE_COLORS.forEachIndexed { idx, c ->
            val isChosen = current != null && current.r == c.r && current.g == c.g && current.b == c.b
            val fill = Color(c.r, c.g, c.b)
            Box(
                Modifier.size(MinTouchTarget)
                    .clickable(role = Role.Button) { onPick(c) }
                    .semantics { contentDescription = text("map2_color") + " ${idx + 1}"; selected = isChosen },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(26.dp)
                        .then(if (isChosen) Modifier.border(ToolbarSize.swatchRing, palette.text, CircleShape) else Modifier)
                        .padding(Space.s4).clip(CircleShape).background(fill)
                        .border(MenuSize.hairline, palette.border, CircleShape),
                )
            }
        }
    }
}

@Composable
private fun MapSourcesCard(
    editor: InkEditor,
    session: CanvasMapSession,
    palette: ToolbarPalette,
    style: TextStyle,
    onDismiss: () -> Unit,
) {
    val map = session.controller
    val node = map.selected ?: return
    val sources = map.selectedSources
    var statuses by remember { mutableStateOf<Map<String, SourceStatus>>(emptyMap()) }

    LaunchedEffect(sources) {
        statuses = withContext(Dispatchers.Default) {
            runCatching { SourceResolver(documentIndex).resolveAll(sources) }.getOrDefault(emptyMap())
        }
    }

    val shape = RoundedCornerShape(MenuSize.corner)
    Column(
        Modifier.padding(top = Space.s8).width(320.dp)
            .clip(shape).background(palette.menu).border(MenuSize.hairline, palette.border, shape)
            .padding(Space.s12),
        verticalArrangement = Arrangement.spacedBy(Space.s8),
    ) {
        BasicText(text("map2_sources"), style = style.copy(fontWeight = FontWeight.SemiBold))
        if (sources.isEmpty()) {
            BasicText(text("map2_no_sources"), style = style.copy(color = palette.secondary, fontSize = TextSize.body))
        }
        for (ref in sources) {
            val status = statuses[ref.id]
            val ready = status is SourceStatus.Ready
            Row(
                Modifier.fillMaxWidth().heightIn(min = MinTouchTarget)
                    .clickable(enabled = ready, role = Role.Button) {
                        onDismiss()
                        session.onFollowSource?.invoke(node, ref)
                    },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Image(
                    if (ref.kind == SourceKind.CANVAS) XnotesIcons.mindMap else XnotesIcons.link,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    colorFilter = ColorFilter.tint(palette.secondary),
                )
                Column(Modifier.weight(1f).padding(horizontal = Space.s8)) {
                    BasicText(
                        sourceDisplayTitle(ref, status),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = style.copy(fontSize = TextSize.body, color = if (ready) palette.text else palette.secondary),
                    )
                    sourceProblemKey(status)?.let { problem ->
                        BasicText(text(problem), style = style.copy(fontSize = TextSize.caption, color = palette.secondary))
                    }
                }
                Box(
                    Modifier.size(MinTouchTarget)
                        .clickable(role = Role.Button) { map.removeSource(ref.id) }
                        .semantics { contentDescription = text("map2_remove_source") },
                    contentAlignment = Alignment.Center,
                ) {
                    Image(XnotesIcons.trash, null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(palette.secondary))
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(MenuSize.hairline).background(palette.border))
        MapStyleChip(text("map2_paste_link"), chosen = false, palette = palette, style = style) {
            val raw = UIPasteboard.generalPasteboard.string
            val parsed = raw?.let { PageLink.parse(it) { Uuids.random() } }
            editor.notice = when {
                parsed == null -> text("map2_no_link")
                map.addSources(listOf(parsed)) -> text("map2_link_added")
                else -> text("map2_link_already")
            }
        }
    }
}

internal fun sourceDisplayTitle(ref: SourceRef, status: SourceStatus?): String = when (status) {
    is SourceStatus.Ready -> status.pageNumber?.let { fmt("map2_source_page", status.name, it) } ?: status.name
    is SourceStatus.PageDeleted -> status.name
    else -> ref.label.ifBlank { "?" }
}

internal fun sourceProblemKey(status: SourceStatus?): String? = when (status) {
    null -> "map2_source_checking"
    is SourceStatus.Ready -> null
    is SourceStatus.PageDeleted -> "map2_source_deleted"
    SourceStatus.Missing -> "map2_source_missing"
    SourceStatus.Unavailable -> "map2_source_unavailable"
    SourceStatus.WrongKind -> "map2_source_wrong_kind"
}

private fun fmt(key: String, name: String, page: Int): String =
    text(key).replace("%1\$s", name).replace("%2\$d", page.toString())

@Composable
private fun RelationLabelDialog(
    initial: String,
    palette: ToolbarPalette,
    style: TextStyle,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var draft by remember(initial) { mutableStateOf(initial) }
    val shape = RoundedCornerShape(MenuSize.corner)
    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.width(340.dp).clip(shape)
                .background(palette.menu).border(MenuSize.hairline, palette.border, shape)
                .padding(Space.s16),
            verticalArrangement = Arrangement.spacedBy(Space.s12),
        ) {
            BasicText(text("map2_relation_label"), style = style.copy(fontSize = TextSize.title, fontWeight = FontWeight.SemiBold))
            Box(
                Modifier.fillMaxWidth().heightIn(min = MinTouchTarget)
                    .border(MenuSize.hairline, palette.border, RoundedCornerShape(Space.s8))
                    .padding(Space.s12),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (draft.isEmpty()) {
                    BasicText(text("map2_relation_label_hint"), style = style.copy(color = palette.secondary))
                }
                BasicTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = style,
                    cursorBrush = SolidColor(palette.text),
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                MapStyleChip(text("cancel"), false, palette, style, onClick = onDismiss)
                Spacer(Modifier.width(Space.s8))
                MapStyleChip(text("save"), true, palette, style) { onSave(draft) }
            }
        }
    }
}

@Composable
internal fun EnablePageIdsDialog(
    palette: ToolbarPalette,
    style: TextStyle,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val shape = RoundedCornerShape(MenuSize.corner)
    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.width(360.dp).clip(shape)
                .background(palette.menu).border(MenuSize.hairline, palette.border, shape)
                .padding(Space.s16),
            verticalArrangement = Arrangement.spacedBy(Space.s12),
        ) {
            BasicText(text("map2_enable_ids_title"), style = style.copy(fontSize = TextSize.title, fontWeight = FontWeight.SemiBold))
            BasicText(text("map2_enable_ids_body"), style = style.copy(fontSize = TextSize.body, color = palette.secondary))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                MapStyleChip(text("cancel"), false, palette, style, onClick = onDismiss)
                Spacer(Modifier.width(Space.s8))
                MapStyleChip(text("map2_enable"), true, palette, style, onClick = onConfirm)
            }
        }
    }
}

internal fun copyOpenPageLink(editor: InkEditor, page: Page, onNeedsPageIds: () -> Unit) {
    val doc = editor.session.note ?: return
    when (val offer = SourceLinks.forPage(doc, page) { Uuids.random() }) {
        is PageLinkOffer.Ready -> {
            UIPasteboard.generalPasteboard.string = PageLink.encode(offer.ref)
            editor.notice = text("map2_link_copied")
        }
        PageLinkOffer.NeedsPageIds -> onNeedsPageIds()
        PageLinkOffer.Unsaved -> editor.notice = text("map2_link_unsaved")
        PageLinkOffer.PageNotSaved -> editor.notice = text("map2_link_page_not_saved")
        PageLinkOffer.NotInDocument -> editor.notice = text("map2_link_not_in_doc")
    }
}

internal fun copyOpenCanvasLink(editor: InkEditor) {
    val canvas = editor.session.canvas ?: return
    when (val offer = SourceLinks.forCanvas(canvas) { Uuids.random() }) {
        is PageLinkOffer.Ready -> {
            UIPasteboard.generalPasteboard.string = PageLink.encode(offer.ref)
            editor.notice = text("map2_link_copied")
        }
        else -> editor.notice = text("map2_canvas_unsaved")
    }
}
