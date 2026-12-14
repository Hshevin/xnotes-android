package com.xnotes.iosapp

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.uikit.LocalUIViewController
import androidx.compose.ui.viewinterop.UIKitInteropInteractionMode
import androidx.compose.ui.viewinterop.UIKitInteropProperties
import androidx.compose.ui.viewinterop.UIKitView
import androidx.compose.ui.window.ComposeUIViewController
import com.xnotes.core.tools.Tool
import com.xnotes.iosapp.home.HomeOpener
import com.xnotes.iosapp.home.HomeScreen
import com.xnotes.iosapp.home.library
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.iosapp.ui.theme.ToolbarPalette
import com.xnotes.settings.ToolbarLook
import com.xnotes.settings.ToolbarPosition
import com.xnotes.storage.lite.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import platform.Foundation.*
import platform.UIKit.UISceneDidActivateNotification
import platform.UIKit.UISceneDidEnterBackgroundNotification
import platform.UIKit.UIUserInterfaceStyle
import platform.UIKit.UIView
import platform.UIKit.UIViewController
import platform.UIKit.addInteraction
import platform.UIKit.removeInteraction

fun rootViewController(): UIViewController = rootViewController("default")

fun rootViewController(sceneId: String): UIViewController {
    com.xnotes.iosapp.math.installMath() // Before any note can be laid out or drawn.
    UserFonts.install()
    return ComposeUIViewController {
        LaunchedEffect(Unit) { Workspaces.initialize() }
        if (Workspaces.ready) key(Workspaces.current.root) { DocumentsHome(sceneId) }
    }
}

internal fun text(key: String) = NSBundle.mainBundle.localizedStringForKey(key, value = null, table = null)

internal val store get() = Workspaces.files.store

