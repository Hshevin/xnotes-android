@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    kotlinx.cinterop.ExperimentalForeignApi::class,
)

package com.xnotes.iosapp.home

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.uikit.LocalUIViewController
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.xnotes.core.model.*
import com.xnotes.core.template.ParamType
import com.xnotes.core.template.TemplateCatalog
import com.xnotes.core.template.TemplateKind
import com.xnotes.core.template.TemplateParam
import com.xnotes.iosapp.bitmap
import com.xnotes.iosapp.previewNotePage
import com.xnotes.iosapp.IosImageInserter
import com.xnotes.iosapp.store
import com.xnotes.iosapp.text
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.HomeSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.iosapp.ui.theme.uiShape
import com.xnotes.kio.KFiles
import com.xnotes.ai.IosTemplateLibrary
import com.xnotes.ai.templateGuide
import platform.UIKit.UIPasteboard
import kotlinx.coroutines.CancellationException
import com.xnotes.storage.lite.LiteNoteSetup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.Path
import okio.Path.Companion.toPath
import platform.Foundation.NSURL
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UIKit.UIViewController
import platform.UniformTypeIdentifiers.UTTypeData
import platform.UniformTypeIdentifiers.UTTypeJSON
import platform.darwin.NSObject
import kotlin.math.floor
import kotlin.math.roundToInt

private enum class NoteFace { PAGES, COVER }

private val PAPER_CHOICES: List<Rgba?> = listOf(
    null, // Follow theme
    Rgba(255, 255, 255),
    Rgba(251, 248, 239),
    Rgba(244, 244, 242),
    Rgba(30, 30, 30),
    Rgba(0, 0, 0),
)

private object NotePreviewCache {
    private val mutex = Mutex()
    private val cache = LinkedHashMap<String, ImageBitmap>()
    private const val MAX = 80

    suspend fun render(setup: LiteNoteSetup, catalog: TemplateCatalog, cover: Boolean, edge: Int, dark: Boolean, keep: Boolean): ImageBitmap? {
        val key = "${setup.widthMm}x${setup.heightMm}|${setup.style}|${setup.cover}|$cover|$edge|$dark"
        if (keep) cache[key]?.let { return it }
        return mutex.withLock {
            if (keep) cache[key]?.let { return@withLock it }
            withContext(Dispatchers.Default) {
                runCatching { previewNotePage(setup, catalog, cover, edge, dark).bitmap() }.getOrNull()
            }?.also { bmp ->
                if (keep) {
                    if (cache.size >= MAX) cache.keys.firstOrNull()?.let(cache::remove)
                    cache[key] = bmp
                }
            }
        }
    }
}

internal fun mmText(v: Double): String {
    val tenths = (v * 10.0).roundToInt()
    return if (tenths % 10 == 0) "${tenths / 10}" else "${tenths / 10}.${kotlin.math.abs(tenths % 10)}"
}

/**
 * Full-screen New Note setup matching Android's `NewNoteScreen`: cover and page previews,
 * paper size and orientation, 33 bundled templates/covers plus imported `.xtemplate` files,
 * paper colour and template parameter customization.
 */
