@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.xnotes.iosapp

import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import com.xnotes.core.util.DocumentKind
import com.xnotes.core.util.SplitDividerDrag
import com.xnotes.iosapp.home.HomeMenu
import com.xnotes.iosapp.home.MenuRow
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.*
import kotlinx.cinterop.ObjCAction
import platform.Foundation.NSSelectorFromString
import platform.UIKit.*
import platform.darwin.NSObject

internal val LocalWorkspace = staticCompositionLocalOf<WindowWorkspace?> { null }

/** The recognition result must match all contacts, including fingers arriving between event batches. */
internal class TapContacts {
    private var largest = 0
    private var mixed = false
    fun joined(previous: Int, direct: Boolean, occupied: Boolean) {
        if (previous == 0) {
            largest = 0
            mixed = occupied
        }
        largest = maxOf(largest, previous + 1)
        mixed = mixed || !direct
    }
    fun consumed() { mixed = true }
    fun accepts(count: Int) = !mixed && largest == count
}

/** Observe UIKit touches too. Reject them here so scrolling, Pencil and text retain the original event. */
internal class PaneTouches(private val editor: InkEditor) : NSObject(), UIGestureRecognizerDelegateProtocol {
    private val taps = (2..4).associateWith { count ->
        UITapGestureRecognizer(this, NSSelectorFromString("tapped:")).apply {
            numberOfTouchesRequired = count.toULong()
            cancelsTouchesInView = false
            delaysTouchesBegan = false
            delaysTouchesEnded = false
            allowedTouchTypes = fingerTypes
        }
    }
    var onTouch: () -> Unit = {}
    private val contacts = TapContacts()
    private val down = mutableSetOf<UITouch>()

    @ObjCAction fun tapped(sender: UITapGestureRecognizer) {
        val count = sender.numberOfTouchesRequired.toInt()
        if (sender.state == UIGestureRecognizerStateEnded && contacts.accepts(count)) editor.fingerTap(count)
    }

    fun observe(view: UIView) {
        for (tap in taps.values) {
            tap.delegate = this
            view.addGestureRecognizer(tap)
        }
        for ((n, tap) in taps) for ((larger, other) in taps) {
            if (larger > n) tap.requireGestureRecognizerToFail(other)
        }
        val observer = UITapGestureRecognizer(target = null, action = null)
        observer.delegate = this
        observer.cancelsTouchesInView = false
        view.addGestureRecognizer(observer)
    }
    fun hasPriorFinger(added: List<UITouch>) = down.any { it.type == UITouchTypeDirect && it !in added }
    fun rulerStarted() = contacts.consumed()
    fun close() { down.clear(); onTouch = {} }

    fun deferTo(vararg navigation: UIGestureRecognizer?) {
        for (tap in taps.values) for (other in navigation) if (other != null) tap.requireGestureRecognizerToFail(other)
    }

    override fun gestureRecognizer(gestureRecognizer: UIGestureRecognizer, shouldReceiveTouch: UITouch): Boolean {
        val count = taps.entries.firstOrNull { it.value == gestureRecognizer }?.key
        if (count != null) {
            val action = AppPreferences.tap(count)
            return when (action) {
                FingerAction.NONE -> false
                FingerAction.TABS -> AppPreferences.tabsEnabled
                else -> !editor.effectiveReadOnly
            }
        }
        down.removeAll { it == shouldReceiveTouch || it.phase == UITouchPhase.UITouchPhaseEnded || it.phase == UITouchPhase.UITouchPhaseCancelled }
        contacts.joined(down.size, shouldReceiveTouch.type == UITouchTypeDirect, editor.active)
        down.add(shouldReceiveTouch)
        onTouch()
        editor.onFocus?.invoke()
        return false
    }
}

@Composable
internal fun WorkspaceToolbar(window: WindowWorkspace, pane: WindowPane, titleStyle: TextStyle, dark: Boolean) {
    val editor = pane.editor
    val palette = ToolbarPalette.forTheme(dark)
    if (editor == null) {
        if (window.split) Row(Modifier.fillMaxWidth().height(MinTouchTarget), verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.weight(1f))
            SplitControls(window, pane, palette)
            PanelIconAction(text("close_pane"), XnotesIcons.close, window.canResize, palette) {
                window.panes.firstOrNull { it !== pane }?.let(window::keep)
            }
        }
        return
    }
    if (editor.readingMode || window.hideTools) return
    BoxWithConstraints(Modifier.fillMaxWidth().background(palette.menu).drawBehind {
        val line = MenuSize.hairline.toPx()
        drawRect(palette.border, Offset(0f, size.height - line), Size(size.width, line))
    }) {
        val compact = maxWidth < MinTouchTarget * 14
        key(editor) {
            val name = editor.fileName
            val positions = if (window.singleBar || !window.split && window.showTabs) window.tabs.toolbar else null
            TabToolbar(positions, palette) {
                EditorToolbar(
                    filename = if (window.showTabs || compact) "" else if (AppPreferences.showExtensions) name else DocumentKind.stripSuffix(name),
                    editor = editor,
                    dark = dark,
                    titleStyle = titleStyle,
                    backToMap = if (pane.returnTo != null) ({ window.backToMap(pane) }) else null,
                    trailing = {
                        if (window.trayHost === editor) AddToTray(window, palette)
                        SplitControls(window, pane, palette)
                    },
                ) { if (!window.busy) editor.save(back = true) }
            }
        }
    }
}

