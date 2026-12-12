@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.xnotes.iosapp

import com.xnotes.core.geometry.*
import com.xnotes.core.infinite.InfiniteDocument
import com.xnotes.core.model.*
import com.xnotes.core.shapes.ShapeKind
import com.xnotes.core.text.*
import com.xnotes.core.pal.FontFace
import com.xnotes.edit.FlowFormat
import com.xnotes.core.tools.Tool
import com.xnotes.format.*
import com.xnotes.kio.*
import com.xnotes.platform.ios.*
import com.xnotes.storage.lite.*
import kotlinx.cinterop.useContents
import platform.Foundation.NSMakeRange
import kotlin.test.*

class TextKeyboardTest {
    private val space = object : InkSpace {
        override val zoom = 1.0
        override val origin = Pt.ZERO
        override fun paper(page: Int): Rect? = null
        override fun night(page: Int) = false
        override fun hasPage(page: Int) = page == 0
        override fun writable(page: Int) = true
        override fun pageAt(content: Pt) = 0
        override fun toPage(page: Int, content: Pt) = content
        override fun fromPage(page: Int, local: Pt) = local
    }

    private fun runEditor(canvas: Boolean = false, test: (InkEditor, TextSurface, () -> LiteSession) -> Unit) {
        val root = KFiles.tempDirectory() / "text-input-${Uuids.random()}"
        val fs = KFiles.system
        val docs = root / "Documents"; fs.createDirectories(docs)
        try {
            val path = docs / if (canvas) "box.xcanvas" else "flow.xnote"
            fs.write(path) {
                if (canvas) CanvasCodec(CgImageCodec, CgTextMeasurer).write(InfiniteDocument(), this)
                else DocumentCodec(CgImageCodec, CgTextMeasurer).write(Document(mutableListOf(Page(1000.0, 1200.0))), this)
            }
            val store = LiteStore(fs, docs, root / "Private", CgImageCodec, CgTextMeasurer)
            fun open() = assertIs<LiteOpen.Opened>(store.open(path)).session
            val editor = InkEditor(open(), SaveWorker.Inline) {}
            val images = editor.session.note?.let { PageImages(it, false) }
            val surface = TextSurface(editor, space, images) { false }
            try {
                editor.invalidate = { images?.invalidateFlow() }
                editor.select(Tool.TEXT); surface.configure()
                assertTrue(surface.start(Pt(98.0, 98.0), true))
                test(editor, surface, ::open)
            } finally { surface.close(); images?.close(); editor.releaseOwner() }
        } finally { fs.deleteRecursively(root) }
    }

    @Test fun markedRangeDoesNotSaveUnchosenPinyinOrLoseFormatting() = runEditor { editor, surface, open ->
        val keyboard = surface.view
        keyboard.insertText("a😀")
        keyboard.deleteBackward()
        surface.format("bold")
        keyboard.setMarkedText("zhong", NSMakeRange(5u, 0u))
        assertEquals(InkEditor.Replacement.WAIT, editor.prepareReplacement())
        assertEquals("zhong", keyboard.textInRange(assertNotNull(keyboard.markedTextRange())))
        editor.save(background = true)
        open().use { assertEquals("a", it.note!!.flow.plainText()) }
        assertEquals("azhong", editor.session.note!!.flow.plainText())
        keyboard.insertText("中")
        val flow = editor.session.note!!.flow
        assertEquals("a中", flow.plainText()); assertTrue(flow.paragraphs.first().runs.last().style.bold)
        assertNull(keyboard.markedTextRange()); editor.replay(true); assertEquals("a", flow.plainText())
        editor.replay(false); assertEquals("a中", flow.plainText())
        val caret = keyboard.caretRectForPosition(keyboard.endOfDocument())
        assertTrue(caret.useContents { size.height > 0 && size.width > 0 })
        keyboard.selectAll(null); surface.format("italic"); surface.format("list")
        assertTrue(flow.paragraphs.first().runs.all { it.style.italic }); assertEquals(ListKind.BULLET, flow.paragraphs.first().list)
        keyboard.replaceRange(assertNotNull(keyboard.selectedTextRange()), "one\ntwo")
        editor.save(); open().use { assertEquals("one\ntwo", it.note!!.flow.plainText()) }
    }