@Composable
internal fun NewNoteDialog(
    state: HomeState,
    dark: Boolean,
    error: String?,
    busy: Boolean,
    onCreate: (String, LiteNoteSetup) -> Unit,
    onClose: () -> Unit,
) {
    val p = LocalHome.current
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()

    val library = remember(state.root) { IosTemplateLibrary(state.root) }
    val filePicker = remember { FilePicker() }
    var making by remember { mutableStateOf<TemplateKind?>(null) }
    var importing by remember { mutableStateOf(false) }
    var catalogVersion by remember { mutableIntStateOf(0) }
    var adopted by remember { mutableStateOf<TemplateCatalog.Entry?>(null) }
    val catalog by produceState(remember { TemplateCatalog(emptyList()) }, catalogVersion) {
        value = withContext(Dispatchers.Default) { runCatching { store.templates() }.getOrElse { TemplateCatalog(emptyList()) } }
    }
    val available = remember(catalog, adopted) {
        adopted?.let { TemplateCatalog(catalog.all() + it) } ?: catalog
    }
    val all = remember(available) { available.all() }
    val pages = remember(all) { all.filter { it.template.kind == TemplateKind.PAGE } }
    val covers = remember(all) { all.filter { it.template.kind == TemplateKind.COVER } }

    var name by remember { mutableStateOf(TextFieldValue("", TextRange.Zero)) }
    val unnamed = suggestedNoteName(state.current)
    val preferred = remember { state.prefs.newPage }
    var size by remember { mutableStateOf(preferred.size) }
    var orientation by remember { mutableStateOf(preferred.orientation) }
    var customW by remember { mutableStateOf(mmText(preferred.customWidthMm)) }
    var customH by remember { mutableStateOf(mmText(preferred.customHeightMm)) }
    val pageTweaks = remember { HashMap<String, TemplateSettings>() }
    val coverTweaks = remember { HashMap<String, PageStyle>() }
    var style by remember { mutableStateOf(state.prefs.newNoteStyle.takeUnless(PageStyle::isEmpty) ?: PageStyle(template = "lines")) }
    var coverOn by remember { mutableStateOf(false) }
    var coverStyle by remember { mutableStateOf(PageStyle()) }
    // A default template since taken out of the library leaves plain paper.
    LaunchedEffect(pages) {
        val key = style.template
        if (pages.isNotEmpty() && key != null && key != PageTemplates.NONE && pages.none { it.key == key }) style = PageStyle(pageColor = style.pageColor, template = PageTemplates.NONE)
    }
    LaunchedEffect(covers) {
        if (!coverOn && coverStyle.template == null) coverStyle = PageStyle(template = covers.firstOrNull()?.key)
    }
    var face by remember { mutableStateOf(NoteFace.PAGES) }
    var tag by remember { mutableStateOf<String?>(null) }
    var customOpen by remember { mutableStateOf(false) }
    var localNotice by remember { mutableStateOf<String?>(null) }

    val custom = size == PageSize.CUSTOM
    val range = PageSize.CUSTOM_MIN_MM..PageSize.CUSTOM_MAX_MM
    val cw = customW.toDoubleOrNull()?.takeIf { it in range }
    val ch = customH.toDoubleOrNull()?.takeIf { it in range }
    val pageMm = when {
        custom -> (cw ?: PageSize.A4.shortMm) to (ch ?: PageSize.A4.longMm)
        orientation == Orientation.PORTRAIT -> size.shortMm to size.longMm
        else -> size.longMm to size.shortMm
    }
    val portrait = pageMm.first <= pageMm.second
    val sizeOk = !custom || (cw != null && ch != null)

    val pageKey = style.template ?: PageTemplates.NONE
    val pageEntry = pages.firstOrNull { it.key == pageKey }
    val coverKey = coverStyle.template
    val coverEntry = covers.firstOrNull { it.key == coverKey }
    val hasCover = coverOn && coverEntry != null
    val canCustomize = face == NoteFace.PAGES || hasCover
    LaunchedEffect(canCustomize) { if (!canCustomize) customOpen = false }

    val faceTitle = when {
        face == NoteFace.PAGES -> pageEntry?.template?.name ?: text("plain_paper")
        hasCover -> coverEntry!!.template.name
        else -> text("no_cover")
    }

    val tags = remember(pages) {
        pages.flatMap { it.template.tags }.groupingBy { it }.eachCount().filter { it.value >= 2 }
            .entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }).map { it.key }
    }

    fun pickPage(key: String) {
        val oldKey = style.template ?: PageTemplates.NONE
        if (oldKey != key) {
            pageTweaks[oldKey] = style.settings
            val restored = pageTweaks[key] ?: TemplateSettings()
            style = PageStyle(pageColor = style.pageColor, template = key).withSettings(restored)
        }
        face = NoteFace.PAGES
    }

    fun pickCover(key: String) {
        if (coverKey != key) {
            coverKey?.let { coverTweaks[it] = coverStyle }
            coverStyle = coverTweaks[key] ?: PageStyle(template = key)
        }
        coverOn = true
        face = NoteFace.COVER
    }

    fun submit() {
        if (busy || importing || making != null || !sizeOk) return
        val stem = name.text.trim()
        onCreate(stem, LiteNoteSetup(pageMm.first, pageMm.second, style, coverStyle.takeIf { hasCover }))
    }

    fun selectImported(entry: TemplateCatalog.Entry) {
        localNotice = null
        tag = null
        adopted = entry
        catalogVersion++
        if (entry.template.kind == TemplateKind.COVER) pickCover(entry.key) else pickPage(entry.key)
        making = null
    }

    fun importTemplate(controller: UIViewController) {
        if (busy || importing) return
        filePicker.pick(controller, listOf(UTTypeData, UTTypeJSON)) { picked ->
            val copy = picked.single()
            importing = true
            scope.launch {
                try {
                    selectImported(withContext(Dispatchers.Default) { library.install(copy) })
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { localNotice = text("import_template_failed") }
                finally {
                    runCatching { KFiles.system.delete(copy) }
                    importing = false
                }
            }
        }
    }

    fun templateFromPicture(controller: UIViewController) {
        if (busy || importing) return
        val kind = if (face == NoteFace.COVER) TemplateKind.COVER else TemplateKind.PAGE
        IosImageInserter.presentPhotoPicker(controller) { bytes ->
            if (bytes == null) { localNotice = text("import_template_failed"); return@presentPhotoPicker }
            importing = true
            scope.launch {
                try {
                    selectImported(withContext(Dispatchers.Default) { library.fromPicture(bytes, kind, text("template_from_picture")) })
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { localNotice = text("import_template_failed") }
                finally { importing = false }
            }
        }
    }

    fun generateTemplate() {
        if (busy || importing) return
        focusManager.clearFocus()
        making = if (face == NoteFace.COVER) TemplateKind.COVER else TemplateKind.PAGE
    }

    fun copyGuide() {
        scope.launch {
            val guide = withContext(Dispatchers.Default) { runCatching { templateGuide() }.getOrNull() }
            if (guide != null) UIPasteboard.generalPasteboard.string = guide
            localNotice = text(if (guide == null) "ai_template_guide_failed" else "copied")
        }
    }

    fun removeImported(key: String) {
        scope.launch {
            withContext(Dispatchers.Default) {
                runCatching { KFiles.system.delete(state.root / ".xnote" / "templates" / "$key${TemplateCatalog.EXT}") }
            }
            if (adopted?.key == key) adopted = null
            if (pageKey == key) pickPage(PageTemplates.NONE)
            if (coverKey == key) coverOn = false
            catalogVersion++
        }
    }

    Dialog(onDismissRequest = { if (!busy && !importing) onClose() }, properties = DialogProperties(usePlatformDefaultWidth = false, usePlatformInsets = false)) {
        BoxWithConstraints(
            Modifier.fillMaxSize().background(p.backdrop).windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            val wide = maxWidth >= 720.dp
            Column(Modifier.fillMaxSize()) {
                // Top bar
                Row(
                    Modifier.fillMaxWidth().height(68.dp).padding(horizontal = if (wide) Space.s20 else Space.s12),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.s12),
                ) {
                    HomeIconButton(XnotesIcons.prev, text("close_new_note"), enabled = !busy && !importing) { onClose() }
                    Column(Modifier.weight(1f)) {
                        val fieldStyle = TextStyle(color = p.text, fontSize = if (wide) TextSize.heading else TextSize.title, fontWeight = FontWeight.Medium)
                        Box(Modifier.widthIn(max = 460.dp).fillMaxWidth().padding(vertical = Space.s4), contentAlignment = Alignment.CenterStart) {
                            if (name.text.isEmpty()) Label(unnamed, p.textDim, if (wide) TextSize.heading else TextSize.title)
                            BasicTextField(
                                value = name,
                                onValueChange = { name = it },
                                singleLine = true,
                                textStyle = fieldStyle,
                                cursorBrush = SolidColor(p.text),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                                modifier = Modifier.fillMaxWidth().semantics { contentDescription = text("new_note") },
                            )
                        }
                        Box(Modifier.widthIn(max = 460.dp).fillMaxWidth().height(HomeSize.hairline).background(p.border))
                        val shownError = error ?: localNotice
                        if (shownError != null) Label(shownError, p.text, TextSize.label, Modifier.padding(top = Space.s4), lines = 2)
                    }
                    DialogButton(text("create"), primary = true, enabled = !busy && !importing && sizeOk) { submit() }
                }

                Box(Modifier.fillMaxWidth().height(HomeSize.hairline).background(p.border))

                val handleSize: (PageSize) -> Unit = { next ->
                    if (next == PageSize.CUSTOM && !custom) {
                        customW = mmText(pageMm.first); customH = mmText(pageMm.second)
                    }
                    size = next
                }
                val handleOrientation: (Orientation) -> Unit = { next ->
                    if (custom && (next == Orientation.PORTRAIT) != portrait) {
                        val tmp = customW; customW = customH; customH = tmp
                    }
                    orientation = next
                }

                if (wide) {
                    Row(Modifier.weight(1f).fillMaxWidth().padding(horizontal = Space.s24), horizontalArrangement = Arrangement.spacedBy(Space.s24)) {
                        Column(
                            Modifier.width(340.dp).fillMaxHeight().verticalScroll(rememberScrollState()).padding(vertical = Space.s24),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(Space.s20),
                        ) {
                            PreviewSheets(
                                pageMm = pageMm, style = style, coverStyle = coverStyle, hasCover = hasCover,
                                face = face, catalog = available, dark = dark, maxW = 144.dp, maxH = 206.dp,
                                onPickCover = {
                                    face = NoteFace.COVER
                                    if (!coverOn && coverEntry != null) coverOn = true
                                },
                                onPickPages = { face = NoteFace.PAGES },
                            )
                            SizeControls(
                                size = size, portrait = portrait, pageMm = pageMm,
                                customW = customW, customH = customH, range = range,
                                onSize = handleSize,
                                onOrientation = handleOrientation,
                                onCustomW = { customW = it },
                                onCustomH = { customH = it },
                            )
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s12)) {
                                Label(faceTitle, p.text, TextSize.bodyLarge, Modifier.weight(1f), FontWeight.Medium)
                                if (canCustomize) {
                                    HomeChip(text("customize"), customOpen, XnotesIcons.sliders) { customOpen = !customOpen }
                                }
                            }
                            if (customOpen && canCustomize) {
                                CustomizeCard(
                                    entry = if (face == NoteFace.PAGES) pageEntry else coverEntry,
                                    current = if (face == NoteFace.PAGES) style else coverStyle,
                                    withPaper = face == NoteFace.PAGES,
                                    onChange = { next -> if (face == NoteFace.PAGES) style = next else coverStyle = next },
                                    onReset = {
                                        if (face == NoteFace.PAGES) style = PageStyle(template = style.template)
                                        else coverStyle = PageStyle(template = coverStyle.template)
                                    },
                                )
                            }
                        }

                        Box(Modifier.width(HomeSize.hairline).fillMaxHeight().background(p.border))

                        Column(Modifier.weight(1f).fillMaxHeight()) {
                            GalleryBar(face, tag, tags, onFace = { face = it }, onTag = { tag = it }, onImport = ::importTemplate, onPicture = ::templateFromPicture,
                            onGenerate = ::generateTemplate, onCopy = ::copyGuide)
                            TemplateGalleryGrid(
                                face = face, pageMm = pageMm, style = style, coverStyle = coverStyle,
                                hasCover = hasCover, pages = pages, covers = covers, tag = tag,
                                catalog = available, dark = dark,
                                onPickPage = ::pickPage, onPickCover = ::pickCover,
                                onClearCover = { coverOn = false; face = NoteFace.COVER },
                                onRemoveImported = ::removeImported,
                            )
                        }
                    }
                } else {
                    Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal = Space.s16)) {
                        Column(
                            Modifier.fillMaxWidth().padding(vertical = Space.s12),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(Space.s12),
                        ) {
                            PreviewSheets(
                                pageMm = pageMm, style = style, coverStyle = coverStyle, hasCover = hasCover,
                                face = face, catalog = available, dark = dark, maxW = 88.dp, maxH = 124.dp,
                                onPickCover = { face = NoteFace.COVER; if (!coverOn && coverEntry != null) coverOn = true },
                                onPickPages = { face = NoteFace.PAGES },
                            )
                            SizeControls(
                                size = size, portrait = portrait, pageMm = pageMm,
                                customW = customW, customH = customH, range = range,
                                onSize = handleSize,
                                onOrientation = handleOrientation,
                                onCustomW = { customW = it },
                                onCustomH = { customH = it },
                            )
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s12)) {
                                Label(faceTitle, p.text, TextSize.bodyLarge, Modifier.weight(1f), FontWeight.Medium)
                                if (canCustomize) {
                                    HomeChip(text("customize"), customOpen, XnotesIcons.sliders) { customOpen = !customOpen }
                                }
                            }
                            if (customOpen && canCustomize) {
                                CustomizeCard(
                                    entry = if (face == NoteFace.PAGES) pageEntry else coverEntry,
                                    current = if (face == NoteFace.PAGES) style else coverStyle,
                                    withPaper = face == NoteFace.PAGES,
                                    onChange = { next -> if (face == NoteFace.PAGES) style = next else coverStyle = next },
                                    onReset = {
                                        if (face == NoteFace.PAGES) style = PageStyle(template = style.template)
                                        else coverStyle = PageStyle(template = coverStyle.template)
                                    },
                                )
                            }
                        }
                        GalleryBar(face, tag, tags, onFace = { face = it }, onTag = { tag = it }, onImport = ::importTemplate, onPicture = ::templateFromPicture,
                            onGenerate = ::generateTemplate, onCopy = ::copyGuide)
                        TemplateGalleryGrid(
                            face = face, pageMm = pageMm, style = style, coverStyle = coverStyle,
                            hasCover = hasCover, pages = pages, covers = covers, tag = tag,
                            catalog = available, dark = dark,
                            onPickPage = ::pickPage, onPickCover = ::pickCover,
                            onClearCover = { coverOn = false; face = NoteFace.COVER },
                            onRemoveImported = ::removeImported,
                        )
                    }
                }
            }
        }
    }
    making?.let { kind ->
        AiTemplateDialog(kind, library, dark, ::selectImported) { making = null }
    }
}

