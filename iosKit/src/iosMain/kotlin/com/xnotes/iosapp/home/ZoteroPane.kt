@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.xnotes.iosapp.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.xnotes.iosapp.ActiveDocuments
import com.xnotes.iosapp.documentIndex
import com.xnotes.iosapp.store
import com.xnotes.iosapp.text
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.HomeSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.storage.ios.IosDocumentIndex
import com.xnotes.storage.ios.IosStorageLocations
import com.xnotes.storage.lite.LiteOpen
import com.xnotes.storage.lite.LiteStore
import com.xnotes.zotero.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path
import okio.buffer
import okio.use
import platform.Foundation.NSURL
import platform.Foundation.NSUserDefaults
import platform.UIKit.UIApplication
import kotlin.concurrent.atomics.AtomicBoolean

private const val ZOTERO_KEYS_PAGE = "https://www.zotero.org/settings/keys/new"
private const val PREF_SELECTED = "zotero.selected"
private const val PREF_EXPANDED = "zotero.expanded"
private const val PREF_TREE_HIDDEN = "zotero.treeHidden"

private val TREE_BESIDE_WIDTH = 720.dp
private val TREE_WIDTH = 248.dp
private val TREE_DRAWER_WIDTH = 300.dp

internal sealed interface ZoteroOpenOutcome {
    data class Existing(val path: Path) : ZoteroOpenOutcome
    data class Imported(val opened: LiteOpen.Opened) : ZoteroOpenOutcome
}

/**
 * Resolves an already-imported Zotero attachment note via [index] (outside Trash), or downloads
 * and verifies the PDF into [cacheDir] BEFORE creating `Zotero/<collection path>` under [documentsRoot]
 * and importing it as a note.
 */
internal fun resolveOrImportZoteroPaper(
    fs: FileSystem,
    documentsRoot: Path,
    cacheDir: Path,
    noteStore: LiteStore,
    index: IosDocumentIndex,
    links: ZoteroLinkStore,
    client: ZoteroClient,
    library: ZoteroLibrary,
    collections: List<ZoteroCollection>,
    item: ZoteroItem,
    attachment: ZoteroAttachment,
    webdav: ZoteroWebDav?,
    openedFrom: String?,
    untitledFallback: String,
    isCancelled: () -> Boolean = { false },
): ZoteroOpenOutcome? {
    links.find(library.key, attachment.key)?.let { saved ->
        index.pathFor(saved.documentId)?.let { existingPath ->
            return ZoteroOpenOutcome.Existing(existingPath)
        }
    }
    if (isCancelled()) return null
    fs.createDirectories(cacheDir)
    val stagedPdf = cacheDir / "zotero-${Uuids.random()}.pdf"
    try {
        fs.sink(stagedPdf).buffer().use { sink ->
            client.download(
                library = library,
                attachment = attachment,
                webdav = if (library.group) null else webdav,
                sink = sink,
                isCancelled = isCancelled,
            )
        }
        if (isCancelled()) return null
        val subPath = zoteroFolderPath(library, collections, item, openedFrom)
        var targetDir = documentsRoot / "Zotero"
        for (segment in subPath) targetDir /= segment
        fs.createDirectories(targetDir)
        val stem = zoteroNoteName(item, untitledFallback)
        val imported = noteStore.importPdf(targetDir, stem, stagedPdf) as? LiteOpen.Opened ?: return null
        val docId = imported.session.note?.identity?.documentId
        if (docId != null) {
            runCatching { index.record(imported.session.path) }
            links.put(ZoteroLink(library.key, item.key, attachment.key, docId, attachment.md5))
        }
        return ZoteroOpenOutcome.Imported(imported)
    } finally {
        runCatching { fs.delete(stagedPdf) }
    }
}

private object ZoteroLocal {
    val links by lazy { ZoteroLinkStore(KFiles.system, IosStorageLocations.`private` / "zotero-links.json") }
    val configStore by lazy { IosZoteroConfigStore() }
    val trees = LinkedHashMap<String, List<ZoteroCollection>>()

    fun forget(defaults: NSUserDefaults = NSUserDefaults.standardUserDefaults) {
        defaults.removeObjectForKey(PREF_SELECTED)
        defaults.removeObjectForKey(PREF_EXPANDED)
        defaults.removeObjectForKey(PREF_TREE_HIDDEN)
        trees.clear()
    }
}

