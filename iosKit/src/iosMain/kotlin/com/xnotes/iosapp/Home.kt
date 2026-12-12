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
import com.xnotes.iosapp.ui.theme.ToolbarPalette
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.map.NodeId
import com.xnotes.map.SourceRef
import com.xnotes.map.source.*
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
import okio.Path.Companion.toPath
import platform.Foundation.*
import platform.UIKit.UIPasteboard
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
    val tabs = remember(sceneId) { DocumentTabs(sceneId) }
    LaunchedEffect(prefs.tabsEnabled) { if (!prefs.tabsEnabled) tabs.clear() }
    val home = remember(sceneId) { HomeState(prefs = prefs, onMove = tabs::followMove) }
    val lastStore = remember { LastPresentationStore() }
    val sourceTrip = remember(sceneId) { SourceTrip() }
    var tripBookmarkId by remember(sceneId) { mutableStateOf<String?>(null) }
    var pendingMapReturn by remember(sceneId) { mutableStateOf<MapReturn?>(null) }
    val scope = rememberCoroutineScope()
    var selected by remember { mutableStateOf<Path?>(null) }
    var initialPage by remember { mutableIntStateOf(0) }
    val created = remember { CreatedDocument() }
    var incoming by remember { mutableStateOf<LiteOpen.Opened?>(null) }
    var incomingSource by remember { mutableStateOf<Path?>(null) }
    var openGeneration by remember { mutableLongStateOf(0L) }
    var tabRequest by remember { mutableStateOf<TabRequest?>(null) }
    var incomingFailed by remember { mutableStateOf(false) }
    var recovery by remember { mutableStateOf<LiteRecovery?>(null) }
    val now = { (NSDate().timeIntervalSince1970 * 1000).toLong() }

    fun clearTrip() {
        sourceTrip.forget()
        tripBookmarkId = null
        pendingMapReturn = null
    }

    // Cold-start reopen of the scene's last open clean document, plus expired Trash purge.
    LaunchedEffect(sceneId) {
        withContext(Dispatchers.Default) {
            val days = prefs.trashDays
            if (days > 0) runCatching { library.purgeExpired(days) }
            val pending = runCatching { store.pendingRecoveries().map { it.original }.toSet() }.getOrDefault(emptySet())
            lastStore.load(sceneId, pending)
        }?.let { last ->
            if (selected == null && openGeneration == 0L) {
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
            tabRequest = null
            val generation = ++openGeneration
            incomingFailed = false
            incoming?.session?.close()
            incoming = null
            val folder = home.current
            val source = selected
            scope.launch {
                var owned: LiteOpen.Opened? = null
                var sameDocument = false
                try {
                    withContext(Dispatchers.Default) {
                        val (target, opened) = SceneUrlOpener.resolveIncomingUrl(url, folder)
                        owned = opened ?: target?.takeIf { it != source }?.let { store.open(it) as? LiteOpen.Opened }
                        sameDocument = target == source && target != null
                    }
                    if (sameDocument || openGeneration != generation || selected != source) return@launch
                    val ready = owned
                    if (ready == null) {
                        if (selected == null) home.say(text("open_corrupt")) else incomingFailed = true
                    } else {
                        incomingSource = source
                        incoming = ready
                        owned = null
                    }
                } finally { owned?.session?.close() }
            }
        }
        val center = NSNotificationCenter.defaultCenter
        val token = center.addObserverForName(UISceneDidActivateNotification, null, NSOperationQueue.mainQueue) { home.revision++ }
        onDispose {
            unbindUrl()
            incoming?.session?.close()
            center.removeObserver(token)
            created.close()
        }
    }

    fun finishIncoming(opened: LiteOpen.Opened, accept: Boolean) {
        if (incoming !== opened) return
        incoming = null
        if (!accept || incomingSource != selected) {
            opened.session.close()
            return
        }
        val path = opened.session.path
        created.adopt(opened)
        clearTrip()
        home.opened(path, now())
        lastStore.save(sceneId, path, 0)
        initialPage = 0
        recovery = null
        selected = path
        ActiveDocuments.notifyChange()
    }

    LaunchedEffect(incoming, selected) {
        incoming?.let { if (selected != incomingSource) finishIncoming(it, false) }
    }
    selected?.let { path ->
        val mapRestoreForThisOpen = pendingMapReturn?.takeIf { it.canvasLocation == path.toString() }
        key(path, recovery) {
            Viewer(
                sceneId = sceneId,
                tabs = tabs,
                request = tabRequest,
                requestTab = { tab, close ->
                    if (selected == path && incoming == null && tabRequest == null) {
                        tabRequest = TabRequest(tab, close, ++openGeneration)
                    }
                },
                completeTab = { request, opened, page ->
                    if (tabRequest !== request || selected != path || request.generation != openGeneration) false
                    else {
                        tabRequest = null
                        tabs.rememberPage(path, page)
                        if (request.close) tabs.close(path)
                        if (opened != null) tabs.toolbar.capture()
                        clearTrip()
                        recovery = null
                        if (opened == null) {
                            lastStore.clear(sceneId)
                            selected = null
                            initialPage = 0
                            home.revision++
                        } else {
                            val target = opened.session.path
                            request.target?.let { if (it.path != target) tabs.followMove(it.path, target) }
                            created.adopt(opened)
                            initialPage = request.target?.page ?: 0
                            home.opened(target, now())
                            lastStore.save(sceneId, target, initialPage)
                            selected = target
                        }
                        true
                    }
                },
                cancelTab = { if (tabRequest === it) tabRequest = null },
                path = path,
                initialPage = initialPage,
                recovery = recovery,
                created = created,
                incoming = incoming?.takeIf { incomingSource == path },
                incomingFailed = incomingFailed,
                clearIncomingFailure = { incomingFailed = false },
                finishIncoming = ::finishIncoming,
                lastStore = lastStore,
                dark = dark,
                background = background,
                nameStyle = nameStyle,
                detailStyle = detailStyle,
                restoreMap = mapRestoreForThisOpen,
                tripBookmarkId = tripBookmarkId,
                onFollowSource = { _, ref, from, editor ->
                    val generation = openGeneration
                    scope.launch {
                        val status = withContext(Dispatchers.Default) {
                            runCatching { SourceResolver(documentIndex).resolve(ref) }.getOrNull()
                        }
                        if (selected != path || generation != openGeneration || tabRequest != null) return@launch
                        if (status !is SourceStatus.Ready) {
                            val key = sourceProblemKey(status) ?: "map2_open_failed"
                            editor.notice = text(key)
                            return@launch
                        }
                        editor.saveAndThen {
                            scope.launch navigate@{
                                withContext(Dispatchers.Default) { runCatching { documentIndex.record(path) } }
                                if (selected != path || generation != openGeneration || tabRequest != null) return@navigate
                                sourceTrip.leave(from)
                                tripBookmarkId = from.canvasDocumentId
                                pendingMapReturn = null
                                val targetPath = status.location.toPath()
                                val pageIdx = ((status.pageNumber ?: 1) - 1).coerceAtLeast(0)
                                home.opened(targetPath, now())
                                lastStore.save(sceneId, targetPath, pageIdx)
                                initialPage = pageIdx
                                recovery = null
                                selected = targetPath
                            }
                        }
                    }
                },
                onBackToMap = { editor ->
                    val generation = openGeneration
                    val pending = sourceTrip.pending
                    if (pending != null) {
                        editor.saveAndThen {
                            scope.launch {
                                val actualCanvasId = withContext(Dispatchers.Default) {
                                    runCatching {
                                        documentIndex.read(pending.canvasLocation)
                                            ?.takeIf { it.kind == SourceCatalog.Kind.CANVAS }
                                            ?.documentId
                                    }.getOrNull()
                                }
                                if (selected != path || generation != openGeneration || tabRequest != null) return@launch
                                val check = sourceTrip.back { loc -> actualCanvasId.takeIf { loc == pending.canvasLocation } }
                                tripBookmarkId = null
                                when (check) {
                                    is ReturnCheck.Go -> {
                                        val targetPath = check.to.canvasLocation.toPath()
                                        pendingMapReturn = check.to
                                        home.opened(targetPath, now())
                                        lastStore.save(sceneId, targetPath, 0)
                                        initialPage = 0
                                        recovery = null
                                        selected = targetPath
                                    }
                                    else -> editor.notice = text("map2_map_gone")
                                }
                            }
                        }
                    }
                },
                back = {
                    openGeneration++
                    tabRequest = null
                    clearTrip()
                    lastStore.clear(sceneId)
                    selected = null
                    initialPage = 0
                    recovery = null
                    home.revision++
                },
            )
        }
        return
    }
    LaunchedEffect(incoming) {
        incoming?.let { if (selected == null) finishIncoming(it, true) }
    }
    HomeScreen(
        state = home,
        dark = dark,
        open = {
            clearTrip()
            initialPage = 0
            home.opened(it, now())
            lastStore.save(sceneId, it, 0)
            selected = it
        },
        restore = {
            clearTrip()
            initialPage = 0
            recovery = it
            selected = it.original
        },
    ) { opened ->
        if (selected != null) false else {
            clearTrip()
            created.adopt(opened)
            val createdPath = opened.session.path
            scope.launch(Dispatchers.Default) { runCatching { documentIndex.record(createdPath) } }
            initialPage = 0
            home.opened(createdPath, now())
            lastStore.save(sceneId, createdPath, 0)
            selected = createdPath
            ActiveDocuments.notifyChange()
            true
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun Viewer(
    sceneId: String,
    tabs: DocumentTabs,
    request: TabRequest?,
    requestTab: (FileTab?, Boolean) -> Unit,
    completeTab: (TabRequest, LiteOpen.Opened?, Int) -> Boolean,
    cancelTab: (TabRequest) -> Unit,
    path: Path,
    initialPage: Int,
    recovery: LiteRecovery?,
    created: CreatedDocument,
    incoming: LiteOpen.Opened?,
    incomingFailed: Boolean,
    clearIncomingFailure: () -> Unit,
    finishIncoming: (LiteOpen.Opened, Boolean) -> Unit,
    lastStore: LastPresentationStore,
    dark: Boolean,
    background: Color,
    nameStyle: TextStyle,
    detailStyle: TextStyle,
    restoreMap: MapReturn?,
    tripBookmarkId: String?,
    onFollowSource: (NodeId, SourceRef, MapReturn, InkEditor) -> Unit,
    onBackToMap: (InkEditor) -> Unit,
    back: () -> Unit,
) {
    var result by remember { mutableStateOf<LiteOpen?>(null) }
    var renderFailed by remember { mutableStateOf(false) }
    var editor by remember { mutableStateOf<InkEditor?>(null) }
    var activePage by remember { mutableIntStateOf(initialPage) }
    var leaseEpoch by remember { mutableIntStateOf(0) }
    var pendingPageIdsCopyIdx by remember { mutableStateOf<Int?>(null) }

    val crossLeaseRevision = ActiveDocuments.revision
    LaunchedEffect(crossLeaseRevision, editor) {
        val current = editor
        if (current != null && current.readOnly && !ActiveDocuments.isEditedElsewhere(sceneId, path)) {
            activePage = current.session.note?.pages?.indexOf(current.panels.page)?.takeIf { it >= 0 } ?: activePage
            leaseEpoch++
        }
    }

    LaunchedEffect(sceneId, path, recovery, leaseEpoch) {
        val upgradeIdx = pendingPageIdsCopyIdx
        var upgradeFailed = false
        if (upgradeIdx != null) {
            pendingPageIdsCopyIdx = null
            val upgraded = withContext(Dispatchers.Default) {
                val ok = store.enablePageIds(path)
                if (ok) runCatching { documentIndex.record(path) }
                ok
            }
            if (upgraded) activePage = upgradeIdx else upgradeFailed = true
        }
        val lease = ActiveDocuments.acquire(sceneId, path)
        var owned: LiteOpen? = created.take(path)
        try {
            if (owned == null) {
                withContext(Dispatchers.Default) {
                    owned = if (recovery != null && lease.writable) store.restore(recovery) else store.open(path)
                }
            }
            result = owned
            editor = (owned as? LiteOpen.Opened)?.let { open ->
                fun recordDocument() {
                    kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch { runCatching { documentIndex.record(path) } }
                }
                recordDocument()
                InkEditor(open.session, readOnly = !lease.writable) { back() }.also { ed ->
                    ed.onSaved = ::recordDocument
                    open.session.note?.pages?.getOrNull(activePage)?.let { page -> ed.panels.page = page }
                    ed.onRequestEnablePageIds = { pageIdx ->
                        ed.saveAndThen {
                            activePage = pageIdx
                            pendingPageIdsCopyIdx = pageIdx
                            leaseEpoch++
                        }
                    }
                    if (upgradeFailed) {
                        ed.notice = text("map2_enable_failed")
                    } else if (upgradeIdx != null) {
                        val doc = open.session.note
                        val targetPage = doc?.pages?.getOrNull(upgradeIdx)
                        if (doc != null && targetPage != null) {
                            when (val offer = SourceLinks.forPage(doc, targetPage) { Uuids.random() }) {
                                is PageLinkOffer.Ready -> {
                                    UIPasteboard.generalPasteboard.string = PageLink.encode(offer.ref)
                                    ed.notice = text("map2_link_copied")
                                }
                                else -> ed.notice = text("map2_enable_failed")
                            }
                        }
                    }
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
    val showTabs = AppPreferences.tabsEnabled && model != null
    if (model != null && showTabs) {
        DisposableEffect(model) {
            tabs.shown(FileTab(path, model.session.documentId, activePage))
            onDispose { tabs.rememberPage(path, model.pageIndex()) }
        }
        if (request != null) LaunchedEffect(request, model) {
            var owned: LiteOpen.Opened? = null
            try {
                val target = request.target
                if (target != null) {
                    withContext(Dispatchers.Default) {
                        owned = target.openForSwitch(store, path) { id -> documentIndex.locations(id).singleOrNull()?.toPath() }
                    }
                    if (owned == null) {
                        model.notice = text("tab_unavailable")
                        return@LaunchedEffect
                    }
                }
                if (model.awaitReplacement() && completeTab(request, owned, model.pageIndex())) owned = null
            } finally {
                owned?.session?.close()
                cancelTab(request)
            }
        }
    }
    if (incoming != null && result != null) {
        LaunchedEffect(incoming, model) {
            finishIncoming(incoming, model == null || model.awaitReplacement())
        }
    }
    if (model != null) {
        LaunchedEffect(model, incomingFailed) {
            if (incomingFailed) {
                model.notice = text("open_corrupt")
                clearIncomingFailure()
            }
        }
        SideEffect { model.dark = dark }
        LaunchedEffect(model.notice) {
            if (model.notice != null) {
                delay(3500)
                model.notice = null
            }
        }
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
                if (!model.active && !model.saving && model.session.dirty && model.warning == null) {
                    model.save()
                }
            }
        }
    }
    val openDocId = model?.session?.note?.identity?.documentId ?: model?.session?.canvas?.identity?.documentId
    val showBackToMap = model != null && tripBookmarkId != null && tripBookmarkId != openDocId
    val shownTitle = if (AppPreferences.showExtensions) path.name else DocumentKind.stripSuffix(path.name)
    Column(Modifier.fillMaxSize().background(background).windowInsetsPadding(WindowInsets.safeDrawing)) {
        if (model != null && showTabs && !model.readingMode) {
            DocumentTabBar(tabs, path, ToolbarPalette.forTheme(dark),
                enabled = request == null && incoming == null && model.replacementIdle,
                switch = requestTab,
                home = { model.save(back = true) })
        }
        TabToolbar(if (showTabs && model?.readingMode == false) tabs.toolbar else null, ToolbarPalette.forTheme(dark)) {
            EditorToolbar(
                filename = if (showTabs) "" else shownTitle,
                editor = model,
                dark = dark,
                titleStyle = nameStyle,
                backToMap = if (showBackToMap) ({ onBackToMap(model!!) }) else null,
            ) { if (model == null) back() else model.save(back = true) }
        }
        val opened = result
        if (model != null) {
            DocumentSearchBar(model, ToolbarPalette.forTheme(dark))
            model.warning?.let { message ->
                BasicText(message, Modifier.padding(horizontal = Space.s12), style = detailStyle)
                if (model.canLeaveProtected) Action("leave_protected", nameStyle, enabled = !model.active) { model.leaveProtected() }
            }
            model.notice?.let { noteMsg ->
                BasicText(noteMsg, Modifier.padding(horizontal = Space.s16, vertical = Space.s4), style = detailStyle)
            }
        }
        if (model != null && !renderFailed) key(dark, model) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                PanelHost(model, dark, nameStyle) {
                    UIKitView(
                        factory = {
                            try {
                                val surface: UIView = if (model.session.canvas != null) {
                                    CanvasView(
                                        editor = model,
                                        dark = dark,
                                        restoreMap = restoreMap,
                                        onFollowMapSource = { node, ref, from -> onFollowSource(node, ref, from, model) },
                                    ) { renderFailed = true }
                                } else {
                                    PagedView(model, dark, activePage) { renderFailed = true }
                                }
                                model.attachSurface(); surface
                            } catch (_: Exception) { renderFailed = true; UIView() }
                        },
                        modifier = Modifier.fillMaxSize(),
                        properties = UIKitInteropProperties(interactionMode = UIKitInteropInteractionMode.NonCooperative),
                        update = { view ->
                            model.readingMode; model.tool
                            when (view) { is CanvasView -> view.configure(model.finger); is PagedView -> view.configure(model.finger) }
                        },
                        onRelease = { view ->
                            when (view) {
                                is CanvasView -> { view.close(); model.releaseSurface() }
                                is PagedView -> { view.close(); model.releaseSurface() }
                            }
                        },
                    )
                }
                ScreenshotActionBar(model, dark)
                EditorAiOverlay(model, dark, Modifier.align(Alignment.TopEnd))
                ReadingIslandsOverlay(
                    filename = path.name.substringBeforeLast('.'),
                    editor = model,
                    dark = dark,
                    titleStyle = nameStyle,
                    backToMap = if (showBackToMap) ({ onBackToMap(model) }) else null,
                    back = { model.save(back = true) },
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