@Composable
private fun PreviewSheets(
    pageMm: Pair<Double, Double>,
    style: PageStyle,
    coverStyle: PageStyle,
    hasCover: Boolean,
    face: NoteFace,
    catalog: TemplateCatalog,
    dark: Boolean,
    maxW: Dp,
    maxH: Dp,
    onPickCover: () -> Unit,
    onPickPages: () -> Unit,
) {
    val p = LocalHome.current
    val aspect = (pageMm.second / pageMm.first).coerceIn(0.4, 2.5).toFloat()
    var w = maxW
    var h = w * aspect
    if (h > maxH) {
        h = maxH
        w = maxH / aspect
    }
    val setup = remember(pageMm, style, coverStyle, hasCover) {
        LiteNoteSetup(pageMm.first, pageMm.second, style, coverStyle.takeIf { hasCover })
    }
    Row(horizontalArrangement = Arrangement.spacedBy(Space.s24), verticalAlignment = Alignment.Bottom) {
        SheetChoice(text(if (hasCover) "cover" else "no_cover"), face == NoteFace.COVER, onPickCover) {
            if (hasCover) {
                RenderedSheet(setup, catalog, cover = true, edge = 420, dark = dark, keep = false, Modifier.size(w, h))
            } else {
                DashedSheet(w, h) { Icon(XnotesIcons.plus, p.textDim, 22.dp) }
            }
        }
        SheetChoice(text("pages"), face == NoteFace.PAGES, onPickPages) {
            val lift = 4.dp
            val pw = (w - lift).coerceAtLeast(24.dp)
            val ph = pw * aspect
            Box(Modifier.size(w, ph + lift)) {
                Box(Modifier.offset(lift, lift).size(pw, ph).background(p.surface).border(HomeSize.hairline, p.border))
                RenderedSheet(setup, catalog, cover = false, edge = 420, dark = dark, keep = false, Modifier.size(pw, ph))
            }
        }
    }
}

