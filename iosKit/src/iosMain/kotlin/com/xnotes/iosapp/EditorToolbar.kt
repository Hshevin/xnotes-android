package com.xnotes.iosapp

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.xnotes.core.model.PageNumbering
import com.xnotes.core.tools.Tool
import com.xnotes.iosapp.ui.icons.StrokeIcons
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.MenuSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.iosapp.ui.theme.ToolbarPalette
import com.xnotes.iosapp.ui.theme.ToolbarSize

internal enum class ToolbarButton(val labelKey: String, val icon: ImageVector, val tool: Tool? = null) {
    BACK("back", XnotesIcons.prev),
    PAGES("pages", XnotesIcons.sidebar),
    CONTENTS("contents", XnotesIcons.contents),
    LAYERS("layers", XnotesIcons.layers),
    PAN(Tool.PAN, XnotesIcons.pan),
    PEN(Tool.PEN, StrokeIcons.regular),
    HIGHLIGHTER(Tool.HIGHLIGHTER, StrokeIcons.highlighter),
    ERASER(Tool.ERASER, XnotesIcons.eraser),
    SELECT(Tool.SELECT, XnotesIcons.select),
    LASSO(Tool.LASSO, XnotesIcons.lasso),
    SHAPE(Tool.SHAPE, XnotesIcons.shape),
    TAPE(Tool.TAPE, XnotesIcons.tape),
    IMAGE(Tool.IMAGE, XnotesIcons.image),
    INSERT_SPACE(Tool.INSERT_SPACE, XnotesIcons.insertSpace),
    MAP(Tool.MAP, XnotesIcons.mindMap),
    TEXT(Tool.TEXT, XnotesIcons.text),
    TEXT_BOX(Tool.TEXT_BOX, XnotesIcons.textBox),
    SCREENSHOT(Tool.SCREENSHOT, XnotesIcons.screenshot),
    MARKUP(Tool.MARKUP, XnotesIcons.markup),
    UNDO("undo", XnotesIcons.undo),
    REDO("redo", XnotesIcons.redo),
    SEARCH("search_in_doc", XnotesIcons.search),
    AI("ai_label", XnotesIcons.ai),
    READING_MODE("reading_mode", XnotesIcons.bookOpen),
    COLOR_PICKER("custom_color", XnotesIcons.palette),
    DELETE("selection_delete", XnotesIcons.trash),
    CUT("selection_cut", XnotesIcons.cut),
    COPY("selection_copy", XnotesIcons.copy),
    PASTE("selection_paste", XnotesIcons.paste),
    DUPLICATE("selection_duplicate", XnotesIcons.duplicate),
    CROP("crop_image", XnotesIcons.crop),
    HEADING("text_heading", XnotesIcons.heading),
    BOLD("text_bold", XnotesIcons.bold),
    ITALIC("text_italic", XnotesIcons.italic),
    UNDERLINE("underline", XnotesIcons.underline),
    STRIKE("strikethrough", XnotesIcons.strikethrough),
    LIST("text_list", XnotesIcons.listBullet),
    LIST_ORDERED("text_ordered_list", XnotesIcons.listOrdered),
    LIST_CHECK("text_checklist", XnotesIcons.checkboxItem),
    CODE("text_code", XnotesIcons.code),
    TABLE("text_table", XnotesIcons.table),
    SLASH("text_slash_menu", XnotesIcons.slash),
    SETTINGS("settings", XnotesIcons.sliders);

    constructor(tool: Tool, icon: ImageVector) : this(tool.id, icon, tool)

