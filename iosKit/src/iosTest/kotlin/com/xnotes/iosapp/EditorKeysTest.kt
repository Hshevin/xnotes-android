package com.xnotes.iosapp

import com.xnotes.core.model.Arrange
import com.xnotes.core.tools.Tool
import platform.UIKit.UIKeyInputEscape
import platform.UIKit.UIKeyInputLeftArrow
import platform.UIKit.UIKeyInputPageDown
import kotlin.test.*

class EditorKeysTest {
    private fun key(input: String, command: Boolean = false, shift: Boolean = false, canvas: Boolean = false) =
        EditorKey.of(input, command, shift, canvas = canvas)

    @Test fun commandKeysMatchAndroid() {
        assertEquals(EditorKey.Undo, key("z", command = true))
        assertEquals(EditorKey.Redo, key("Z", command = true, shift = true))
        assertEquals(EditorKey.Redo, key("y", command = true))
        assertEquals(EditorKey.Group(false), key("g", command = true, shift = true))
        assertEquals(EditorKey.Order(Arrange.FRONT), key("}", command = true, shift = true))
        assertEquals(EditorKey.Order(Arrange.BACKWARD), key("[", command = true))
        assertEquals(EditorKey.FitWidth, key("0", command = true))
        assertEquals(EditorKey.FitPage, key("0", command = true, canvas = true))
        assertNull(key("f", command = true, canvas = true))
        assertNull(key("t", command = true), "a plain ⌘T stays with the system")
    }

    @Test fun plainKeysPickToolsAndTurnPages() {
        assertEquals(EditorKey.Pick(Tool.HIGHLIGHTER), key("h"))
        assertEquals(EditorKey.Pick(Tool.ERASER), key("e"))
        assertNull(key("H", shift = true))
        assertNull(EditorKey.of("h", command = false, shift = false, alternate = true))
        assertEquals(EditorKey.Step(-1, 0, page = true), key(UIKeyInputLeftArrow!!))
        assertEquals(EditorKey.Step(-1, 0, page = false), key(UIKeyInputLeftArrow!!, canvas = true))
        assertEquals(EditorKey.Step(0, 1, page = true), key(UIKeyInputPageDown!!))
        assertEquals(EditorKey.Step(0, -1, page = true), key(" ", shift = true))
        assertNull(key(" ", canvas = true))
        assertEquals(EditorKey.Delete, key("\b"))
        assertEquals(EditorKey.Escape, key(UIKeyInputEscape!!))
    }
}