@Composable
private fun SheetChoice(label: String, chosen: Boolean, onClick: () -> Unit, content: @Composable () -> Unit) {
    val p = LocalHome.current
    val ring = RoundedCornerShape(6.dp)
    Column(
        Modifier.clip(ring).clickable(role = Role.Button, onClick = onClick).semantics { selected = chosen }.padding(Space.s4),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Space.s8),
    ) {
        Box(Modifier.border(if (chosen) 2.dp else 0.dp, if (chosen) p.text else Color.Transparent, ring).padding(Space.s4)) { content() }
        Label(label, if (chosen) p.text else p.textDim, TextSize.body, weight = if (chosen) FontWeight.Medium else null)
    }
}

@Composable
private fun DashedSheet(w: Dp, h: Dp, content: @Composable () -> Unit) {
    val dim = LocalHome.current.textDim
    Box(
        Modifier.size(w, h).drawBehind {
            drawRoundRect(
                color = dim.copy(alpha = 0.55f),
                cornerRadius = CornerRadius(3.dp.toPx()),
                style = Stroke(1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx()))),
            )
        },
        contentAlignment = Alignment.Center,
    ) { content() }
}

@Composable
internal fun RenderedSheet(
    setup: LiteNoteSetup,
    catalog: TemplateCatalog,
    cover: Boolean,
    edge: Int,
    dark: Boolean,
    keep: Boolean,
    modifier: Modifier,
) {
    val p = LocalHome.current
    val bmp by produceState<ImageBitmap?>(null, setup, catalog, cover, edge, dark) {
        value = NotePreviewCache.render(setup, catalog, cover, edge, dark, keep)
    }
    Box(modifier.background(p.paper).border(HomeSize.hairline, p.border)) {
        val img = bmp
        if (img != null) Image(img, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }
}

@Composable
internal fun SizeControls(
    size: PageSize,
    portrait: Boolean,
    pageMm: Pair<Double, Double>,
    customW: String,
    customH: String,
    range: ClosedFloatingPointRange<Double>,
    onSize: (PageSize) -> Unit,
    onOrientation: (Orientation) -> Unit,
    onCustomW: (String) -> Unit,
    onCustomH: (String) -> Unit,
) {
    val p = LocalHome.current
    val custom = size == PageSize.CUSTOM
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Space.s8)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
            var open by remember { mutableStateOf(false) }
            val pillShape = uiShape(HomeSize.chipCorner)
            Box {
                Row(
                    Modifier.height(MinTouchTarget).clip(pillShape).background(p.surface).border(HomeSize.hairline, p.border, pillShape)
                        .clickable(role = Role.DropdownList) { open = true }.padding(start = Space.s16, end = Space.s12),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.s8),
                ) {
                    Label(if (size == PageSize.CUSTOM) text("custom_size") else size.displayName, p.text, TextSize.bodyLarge)
                    if (!custom) Label("${pageMm.first.roundToInt()} × ${pageMm.second.roundToInt()} mm", p.textDim, TextSize.body)
                    Icon(XnotesIcons.chevronDown, p.textDim, 16.dp)
                }
                if (open) HomeMenu({ open = false }, width = 250.dp) {
                    val ordered = PageSize.entries.filter { it != PageSize.CUSTOM } + PageSize.CUSTOM
                    ordered.forEach { s ->
                        val dims = if (s == PageSize.CUSTOM) "" else {
                            val (a, b) = if (portrait) s.shortMm to s.longMm else s.longMm to s.shortMm
                            "  ${a.roundToInt()}×${b.roundToInt()} mm"
                        }
                        val label = (if (s == PageSize.CUSTOM) text("custom_size") else s.displayName) + dims
                        MenuRow(label, chosen = s == size) { open = false; onSize(s) }
                    }
                }
            }
            Row(Modifier.height(MinTouchTarget).clip(pillShape).border(HomeSize.hairline, p.border, pillShape).background(p.surface)) {
                listOf(Orientation.PORTRAIT to true, Orientation.LANDSCAPE to false).forEach { (o, isPort) ->
                    val on = portrait == isPort
                    Box(
                        Modifier.size(MinTouchTarget, MinTouchTarget).background(if (on) p.selectionBackground else Color.Transparent)
                            .clickable(role = Role.Button) { onOrientation(o) }
                            .semantics {
                                contentDescription = text(if (isPort) "orientation_portrait" else "orientation_landscape")
                                selected = on
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier.size(if (isPort) 11.dp else 15.dp, if (isPort) 15.dp else 11.dp)
                                .border(1.5.dp, if (on) p.selectionForeground else p.textDim, RoundedCornerShape(2.dp))
                        )
                    }
                }
            }
        }
        if (custom) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s6)) {
                MmInput(customW, text("width_mm"), range, onCustomW)
                Label("×", p.textDim, TextSize.body)
                MmInput(customH, text("height_mm"), range, onCustomH)
                Label("mm", p.textDim, TextSize.body)
            }
            val valid = customW.toDoubleOrNull()?.let { it in range } == true && customH.toDoubleOrNull()?.let { it in range } == true
            if (!valid) Label(fmt("custom_size_range", mmText(range.start), mmText(range.endInclusive)), p.textDim, TextSize.label)
        }
    }
}