internal fun zoteroErrorKey(error: Throwable, group: Boolean = false): String = when ((error as? ZoteroException)?.failure) {
    ZoteroFailure.BAD_KEY -> "zotero_err_bad_key"
    ZoteroFailure.NO_FILE_ACCESS -> "zotero_err_no_file_access"
    ZoteroFailure.NOT_STORED -> "zotero_err_not_stored"
    ZoteroFailure.FILE_MISSING -> if (group) "zotero_err_file_missing_group" else "zotero_err_file_missing"
    ZoteroFailure.WEBDAV_AUTH -> "zotero_err_webdav_auth"
    ZoteroFailure.WEBDAV_MISSING -> "zotero_err_webdav_missing"
    ZoteroFailure.CHECKSUM -> "zotero_err_checksum"
    ZoteroFailure.RATE_LIMITED -> "zotero_err_rate_limited"
    ZoteroFailure.NETWORK -> "zotero_err_network"
    ZoteroFailure.SERVER, ZoteroFailure.CANCELLED, null -> "zotero_err_server"
}

@Composable
internal fun ZoteroPane(
    state: HomeState,
    open: (Path) -> Unit,
    created: (LiteOpen.Opened) -> Boolean,
) {
    var revision by remember { mutableIntStateOf(0) }
    val loaded by produceState<Pair<ZoteroConfig?, Int>?>(null, revision) {
        val cfg = withContext(Dispatchers.Default) { runCatching { ZoteroLocal.configStore.load() }.getOrNull() }
        value = cfg to revision
    }
    val config = loaded?.first
    SideEffect {
        state.zoteroConnected = config != null
        if (config == null && state.zoteroEditing) state.zoteroEditing = false
    }

    when {
        loaded == null -> EmptyPane(text("zotero_loading"), null)
        config == null || state.zoteroEditing -> ZoteroSetupView(
            initial = config,
            onSaved = {
                state.zoteroEditing = false
                revision++
            },
            onCancel = if (config != null) ({ state.zoteroEditing = false }) else null,
            onDisconnect = if (config != null) ({
                state.zoteroEditing = false
                revision++
            }) else null,
        )
        else -> key(revision) {
            ZoteroLibraryBrowser(state = state, config = config, open = open, created = created)
        }
    }
}