    @Test fun boxEditsJoinDocumentHistoryAndSurviveReopen() = runEditor(true) { editor, surface, open ->
        val keyboard = surface.view
        assertTrue(editor.session.canvas!!.items.isEmpty())
        keyboard.setMarkedText("ni", NSMakeRange(2u, 0u)); editor.save(background = true)
        open().use { assertTrue(it.canvas!!.items.isEmpty()) }
        keyboard.setMarkedText("", NSMakeRange(0u, 0u)); keyboard.unmarkText(); assertFalse(editor.canUndo)
        keyboard.insertText("Notes")
        val box = assertIs<ShapeItem>(editor.session.canvas!!.items.single())
        assertTrue(surface.start(box.labelFrame()!!.topLeft, true)); keyboard.insertText("My ")
        assertEquals("My Notes", box.label?.text)
        keyboard.setMarkedText("bi", NSMakeRange(2u, 0u)); assertEquals("My biNotes", box.label?.text)
        editor.save(); assertNull(editor.warning)
        open().use { assertEquals("My Notes", (it.canvas!!.items.single() as ShapeItem).label?.text) }
        keyboard.setMarkedText("笔", NSMakeRange(1u, 0u)); keyboard.unmarkText()
        editor.replay(true); assertEquals("My Notes", box.label?.text)
        editor.replay(false); assertEquals("My 笔Notes", box.label?.text)
        editor.save(); assertNull(editor.warning)
        val decoded = KFiles.system.read(editor.session.path) { CanvasCodec(CgImageCodec, CgTextMeasurer).read(this) }
        val restored = assertIs<ShapeItem>(decoded.items.single())
        assertEquals(box.label?.text, restored.label?.text); assertEquals(box.bounds(), restored.bounds())
        val oldRange = assertNotNull(keyboard.selectedTextRange())
        assertTrue(surface.start(Pt(2000.0, 2000.0), true)); keyboard.replaceRange(oldRange, "wrong box")
        assertEquals(1, editor.session.canvas!!.items.size); assertNull(keyboard.textInRange(oldRange))
        assertTrue(surface.start(box.labelFrame()!!.topLeft, true))
        keyboard.selectAll(null); keyboard.deleteBackward(); surface.finishEditing()
        assertTrue(editor.session.canvas!!.items.isEmpty())
        editor.replay(true); assertEquals("My 笔Notes", (editor.session.canvas!!.items.single() as ShapeItem).label?.text)
    }

    /** Android's canvas reads no rich boxes and drops them on its next save. */
    @Test fun canvasBoxesAreTheLabelledRectanglesAndroidReads() = runEditor(true) { editor, surface, open ->
        assertTrue(surface.start(Pt(200.0, 100.0), true, Pt(540.0, 210.0)))
        val box = assertIs<LabelText>(surface.target).item as ShapeItem
        surface.view.insertText("words")
        assertEquals(ShapeKind.RECTANGLE, box.shape); assertEquals(0, box.strokeRgba.a); assertNull(box.fillRgba)
        assertEquals(340.0, box.box.w); assertEquals(110.0, box.box.h)
        editor.save()
        open().use { assertEquals("words", assertIs<ShapeItem>(it.canvas!!.items.single()).label?.text) }
        surface.finishEditing()
        editor.replay(true); assertTrue(editor.session.canvas!!.items.isEmpty())
        editor.replay(false); assertEquals("words", assertIs<ShapeItem>(editor.session.canvas!!.items.single()).label?.text)
    }