@Composable
private fun MmInput(value: String, desc: String, range: ClosedFloatingPointRange<Double>, onChange: (String) -> Unit) {
    val p = LocalHome.current
    val ok = value.toDoubleOrNull()?.let { it in range } == true
    val shape = uiShape(HomeSize.chipCorner)
    Box(
        Modifier.width(76.dp).height(40.dp).clip(shape).background(p.surface)
            .border(if (ok) HomeSize.hairline else 1.5.dp, if (ok) p.border else p.text, shape),
        contentAlignment = Alignment.Center,
    ) {
        BasicTextField(
            value = value,
            onValueChange = onChange,
            singleLine = true,
            textStyle = TextStyle(color = p.text, fontSize = TextSize.bodyLarge, textAlign = TextAlign.Center),
            cursorBrush = SolidColor(p.text),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
            modifier = Modifier.fillMaxWidth().padding(horizontal = Space.s8).semantics { contentDescription = desc },
        )
    }
}

@Composable
private fun CustomizeCard(
    entry: TemplateCatalog.Entry?,
    current: PageStyle,
    withPaper: Boolean,
    onChange: (PageStyle) -> Unit,
    onReset: () -> Unit,
) {
    val p = LocalHome.current
    val shape = uiShape(HomeSize.tileCorner)
    Column(
        Modifier.fillMaxWidth().clip(shape).background(p.surface).border(HomeSize.hairline, p.border, shape).padding(Space.s12),
        verticalArrangement = Arrangement.spacedBy(Space.s12),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Label(text("customize"), p.text, TextSize.bodyLarge, Modifier.weight(1f), FontWeight.SemiBold)
            HomeChip(text("reset"), false) { onReset() }
        }
        if (withPaper) {
            Label(text("paper_colour"), p.textDim, TextSize.label, weight = FontWeight.Medium)
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s4), verticalAlignment = Alignment.CenterVertically) {
                PAPER_CHOICES.forEach { choice ->
                    val chosen = current.pageColor == choice
                    Box(
                        Modifier.size(MinTouchTarget).clip(CircleShape)
                            .clickable(role = Role.Button) { onChange(current.copy(pageColor = choice)) }
                            .semantics {
                                selected = chosen
                                if (choice == null) contentDescription = text("paper_theme")
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier.size(32.dp).clip(CircleShape)
                                .background(choice?.let { Color(it.r, it.g, it.b) } ?: Color.White)
                                .then(
                                    if (choice == null) Modifier.drawBehind {
                                        drawArc(Color.Black, startAngle = -90f, sweepAngle = 180f, useCenter = true)
                                    } else Modifier
                                )
                                .border(if (chosen) 2.dp else HomeSize.hairline, if (chosen) p.text else p.border, CircleShape),
                        )
                    }
                }
            }
        }
        entry?.template?.params?.forEach { param ->
            ParamControl(param, current.settings) { nextSettings -> onChange(current.withSettings(nextSettings)) }
        }
    }
}

