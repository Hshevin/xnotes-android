package com.xnotes.iosapp.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.uikit.LocalUIViewController
import com.xnotes.iosapp.Workspaces
import com.xnotes.iosapp.text
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.HomeSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.iosapp.ui.theme.uiShape
import com.xnotes.storage.ios.AddResult
import com.xnotes.storage.ios.IosWorkspace
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch

/** Switching rebuilds every window, so the change cannot belong to the window that asked for it. */
private val changes = MainScope()
private var toldRestoreFailed = false

private val IosWorkspace.shown get() = if (builtIn) text("on_this_ipad") else name

/** What the top of the work folder is called wherever a place is named. */
internal val topFolderName get() = Workspaces.current.let { if (it.builtIn) text("app_name") else it.name }

/** The folder all of Home is about, and the menu that changes it. */
@Composable
internal fun WorkFolder(state: HomeState, modifier: Modifier) {
    val p = LocalHome.current
    val controller = LocalUIViewController.current
    val picker = remember { FilePicker() }
    var open by remember { mutableStateOf(false) }
    var forgetting by remember { mutableStateOf<IosWorkspace?>(null) }
    LaunchedEffect(state) {
        if (Workspaces.restoreFailed && !toldRestoreFailed) { toldRestoreFailed = true; state.say(text("work_folder_restore_failed")) }
    }
    fun switch(to: IosWorkspace) { changes.launch { if (!Workspaces.switch(to.id)) state.say(fmt("work_folder_unavailable", to.shown)) } }
    val current = Workspaces.current
    Box(modifier) {
        Row(
            Modifier.heightIn(min = MinTouchTarget).clip(uiShape(HomeSize.rowCorner))
                .clickable(role = Role.DropdownList, onClickLabel = text("work_folder")) { open = true }.semantics { heading() },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Label(topFolderName, p.text, TextSize.heading, Modifier.weight(1f, fill = false), FontWeight.SemiBold)
            Spacer(Modifier.width(Space.s6))
            Icon(XnotesIcons.chevronDown, p.textDim, HomeSize.navIcon / 2)
        }
        if (open) HomeMenu({ open = false }) {
            Label(text("work_folder"), p.textDim, TextSize.label, Modifier.padding(horizontal = Space.s20, vertical = Space.s8), FontWeight.Medium)
            Workspaces.all().forEach { folder ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        MenuRow(folder.shown, if (folder.builtIn) XnotesIcons.home else XnotesIcons.folder, chosen = folder.id == current.id) {
                            open = false
                            if (folder.id != current.id) switch(folder)
                        }
                    }
                    if (!folder.builtIn) HomeIconButton(XnotesIcons.close, fmt("work_folder_forget", folder.name), p.textDim) { open = false; forgetting = folder }
                }
            }
            Box(Modifier.padding(vertical = Space.s4).fillMaxWidth().height(HomeSize.hairline).background(p.border))
            MenuRow(text("work_folder_add"), XnotesIcons.newFolder) {
                open = false
                picker.pickFolder(controller) { url ->
                    changes.launch {
                        when (Workspaces.add(url)) {
                            AddResult.ADDED -> switch(Workspaces.all().last())
                            AddResult.ALREADY -> state.say(text("work_folder_already"))
                            AddResult.UNAVAILABLE -> state.say(text("work_folder_pick_failed"))
                            AddResult.NOT_WRITABLE -> state.say(text("work_folder_read_only"))
                            AddResult.OVERLAPS -> state.say(text("work_folder_overlaps"))
                        }
                    }
                }
            }
        }
    }
    forgetting?.let { folder ->
        ConfirmDialog(fmt("work_folder_forget_title", folder.name), text("work_folder_forget_body"), text("remove"), onConfirm = {
            forgetting = null
            changes.launch { if (!Workspaces.forget(folder.id)) state.say(text("work_folder_forget_failed")) }
        }) { forgetting = null }
    }
}