    @Test fun pagedBoxesKeepRichTextAndUndoBlankRemoval() = runEditor { editor, surface, open ->
        val defaults = BoxDefaults(FontFace.SERIF, 19.0, Rgba(30, 40, 50),
            BoxStyle(Rgba(210, 220, 230, 76), black, 2.0, 5.0))
        val before = editor.tools.boxDefaults
        val at = Pt(200.0, 100.0)
        val page = 0
        fun LiteSession.items() = note!!.pages.single().items
        editor.select(Tool.TEXT_BOX); surface.configure()
        try {
            editor.tools.setBoxDefaults(defaults)
            assertTrue(surface.start(at, true))
            val fresh = assertIs<ItemText>(surface.target)
            assertSame(fresh.flow, fresh.item.flow)
            assertTrue(fresh.rich); assertFalse(fresh.page)
            assertTrue(fresh.item.autoWidth); assertEquals(at.x, fresh.item.pos.x)
            assertEquals(defaults.face, fresh.item.face); assertEquals(defaults.sizePt, fresh.item.pointSize)
            assertEquals(defaults.color, fresh.item.color); assertEquals(defaults.box, fresh.item.box)
            surface.finishEditing()
            assertTrue(editor.session.items().isEmpty())
            assertTrue(surface.start(at, true, at + Pt(340.0, 110.0)))
        } finally { editor.tools.setBoxDefaults(before) }
        val target = assertIs<ItemText>(surface.target)
        val box = target.item
        assertFalse(box.autoWidth); assertEquals(340.0, box.bounds().w)
        val keys = surface.view
        keys.insertText("ab"); keys.insertText("cd"); keys.insertText("ef")
        assertEquals("abcdef", box.text)
        editor.replay(true); assertTrue(editor.session.items().isEmpty())
        editor.replay(false); assertSame(box, editor.session.items().single()); assertEquals("abcdef", box.text)
        assertTrue(surface.start(box.pos, true)); assertSame(box, assertIs<ItemText>(surface.target).item)
        assertTrue(surface.editBox(box, page))
        val edit = assertIs<ItemText>(surface.target)
        val range = FlowRange(FlowPos(0, 1), FlowPos(0, 4))
        val color = Rgba(110, 120, 130)
        edit.committed(assertNotNull(FlowFormat(box.flow, range).setColor(color)))
        assertEquals(color, box.content.frozen.paragraphs.single().runs[1].style.color)
        keys.insertText("\nx^2")
        val formula = FlowRange(FlowPos(1, 0), FlowPos(1, 3))
        edit.committed(assertNotNull(FlowFormat(box.flow, formula).toggleMath()))
        assertEquals(2, box.flow.paragraphs.size)
        val pos = FlowPos(0, 3)
        val caret = assertNotNull(edit.caret(pos))
        assertEquals(pos, edit.hit(0, caret.rect.center))
        assertTrue(edit.rects(range).all { it.rect.intersects(box.bounds()) })
        assertTrue(edit.stepMath(-1))
        surface.selectionChanged()
        assertTrue(assertNotNull(edit.input.typingStyle).math)
        edit.input.selection = FlowRange.caret(formula.start)
        edit.input.typingStyle = null
        surface.selectionChanged()
        assertTrue(assertNotNull(edit.input.typingStyle).math)
        assertTrue(edit.stepMath(-1))
        surface.selectionChanged()
        assertNull(edit.input.typingStyle)
        assertEquals(-1, box.revealedMath(box.flow.paragraphs.last()))
        edit.input.selection = FlowRange.caret(FlowPos(1, 1))
        surface.selectionChanged()
        assertEquals(0, box.revealedMath(box.flow.paragraphs.last()))
        surface.finishEditing()
        assertEquals(-1, box.revealedMath(box.flow.paragraphs.last()))
        editor.save(); assertNull(editor.warning)
        open().use { session ->
            val restored = assertIs<TextItem>(session.items().single())
            assertEquals("abcdef\nx^2", restored.text)
            assertEquals(defaults.box, restored.box); assertEquals(defaults.face, restored.face)
            assertEquals(defaults.color, restored.color); assertEquals(defaults.sizePt, restored.pointSize)
            assertEquals(color, restored.flow.paragraphs.first().runs[1].style.color)
            assertTrue(restored.flow.paragraphs.last().runs.single().style.math)
        }
        assertTrue(surface.editBox(box, page))
        keys.selectAll(null); keys.deleteBackward()
        assertSame(box, editor.session.items().single())
        surface.finishEditing()
        assertTrue(editor.session.items().isEmpty())
        editor.replay(true); assertSame(box, editor.session.items().single())
        assertEquals("abcdef\nx^2", box.text); assertTrue(box.flow.paragraphs.last().runs.single().style.math)
        editor.replay(false); assertTrue(editor.session.items().isEmpty())
    }

    private fun TextSurface.edit(item: CanvasItem, page: Int?) = if (item is TextItem) editBox(item, page) else editLabel(item as Labelled, page)