@Composable
internal fun ParamControl(param: TemplateParam, settings: TemplateSettings, onChange: (TemplateSettings) -> Unit) {
    val p = LocalHome.current
    val title = param.label?.ifBlank { null } ?: param.name
    when (param.type) {
        ParamType.COLOR -> {
            var open by remember { mutableStateOf(false) }
            val currentColors = settings.colors.orEmpty()
            val current = currentColors[param.name] ?: param.defaultColor ?: Rgba(128, 128, 128)
            Row(Modifier.fillMaxWidth().heightIn(min = MinTouchTarget), verticalAlignment = Alignment.CenterVertically) {
                Label(title, p.text, TextSize.body, Modifier.weight(1f))
                Box {
                    Box(
                        Modifier.size(MinTouchTarget).clip(CircleShape).clickable(role = Role.Button) { open = true },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier.size(28.dp).clip(CircleShape).background(Color(current.r, current.g, current.b))
                                .border(HomeSize.hairline, p.border, CircleShape)
                        )
                    }
                    if (open) HomeMenu({ open = false }, width = HomeSize.colorMenuWidth) {
                        ColorCodeChoices { picked ->
                            open = false
                            val next = if (picked == null) currentColors - param.name else currentColors + (param.name to picked)
                            onChange(settings.copy(colors = next.ifEmpty { null }))
                        }
                    }
                }
            }
        }
        ParamType.LENGTH, ParamType.NUMBER, ParamType.INTEGER -> {
            val currentParams = settings.params.orEmpty()
            val isSpacing = param.role == TemplateParam.ROLE_SPACING
            val rawValue = if (isSpacing) settings.spacing?.let { it * 25.4 / 150.0 } ?: currentParams[param.name] else currentParams[param.name]
            val v = param.clamp(rawValue ?: param.default)
            val display = if (param.type == ParamType.INTEGER || v == floor(v)) "${v.roundToInt()}" else mmText(v)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
                Label("$title ($display)", p.text, TextSize.body, Modifier.weight(1f))
                fun applyValue(nextVal: Double) {
                    val clamped = param.clamp(nextVal)
                    if (isSpacing) {
                        onChange(settings.copy(spacing = clamped * 150.0 / 25.4, params = (currentParams - param.name).ifEmpty { null }))
                    } else {
                        onChange(settings.copy(params = currentParams + (param.name to clamped)))
                    }
                }
                HomeChip("−", false) {
                    val step = param.step ?: if (param.type == ParamType.INTEGER) 1.0 else 0.5
                    applyValue(v - step)
                }
                HomeChip("+", false) {
                    val step = param.step ?: if (param.type == ParamType.INTEGER) 1.0 else 0.5
                    applyValue(v + step)
                }
            }
        }
    }
}