@Composable
private fun SplitControls(window: WindowWorkspace, pane: WindowPane, palette: ToolbarPalette) {
    var open by remember { mutableStateOf(false) }
    Box {
        PanelIconAction(text("split_workspace"), XnotesIcons.split, window.canResize, palette) { open = true }
        if (open) HomeMenu({ open = false }) {
            if (!window.split) {
                MenuRow(text("open_beside"), XnotesIcons.split) { open = false; window.openSide() }
                MenuRow(text("second_view"), XnotesIcons.pages) { open = false; window.duplicateView(pane) }
            } else {
                MenuRow(text(if (window.stacked) "side_by_side" else "stack_panes"), XnotesIcons.split) {
                    open = false
                    window.rotate()
                }
                MenuRow(text("swap_panes")) { open = false; window.swap() }
                MenuRow(text("end_split"), XnotesIcons.close) { open = false; window.keep(pane) }
            }
            if (AppPreferences.tabsEnabled) {
                MenuRow(text(if (window.tabs.hidden) "show_tabs" else "hide_tabs")) {
                    open = false
                    if (window.canResize) window.tabs.toggleHidden()
                }
            }
        }
    }
}

/** Both orientations use the same keyed children so swapping sides doesn't rebuild drawing surfaces. */
@Composable
internal fun PaneLayout(window: WindowWorkspace, palette: ToolbarPalette, content: @Composable (WindowPane) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val split = window.split
        val vertical = window.stacked
        val length = if (vertical) maxHeight else maxWidth
        val pixels = if (vertical) constraints.maxHeight else constraints.maxWidth
        val boundary = length * window.ratio
        val hair = Space.s2
        window.panes.forEachIndexed { index, pane ->
            key(pane) {
                val end = index == 1
                val start = if (end) boundary + hair / 2 else Space.s2 * 0
                val size = if (end) length - start else boundary - hair / 2
                val frame = when {
                    !split -> Modifier.fillMaxSize()
                    vertical -> Modifier.offset(y = start).height(size.coerceAtLeast(hair)).fillMaxWidth()
                    else -> Modifier.offset(x = start).width(size.coerceAtLeast(hair)).fillMaxHeight()
                }
                Box(frame.clipToBounds().pointerInput(pane) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        window.focus(pane)
                    }
                }) {
                    content(pane)
                    if (split && window.focused === pane) {
                        Spacer(Modifier.fillMaxWidth().height(hair).background(palette.text))
                    }
                }
            }
        }
        if (split) {
            val line = if (vertical) Modifier.offset(y = boundary - hair / 2).fillMaxWidth().height(hair)
                else Modifier.offset(x = boundary - hair / 2).fillMaxHeight().width(hair)
            Spacer(line.background(palette.secondary))
            val handle = if (vertical) Modifier.align(Alignment.TopCenter).offset(y = boundary - MinTouchTarget / 2)
                else Modifier.align(Alignment.CenterStart).offset(x = boundary - MinTouchTarget / 2)
            Box(handle.size(MinTouchTarget).semantics {
                contentDescription = text("resize_panes")
                setProgress { if (!window.canResize) return@setProgress false; window.ratio = it.coerceIn(0.18f, 0.82f); window.saveRatio(); true }
                progressBarRangeInfo = ProgressBarRangeInfo(window.ratio, 0.18f..0.82f)
            }.pointerInput(vertical, pixels) {
                var initial = window.ratio
                var drag = SplitDividerDrag(initial)
                detectDragGestures(
                    onDragStart = { initial = window.ratio; drag = SplitDividerDrag(initial) },
                    onDragCancel = { window.ratio = initial },
                    onDragEnd = { window.saveRatio() },
                ) { change, delta ->
                    change.consume()
                    if (!window.canResize) return@detectDragGestures
                    window.ratio = drag.move((if (vertical) delta.y else delta.x) / pixels.coerceAtLeast(1))
                }
            }, contentAlignment = Alignment.Center) {
                val grip = if (vertical) Modifier.size(MinTouchTarget, Space.s8) else Modifier.size(Space.s8, MinTouchTarget)
                Spacer(grip.background(palette.text, androidx.compose.foundation.shape.CircleShape))
            }
        }
    }
}
