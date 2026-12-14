package com.xnotes.iosapp

import com.xnotes.core.model.Arrange
import com.xnotes.core.tools.Tool
import com.xnotes.map.ui.MapController
import platform.UIKit.UIKeyInputDelete
import platform.UIKit.UIKeyInputDownArrow
import platform.UIKit.UIKeyInputEscape
import platform.UIKit.UIKeyInputLeftArrow
import platform.UIKit.UIKeyInputPageDown
import platform.UIKit.UIKeyInputPageUp
import platform.UIKit.UIKeyInputRightArrow
import platform.UIKit.UIKeyInputUpArrow

/** What a hardware key asks of the open note or canvas, the same keys as on Android. */
internal sealed interface EditorKey {
    data object Undo : EditorKey
    data object Redo : EditorKey
    data object Copy : EditorKey
    data object Cut : EditorKey
    data object Paste : EditorKey
    data object Duplicate : EditorKey
    data object SelectAll : EditorKey
    data object Delete : EditorKey
    data object Escape : EditorKey
    data object Find : EditorKey
    data object SidePanel : EditorKey
    data object Save : EditorKey
    data object Preferences : EditorKey
    data object ReopenTab : EditorKey
    data object ZoomIn : EditorKey
    data object ZoomOut : EditorKey
    data object FitWidth : EditorKey
    data object FitPage : EditorKey
    data object FitHeight : EditorKey
    data class Group(val on: Boolean) : EditorKey
    data class Order(val how: Arrange) : EditorKey
    data class Pick(val tool: Tool) : EditorKey
    /** Turns a page, or moves the canvas an eighth of the view. */
    data class Step(val dx: Int, val dy: Int, val page: Boolean) : EditorKey

    companion object {
        private val deletes = setOf("\b", "\u007F", UIKeyInputDelete)
        private val tools = mapOf(
            "p" to Tool.PEN, "c" to Tool.CALLIGRAPHY, "h" to Tool.HIGHLIGHTER, "e" to Tool.ERASER,
            "v" to Tool.SELECT, "l" to Tool.LASSO, "s" to Tool.SHAPE, "t" to Tool.TEXT,
        )

        /** [command] is ⌘ or ⌃. Null leaves the key to the system. */
        fun of(input: String, command: Boolean, shift: Boolean, alternate: Boolean = false, canvas: Boolean = false): EditorKey? {
            if (alternate) return null
            val key = if (input.length == 1) input.lowercase() else input
            if (command) return when (key) {
                "z" -> if (shift) Redo else Undo
                "y" -> Redo
                "c" -> Copy
                "x" -> Cut
                "v" -> Paste
                "d" -> Duplicate
                "a" -> SelectAll
                "g" -> Group(!shift)
                "b" -> SidePanel
                "s" -> Save
                "f" -> Find.takeIf { !canvas }
                "t" -> ReopenTab.takeIf { shift }
                "," -> Preferences
                "=", "+" -> ZoomIn
                "-" -> ZoomOut
                "0" -> if (canvas) FitPage else FitWidth
                "9" -> FitPage.takeIf { !canvas }
                "8" -> FitHeight.takeIf { !canvas }
                "]", "}" -> Order(if (shift) Arrange.FRONT else Arrange.FORWARD)
                "[", "{" -> Order(if (shift) Arrange.BACK else Arrange.BACKWARD)
                else -> null
            }
            if (key in deletes) return Delete
            return when (key) {
                UIKeyInputEscape -> Escape
                UIKeyInputLeftArrow -> Step(-1, 0, !canvas)
                UIKeyInputRightArrow -> Step(1, 0, !canvas)
                UIKeyInputUpArrow -> Step(0, -1, !canvas)
                UIKeyInputDownArrow -> Step(0, 1, !canvas)
                UIKeyInputPageUp -> Step(0, -1, true).takeIf { !canvas }
                UIKeyInputPageDown -> Step(0, 1, true).takeIf { !canvas }
                " " -> Step(0, if (shift) -1 else 1, true).takeIf { !canvas }
                else -> tools[key]?.takeIf { !shift }?.let(::Pick)
            }
        }
    }
}