    @Test fun lockedDetachedAndReadOnlyBoxesRejectInput() {
        for (canvas in listOf(false, true)) runEditor(canvas) { editor, surface, open ->
            val page = if (canvas) null else 0
            val layers = editor.panels.layers
            editor.select(Tool.TEXT_BOX); surface.configure()
            val pos = Pt(300.0, 180.0)
            assertTrue(surface.start(pos, true))
            surface.view.insertText("ok")
            val item = assertIs<ObjectText>(surface.target).item
            item.locked = true
            surface.view.insertText("no")
            assertFalse(surface.edit(item, page)); assertFalse(surface.start(pos, true))
            item.locked = false
            layers.update(layers.activeId) { it.copy(locked = true) }
            assertFalse(surface.start(Pt(700.0, 500.0), true)); surface.view.insertText("no")
            layers.update(layers.activeId) { it.copy(locked = false) }
            editor.replacing = true
            assertFalse(surface.start(pos, true)); assertFalse(surface.edit(item, page))
            surface.view.insertText("no")
            editor.replacing = false
            assertFalse(surface.edit(item.deepCopy(CgTextMeasurer), page))
            assertEquals("ok", (item as? TextItem)?.text ?: (item as Labelled).label?.text)
            editor.save()
            val reader = InkEditor(open(), SaveWorker.Inline, readOnly = true) {}
            val readSurface = TextSurface(reader, space) { false }
            try {
                val restored = (reader.session.canvas?.items ?: reader.session.note!!.pages.single().items).single()
                readSurface.configure()
                assertFalse(readSurface.edit(restored, page))
                assertFalse(readSurface.start(pos, true))
                assertNull(readSurface.target)
            } finally { readSurface.close(); reader.releaseOwner() }
        }
    }

    @Test fun boxCommandsAndEmptyDraftLeaveNoUndoBehind() {
        runEditor { editor, surface, _ ->
            editor.select(Tool.TEXT_BOX); surface.configure()
            val previous = editor.history.nextUndo
            assertTrue(surface.start(Pt(300.0, 150.0), true))
            val box = assertIs<ItemText>(surface.target).item
            val keys = surface.view
            keys.insertText("/h2")
            assertEquals("h2", surface.commands.slash?.armed?.id)
            keys.insertText("\n")
            keys.insertText("Heading"); keys.insertText("\n"); keys.insertText("body")
            assertEquals("Heading\nbody", box.text)
            assertTrue(box.flow.paragraphs.first().runs.single().style.bold)
            assertFalse(box.flow.paragraphs.last().runs.single().style.bold)
            surface.format("italic")
            keys.insertText("i"); keys.insertText("t")
            assertTrue(box.flow.paragraphs.last().runs.last().style.italic)
            editor.replay(true)
            assertEquals("Heading\nbody", box.text)
            editor.replay(false)
            assertEquals("Heading\nbodyit", box.text)
            keys.insertText("\n/table")
            assertNull(surface.commands.slash)
            keys.selectAll(null); keys.deleteBackward()
            surface.finishEditing()
            assertTrue(editor.session.note!!.pages.single().items.isEmpty())
            assertSame(previous, editor.history.nextUndo)
            assertEquals(previous != null, editor.canUndo); assertFalse(editor.canRedo)
        }
    }

    @Test fun undoOfRemovingABoxKeepsItsOriginalStackOrder() = runEditor { editor, surface, _ ->
        val sheet = editor.session.note!!.pages.single()
        val box = TextItem(Pt.ZERO, text = "old", measurer = CgTextMeasurer)
        val over = ShapeItem(ShapeKind.ELLIPSE, Pt.ZERO, Pt(100.0, 120.0), black)
        sheet.items.addAll(listOf(box, over))
        assertTrue(surface.editBox(box, 0))
        surface.view.selectAll(null); surface.view.deleteBackward(); surface.finishEditing()
        assertSame(over, sheet.items.single())
        editor.replay(true)
        assertSame(box, sheet.items.first()); assertEquals("old", box.text)
        assertSame(over, sheet.items.last())
    }