@Composable
private fun ZoteroSetupView(
    initial: ZoteroConfig?,
    onSaved: () -> Unit,
    onCancel: (() -> Unit)?,
    onDisconnect: (() -> Unit)?,
) {
    val p = LocalHome.current
    val scope = rememberCoroutineScope()
    var apiKey by remember(initial) { mutableStateOf(initial?.apiKey.orEmpty()) }
    var useDav by remember(initial) { mutableStateOf(initial?.webdav != null) }
    var davUrl by remember(initial) { mutableStateOf(initial?.webdav?.url.orEmpty()) }
    var davUser by remember(initial) { mutableStateOf(initial?.webdav?.username.orEmpty()) }
    var davPassword by remember(initial) { mutableStateOf(initial?.webdav?.password.orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var confirmDisconnect by remember { mutableStateOf(false) }

    fun connect() {
        val key = apiKey.trim()
        val url = davUrl.trim().trimEnd('/').removeSuffix("/zotero").trimEnd('/')
        val dav = if (useDav) ZoteroWebDav(url, davUser.trim(), davPassword) else null
        error = when {
            key.isEmpty() -> text("zotero_need_key")
            dav != null && !dav.url.startsWith("https://", ignoreCase = true) -> text("zotero_need_https")
            dav != null && dav.username.isEmpty() -> text("zotero_need_webdav_user")
            else -> null
        }
        if (error != null) return
        busy = true
        scope.launch {
            error = try {
                val account = withContext(Dispatchers.Default) { ZoteroClient(UrlSessionZoteroHttp(), key).account() }
                when {
                    !account.libraryAccess -> text("zotero_err_bad_key")
                    !account.fileAccess && dav == null -> text("zotero_err_no_file_access")
                    else -> {
                        withContext(Dispatchers.Default) {
                            ZoteroLocal.configStore.save(ZoteroConfig(key, account.userId, account.username, dav))
                        }
                        null
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                text(zoteroErrorKey(e))
            }
            busy = false
            if (error == null) onSaved()
        }
    }

    if (confirmDisconnect) {
        val shape = RoundedCornerShape(HomeSize.sheetCorner)
        Dialog(onDismissRequest = { confirmDisconnect = false }) {
            Column(
                Modifier.width(HomeSize.dialogWidth).clip(shape).background(p.sheet)
                    .border(HomeSize.hairline, p.border, shape).padding(Space.s24),
                verticalArrangement = Arrangement.spacedBy(Space.s16),
            ) {
                Label(text("zotero_disconnect_title"), p.text, TextSize.heading, Modifier.semantics { heading() }, FontWeight.SemiBold)
                Label(text("zotero_disconnect_body"), p.textDim, TextSize.bodyLarge, lines = 5)
                Row(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
                    DialogButton(text("cancel"), primary = false, enabled = true) { confirmDisconnect = false }
                    DialogButton(text("zotero_disconnect"), primary = true, enabled = true) {
                        confirmDisconnect = false
                        scope.launch {
                            withContext(Dispatchers.Default) { runCatching { ZoteroLocal.configStore.clear() } }
                            ZoteroLocal.forget()
                            onDisconnect?.invoke()
                        }
                    }
                }
            }
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = HomeSize.gutter, vertical = Space.s12),
    ) {
        Column(
            Modifier.widthIn(max = 560.dp).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(Space.s12),
        ) {
            Label(
                if (initial == null) text("zotero_intro") else fmt("zotero_connected_as", initial.username),
                p.text, TextSize.bodyLarge, lines = 5,
            )
            Label(text("zotero_key_steps"), p.textDim, TextSize.body, lines = 4)
            Row {
                DialogButton(text("zotero_open_keys_page"), primary = false, enabled = !busy) {
                    val nsUrl = NSURL.URLWithString(ZOTERO_KEYS_PAGE)
                    if (nsUrl != null) UIApplication.sharedApplication.openURL(nsUrl, emptyMap<Any?, Any>(), null)
                    else error = fmt("zotero_open_keys_failed", ZOTERO_KEYS_PAGE)
                }
            }

            ZoteroField(
                label = text("zotero_api_key"),
                value = apiKey,
                placeholder = "",
                password = true,
                keyboardType = KeyboardType.Password,
                enabled = !busy,
                onChange = { apiKey = it; error = null },
            )

            Row(
                Modifier.fillMaxWidth().heightIn(min = MinTouchTarget)
                    .clip(RoundedCornerShape(HomeSize.rowCorner))
                    .clickable(enabled = !busy, role = Role.Checkbox) { useDav = !useDav; error = null }
                    .padding(horizontal = Space.s4),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s12),
            ) {
                val boxShape = RoundedCornerShape(Space.s4)
                Box(
                    Modifier.size(22.dp).clip(boxShape)
                        .background(if (useDav) p.selectionBackground else Color.Transparent)
                        .border(HomeSize.hairline, if (useDav) p.selectionBackground else p.border, boxShape),
                    contentAlignment = Alignment.Center,
                ) {
                    if (useDav) Icon(XnotesIcons.check, p.selectionForeground, 14.dp)
                }
                Label(text("zotero_use_webdav"), p.text, TextSize.bodyLarge, lines = 2)
            }

            if (useDav) {
                Label(text("zotero_webdav_hint"), p.textDim, TextSize.body, lines = 3)
                ZoteroField(
                    label = text("zotero_webdav_url"),
                    value = davUrl,
                    placeholder = "https://",
                    password = false,
                    keyboardType = KeyboardType.Uri,
                    enabled = !busy,
                    onChange = { davUrl = it; error = null },
                )
                ZoteroField(
                    label = text("zotero_webdav_user"),
                    value = davUser,
                    placeholder = "",
                    password = false,
                    keyboardType = KeyboardType.Text,
                    enabled = !busy,
                    onChange = { davUser = it; error = null },
                )
                ZoteroField(
                    label = text("zotero_webdav_password"),
                    value = davPassword,
                    placeholder = "",
                    password = true,
                    keyboardType = KeyboardType.Password,
                    enabled = !busy,
                    onChange = { davPassword = it; error = null },
                )
            }

            error?.let { Label(it, p.text, TextSize.body, weight = FontWeight.SemiBold, lines = 4) }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Space.s8),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DialogButton(
                    label = text(if (busy) "zotero_connecting" else if (initial == null) "zotero_connect" else "save"),
                    primary = true,
                    enabled = !busy,
                    onClick = ::connect,
                )
                if (onCancel != null) {
                    DialogButton(text("cancel"), primary = false, enabled = !busy, onClick = onCancel)
                }
                Spacer(Modifier.weight(1f))
                if (onDisconnect != null) {
                    DialogButton(text("zotero_disconnect"), primary = false, enabled = !busy) { confirmDisconnect = true }
                }
            }

            Label(text("zotero_privacy"), p.textDim, TextSize.label, lines = 4)
        }
    }
}

@Composable
private fun ZoteroField(
    label: String,
    value: String,
    placeholder: String,
    password: Boolean,
    keyboardType: KeyboardType,
    enabled: Boolean,
    onChange: (String) -> Unit,
) {
    val p = LocalHome.current
    val shape = RoundedCornerShape(HomeSize.chipCorner)
    Column(verticalArrangement = Arrangement.spacedBy(Space.s4)) {
        Label(label, p.textDim, TextSize.label, weight = FontWeight.Medium)
        Box(
            Modifier.fillMaxWidth().heightIn(min = MinTouchTarget).clip(shape)
                .background(p.surface).border(HomeSize.hairline, p.border, shape)
                .padding(horizontal = Space.s12),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (value.isEmpty() && placeholder.isNotEmpty()) {
                Label(placeholder, p.textDim, TextSize.bodyLarge)
            }
            BasicTextField(
                value = value,
                onValueChange = onChange,
                enabled = enabled,
                singleLine = true,
                visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
                keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
                textStyle = TextStyle(color = p.text, fontSize = TextSize.bodyLarge),
                cursorBrush = SolidColor(p.text),
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
            )
        }
    }
}

private class ItemList(val items: List<ZoteroItem>, val nextStart: Int?)

private data class Spot(val library: String, val collection: String?) {
    val id: String get() = if (collection == null) library else "$library/$collection"
    companion object {
        fun parse(id: String?): Spot? = id?.takeIf { it.isNotBlank() }?.split('/', limit = 2)?.let { Spot(it[0], it.getOrNull(1)) }
    }
}

private data class TreeRow(
    val library: ZoteroLibrary,
    val collection: ZoteroCollection?,
    val depth: Int,
    val hasChildren: Boolean,
    val open: Boolean,
    val loading: Boolean = false,
) {
    val node: String get() = if (collection == null) library.key else "${library.key}/${collection.key}"
}

@Composable
private fun ZoteroLibraryBrowser(
    state: HomeState,
    config: ZoteroConfig,
    open: (Path) -> Unit,
    created: (LiteOpen.Opened) -> Boolean,
) {
    val p = LocalHome.current
    val scope = rememberCoroutineScope()
    val defaults = remember { NSUserDefaults.standardUserDefaults }
    val client = remember(config) { ZoteroClient(UrlSessionZoteroHttp(), config.apiKey) }
    val links = ZoteroLocal.links
    var reload by remember { mutableIntStateOf(0) }
    var libraries by remember { mutableStateOf<List<ZoteroLibrary>?>(null) }
    val trees = remember { mutableStateMapOf<String, List<ZoteroCollection>>().apply { putAll(ZoteroLocal.trees) } }
    val expanded = remember {
        mutableStateMapOf<String, Boolean>().apply {
            val saved = defaults.stringArrayForKey(PREF_EXPANDED)?.mapNotNull { it as? String }
            (saved ?: listOf("u${config.userId}")).forEach { put(it, true) }
        }
    }
    var spot by remember { mutableStateOf(Spot.parse(defaults.stringForKey(PREF_SELECTED)) ?: Spot("u${config.userId}", null)) }
    var treeHidden by remember { mutableStateOf(defaults.boolForKey(PREF_TREE_HIDDEN)) }
    var drawerOpen by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var list by remember { mutableStateOf<ItemList?>(null) }
    var loadingMore by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var linked by remember { mutableStateOf<Set<String>>(emptySet()) }
    var opening by remember { mutableStateOf<ZoteroItem?>(null) }
    var openJob by remember { mutableStateOf<Job?>(null) }
    val openCancelled = remember { AtomicBoolean(false) }
    var choosing by remember { mutableStateOf<Triple<ZoteroLibrary, ZoteroItem, List<ZoteroAttachment>>?>(null) }
    var choosingFrom by remember { mutableStateOf<String?>(null) }

    suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.Default) { block() }
    val library = libraries?.firstOrNull { it.key == spot.library }

    fun select(next: Spot) {
        spot = next
        drawerOpen = false
        defaults.setObject(next.id, PREF_SELECTED)
    }

    fun saveExpanded() {
        defaults.setObject(expanded.filterValues { it }.keys.toList(), PREF_EXPANDED)
    }

    suspend fun treeOf(lib: ZoteroLibrary): List<ZoteroCollection> {
        trees[lib.key]?.let { return it }
        val fetched = io { client.collections(lib) }
        ZoteroLocal.trees[lib.key] = fetched
        trees[lib.key] = fetched
        return fetched
    }

    fun loadTree(lib: ZoteroLibrary) {
        if (trees.containsKey(lib.key)) return
        scope.launch {
            try {
                treeOf(lib)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                trees[lib.key] = emptyList()
                state.say(text(zoteroErrorKey(e)))
            }
        }
    }

    LaunchedEffect(reload) {
        error = null
        if (reload > 0) { ZoteroLocal.trees.clear(); trees.clear() }
        try {
            val libs = io { client.libraries(config.userId, config.username) }
            libraries = libs
            if (libs.none { it.key == spot.library }) select(Spot(libs.first().key, null))
            for (lib in libs) if (expanded[lib.key] == true || lib.key == spot.library) loadTree(lib)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            error = text(zoteroErrorKey(e))
        }
    }

    val tree = trees[spot.library]
    LaunchedEffect(tree, spot) {
        val key = spot.collection ?: return@LaunchedEffect
        if (tree != null && tree.none { it.key == key }) select(Spot(spot.library, null))
    }

    LaunchedEffect(library, spot, query, reload) {
        val lib = library ?: return@LaunchedEffect
        list = null
        if (query.isNotBlank()) delay(350)
        try {
            val page = io { client.items(lib, spot.collection, query, start = 0) }
            linked = io { links.linkedItems(lib.key) }
            list = ItemList(page.items, page.nextStart)
            error = null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            error = text(zoteroErrorKey(e))
        }
    }

    fun loadMore() {
        val lib = library ?: return
        val current = list ?: return
        val start = current.nextStart ?: return
        if (loadingMore) return
        loadingMore = true
        val from = spot
        scope.launch {
            try {
                val page = io { client.items(lib, from.collection, query, start) }
                if (list === current) list = ItemList(current.items + page.items, page.nextStart)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                state.say(text(zoteroErrorKey(e)))
            } finally {
                loadingMore = false
            }
        }
    }

    fun openAttachment(lib: ZoteroLibrary, item: ZoteroItem, attachment: ZoteroAttachment, openedFrom: String?) {
        opening = item
        openCancelled.store(false)
        openJob = scope.launch {
            var handedOff: LiteOpen.Opened? = null
            try {
                val collections = try { treeOf(lib) } catch (c: CancellationException) { throw c } catch (_: Exception) { emptyList() }
                val untitled = text("zotero_untitled")
                val outcome = io {
                    resolveOrImportZoteroPaper(
                        fs = KFiles.system,
                        documentsRoot = state.root,
                        cacheDir = IosStorageLocations.cache,
                        noteStore = store,
                        index = documentIndex,
                        links = links,
                        client = client,
                        library = lib,
                        collections = collections,
                        item = item,
                        attachment = attachment,
                        webdav = config.webdav,
                        openedFrom = openedFrom,
                        untitledFallback = untitled,
                        isCancelled = { openCancelled.load() },
                    )
                }
                when (outcome) {
                    null -> if (!openCancelled.load()) state.say(text("zotero_err_import"))
                    is ZoteroOpenOutcome.Existing -> open(outcome.path)
                    is ZoteroOpenOutcome.Imported -> {
                        handedOff = outcome.opened
                        linked = linked + item.key
                        state.revision++
                        ActiveDocuments.notifyChange()
                        if (created(outcome.opened)) handedOff = null
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                if (!openCancelled.load() && (e as? ZoteroException)?.failure != ZoteroFailure.CANCELLED) {
                    state.say(text(zoteroErrorKey(e, lib.group)))
                }
            } finally {
                handedOff?.session?.close()
                opening = null
                openJob = null
            }
        }
    }

    fun openItem(item: ZoteroItem) {
        val lib = library ?: return
        if (opening != null) return
        val from = spot.collection
        opening = item
        openCancelled.store(false)
        openJob = scope.launch {
            var handedOn = false
            try {
                val pdfs = io { client.pdfs(lib, item) }
                when (pdfs.size) {
                    0 -> state.say(text("zotero_no_pdf"))
                    1 -> { handedOn = true; opening = null; openAttachment(lib, item, pdfs[0], from) }
                    else -> { choosing = Triple(lib, item, pdfs); choosingFrom = from }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                if (!openCancelled.load()) state.say(text(zoteroErrorKey(e, lib.group)))
            } finally {
                if (!handedOn) { opening = null; openJob = null }
            }
        }
    }

    fun toggle(row: TreeRow) {
        val next = !row.open
        expanded[row.node] = next
        saveExpanded()
        if (next && row.collection == null) loadTree(row.library)
    }

    opening?.let { item ->
        val shape = RoundedCornerShape(HomeSize.sheetCorner)
        Dialog(onDismissRequest = {}) {
            Column(
                Modifier.width(HomeSize.dialogWidth).clip(shape).background(p.sheet)
                    .border(HomeSize.hairline, p.border, shape).padding(Space.s24),
                verticalArrangement = Arrangement.spacedBy(Space.s12),
            ) {
                Label(text("zotero_opening"), p.text, TextSize.heading, weight = FontWeight.SemiBold)
                Label(item.title, p.textDim, TextSize.bodyLarge, lines = 3)
                Row(Modifier.align(Alignment.End)) {
                    DialogButton(text("cancel"), primary = false, enabled = true) {
                        openCancelled.store(true)
                        openJob?.cancel()
                        opening = null
                    }
                }
            }
        }
    }

    choosing?.let { (lib, item, pdfs) ->
        val shape = RoundedCornerShape(HomeSize.sheetCorner)
        Dialog(onDismissRequest = { choosing = null }) {
            Column(
                Modifier.width(HomeSize.dialogWidth).heightIn(max = 440.dp).clip(shape).background(p.sheet)
                    .border(HomeSize.hairline, p.border, shape).padding(Space.s24),
                verticalArrangement = Arrangement.spacedBy(Space.s12),
            ) {
                Label(text("zotero_choose_pdf"), p.text, TextSize.heading, weight = FontWeight.SemiBold)
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    pdfs.forEach { pdf ->
                        Column(
                            Modifier.fillMaxWidth().heightIn(min = MinTouchTarget)
                                .clip(RoundedCornerShape(HomeSize.rowCorner))
                                .clickable(role = Role.Button) {
                                    val from = choosingFrom
                                    choosing = null
                                    openAttachment(lib, item, pdf, from)
                                }
                                .padding(horizontal = Space.s8, vertical = Space.s8),
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Label(pdf.title.ifBlank { pdf.filename }, p.text, TextSize.bodyLarge, lines = 2)
                            if (pdf.title.isNotBlank() && pdf.filename.isNotBlank() && pdf.filename != pdf.title) {
                                Label(pdf.filename, p.textDim, TextSize.body, lines = 1)
                            }
                        }
                    }
                }
                Row(Modifier.align(Alignment.End)) {
                    DialogButton(text("cancel"), primary = false, enabled = true) { choosing = null }
                }
            }
        }
    }

    val rows = buildList {
        for (lib in libraries.orEmpty()) {
            val all = trees[lib.key]
            val libOpen = expanded[lib.key] == true
            add(TreeRow(lib, null, 0, all == null || all.isNotEmpty(), libOpen))
            if (!libOpen) continue
            if (all == null) { add(TreeRow(lib, null, 1, false, false, loading = true)); continue }
            val keys = all.mapTo(HashSet()) { it.key }
            val children = all.groupBy { c -> c.parentKey?.takeIf(keys::contains) }
            fun walk(parent: String?, depth: Int, seen: Set<String>) {
                for (c in children[parent].orEmpty()) {
                    if (c.key in seen) continue
                    val row = TreeRow(lib, c, depth, !children[c.key].isNullOrEmpty(), false)
                    val isOpen = expanded[row.node] == true
                    add(row.copy(open = isOpen))
                    if (isOpen) walk(c.key, depth + 1, seen + c.key)
                }
            }
            walk(null, 1, emptySet())
        }
    }

    val treeKeys = trees[spot.library].orEmpty().associateBy { it.key }
    val crumbs = buildList {
        add(library?.let { if (it.group) it.name else text("zotero_my_library") }.orEmpty())
        val chain = ArrayList<String>()
        var at = spot.collection?.let(treeKeys::get)
        val seen = HashSet<String>()
        while (at != null && seen.add(at.key)) { chain += at.name; at = at.parentKey?.let(treeKeys::get) }
        addAll(chain.asReversed())
    }
    val subcollections = spot.collection?.let { key -> trees[spot.library].orEmpty().filter { it.parentKey == key } }.orEmpty()

    @Composable
    fun treePane(modifier: Modifier, onHide: (() -> Unit)?) {
        Column(modifier) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = MinTouchTarget).padding(start = Space.s16, end = Space.s4),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Label(text("zotero_libraries"), p.textDim, TextSize.body, Modifier.weight(1f), FontWeight.Medium)
                if (onHide != null) {
                    Box(
                        Modifier.size(MinTouchTarget).clickable(role = Role.Button, onClick = onHide)
                            .semantics { contentDescription = text("zotero_hide_collections") },
                        contentAlignment = Alignment.Center,
                    ) { Icon(XnotesIcons.prev, p.text, 20.dp) }
                }
            }
            LazyColumn(Modifier.fillMaxSize()) {
                items(rows, key = { (if (it.loading) "loading:" else "") + it.node }) { row ->
                    if (row.loading) {
                        Label(
                            text("zotero_loading"), p.textDim, TextSize.body,
                            Modifier.padding(start = MinTouchTarget + Space.s12, top = Space.s12, bottom = Space.s12),
                        )
                    } else {
                        ZoteroTreeRowItem(row, isSelected = row.node == spot.id, onToggle = { toggle(row) }) {
                            select(Spot(row.library.key, row.collection?.key))
                            if (row.collection == null) loadTree(row.library)
                        }
                    }
                }
            }
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().padding(start = Space.s8, end = HomeSize.gutter, bottom = Space.s8)) {
        val beside = maxWidth >= TREE_BESIDE_WIDTH
        val treeShown = beside && !treeHidden
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
            if (treeShown) {
                val treeShape = RoundedCornerShape(HomeSize.sheetCorner)
                treePane(
                    Modifier.width(TREE_WIDTH).fillMaxHeight().clip(treeShape)
                        .background(p.sheet).border(HomeSize.hairline, p.border, treeShape),
                ) {
                    treeHidden = true
                    defaults.setBool(true, PREF_TREE_HIDDEN)
                }
            }
            val listShape = RoundedCornerShape(HomeSize.sheetCorner)
            Column(
                Modifier.weight(1f).fillMaxHeight().clip(listShape)
                    .background(p.sheet).border(HomeSize.hairline, p.border, listShape),
            ) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp)
                        .padding(start = if (treeShown) Space.s16 else Space.s4, end = Space.s8),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.s8),
                ) {
                    if (!treeShown) {
                        Box(
                            Modifier.size(MinTouchTarget).clickable(role = Role.Button) {
                                if (beside) {
                                    treeHidden = false
                                    defaults.setBool(false, PREF_TREE_HIDDEN)
                                } else {
                                    drawerOpen = true
                                }
                            }.semantics { contentDescription = text("zotero_show_collections") },
                            contentAlignment = Alignment.Center,
                        ) { Icon(XnotesIcons.library, p.text, 22.dp) }
                    }
                    if (crumbs.size > 1) {
                        Label(
                            crumbs.dropLast(1).joinToString("") { "$it › " },
                            p.textDim, TextSize.bodyLarge, Modifier.weight(1f, fill = false),
                        )
                    }
                    Label(crumbs.lastOrNull().orEmpty(), p.text, TextSize.bodyLarge, weight = FontWeight.SemiBold)
                    Spacer(Modifier.weight(1f))

                    // Inline search box
                    val searchShape = RoundedCornerShape(HomeSize.chipCorner)
                    Row(
                        Modifier.widthIn(min = 160.dp, max = 260.dp).height(40.dp).clip(searchShape)
                            .background(p.surface).border(HomeSize.hairline, p.border, searchShape)
                            .padding(start = Space.s12, end = Space.s4),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(XnotesIcons.search, p.textDim, 16.dp)
                        Spacer(Modifier.width(Space.s8))
                        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                            if (query.isEmpty()) Label(text("search_notes"), p.textDim, TextSize.body)
                            BasicTextField(
                                value = query,
                                onValueChange = { query = it },
                                singleLine = true,
                                textStyle = TextStyle(color = p.text, fontSize = TextSize.body),
                                cursorBrush = SolidColor(p.text),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (query.isNotEmpty()) {
                            Box(
                                Modifier.size(32.dp).clickable(role = Role.Button) { query = "" }
                                    .semantics { contentDescription = text("clear_search") },
                                contentAlignment = Alignment.Center,
                            ) { Icon(XnotesIcons.close, p.textDim, 14.dp) }
                        }
                    }

                    Box(
                        Modifier.size(MinTouchTarget).clickable(role = Role.Button) { reload++ }
                            .semantics { contentDescription = text("zotero_refresh") },
                        contentAlignment = Alignment.Center,
                    ) { Icon(XnotesIcons.rotateRight, p.text, 20.dp) }
                }

                Box(Modifier.fillMaxWidth().height(HomeSize.hairline).background(p.border))

                val shown = list
                when {
                    error != null && shown == null -> Column(
                        Modifier.fillMaxWidth().padding(Space.s20),
                        verticalArrangement = Arrangement.spacedBy(Space.s12),
                    ) {
                        Label(error.orEmpty(), p.text, TextSize.bodyLarge, lines = 4)
                        Row { DialogButton(text("zotero_retry"), primary = false, enabled = true) { reload++ } }
                    }
                    shown == null -> Label(text("zotero_loading"), p.textDim, TextSize.bodyLarge, Modifier.padding(Space.s20))
                    shown.items.isEmpty() -> Column(
                        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(Space.s20),
                        verticalArrangement = Arrangement.spacedBy(Space.s12),
                    ) {
                        when {
                            query.isNotBlank() -> {
                                Label(text("zotero_no_match"), p.textDim, TextSize.bodyLarge)
                                if (spot.collection != null) {
                                    Row {
                                        DialogButton(fmt("zotero_search_library", crumbs.firstOrNull().orEmpty()), primary = false, enabled = true) {
                                            select(Spot(spot.library, null))
                                        }
                                    }
                                }
                            }
                            subcollections.isNotEmpty() -> {
                                Label(text("zotero_no_direct_items"), p.textDim, TextSize.bodyLarge, lines = 3)
                                subcollections.forEach { c ->
                                    Row(
                                        Modifier.fillMaxWidth().heightIn(min = MinTouchTarget)
                                            .clip(RoundedCornerShape(HomeSize.rowCorner))
                                            .clickable(role = Role.Button) {
                                                expanded["${spot.library}/${spot.collection}"] = true
                                                saveExpanded()
                                                select(Spot(spot.library, c.key))
                                            }
                                            .padding(horizontal = Space.s8),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(Space.s8),
                                    ) {
                                        Icon(XnotesIcons.folder, p.text, 18.dp)
                                        Label(c.name, p.text, TextSize.bodyLarge)
                                    }
                                }
                            }
                            else -> Label(text("zotero_empty"), p.textDim, TextSize.bodyLarge)
                        }
                    }
                    else -> {
                        val listState = rememberLazyListState()
                        LaunchedEffect(spot, query) { listState.scrollToItem(0) }
                        val nearEnd by remember {
                            derivedStateOf {
                                listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index?.let {
                                    it >= listState.layoutInfo.totalItemsCount - 5
                                } == true
                            }
                        }
                        LaunchedEffect(nearEnd, shown) { if (nearEnd) loadMore() }
                        LazyColumn(Modifier.fillMaxSize(), state = listState) {
                            items(shown.items, key = { it.key }) { item ->
                                ZoteroPaperRow(item, opened = item.key in linked) { openItem(item) }
                                Box(Modifier.fillMaxWidth().height(HomeSize.hairline).background(p.border))
                            }
                            if (shown.nextStart != null) {
                                item {
                                    Label(text("zotero_loading"), p.textDim, TextSize.body, Modifier.padding(Space.s16))
                                }
                            }
                        }
                    }
                }
            }
        }

        if (!beside && drawerOpen) {
            Box(
                Modifier.fillMaxSize().background(p.selectionBackground.copy(alpha = 0.32f))
                    .clickable { drawerOpen = false },
            )
            val drawerShape = RoundedCornerShape(HomeSize.sheetCorner)
            treePane(
                Modifier.width(TREE_DRAWER_WIDTH).fillMaxHeight().clip(drawerShape)
                    .background(p.sheet).border(HomeSize.hairline, p.border, drawerShape),
                onHide = { drawerOpen = false },
            )
        }
    }
}

