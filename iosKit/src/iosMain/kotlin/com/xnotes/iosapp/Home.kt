package com.xnotes.iosapp

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.uikit.LocalUIViewController
import androidx.compose.ui.viewinterop.UIKitInteropInteractionMode
import androidx.compose.ui.viewinterop.UIKitInteropProperties
import androidx.compose.ui.viewinterop.UIKitView
import androidx.compose.ui.window.ComposeUIViewController
import com.xnotes.core.util.DocumentKind
import com.xnotes.iosapp.home.HomeScreen
import com.xnotes.iosapp.home.HomeState
import com.xnotes.iosapp.home.library
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.kio.KFiles
import com.xnotes.platform.ios.CgImageCodec
import com.xnotes.platform.ios.CgTextMeasurer
import com.xnotes.storage.ios.IosStorageLocations
import com.xnotes.storage.lite.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.Path
import platform.Foundation.*
import platform.UIKit.UISceneDidActivateNotification
import platform.UIKit.UISceneDidEnterBackgroundNotification
import platform.UIKit.UIView
import platform.UIKit.UIViewController

fun rootViewController(): UIViewController = rootViewController("default")

fun rootViewController(sceneId: String): UIViewController = ComposeUIViewController { DocumentsHome(sceneId) }

internal fun text(key: String) = NSBundle.mainBundle.localizedStringForKey(key, value = null, table = null)

internal val store by lazy { LiteStore(KFiles.system, IosStorageLocations.documents, IosStorageLocations.`private`, CgImageCodec, CgTextMeasurer) }