    @Test fun boxHeightMovesGluedConnectorAndUndoRestoresBoth() = runEditor { editor, surface, _ ->
        editor.select(Tool.TEXT_BOX); surface.configure()
        assertTrue(surface.start(Pt(300.0, 150.0), true))
        surface.view.insertText("A")
        val box = assertIs<ItemText>(surface.target).item
        val port = Glue.points(box).indices.maxBy { Glue.points(box)[it].at.y }
        val old = Glue.points(box)[port].at
        val line = ConnectorItem(Routing.STRAIGHT, ConnectorEnd(old, box, port), ConnectorEnd(Pt.ZERO), black)
        editor.session.note!!.pages.single().items.add(line)
        assertTrue(surface.editBox(box, 0))
        surface.view.insertText("\nB")
        val moved = line.start.at
        assertTrue(moved.y > old.y); assertEquals(Glue.points(box)[port].at, moved)
        editor.replay(true); assertEquals(old, line.start.at); assertEquals("A", box.text)
        editor.replay(false); assertEquals(moved, line.start.at); assertEquals("A\nB", box.text)
    }

    @Test fun rotatedLegacyLabelsAndConnectorKeepTheirOwner() = runEditor(true) { editor, surface, open ->
        val canvas = editor.session.canvas!!
        val legacy = ShapeItem(ShapeKind.RECTANGLE, Pt(10.0, 80.0), Pt(310.0, 170.0), black.withAlpha(0), 0.0, rotation = 0.7)
        legacy.label = ShapeLabel("legacy", TextStyle(black, 14.0, FontFace.MONO), CgTextMeasurer)
        canvas.add(legacy)
        assertTrue(surface.start(legacy.box.center, true))
        val label = assertIs<LabelText>(surface.target)
        assertSame(legacy, label.item); assertFalse(label.rich); assertFalse(label.page)
        val pos = FlowPos(0, 3)
        val caret = assertNotNull(label.caret(pos))
        assertEquals(legacy.rotation, caret.turn); assertEquals(pos, label.hit(0, caret.rect.center))
        assertTrue(label.rects(FlowRange(FlowPos.START, label.flow.endPos())).all { it.turn == legacy.rotation })
        val keys = surface.view
        keys.selectAll(null); keys.insertText("new")
        editor.save(); open().use { assertEquals("new", assertIs<ShapeItem>(it.canvas!!.items.single()).label?.text) }
        keys.selectAll(null); keys.deleteBackward(); surface.finishEditing()
        assertTrue(canvas.items.isEmpty(), "a box of words goes with its words")
        editor.replay(true); assertSame(legacy, canvas.items.single()); assertEquals("new", legacy.label?.text)
        val ellipse = ShapeItem(ShapeKind.ELLIPSE, Pt.ZERO, Pt(200.0, 300.0), black)
        val line = ConnectorItem(Routing.STRAIGHT, ConnectorEnd(Pt.ZERO), ConnectorEnd(Pt(400.0, 200.0)), black)
        for (owner in listOf<Labelled>(ellipse, line)) {
            canvas.add(owner)
            assertTrue(surface.editLabel(owner, null))
            keys.insertText("/h2")
            assertNull(surface.commands.slash)
            assertEquals("/h2", owner.label?.text)
            surface.finishEditing()
            editor.replay(true); assertNull(owner.label); assertTrue(canvas.holds(owner))
            editor.replay(false); assertEquals("/h2", owner.label?.text)
        }
    }