@Composable
private fun GalleryBar(
    face: NoteFace,
    tag: String?,
    tags: List<String>,
    onFace: (NoteFace) -> Unit,
    onTag: (String?) -> Unit,
    onImport: (UIViewController) -> Unit,
    onPicture: (UIViewController) -> Unit,
    onGenerate: () -> Unit,
    onCopy: () -> Unit,
) {
    val p = LocalHome.current
    val controller = LocalUIViewController.current
    val segShape = uiShape(HomeSize.chipCorner)
    BoxWithConstraints(Modifier.fillMaxWidth().height(56.dp)) {
        val segment = ((maxWidth - MinTouchTarget * 2 - Space.s8 * 3) / 2).coerceIn(MinTouchTarget, 96.dp)
        val filters = maxWidth - segment * 2 - MinTouchTarget - Space.s8 * 3
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
            Row(Modifier.height(MinTouchTarget).clip(segShape).border(HomeSize.hairline, p.border, segShape).background(p.surface)) {
                listOf(NoteFace.PAGES to "pages", NoteFace.COVER to "cover").forEach { (f, key) ->
                    val on = face == f
                    Box(
                        Modifier.width(segment).fillMaxHeight().background(if (on) p.selectionBackground else Color.Transparent)
                            .clickable(role = Role.Tab) { onFace(f) }.semantics { selected = on },
                        contentAlignment = Alignment.Center,
                    ) {
                        Label(text(key), if (on) p.selectionForeground else p.text, TextSize.body, weight = FontWeight.Medium)
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            if (face == NoteFace.PAGES && tags.isNotEmpty()) {
                var open by remember { mutableStateOf(false) }
                Box {
                    val label = tag?.replaceFirstChar { it.uppercase() } ?: text("all_templates")
                    Box(Modifier.widthIn(min = MinTouchTarget, max = filters.coerceAtLeast(MinTouchTarget))
                        .height(MinTouchTarget).clip(segShape)
                        .background(if (tag == null) p.surface else p.selectionBackground)
                        .border(HomeSize.hairline, p.border, segShape)
                        .clickable(role = Role.Button) { open = true }.semantics { contentDescription = label },
                        contentAlignment = Alignment.Center) {
                        val color = if (tag == null) p.text else p.selectionForeground
                        if (filters < 128.dp) Icon(XnotesIcons.filter, color, HomeSize.navIcon)
                        else Row(Modifier.padding(horizontal = Space.s12), verticalAlignment = Alignment.CenterVertically) {
                            Label(label, color, TextSize.body, Modifier.weight(1f, fill = false))
                            Spacer(Modifier.width(Space.s4))
                            Icon(XnotesIcons.chevronDown, color, 16.dp)
                        }
                    }
                    if (open) HomeMenu({ open = false }) {
                        MenuRow(text("all_templates"), chosen = tag == null) { open = false; onTag(null) }
                        tags.forEach { t ->
                            MenuRow(t.replaceFirstChar { it.uppercase() }, chosen = tag == t) { open = false; onTag(t) }
                        }
                    }
                }
            }
            var add by remember { mutableStateOf(false) }
            Box {
                Box(Modifier.size(MinTouchTarget).clip(CircleShape).clickable(role = Role.Button) { add = true }
                    .semantics { contentDescription = text("add_template") }, contentAlignment = Alignment.Center) {
                    Icon(XnotesIcons.plus, p.text, HomeSize.navIcon)
                }
                if (add) HomeMenu({ add = false }, width = 284.dp) {
                    MenuRow(text("ai_make_template"), XnotesIcons.ai) { add = false; onGenerate() }
                    MenuRow(text("import_template"), XnotesIcons.importDoc) { add = false; onImport(controller) }
                    MenuRow(text(if (face == NoteFace.COVER) "cover_from_image" else "page_from_image"), XnotesIcons.image) { add = false; onPicture(controller) }
                    MenuRow(text("ai_template_guide"), XnotesIcons.copy) { add = false; onCopy() }
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.TemplateGalleryGrid(
    face: NoteFace,
    pageMm: Pair<Double, Double>,
    style: PageStyle,
    coverStyle: PageStyle,
    hasCover: Boolean,
    pages: List<TemplateCatalog.Entry>,
    covers: List<TemplateCatalog.Entry>,
    tag: String?,
    catalog: TemplateCatalog,
    dark: Boolean,
    onPickPage: (String) -> Unit,
    onPickCover: (String) -> Unit,
    onClearCover: () -> Unit,
    onRemoveImported: (String) -> Unit,
) {
    val p = LocalHome.current
    val pageKey = style.template ?: PageTemplates.NONE
    val coverKey = coverStyle.template
    val aspect = (pageMm.first / pageMm.second).coerceIn(0.4, 2.5).toFloat()

    LazyVerticalGrid(
        columns = GridCells.Adaptive(112.dp),
        modifier = Modifier.weight(1f).fillMaxWidth(),
        contentPadding = PaddingValues(top = Space.s12, bottom = Space.s32),
        horizontalArrangement = Arrangement.spacedBy(Space.s16),
        verticalArrangement = Arrangement.spacedBy(Space.s16),
    ) {
        if (face == NoteFace.PAGES) {
            val matches = { e: TemplateCatalog.Entry -> tag == null || tag in e.template.tags }
            val bundled = pages.filter { it.source != TemplateCatalog.Source.IMPORTED && matches(it) }
            val imported = pages.filter { it.source == TemplateCatalog.Source.IMPORTED && matches(it) }
            if (tag == null) {
                item(key = "none") {
                    TemplateGalleryTile(text("none"), pageKey == PageTemplates.NONE, aspect, onClick = { onPickPage(PageTemplates.NONE) }, onRemove = null) {
                        Box(Modifier.fillMaxSize().background(p.paper))
                    }
                }
            }
            items(bundled, key = { it.key }) { e ->
                val setup = remember(pageMm, e.key, style.pageColor) {
                    LiteNoteSetup(pageMm.first, pageMm.second, PageStyle(pageColor = style.pageColor, template = e.key))
                }
                TemplateGalleryTile(e.template.name, pageKey == e.key, aspect, onClick = { onPickPage(e.key) }, onRemove = null) {
                    RenderedSheet(setup, catalog, cover = false, edge = 240, dark = dark, keep = true, Modifier.fillMaxSize())
                }
            }
            if (imported.isNotEmpty()) {
                item(key = "hdr-imported", span = { GridItemSpan(maxLineSpan) }) {
                    Label(text("templates_imported"), p.textDim, TextSize.label, Modifier.padding(top = Space.s8), FontWeight.Medium)
                }
                items(imported, key = { it.key }) { e ->
                    val setup = remember(pageMm, e.key, style.pageColor) {
                        LiteNoteSetup(pageMm.first, pageMm.second, PageStyle(pageColor = style.pageColor, template = e.key))
                    }
                    TemplateGalleryTile(e.template.name, pageKey == e.key, aspect, onClick = { onPickPage(e.key) }, onRemove = { onRemoveImported(e.key) }) {
                        RenderedSheet(setup, catalog, cover = false, edge = 240, dark = dark, keep = true, Modifier.fillMaxSize())
                    }
                }
            }
        } else {
            val bundled = covers.filter { it.source != TemplateCatalog.Source.IMPORTED }
            val imported = covers.filter { it.source == TemplateCatalog.Source.IMPORTED }
            item(key = "no-cover") {
                TemplateGalleryTile(text("none"), !hasCover, aspect, onClick = onClearCover, onRemove = null, framed = false) {
                    DashedSheet(100.dp, 140.dp) {}
                }
            }
            items(bundled, key = { it.key }) { e ->
                val setup = remember(pageMm, e.key) {
                    LiteNoteSetup(pageMm.first, pageMm.second, PageStyle(), PageStyle(template = e.key))
                }
                TemplateGalleryTile(e.template.name, hasCover && coverKey == e.key, aspect, onClick = { onPickCover(e.key) }, onRemove = null) {
                    RenderedSheet(setup, catalog, cover = true, edge = 240, dark = dark, keep = true, Modifier.fillMaxSize())
                }
            }
            if (imported.isNotEmpty()) {
                item(key = "hdr-cover-imported", span = { GridItemSpan(maxLineSpan) }) {
                    Label(text("templates_imported"), p.textDim, TextSize.label, Modifier.padding(top = Space.s8), FontWeight.Medium)
                }
                items(imported, key = { it.key }) { e ->
                    val setup = remember(pageMm, e.key) {
                        LiteNoteSetup(pageMm.first, pageMm.second, PageStyle(), PageStyle(template = e.key))
                    }
                    TemplateGalleryTile(e.template.name, hasCover && coverKey == e.key, aspect, onClick = { onPickCover(e.key) }, onRemove = { onRemoveImported(e.key) }) {
                        RenderedSheet(setup, catalog, cover = true, edge = 240, dark = dark, keep = true, Modifier.fillMaxSize())
                    }
                }
            }
        }
    }
}

@Composable
internal fun TemplateGalleryTile(
    label: String,
    chosen: Boolean,
    aspect: Float,
    onClick: () -> Unit,
    onRemove: (() -> Unit)?,
    framed: Boolean = true,
    onKeep: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    val p = LocalHome.current
    var menu by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).semantics { selected = chosen }
            .combinedClickable(role = Role.Button, onClick = onClick, onLongClick = if (onRemove != null || onKeep != null) ({ menu = true }) else null),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.fillMaxWidth().border(if (chosen) 2.dp else 0.dp, if (chosen) p.text else Color.Transparent, RoundedCornerShape(7.dp)).padding(Space.s6)) {
            Box(
                Modifier.fillMaxWidth().aspectRatio(aspect).clip(RoundedCornerShape(3.dp))
                    .then(if (framed) Modifier.border(HomeSize.hairline, p.border, RoundedCornerShape(3.dp)) else Modifier),
                contentAlignment = Alignment.Center,
                content = content,
            )
        }
        Spacer(Modifier.height(Space.s4))
        Label(label, if (chosen) p.text else p.textDim, TextSize.label, Modifier.fillMaxWidth(), if (chosen) FontWeight.Medium else null, align = TextAlign.Center)
        if (menu) {
            HomeMenu({ menu = false }) {
                if (onKeep != null) MenuRow(text("keep_template"), XnotesIcons.save) { menu = false; onKeep() }
                if (onRemove != null) MenuRow(text("remove_template"), XnotesIcons.trash) { menu = false; onRemove() }
            }
        }
    }
}