    /** Exhaustive per-document tool placement matching shared ToolbarLayout scopes. */
    fun visibleFor(canvas: Boolean, hasPdf: Boolean): Boolean = when (this) {
        PAN, PEN, HIGHLIGHTER, ERASER, SELECT, LASSO, SHAPE, TAPE, IMAGE, TEXT, SCREENSHOT -> true
        TEXT_BOX, INSERT_SPACE -> !canvas
        MARKUP -> !canvas && hasPdf
        MAP -> canvas
        BACK, PAGES, CONTENTS, LAYERS, UNDO, REDO, SEARCH, AI, READING_MODE, COLOR_PICKER,
        DELETE, CUT, COPY, PASTE, DUPLICATE, CROP,
        HEADING, BOLD, ITALIC, UNDERLINE, STRIKE, LIST, LIST_ORDERED, LIST_CHECK, CODE, TABLE, SLASH, SETTINGS -> false
    }
}

@Composable
internal fun EditorToolbar(
    filename: String,
    editor: InkEditor?,
    dark: Boolean,
    titleStyle: TextStyle,
    backToMap: (() -> Unit)? = null,
    back: () -> Unit,
) {
    val palette = ToolbarPalette.forTheme(dark)
    if (editor != null && editor.readingMode) {
        ReadingModeBar(filename, editor, palette, titleStyle, backToMap, back)
        return
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        ToolbarIcon(ToolbarButton.BACK, palette, onClick = back)
        if (backToMap != null) {
            BackToMapPill(editor, palette, titleStyle, backToMap)
        }
        val titleWidth = if (editor == null) Modifier.weight(1f) else Modifier.widthIn(max = ToolbarSize.maxFilename)
        BasicText(
            filename, titleWidth.padding(end = Space.s12),
            maxLines = 1, overflow = TextOverflow.Ellipsis, style = titleStyle,
        )
        if (editor != null) {
            if (editor.readOnly) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    if (editor.session.note != null) {
                        val pagesShown = editor.panels.shown == Panel.PAGES
                        ToolbarIcon(ToolbarButton.PAGES, palette, chosen = pagesShown) {
                            editor.panels.shown = if (pagesShown) null else Panel.PAGES
                        }
                        if (editor.hasPdf) {
                            val contentsShown = editor.panels.shown == Panel.CONTENTS
                            ToolbarIcon(ToolbarButton.CONTENTS, palette, chosen = contentsShown) {
                                editor.panels.shown = if (contentsShown) null else Panel.CONTENTS
                            }
                        }
                        ToolbarIcon(ToolbarButton.SEARCH, palette, chosen = editor.search.open) {
                            if (editor.search.open) editor.search.close() else editor.search.show()
                        }
                    }
                    BasicText(
                        text("read_only_other_window"),
                        Modifier.padding(horizontal = Space.s12),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = titleStyle.copy(color = palette.secondary),
                    )
                }
            } else {
                val isCanvas = editor.session.canvas != null
                val hasPdf = editor.hasPdf
                Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                    PanelActions(editor, palette)
                    for (button in ToolbarButton.entries) {
                        if (button.tool != null && button.visibleFor(isCanvas, hasPdf)) ToolButton(editor, button, palette)
                    }
                    if (editor.tool == Tool.TEXT) editor.textSurface?.formatButtons(palette) else InkSwatches(editor, palette)
                    ToolbarIcon(ToolbarButton.UNDO, palette, enabled = !editor.active && editor.canUndo) { editor.replay(true) }
                    ToolbarIcon(ToolbarButton.REDO, palette, enabled = !editor.active && editor.canRedo) { editor.replay(false) }
                }
                if (!isCanvas) {
                    ToolbarIcon(ToolbarButton.SEARCH, palette, chosen = editor.search.open, enabled = !editor.active) {
                        if (editor.search.open) editor.search.close() else editor.search.show()
                    }
                }
                ToolbarIcon(ToolbarButton.AI, palette, chosen = editor.aiOpen, enabled = !editor.active) {
                    editor.aiOpen = !editor.aiOpen
                }
                ToolbarIcon(ToolbarButton.READING_MODE, palette, chosen = false, enabled = !editor.active) {
                    editor.toggleReadingMode()
                }
                SettingsButton(editor, palette)
            }
        }
    }
}