@Composable
private fun ZoteroTreeRowItem(
    row: TreeRow,
    isSelected: Boolean,
    onToggle: () -> Unit,
    onSelect: () -> Unit,
) {
    val p = LocalHome.current
    val fg = if (isSelected) p.selectionForeground else p.text
    val name = row.collection?.name ?: if (row.library.group) row.library.name else text("zotero_my_library")
    val shape = RoundedCornerShape(HomeSize.rowCorner)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Space.s6, vertical = Space.s2).height(MinTouchTarget)
            .clip(shape)
            .background(if (isSelected) p.selectionBackground else Color.Transparent)
            .padding(start = Space.s12 * row.depth.coerceAtMost(5)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (row.hasChildren) {
            Box(
                Modifier.size(MinTouchTarget).clickable(role = Role.Button, onClick = onToggle)
                    .semantics { contentDescription = fmt(if (row.open) "folder_tree_collapse" else "folder_tree_expand", name) },
                contentAlignment = Alignment.Center,
            ) {
                Icon(if (row.open) XnotesIcons.chevronDown else XnotesIcons.chevronRight, fg, 16.dp)
            }
        } else {
            Spacer(Modifier.width(MinTouchTarget))
        }
        Row(
            Modifier.weight(1f).fillMaxHeight()
                .clickable(role = Role.Button, onClick = onSelect)
                .semantics { selected = isSelected }
                .padding(end = Space.s12),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.s8),
        ) {
            Icon(if (row.collection == null) XnotesIcons.library else XnotesIcons.folder, fg, 18.dp)
            Label(name, fg, TextSize.bodyLarge, Modifier.weight(1f), if (row.collection == null) FontWeight.SemiBold else null)
        }
    }
}

@Composable
private fun ZoteroPaperRow(item: ZoteroItem, opened: Boolean, onClick: () -> Unit) {
    val p = LocalHome.current
    val names = item.creators
    val who = when (names.size) {
        0 -> null
        1 -> names[0]
        2 -> fmt("zotero_two_authors", names[0], names[1])
        else -> fmt("zotero_many_authors", names[0])
    }
    val sub = listOfNotNull(who, item.year).joinToString(" · ")
    Row(
        Modifier.fillMaxWidth().heightIn(min = MinTouchTarget)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = Space.s16, vertical = Space.s8),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.s12),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.s2)) {
            Label(item.title, p.text, TextSize.bodyLarge, lines = 2)
            if (sub.isNotEmpty()) Label(sub, p.textDim, TextSize.body)
        }
        if (opened) {
            Box(Modifier.semantics { contentDescription = text("zotero_opened_before") }) {
                Icon(XnotesIcons.bookOpen, p.textDim, 18.dp)
            }
        }
    }
}
