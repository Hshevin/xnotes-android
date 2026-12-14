package com.xnotes.iosapp

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.VectorGroup
import androidx.compose.ui.graphics.vector.VectorPath
import androidx.compose.ui.unit.dp
import com.xnotes.core.tools.Tool
import com.xnotes.iosapp.ui.icons.StrokeIcons
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.MenuSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.ToolbarPalette
import com.xnotes.iosapp.ui.theme.ToolbarSize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ToolbarIconTest {
    @Test fun everyButtonUsesItsExistingLabelAndAndroidIcon() {
        val expected = mapOf(
            "back" to XnotesIcons.prev,
            "side_panel" to XnotesIcons.sidebar,
            "layers" to XnotesIcons.layers,
            "pen" to StrokeIcons.regular,
            "highlighter" to StrokeIcons.highlighter,
            "eraser" to XnotesIcons.eraser,
            "pan" to XnotesIcons.pan,
            "select" to XnotesIcons.select,
            "lasso" to XnotesIcons.lasso,
            "insert_space" to XnotesIcons.insertSpace,
            "screenshot" to XnotesIcons.scissors,
            "tape" to XnotesIcons.tape,
            "shape" to XnotesIcons.shape,
            "ruler" to XnotesIcons.ruler,
            "tool_wand" to XnotesIcons.magicWand,
            "map" to XnotesIcons.mindMap,
            "text" to XnotesIcons.text,
            "text_box" to XnotesIcons.textBox,
            "markup" to XnotesIcons.markup,
            "insert" to XnotesIcons.paperclip,
            "undo" to XnotesIcons.undo,
            "redo" to XnotesIcons.redo,
            "search_in_doc" to XnotesIcons.search,
            "ai_label" to XnotesIcons.ai,
            "selection_delete" to XnotesIcons.trash,
            "selection_cut" to XnotesIcons.cut,
            "selection_copy" to XnotesIcons.copy,
            "selection_paste" to XnotesIcons.paste,
            "selection_duplicate" to XnotesIcons.duplicate,
            "crop_image" to XnotesIcons.crop,
            "audio_play" to XnotesIcons.play,
            "audio_pause" to XnotesIcons.pause,
            "edit_text" to XnotesIcons.edit,
            "box_style" to XnotesIcons.palette,
            "arrange" to XnotesIcons.front,
            "more" to XnotesIcons.more,
            "unlock" to XnotesIcons.unlock,
            "text_heading" to XnotesIcons.heading,
            "text_bold" to XnotesIcons.bold,
            "text_italic" to XnotesIcons.italic,
            "underline" to XnotesIcons.underline,
            "strikethrough" to XnotesIcons.strikethrough,
            "text_list" to XnotesIcons.listBullet,
            "text_ordered_list" to XnotesIcons.listOrdered,
            "text_checklist" to XnotesIcons.checkboxItem,
            "code_block" to XnotesIcons.code,
            "equation" to XnotesIcons.equation,
            "text_table" to XnotesIcons.table,
            "alignment" to XnotesIcons.alignLeft,
            "indent" to XnotesIcons.indentIncrease,
            "outdent" to XnotesIcons.indentDecrease,
            "settings" to XnotesIcons.settings,
        )
        assertEquals(expected.keys.toList(), ToolbarButton.entries.map { it.labelKey })
        for (button in ToolbarButton.entries) {
            assertSame(expected.getValue(button.labelKey), button.icon)
            assertTrue(button.icon.root.size > 0)
            assertTrue(text(button.labelKey).isNotBlank())
        }
        assertEquals(
            listOf(
                Tool.PEN, Tool.HIGHLIGHTER, Tool.ERASER, Tool.PAN, Tool.SELECT, Tool.LASSO,
                Tool.INSERT_SPACE, Tool.SCREENSHOT, Tool.TAPE, Tool.SHAPE, Tool.MAP, Tool.TEXT,
                Tool.TEXT_BOX, Tool.MARKUP, Tool.IMAGE,
            ),
            ToolbarButton.entries.mapNotNull { it.tool },
        )
        assertEquals(
            5,
            listOf(Tool.PEN, Tool.DASHED, Tool.CALLIGRAPHY, Tool.SPEED, Tool.TAPER).map(StrokeIcons::forTool).distinct().size,
        )
    }

    @Test fun toolVisibilityFollowsDocumentKindAndPdfPresence() {
        assertTrue(ToolbarButton.RULER.visibleFor(canvas = true, hasPdf = false))
        assertTrue(ToolbarButton.RULER.visibleFor(canvas = false, hasPdf = true))
        assertTrue(ToolbarButton.INSERT_SPACE.visibleFor(canvas = false, hasPdf = false))
        assertTrue(ToolbarButton.INSERT_SPACE.visibleFor(canvas = false, hasPdf = true))
        assertFalse(ToolbarButton.INSERT_SPACE.visibleFor(canvas = true, hasPdf = false))

        assertFalse(ToolbarButton.MARKUP.visibleFor(canvas = false, hasPdf = false))
        assertTrue(ToolbarButton.MARKUP.visibleFor(canvas = false, hasPdf = true))
        assertFalse(ToolbarButton.MARKUP.visibleFor(canvas = true, hasPdf = true))

        assertFalse(ToolbarButton.MAP.visibleFor(canvas = false, hasPdf = false))
        assertFalse(ToolbarButton.MAP.visibleFor(canvas = false, hasPdf = true))
        assertTrue(ToolbarButton.MAP.visibleFor(canvas = true, hasPdf = false))
    }

    @Test fun strokeIconsKeepTheirViewportAndHighlighterCompositing() {
        for (icon in listOf(StrokeIcons.regular, StrokeIcons.highlighter)) {
            assertEquals(100f, icon.viewportWidth)
            assertEquals(100f, icon.viewportHeight)
        }
        assertNotNull((StrokeIcons.regular.root[0] as VectorPath).fill)
        val highlight = StrokeIcons.highlighter.root
        assertEquals(4, highlight.size)
        for (i in 0..2) {
            val rule = highlight[i] as VectorPath
            assertEquals(4.5f, rule.strokeLineWidth)
            assertEquals(StrokeCap.Round, rule.strokeLineCap)
            assertNotNull(rule.stroke)
        }
        val band = highlight[3] as VectorGroup
        assertEquals(-3f, band.rotation)
        assertEquals(50f, band.pivotX)
        assertEquals(50f, band.pivotY)
        val fill = band[0] as VectorPath
        assertNotNull(fill.fill)
        assertEquals(0.32f, fill.fillAlpha)
    }

    @Test fun regularToolbarSizesPreserveTheTouchTarget() {
        assertEquals(52.dp, ToolbarSize.button)
        assertEquals(60.dp, ToolbarSize.bar)
        assertTrue(ToolbarSize.button >= MinTouchTarget)
        assertEquals(38.dp, ToolbarSize.circle)
        assertEquals(22.dp, ToolbarSize.icon)
        assertEquals(26.dp, ToolbarSize.rule)
        assertTrue(MenuSize.button >= MinTouchTarget)
        assertEquals(300.dp, MenuSize.popupWidth)
        assertEquals(34.dp, MenuSize.chipHeight)
    }

    @Test fun bothPalettesInvertSelectionAndDimDisabledIcons() {
        for (dark in listOf(false, true)) {
            val palette = ToolbarPalette.forTheme(dark)
            assertEquals(if (dark) Color.White else Color.Black, palette.selectionBackground)
            assertEquals(if (dark) Color.Black else Color.White, palette.tint(selected = true, enabled = true))
            assertEquals(palette.secondary, palette.tint(selected = false, enabled = true))
            for (selected in listOf(false, true)) {
                assertEquals(palette.disabled, palette.tint(selected, enabled = false))
            }
            for (gray in listOf(palette.secondary, palette.disabled)) {
                assertEquals(gray.red, gray.green)
                assertEquals(gray.green, gray.blue)
                assertTrue(gray.red > 0f && gray.red < 1f)
            }
            assertTrue(if (dark) palette.disabled.red < palette.secondary.red else palette.disabled.red > palette.secondary.red)
        }
    }
}