@Composable
private fun DocumentsHome(sceneId: String) {
    val dark = when (AppPreferences.appearance) { "dark" -> true; "light" -> false; else -> isSystemInDarkTheme() }
    val scope = rememberCoroutineScope()
    val window = remember(sceneId) { WindowWorkspace(sceneId, scope) }
    val urls = remember(sceneId) { kotlinx.coroutines.channels.Channel<NSURL>(kotlinx.coroutines.channels.Channel.UNLIMITED) }
    val controller = LocalUIViewController.current
    KeepScreenAwake(window, controller)
    // UIKit's own keyboard, menus and pickers follow the choice too. Unspecified hands it back to the system.
    LaunchedEffect(AppPreferences.appearance, controller) {
        controller.overrideUserInterfaceStyle = when (AppPreferences.appearance) {
            "dark" -> UIUserInterfaceStyle.UIUserInterfaceStyleDark
            "light" -> UIUserInterfaceStyle.UIUserInterfaceStyleLight
            else -> UIUserInterfaceStyle.UIUserInterfaceStyleUnspecified
        }
    }
    LaunchedEffect(sceneId) {
        val days = AppPreferences.trashDays
        if (days > 0) withContext(Dispatchers.Default) { runCatching { library.purgeExpired(days) } }
        window.restore()
        window.panes.forEach { it.home.revision++ }
    }
    LaunchedEffect(sceneId, AppPreferences.tabsEnabled) { window.syncTabs() }
    LaunchedEffect(sceneId) { for (url in urls) window.incoming(url) }
    DisposableEffect(window, controller) {
        Workspaces.attach(window)
        val drop = PdfDrop(window, scope)
        controller.view.addInteraction(drop.interaction)
        val unbind = SceneUrlOpener.bind(sceneId) { urls.trySend(it) }
        val center = NSNotificationCenter.defaultCenter
        val active = listOf(UISceneDidActivateNotification, platform.UIKit.UISceneWillEnterForegroundNotification).map { name ->
            center.addObserverForName(name, null, NSOperationQueue.mainQueue) {
                if (it?.`object` == controller.view.window?.windowScene) {
                    window.tray.resume()
                    window.panes.forEach { it.home.refresh() }
                }
            }
        }
        val changes = listOf(NSCurrentLocaleDidChangeNotification, NSSystemTimeZoneDidChangeNotification,
            platform.UIKit.UIApplicationSignificantTimeChangeNotification).map { name ->
            center.addObserverForName(name, null, NSOperationQueue.mainQueue) { window.tray.resume() }
        }
        val background = center.addObserverForName(UISceneDidEnterBackgroundNotification, null, NSOperationQueue.mainQueue) {
            if (it?.`object` == controller.view.window?.windowScene) {
                window.rememberPosition()
                window.panes.forEach { it.editor?.save(background = true) }
            }
        }
        onDispose {
            controller.view.removeInteraction(drop.interaction)
            unbind()
            urls.close()
            active.forEach { center.removeObserver(it) }
            center.removeObserver(background)
            changes.forEach { center.removeObserver(it) }
            Workspaces.detach(window)
            window.close()
        }
    }
    LaunchedEffect(ActiveDocuments.revision) {
        window.refreshDocuments()
    }
    LaunchedEffect(AppPreferences.reloadRevision) {
        if (AppPreferences.reloadRevision > 0) window.panes.forEach { it.editor?.tools?.reload() }
    }
    val palette = ToolbarPalette.forTheme(dark)
    SideEffect { com.xnotes.core.model.AudioLook.current = ToolbarPalette.audioLook(dark) }
    val nameStyle = TextStyle(color = palette.text, fontSize = TextSize.title)
    CompositionLocalProvider(
        com.xnotes.iosapp.home.LocalHome provides com.xnotes.iosapp.ui.theme.HomePalette.forTheme(dark),
        LocalWorkspace provides window,
    ) {
        TrayPreferences(window)
        // The status bar takes the colour of what lies under it, the foot that of the page's surroundings.
        val top = WindowInsets.safeDrawing.getTop(LocalDensity.current).toFloat()
        val head = if (window.showTabs || window.showTray) palette.strip else if (window.focused.editor != null && AppPreferences.toolbarLook.run { position == ToolbarPosition.TOP && !floating }) palette.menu else palette.desk
        BoxWithConstraints(Modifier.fillMaxSize().tabShortcuts(window).drawBehind {
            drawRect(palette.desk)
            drawRect(head, size = Size(size.width, top))
        }.windowInsetsPadding(WindowInsets.safeDrawing)) {
            val tabDrag = remember(window) { TabDragState() }
            Column(Modifier.fillMaxSize()) {
                window.importing?.let {
                    BasicText(text("import_title") + " · " + it, Modifier.padding(Space.s8), style = nameStyle, maxLines = 1)
                }
                if (window.showTabs) DocumentTabBar(window, palette, tabDrag, this@BoxWithConstraints.maxWidth)
                else if (window.showTray) {
                    Row(Modifier.fillMaxWidth().height(MinTouchTarget).background(palette.strip), horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically) {
                        TrayControls(window, palette, this@BoxWithConstraints.maxWidth - MinTouchTarget)
                    }
                }
                val perPane = window.split && !window.singleBar
                val look = AppPreferences.toolbarLook
                val sharedGlide = remember(window) { BarGlide() }
                val paneGlides = remember(window) { HashMap<Int, BarGlide>() }
                if (!perPane && window.focused.editor == null) SideEffect { sharedGlide.clear() }
                ToolbarAround(
                    if (perPane || window.focused.editor == null) ToolbarLook() else look, Modifier.weight(1f).fillMaxWidth(),
                    bar = {
                        if (!perPane) CompositionLocalProvider(LocalBarGlide provides sharedGlide) {
                            WorkspaceToolbar(window, window.focused, nameStyle, dark)
                        }
                    },
                ) {
                    Box(Modifier.onGloballyPositioned { tabDrag.panes = it.boundsInWindow() }) {
                        PaneLayout(window, palette) { pane ->
                            val editor = pane.editor
                            val slot = window.panes.indexOf(pane).coerceAtLeast(0)
                            val paneGlide = paneGlides.getOrPut(slot) { BarGlide() }
                            if (perPane && editor == null) SideEffect { paneGlide.clear() }
                            ToolbarAround(
                                if (perPane && editor != null) look else ToolbarLook(), Modifier.fillMaxSize(),
                                bar = {
                                    if (perPane) CompositionLocalProvider(LocalBarGlide provides paneGlide) {
                                        WorkspaceToolbar(window, pane, nameStyle, dark)
                                    }
                                },
                            ) {
                                Column {
                                    if (editor != null) key(editor) { Viewer(window, pane, editor, dark, nameStyle) }
                                    else HomeScreen(
                                        state = pane.home,
                                        dark = dark,
                                        opener = HomeOpener(
                                            open = { window.open(pane, it) },
                                            beside = if (window.split) null else ({ window.openBeside(pane, it) }),
                                            pair = if (window.split) null else ({ a, b -> window.openPair(pane, a, b) }),
                                            tabs = if (window.split || !AppPreferences.tabsEnabled) null else ({ window.openTabs(pane, it) }),
                                        ),
                                        restore = { window.open(pane, it.original, it) },
                                        created = { window.created(pane, it) },
                                    )
                                }
                            }
                        }
                        TabDragOverlay(window, palette, tabDrag)
                    }
                }
            }
            ColorTransferOverlay(window.colors)
            window.missing?.let { key(it) { MissingPdfDialog(window, it) } }
            EyedropperOverlay(palette)
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun ColumnScope.Viewer(
    window: WindowWorkspace,
    pane: WindowPane,
    model: InkEditor,
    dark: Boolean,
    nameStyle: TextStyle,
) {
    val palette = ToolbarPalette.forTheme(dark)
    val detailStyle = TextStyle(color = palette.secondary, fontSize = TextSize.bodyLarge)
    val activePage = remember(model) { model.pageIndex() }
    var renderFailed by remember(model) { mutableStateOf(false) }
    SideEffect { model.dark = dark }
    LaunchedEffect(model) { model.audio.checkLeftovers() }
    LaunchedEffect(model.notice, model.noticeAction) {
        if (model.notice != null) {
            delay(model.noticeDurationMs)
            model.notice = null
            model.noticeAction = null
        }
    }
    LaunchedEffect(model, model.revision, model.active, model.saving) {
        if (!model.readOnly && model.session.dirty && !model.active && !model.saving) {
            delay(3000)
            if (!model.active && !model.saving && model.session.dirty && model.warning == null) model.save()
        }
    }
    DocumentSearchBar(model, palette)
    model.warning?.let { message ->
        BasicText(message, Modifier.padding(horizontal = Space.s12), style = detailStyle)
        if (model.canLeaveProtected) Action("leave_protected", nameStyle, enabled = !model.active && !window.busy) { model.leaveProtected() }
    }
    model.notice?.let { msg ->
        Row(
            Modifier.fillMaxWidth().padding(horizontal = Space.s16, vertical = Space.s4),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.s12),
        ) {
            BasicText(msg, Modifier.weight(1f), style = detailStyle)
            model.noticeAction?.let { (label, run) ->
                Box(
                    Modifier.heightIn(min = MinTouchTarget)
                        .clickable(role = Role.Button) {
                            model.notice = null
                            model.noticeAction = null
                            run()
                        }
                        .padding(horizontal = Space.s12),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(label, style = nameStyle.copy(fontSize = TextSize.bodyLarge, fontWeight = FontWeight.Medium))
                }
            }
        }
    }
    if (renderFailed) {
        BasicText(text("render_failed"), Modifier.padding(Space.s24), style = detailStyle)
        return
    }
    Box(Modifier.weight(1f).fillMaxWidth()) {
        key(dark, model) {
            PanelHost(model, dark, nameStyle) {
                UIKitView(
                    factory = {
                        if (!model.tryAttachSurface()) UIView() else try {
                            if (model.session.canvas != null) {
                                CanvasView(
                                    editor = model,
                                    dark = dark,
                                    restoreMap = pane.restoreMap,
                                    onFollowMapSource = { _, ref, from -> window.followSource(pane, ref, from) },
                                ) { renderFailed = true }
                            } else PageStage(model, PagedView(model, dark, activePage) { renderFailed = true })
                        } catch (_: Exception) { model.releaseSurface(); renderFailed = true; UIView() }
                    },
                    modifier = Modifier.fillMaxSize().onGloballyPositioned {
                        val bounds = it.boundsInWindow()
                        if (model.dropBounds != bounds) window.colors.cancelPreview()
                        model.dropBounds = bounds
                    },
                    properties = UIKitInteropProperties(interactionMode = UIKitInteropInteractionMode.NonCooperative),
                    update = { view ->
                        model.readingMode; model.tool; model.zoomLocked; model.replacing
                        AppPreferences.minimap; AppPreferences.momentum; AppPreferences.zoomLockPan; AppPreferences.hidePageBorders; AppPreferences.minZoom; AppPreferences.maxZoom
                        model.view; model.autoScroll; model.ruler.visible
                        when (view) {
                            is CanvasView -> view.configure(model.finger)
                            is PageStage -> view.configure(model.finger)
                        }
                    },
                    onRelease = { view ->
                        when (view) {
                            is CanvasView -> { view.close(); model.releaseSurface() }
                            is PageStage -> { view.pages.close(); model.releaseSurface() }
                        }
                    },
                )
            }
            if (model.session.canvas != null) {
                var opening by remember(model) { mutableStateOf(true) }
                LaunchedEffect(model) {
                    withFrameNanos { }
                    withFrameNanos { }
                    opening = false
                }
                val paper = model.session.canvas?.background?.paperColor?.let { Color(it.r, it.g, it.b) }
                    ?: if (dark) Color.Black else Color.White
                androidx.compose.animation.AnimatedVisibility(opening, enter = EnterTransition.None, exit = fadeOut(tween(180))) {
                    Box(Modifier.fillMaxSize().background(paper))
                }
            }
        }
        ScreenshotActionBar(model, dark)
        EditorAiOverlay(model, dark, Modifier.align(Alignment.TopEnd))
        if (model.audio.recoveryOpen) RecordingRecoveryDialog(model, palette) { model.audio.recoveryOpen = false }
        ReadingIslandsOverlay(
            filename = model.fileName.substringBeforeLast('.'),
            editor = model,
            dark = dark,
            titleStyle = nameStyle,
            backToMap = if (pane.returnTo != null) ({ window.backToMap(pane) }) else null,
            back = { window.goHome(pane) },
        )
    }
    if (!model.effectiveReadOnly && (model.tool == Tool.TEXT || model.tool == Tool.TEXT_BOX && model.textSurface?.look != null)) model.textSurface?.let { FormatBar(it, palette) }
}

@Composable
internal fun Action(label: String, style: TextStyle, chosen: Boolean? = null, enabled: Boolean = true, onPress: () -> Unit) {
    val inverse = if (style.color == Color.Black) Color.White else Color.Black
    Box(
        Modifier.then(if (chosen == true) Modifier.background(style.color) else Modifier)
            .semantics { if (chosen != null) selected = chosen }
            .clickable(enabled = enabled, role = Role.Button, onClick = onPress)
            .sizeIn(minWidth = MinTouchTarget, minHeight = MinTouchTarget)
            .padding(horizontal = Space.s12),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(text(label), style = style.copy(color = if (chosen == true) inverse else if (enabled) style.color else Color.Gray))
    }
}
