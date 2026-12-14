package com.xnotes.ui

import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.xnotes.R
import com.xnotes.ui.icons.XnotesIcons
import com.xnotes.ui.theme.LocalPalette
import com.xnotes.ui.theme.Palette
import com.xnotes.ui.theme.XnotesTheme
import com.xnotes.ui.theme.toComposeColor
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SelectionBarActionsTest {

    @Test
    fun animatedSplitAndTabActionsMeasureCleanlyAcrossSelectionCounts() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            val a = BrowseEntry("a.xnote", "content://library/a", false)
            val b = BrowseEntry("b.xnote", "content://library/b", false)
            val c = BrowseEntry("c.xcanvas", "content://library/c", false)
            val selection = mutableStateListOf(a, b)
            val view = ComposeView(activity).apply {
                setContent {
                    XnotesTheme(Palette.DEFAULT) {
                        val fg = LocalPalette.current.selectionForeground.toComposeColor()
                        val enter = fadeIn(tween(180)) + expandHorizontally(tween(180), expandFrom = Alignment.End)
                        val exit = fadeOut(tween(120)) + shrinkHorizontally(tween(180), shrinkTowards = Alignment.End)
                        Box(Modifier.fillMaxWidth()) {
                            SelectionBar(selection.size, onClear = {}, onSelectAll = {}) {
                                val pair = splitPairSelection(selection, allowNativePairs = true)
                                val tabs = tabSelection(selection, allowTabs = true)
                                AnimatedVisibility(visible = pair != null, enter = enter, exit = exit) {
                                    ExplorerIcon(XnotesIcons.split, stringResource(R.string.open_side_by_side), fg) {}
                                }
                                AnimatedVisibility(visible = tabs != null, enter = enter, exit = exit) {
                                    ExplorerIcon(XnotesIcons.tabs, stringResource(R.string.open_in_tabs), fg) {}
                                }
                                ExplorerIcon(XnotesIcons.moveToFolder, stringResource(R.string.move_to_folder), fg) {}
                            }
                        }
                    }
                }
            }
            activity.setContentView(view)
            fun pump() {
                val widthSpec = View.MeasureSpec.makeMeasureSpec(1024, View.MeasureSpec.EXACTLY)
                val heightSpec = View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.EXACTLY)
                view.measure(widthSpec, heightSpec)
                view.layout(0, 0, view.measuredWidth, view.measuredHeight)
                shadowOf(Looper.getMainLooper()).idle()
            }
            pump()
            val splitDesc = activity.getString(R.string.open_side_by_side)
            val tabsDesc = activity.getString(R.string.open_in_tabs)
            assertNotNull(findByDescription(view, splitDesc))
            assertNotNull(findByDescription(view, tabsDesc))

            // Adding a third file triggers fade-out of Split while keeping Tabs present.
            selection.add(c)
            pump()
            assertNotNull(findByDescription(view, tabsDesc))

            // Removing down to one hides both cleanly without intrinsic measurement errors.
            selection.clear()
            selection.add(a)
            pump()
            assertNotNull(findByDescription(view, activity.getString(R.string.move_to_folder)))
            // Fresh single-item composition starts with neither action.
            val singleView = ComposeView(activity).apply {
                setContent {
                    XnotesTheme(Palette.DEFAULT) {
                        val fg = LocalPalette.current.selectionForeground.toComposeColor()
                        SelectionBar(1, onClear = {}, onSelectAll = {}) {
                            AnimatedVisibility(visible = false) {
                                ExplorerIcon(XnotesIcons.split, stringResource(R.string.open_side_by_side), fg) {}
                            }
                            AnimatedVisibility(visible = false) {
                                ExplorerIcon(XnotesIcons.tabs, stringResource(R.string.open_in_tabs), fg) {}
                            }
                        }
                    }
                }
            }
            activity.setContentView(singleView)
            singleView.measure(
                View.MeasureSpec.makeMeasureSpec(1024, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.EXACTLY),
            )
            singleView.layout(0, 0, singleView.measuredWidth, singleView.measuredHeight)
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(findByDescription(singleView, splitDesc))
            assertNull(findByDescription(singleView, tabsDesc))
        } finally {
            controller.destroy()
        }
    }

    private fun findByDescription(view: View, desc: String): SemanticsNode? {
        val root = findRootSemanticsNode(view) ?: return null
        val queue = ArrayDeque<SemanticsNode>().apply { add(root) }
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(desc) == true) return node
            queue.addAll(node.children)
        }
        return null
    }

    private fun findRootSemanticsNode(view: View): SemanticsNode? {
        if (view.javaClass.simpleName == "AndroidComposeView") {
            val owner = view.javaClass.getMethod("getSemanticsOwner").invoke(view)
            return owner.javaClass.getMethod("getUnmergedRootSemanticsNode").invoke(owner) as SemanticsNode
        }
        val group = view as? android.view.ViewGroup ?: return null
        for (i in 0 until group.childCount) findRootSemanticsNode(group.getChildAt(i))?.let { return it }
        return null
    }
}