/** Runs [key]; false when there was nothing for it to do, so the system may still have it. */
internal fun InkEditor.press(key: EditorKey): Boolean {
    val selection = selection
    fun edit(run: () -> Unit): Boolean {
        if (effectiveReadOnly || active) return false
        run()
        return true
    }
    fun onSelection(run: ItemSelection.() -> Unit): Boolean =
        if (effectiveReadOnly || active || selection?.members.isNullOrEmpty()) false else { selection!!.run(); true }
    when (key) {
        EditorKey.Undo -> replay(true)
        EditorKey.Redo -> replay(false)
        EditorKey.Copy -> {
            if (pdfInteraction?.copySelectedText() == true) return true
            if (selection?.members.isNullOrEmpty()) return copyOnMap(cut = false)
            selection!!.copy()
        }
        EditorKey.Cut -> return onSelection { cut() } || copyOnMap(cut = true)
        EditorKey.Paste -> return edit { pasteAtCentre() }
        EditorKey.Duplicate -> return onSelection { insert(true) }
        EditorKey.SelectAll -> return edit { selectAll() }
        EditorKey.Delete -> return onSelection { delete() }
        is EditorKey.Group -> return onSelection { if (key.on) edits.group() else edits.ungroup() }
        is EditorKey.Order -> return onSelection { edits.arrange(key.how) }
        EditorKey.Find -> if (search.open) search.close() else search.show()
        EditorKey.SidePanel -> panels.toggleLast()
        EditorKey.Save -> save()
        EditorKey.Preferences -> onPreferences?.invoke() ?: return false
        EditorKey.ReopenTab -> onReopenTab?.invoke() ?: return false
        EditorKey.ZoomIn -> viewport?.zoomBy(EditorViewport.ZOOM_STEP)
        EditorKey.ZoomOut -> viewport?.zoomBy(1 / EditorViewport.ZOOM_STEP)
        EditorKey.FitWidth -> viewport?.fitWidth()
        EditorKey.FitPage -> viewport?.fitAll()
        EditorKey.FitHeight -> viewport?.fitHeight()
        is EditorKey.Pick -> return edit { select(if (key.tool == Tool.PEN) tools.penStyle else key.tool) }
        is EditorKey.Step -> if (key.page) viewport?.turnPage(if (key.dx + key.dy < 0) -1 else 1) else viewport?.nudge(key.dx, key.dy)
        EditorKey.Escape -> when {
            popup != null -> popup = null
            search.open -> search.close()
            readingMode -> toggleReadingMode()
            mapSession?.controller?.selected != null -> mapSession?.controller?.clearSelection()
            !selection?.members.isNullOrEmpty() -> selection?.clear()
            else -> return false
        }
    }
    return true
}

/** Keys for the selected node: Tab a subtopic, Enter a sibling, Space types, Delete deletes. */
private fun InkEditor.copyOnMap(cut: Boolean): Boolean {
    val map = mapSession ?: return false
    if (map.controller.selected == null || map.controller.titleField != null || active || cut && effectiveReadOnly) return false
    map.copySelection(cut)
    return true
}

internal fun InkEditor.pressOnMap(input: String, command: Boolean): Boolean {
    val map = mapSession?.controller ?: return false
    if (effectiveReadOnly || active || map.titleField != null) return false
    val node = map.selected ?: return false
    if (command) return false
    when (input) {
        "\t" -> map.commitAndAdd(MapController.HandleKind.CHILD)
        "\r", "\n" -> map.commitAndAdd(MapController.HandleKind.SIBLING)
        " " -> map.editTitle(node)
        "\b", "\u007F", UIKeyInputDelete -> map.deleteSelected()
        else -> return false
    }
    return true
}