@Composable
private fun DocumentsHome(sceneId: String) {
    val dark = isSystemInDarkTheme()
    val foreground = if (dark) Color.White else Color.Black
    val background = if (dark) Color.Black else Color.White
    val secondary = if (dark) Color.LightGray else Color.DarkGray
    val nameStyle = TextStyle(color = foreground, fontSize = TextSize.title)
    val detailStyle = TextStyle(color = secondary, fontSize = TextSize.bodyLarge)
    val prefs = AppPreferences
    val home = remember(sceneId) { HomeState(prefs = prefs) }
    val lastStore = remember { LastPresentationStore() }
    val scope = rememberCoroutineScope()
    var selected by remember { mutableStateOf<Path?>(null) }
    var initialPage by remember { mutableIntStateOf(0) }
    val created = remember { CreatedDocument() }
    var recovery by remember { mutableStateOf<LiteRecovery?>(null) }
    val now = { (NSDate().timeIntervalSince1970 * 1000).toLong() }

    // Cold-start reopen of the scene's last open clean document, plus expired Trash purge.
    LaunchedEffect(sceneId) {
        withContext(Dispatchers.Default) {
            val days = prefs.trashDays
            if (days > 0) runCatching { library.purgeExpired(days) }
            val pending = runCatching { store.pendingRecoveries().map { it.original }.toSet() }.getOrDefault(emptySet())
            lastStore.load(sceneId, pending)
        }?.let { last ->
            if (selected == null) {
                initialPage = last.pageIndex
                selected = last.path
            }
        }
        home.revision++
    }

    // Cross-scene updates bump every open Home listing automatically.
    val crossSceneRevision = ActiveDocuments.revision
    LaunchedEffect(crossSceneRevision) {
        if (crossSceneRevision > 0) home.revision++
    }

    // Files opened from the iPadOS Files app or AirDrop.
    DisposableEffect(sceneId) {
        val unbindUrl = SceneUrlOpener.bind(sceneId) { url ->
            scope.launch {
                val (target, opened) = withContext(Dispatchers.Default) { SceneUrlOpener.resolveIncomingUrl(url, home.current) }
                if (target != null) {
                    if (opened != null) created.adopt(opened)
                    home.opened(target, now())
                    initialPage = 0
                    recovery = null
                    selected = target
                    ActiveDocuments.notifyChange()
                } else {
                    home.say(text("open_corrupt"))
                }
            }
        }
        val center = NSNotificationCenter.defaultCenter
        val token = center.addObserverForName(UISceneDidActivateNotification, null, NSOperationQueue.mainQueue) { home.revision++ }
        onDispose {
            unbindUrl()
            center.removeObserver(token)
            created.close()
        }
    }

    selected?.let { path ->
        key(path, recovery) {
            Viewer(sceneId, path, initialPage, recovery, created, lastStore, dark, background, nameStyle, detailStyle) {
                lastStore.clear(sceneId)
                selected = null
                initialPage = 0
                recovery = null
                home.revision++
            }
        }
        return
    }
    HomeScreen(
        state = home,
        dark = dark,
        open = {
            initialPage = 0
            home.opened(it, now())
            lastStore.save(sceneId, it, 0)
            selected = it
        },
        restore = {
            initialPage = 0
            recovery = it
            selected = it.original
        },
    ) { opened ->
        if (selected != null) false else {
            created.adopt(opened)
            initialPage = 0
            home.opened(opened.session.path, now())
            lastStore.save(sceneId, opened.session.path, 0)
            selected = opened.session.path
            ActiveDocuments.notifyChange()
            true
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun Viewer(
    sceneId: String,
    path: Path,
    initialPage: Int,
    recovery: LiteRecovery?,
    created: CreatedDocument,
    lastStore: LastPresentationStore,
    dark: Boolean,
    background: Color,
    nameStyle: TextStyle,
    detailStyle: TextStyle,
    back: () -> Unit,
) {
    var result by remember { mutableStateOf<LiteOpen?>(null) }
    var renderFailed by remember { mutableStateOf(false) }
    var editor by remember { mutableStateOf<InkEditor?>(null) }
    var activePage by remember { mutableIntStateOf(initialPage) }
    var leaseEpoch by remember { mutableIntStateOf(0) }

    val crossLeaseRevision = ActiveDocuments.revision
    LaunchedEffect(crossLeaseRevision, editor) {
        val current = editor
        if (current != null && current.readOnly && !ActiveDocuments.isEditedElsewhere(sceneId, path)) {
            activePage = current.session.note?.pages?.indexOf(current.panels.page)?.takeIf { it >= 0 } ?: activePage
            leaseEpoch++
        }
    }

    LaunchedEffect(sceneId, path, recovery, leaseEpoch) {
        val lease = ActiveDocuments.acquire(sceneId, path)
        var owned: LiteOpen? = if (lease.writable) created.take(path) else {
            created.close()
            null
        }
        try {
            if (owned == null) {
                withContext(Dispatchers.Default) {
                    owned = if (recovery != null && lease.writable) store.restore(recovery) else store.open(path)
                }
            }
            result = owned
            editor = (owned as? LiteOpen.Opened)?.let { open ->
                InkEditor(open.session, readOnly = !lease.writable) { back() }.also { ed ->
                    open.session.note?.pages?.getOrNull(activePage)?.let { page -> ed.panels.page = page }
                }
            }
            awaitCancellation()
        } finally {
            try {
                editor?.releaseOwner() ?: (owned as? LiteOpen.Opened)?.session?.close()
            } finally {
                lease.close()
            }
        }
    }
    val model = editor
    if (model != null) {
        SideEffect { model.dark = dark }
        val controller = LocalUIViewController.current
        DisposableEffect(model, controller) {
            val center = NSNotificationCenter.defaultCenter
            val token = center.addObserverForName(UISceneDidEnterBackgroundNotification, null, NSOperationQueue.mainQueue) {
                if (it?.`object` == controller.view.window?.windowScene) {
                    val pageIdx = model.session.note?.pages?.indexOf(model.panels.page)?.takeIf { idx -> idx >= 0 } ?: 0
                    lastStore.save(sceneId, path, pageIdx)
                    model.save(background = true)
                }
            }
            onDispose { center.removeObserver(token) }
        }
        LaunchedEffect(model, model.revision, model.active, model.saving) {
            if (!model.readOnly && model.session.dirty && !model.active && !model.saving) {
                delay(3000)
                if (!model.active && !model.saving && model.session.dirty && model.warning == null) model.save()
            }
        }
    }
    val shownTitle = if (AppPreferences.showExtensions) path.name else DocumentKind.stripSuffix(path.name)
    Column(Modifier.fillMaxSize().background(background).windowInsetsPadding(WindowInsets.safeDrawing)) {
        EditorToolbar(shownTitle, model, dark, nameStyle) { if (model == null) back() else model.save(back = true) }
        val opened = result
        if (model != null) {
            model.warning?.let { message ->
                BasicText(message, Modifier.padding(horizontal = Space.s12), style = detailStyle)
                if (model.canLeaveProtected) Action("leave_protected", nameStyle, enabled = !model.active) { model.leaveProtected() }
            }
        }
        if (model != null && !renderFailed) key(dark, model) {
            PanelHost(model, dark, nameStyle) {
                UIKitView(
                    factory = {
                        try {
                            val surface: UIView = if (model.session.canvas != null) CanvasView(model, dark) { renderFailed = true }
                            else PagedView(model, dark, activePage) { renderFailed = true }
                            model.attachSurface(); surface
                        } catch (_: Exception) { renderFailed = true; UIView() }
                    },
                    modifier = Modifier.fillMaxSize(),
                    properties = UIKitInteropProperties(interactionMode = UIKitInteropInteractionMode.NonCooperative),
                    update = { view -> when (view) { is CanvasView -> view.configure(model.finger); is PagedView -> view.configure(model.finger) } },
                    onRelease = { view ->
                        when (view) {
                            is CanvasView -> { view.close(); model.releaseSurface() }
                            is PagedView -> { view.close(); model.releaseSurface() }
                        }
                    },
                )
            }
        } else {
            val message = when ((opened as? LiteOpen.Refused)?.reason) {
                LiteRefusal.NOT_FOUND -> "open_missing"
                LiteRefusal.UNSUPPORTED_KIND -> if (DocumentKind.ofName(path.name) == DocumentKind.MIND_MAP) "open_legacy_map" else "open_unsupported"
                LiteRefusal.FUTURE_VERSION -> "open_future"
                LiteRefusal.CORRUPT, LiteRefusal.PDF_UNREADABLE -> "open_corrupt"
                null -> if (renderFailed) "render_failed" else "loading"
            }
            BasicText(text(message), Modifier.padding(Space.s24), style = detailStyle)
        }
    }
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