    @Test fun allSlashCommandsCommitOnReturnAndUndoToTheTypedQuery() = runEditor { editor, surface, _ ->
        val keys = surface.view
        val commands = surface.commands
        val flow = assertIs<PageText>(surface.target).flow
        for (kind in SlashCommands.Kind.entries) {
            val entry = SlashCommands.entries().first { it.kind == kind }
            val arg = when (kind) {
                SlashCommands.Kind.COLOR -> " red"
                SlashCommands.Kind.SIZE -> " 15"
                SlashCommands.Kind.MATH -> " x^2"
                SlashCommands.Kind.CODE -> " plain"
                SlashCommands.Kind.TABLE -> " 2x3"
                else -> ""
            }
            val query = "/" + entry.id + arg
            keys.insertText(query)
            assertSame(entry, commands.slash?.armed, query)
            keys.insertText("\n")
            assertFalse(flow.plainText().contains(query), query)
            val para = flow.paragraphs.first()
            when (kind) {
                SlashCommands.Kind.HEADING -> assertEquals(entry.level, para.headingLevel)
                SlashCommands.Kind.BODY -> assertEquals(0, para.headingLevel)
                SlashCommands.Kind.BULLET -> assertEquals(ListKind.BULLET, para.list)
                SlashCommands.Kind.ORDERED -> assertEquals(ListKind.ORDERED, para.list)
                SlashCommands.Kind.TODO -> assertEquals(ListKind.CHECK, para.list)
                SlashCommands.Kind.QUOTE -> assertNotNull(para.quote)
                SlashCommands.Kind.CALLOUT -> assertEquals(entry.id, para.quote?.kind?.id)
                SlashCommands.Kind.CODE -> assertEquals("", para.codeLang)
                SlashCommands.Kind.TABLE -> assertEquals(6, flow.paragraphs.count { it.table != null })
                SlashCommands.Kind.PAGE_BREAK -> assertTrue(flow.paragraphs[1].breakBefore)
                SlashCommands.Kind.SIZE -> assertEquals(15.0, surface.target?.input?.typingStyle?.sizePt)
                SlashCommands.Kind.COLOR -> assertEquals(Rgba(255, 0, 0), surface.target?.input?.typingStyle?.color)
                SlashCommands.Kind.MATH -> assertTrue(para.runs.single().style.math)
                SlashCommands.Kind.DATE, SlashCommands.Kind.TIME -> assertTrue(flow.plainText().isNotBlank())
            }
            editor.replay(true)
            assertEquals(query, flow.plainText(), query)
            editor.replay(true)
            assertEquals("", flow.plainText())
        }
    }

    @Test fun bareSlashEscapingArrowSelectionDismissAndComposition() = runEditor { _, surface, _ ->
        val commands = surface.commands
        val keys = surface.view
        val flow = surface.target!!.flow
        keys.insertText("/")
        assertNull(assertNotNull(commands.slash).armed)
        assertTrue(commands.step(-1)); assertSame(SlashCommands.entries().last(), commands.slash?.armed)
        assertTrue(commands.step(1)); assertSame(SlashCommands.entries().first(), commands.slash?.armed)
        commands.dismiss()
        keys.insertText("h2")
        assertNull(commands.slash)
        keys.selectAll(null); keys.deleteBackward()
        keys.insertText("/"); keys.insertText("\n")
        assertEquals("/\n", flow.plainText())
        keys.insertText("/"); keys.insertText("/")
        assertEquals("/\n/", flow.plainText()); assertNull(commands.slash)
        keys.selectAll(null); keys.deleteBackward()
        keys.setMarkedText("/h2", NSMakeRange(3u, 0u))
        assertNull(commands.slash); assertFalse(commands.enter()); assertFalse(commands.step(1))
        keys.setMarkedText(":smi", NSMakeRange(4u, 0u))
        assertNull(commands.emoji); assertFalse(commands.pickEmoji(0))
        keys.insertText("中")
        assertEquals("中", flow.plainText())
        keys.insertText(" /color invalid")
        assertFalse(commands.run(assertNotNull(commands.slash?.armed)))
        assertEquals("中 /color invalid", flow.plainText())
    }

    @Test fun emojiCompletionAndClosedShortcodesAreIndependentUndoSteps() = runEditor { editor, surface, _ ->
        val commands = surface.commands
        val keys = surface.view
        val flow = surface.target!!.flow
        keys.insertText(":smi")
        val matches = assertNotNull(commands.emoji).matches
        assertTrue(commands.step(-1)); assertEquals(matches.lastIndex, commands.emoji?.armed)
        keys.insertText("\n")
        assertEquals(matches.last().second, flow.plainText())
        editor.replay(true); assertEquals(":smi", flow.plainText())
        keys.selectAll(null); keys.insertText(":smile:")
        assertEquals(EmojiShortcodes.emoji("smile"), flow.plainText())
        editor.replay(true); assertEquals(":smile:", flow.plainText())
        keys.selectAll(null); keys.insertText(":smile")
        commands.dismiss(); assertNull(commands.emoji)
        keys.insertText(":")
        assertEquals(EmojiShortcodes.emoji("smile"), flow.plainText())
    }
}