@Composable
private fun ReadingModeBar(
    filename: String,
    editor: InkEditor,
    palette: ToolbarPalette,
    titleStyle: TextStyle,
    backToMap: (() -> Unit)?,
    back: () -> Unit,
) {
    val doc = editor.session.note
    val pill = RoundedCornerShape(Space.s8)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Space.s4),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ToolbarIcon(ToolbarButton.BACK, palette, onClick = back)
        if (backToMap != null) BackToMapPill(editor, palette, titleStyle, backToMap)
        BasicText(
            filename,
            Modifier.weight(1f).padding(end = Space.s8),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = titleStyle,
        )
        if (doc != null) {
            editor.revision
            val idx = editor.panels.page?.let(doc.pages::indexOf)?.takeIf { it >= 0 } ?: 0
            val numbering = PageNumbering(doc.pages.size, doc.bodyStartPage ?: 0)
            val byBody = AppPreferences.preferBodyPageNumbers && numbering.hasBodyOffset
            val badge = "${numbering.displayLabel(idx, byBody)} / ${numbering.displayTotal(idx, byBody)}"
            Box(
                Modifier.padding(end = Space.s4).heightIn(min = MinTouchTarget).clip(pill)
                    .background(palette.fill).border(MenuSize.hairline, palette.border, pill)
                    .clickable(role = Role.Button) {
                        editor.panels.shown = if (editor.panels.shown == Panel.PAGES) null else Panel.PAGES
                    }
                    .padding(horizontal = Space.s12),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(badge, style = titleStyle.copy(fontSize = TextSize.body, fontWeight = FontWeight.Medium))
            }
            if (editor.hasPdf) {
                val contentsShown = editor.panels.shown == Panel.CONTENTS
                ToolbarIcon(ToolbarButton.CONTENTS, palette, chosen = contentsShown) {
                    editor.panels.shown = if (contentsShown) null else Panel.CONTENTS
                }
            }
            ToolbarIcon(ToolbarButton.SEARCH, palette, chosen = editor.search.open) {
                if (editor.search.open) editor.search.close() else editor.search.show()
            }
        }
        ToolbarIcon(ToolbarButton.READING_MODE, palette, chosen = true) { editor.toggleReadingMode() }
    }
}

@Composable
private fun BackToMapPill(editor: InkEditor?, palette: ToolbarPalette, titleStyle: TextStyle, backToMap: () -> Unit) {
    val pill = RoundedCornerShape(Space.s8)
    Row(
        Modifier.padding(end = Space.s8).heightIn(min = MinTouchTarget).clip(pill)
            .background(palette.fill).border(MenuSize.hairline, palette.border, pill)
            .clickable(enabled = editor?.active != true, role = Role.Button, onClick = backToMap)
            .padding(horizontal = Space.s12),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.s6),
    ) {
        Image(XnotesIcons.mindMap, null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(palette.text))
        BasicText(
            text("map2_back_to_map"),
            maxLines = 1,
            style = titleStyle.copy(fontSize = TextSize.body, fontWeight = FontWeight.Medium),
        )
    }
}

@Composable
internal fun ToolbarIcon(button: ToolbarButton, palette: ToolbarPalette, chosen: Boolean? = null, enabled: Boolean = true, onClick: () -> Unit) {
    val label = text(button.labelKey)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        if (pressed) 0.85f else 1f,
        spring(dampingRatio = 0.5f, stiffness = Spring.StiffnessMedium),
        label = "toolPress",
    )
    Box(
        Modifier.size(ToolbarSize.button)
            .clickable(interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = label
                if (chosen != null) selected = chosen
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(ToolbarSize.circle).drawBehind {
                if (chosen == true) drawCircle(palette.selectionBackground)
            },
            contentAlignment = Alignment.Center,
        ) {
            Image(
                button.icon, contentDescription = null,
                modifier = Modifier.size(ToolbarSize.icon).graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                },
                colorFilter = ColorFilter.tint(palette.tint(chosen == true, enabled)),
            )
        }
    }
}
