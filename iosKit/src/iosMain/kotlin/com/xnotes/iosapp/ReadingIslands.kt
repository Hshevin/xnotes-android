package com.xnotes.iosapp

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.launch
import kotlin.math.abs
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.xnotes.core.model.PageNumbering
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.MenuSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.iosapp.ui.theme.ToolbarPalette
import com.xnotes.iosapp.ui.theme.ToolbarSize
import kotlin.math.roundToInt

private const val ISLAND_START = "reading_start"
private const val ISLAND_TITLE = "reading_title"
private const val ISLAND_END = "reading_end"

private val BOTTOM_MAX_WIDTH = 560.dp
private val TITLE_MIN_WIDTH = 120.dp
private val TITLE_GAP = Space.s8
private val SCRUB_INSET = Space.s12
private val PAGE_NUMBER_MIN_WIDTH = 72.dp
private val PAGE_FIELD_MIN_WIDTH = 48.dp
private val PAGE_FIELD_MAX_WIDTH = 84.dp
private val PAGE_FIELD_HEIGHT = 34.dp
private val SMALL_ICON_SIZE = 18.dp

/**
 * Floating monochrome reading-mode islands matching Android's ReadingIslands:
 * three top capsules (navigation/panels, title, edit/settings) and a bottom
 * page-navigation capsule with inline page jump and real-time scrubber.
 */
@Composable
internal fun ReadingIslandsOverlay(
    filename: String,
    editor: InkEditor,
    dark: Boolean,
    titleStyle: TextStyle,
    backToMap: (() -> Unit)?,
    back: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!editor.readingMode) return
    val doc = editor.session.note ?: return
    if (doc.pages.isEmpty()) return

    val palette = ToolbarPalette.forTheme(dark)
    editor.revision
    val pageCount = doc.pages.size
    val lastIndex = (pageCount - 1).coerceAtLeast(0)
    val currentIndex = editor.panels.page?.let(doc.pages::indexOf)?.takeIf { it >= 0 } ?: 0

    var scrubIndex by remember(doc) { mutableIntStateOf(-1) }
    val scrubbing = scrubIndex >= 0
    val shownIndex = (if (scrubbing) scrubIndex else currentIndex).coerceIn(0, lastIndex)

    var editingPage by remember(doc) { mutableStateOf(false) }
    var pageInput by remember(doc) { mutableStateOf(TextFieldValue("")) }

    val numbering = PageNumbering(pageCount, doc.bodyStartPage ?: 0)
    val byBody = AppPreferences.preferBodyPageNumbers && numbering.hasBodyOffset
    val shownLabel = numbering.displayLabel(shownIndex, byBody)
    val shownTotal = numbering.displayTotal(shownIndex, byBody)

    fun jumpToIndex(targetIdx: Int) {
        val clamped = targetIdx.coerceIn(0, lastIndex)
        val targetPage = doc.pages.getOrNull(clamped) ?: return
        editor.panels.page = targetPage
        editor.panels.scrollTo?.invoke(targetPage)
    }

    fun submitPageJump() {
        val raw = pageInput.text.trim()
        val targetIdx = if (raw.isEmpty()) {
            null
        } else if (byBody) {
            numbering.resolve(raw)
        } else {
            numbering.resolveAbsolute(raw)
        }
        if (targetIdx != null && targetIdx in doc.pages.indices) {
            jumpToIndex(targetIdx)
        }
        editingPage = false
    }

    Box(modifier.fillMaxSize()) {
        TopReadingIslands(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .padding(top = Space.s12, start = Space.s12, end = Space.s12),
        ) {
            // Top-left island: Back, optional Back to map, Pages, optional PDF Contents, Search.
            ReadingIsland(palette, Modifier.layoutId(ISLAND_START)) {
                ToolbarIcon(ToolbarButton.BACK, palette, onClick = back)
                if (backToMap != null) {
                    IslandActionPill(
                        icon = XnotesIcons.mindMap,
                        label = text("map2_back_to_map"),
                        palette = palette,
                        titleStyle = titleStyle,
                        enabled = !editor.active,
                        onClick = backToMap,
                    )
                }
                val pagesShown = editor.panels.shown == Panel.PAGES
                ToolbarIcon(ToolbarButton.PAGES, palette, chosen = pagesShown) {
                    editor.panels.shown = if (pagesShown) null else Panel.PAGES
                }
                if (editor.hasPdf) {
                    val contentsShown = editor.panels.shown == Panel.CONTENTS
                    ToolbarIcon(ToolbarButton.CONTENTS, palette, chosen = contentsShown) {
                        editor.panels.shown = if (contentsShown) null else Panel.CONTENTS
                    }
                }
                ToolbarIcon(ToolbarButton.SEARCH, palette, chosen = editor.search.open) {
                    if (editor.search.open) editor.search.close() else editor.search.show()
                }
            }

            // Top-center island: Open-book icon + single-line ellipsized document name.
            ReadingIsland(
                palette = palette,
                modifier = Modifier.layoutId(ISLAND_TITLE),
                horizontalPadding = Space.s16,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.s8),
                ) {
                    Image(
                        XnotesIcons.bookOpen,
                        contentDescription = null,
                        modifier = Modifier.size(SMALL_ICON_SIZE),
                        colorFilter = ColorFilter.tint(palette.text),
                    )
                    BasicText(
                        filename.ifBlank { text("untitled") },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = titleStyle.copy(
                            color = palette.text,
                            fontSize = TextSize.bodyLarge,
                            fontWeight = FontWeight.Medium,
                        ),
                    )
                }
            }

            // Top-right island: Exit reading mode pill + Settings button (shares SettingsButton popup).
            ReadingIsland(palette, Modifier.layoutId(ISLAND_END)) {
                IslandActionPill(
                    icon = XnotesIcons.edit,
                    label = text("edit"),
                    palette = palette,
                    titleStyle = titleStyle,
                    enabled = !editor.active,
                    onClick = { editor.toggleReadingMode() },
                )
                LocalWorkspace.current?.takeIf { it.trayHost === editor }?.let { AddToTray(it, palette) }
                SettingsButton(editor, palette)
            }
        }

        // Bottom centered island: Prev, inline page number/jump input, real-time scrubber, Next.
        val bottomModifier = Modifier
            .align(Alignment.BottomCenter)
            .padding(start = Space.s12, end = Space.s12, bottom = Space.s16)
            .widthIn(max = BOTTOM_MAX_WIDTH)
            .then(if (pageCount > 1) Modifier.fillMaxWidth() else Modifier)

        ReadingIsland(palette, bottomModifier) {
            ReadingIconButton(
                icon = XnotesIcons.prev,
                label = text("previous"),
                palette = palette,
                enabled = shownIndex > 0,
            ) {
                editingPage = false
                jumpToIndex(shownIndex - 1)
            }

            if (editingPage) {
                InlinePageJumpField(
                    value = pageInput,
                    onValueChange = { pageInput = it },
                    totalLabel = shownTotal,
                    allowRoman = byBody && numbering.start > 0,
                    palette = palette,
                    titleStyle = titleStyle,
                    onSubmit = ::submitPageJump,
                    onCancel = { editingPage = false },
                )
            } else {
                PageNumberTrigger(
                    label = shownLabel,
                    total = shownTotal,
                    palette = palette,
                    titleStyle = titleStyle,
                ) {
                    val currentLabel = numbering.displayLabel(currentIndex, byBody)
                    pageInput = TextFieldValue(currentLabel, TextRange(0, currentLabel.length))
                    editingPage = true
                }
            }

            if (pageCount > 1) {
                ReadingPageScrubber(
                    index = shownIndex,
                    lastIndex = lastIndex,
                    scrubbing = scrubbing,
                    label = shownLabel,
                    total = shownTotal,
                    palette = palette,
                    onScrub = { nextIdx ->
                        editingPage = false
                        if (nextIdx != scrubIndex) {
                            scrubIndex = nextIdx
                            jumpToIndex(nextIdx)
                        }
                    },
                    onLetGo = {
                        val finalIdx = scrubIndex
                        scrubIndex = -1
                        if (finalIdx >= 0) jumpToIndex(finalIdx)
                    },
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = Space.s4),
                )
            }

            ReadingIconButton(
                icon = XnotesIcons.next,
                label = text("next"),
                palette = palette,
                enabled = shownIndex < lastIndex,
            ) {
                editingPage = false
                jumpToIndex(shownIndex + 1)
            }
        }
    }
}

/**
 * Top three-island layout: pins start and end capsules to opposite edges, centers the title
 * capsule in the middle when there is enough room, or drops it gracefully on narrow widths.
 */
@Composable
private fun TopReadingIslands(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Layout(content = content, modifier = modifier) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val start = measurables.firstOrNull { it.layoutId == ISLAND_START }?.measure(loose)
        val end = measurables.firstOrNull { it.layoutId == ISLAND_END }?.measure(loose)
        val startW = start?.width ?: 0
        val endW = end?.width ?: 0
        val gapPx = TITLE_GAP.roundToPx()
        val minTitlePx = TITLE_MIN_WIDTH.roundToPx()

        val centeredSide = maxOf(startW, endW) + gapPx
        val centeredRoom = constraints.maxWidth - 2 * centeredSide
        val availableRoom = constraints.maxWidth - startW - endW - 2 * gapPx

        val title = when {
            centeredRoom >= minTitlePx ->
                measurables.firstOrNull { it.layoutId == ISLAND_TITLE }
                    ?.measure(loose.copy(maxWidth = centeredRoom))
            availableRoom >= minTitlePx ->
                measurables.firstOrNull { it.layoutId == ISLAND_TITLE }
                    ?.measure(loose.copy(maxWidth = availableRoom))
            else -> null
        }

        val height = maxOf(start?.height ?: 0, end?.height ?: 0, title?.height ?: 0)
        layout(constraints.maxWidth, height) {
            start?.place(0, (height - start.height) / 2)
            title?.let { placed ->
                val x = if (centeredRoom >= minTitlePx) {
                    (constraints.maxWidth - placed.width) / 2
                } else {
                    startW + gapPx + (availableRoom - placed.width) / 2
                }
                placed.place(x, (height - placed.height) / 2)
            }
            end?.place(constraints.maxWidth - end.width, (height - end.height) / 2)
        }
    }
}

/** Monochrome floating pill island that holds touches so taps between buttons never leak through. */
@Composable
private fun ReadingIsland(
    palette: ToolbarPalette,
    modifier: Modifier = Modifier,
    horizontalPadding: androidx.compose.ui.unit.Dp = Space.s4,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier
            .height(ToolbarSize.bar)
            .clip(CircleShape)
            .background(palette.menu)
            .border(MenuSize.hairline, palette.border, CircleShape)
            .keepsTouches()
            .padding(horizontal = horizontalPadding),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

/** Consumes stray pointer events landing on an island's padding between controls. */
private fun Modifier.keepsTouches(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            awaitPointerEvent()
        }
    }
}

/** Compact monochrome capsule button inside a reading island with a >= 48 dp touch target. */
@Composable
private fun IslandActionPill(
    icon: ImageVector,
    label: String,
    palette: ToolbarPalette,
    titleStyle: TextStyle,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .heightIn(min = MinTouchTarget)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = Space.s4),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .height(ToolbarSize.circle)
                .clip(CircleShape)
                .background(palette.fill)
                .border(MenuSize.hairline, palette.border, CircleShape)
                .padding(horizontal = Space.s12),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.s6),
        ) {
            Image(
                icon,
                contentDescription = null,
                modifier = Modifier.size(SMALL_ICON_SIZE),
                colorFilter = ColorFilter.tint(if (enabled) palette.text else palette.disabled),
            )
            BasicText(
                label,
                maxLines = 1,
                style = titleStyle.copy(
                    color = if (enabled) palette.text else palette.disabled,
                    fontSize = TextSize.body,
                    fontWeight = FontWeight.Medium,
                ),
            )
        }
    }
}

/** Icon button inside the bottom reading island matching ToolbarSize.button (52 dp). */
@Composable
private fun ReadingIconButton(
    icon: ImageVector,
    label: String,
    palette: ToolbarPalette,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .size(ToolbarSize.button)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            icon,
            contentDescription = null,
            modifier = Modifier.size(ToolbarSize.icon),
            colorFilter = ColorFilter.tint(if (enabled) palette.text else palette.disabled),
        )
    }
}

/** Tappable current/total page indicator that turns into an inline jump field on tap. */
@Composable
private fun PageNumberTrigger(
    label: String,
    total: String,
    palette: ToolbarPalette,
    titleStyle: TextStyle,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .widthIn(min = PAGE_NUMBER_MIN_WIDTH)
            .heightIn(min = MinTouchTarget)
            .clip(RoundedCornerShape(Space.s8))
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = text("page_jump_title") }
            .padding(horizontal = Space.s8),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            label,
            style = titleStyle.copy(
                color = palette.text,
                fontSize = TextSize.bodyLarge,
                fontWeight = FontWeight.Medium,
                fontFeatureSettings = "tnum",
            ),
        )
        BasicText(
            " / $total",
            style = titleStyle.copy(
                color = palette.secondary,
                fontSize = TextSize.body,
                fontFeatureSettings = "tnum",
            ),
        )
    }
}

/** Compact inline page-number field + inverted Go capsule shown in place of the page indicator. */
@Composable
private fun InlinePageJumpField(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    totalLabel: String,
    allowRoman: Boolean,
    palette: ToolbarPalette,
    titleStyle: TextStyle,
    onSubmit: () -> Unit,
    onCancel: () -> Unit,
) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val fieldShape = RoundedCornerShape(Space.s8)

    Row(
        Modifier.padding(horizontal = Space.s4),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.s6),
    ) {
        Box(
            Modifier
                .widthIn(min = PAGE_FIELD_MIN_WIDTH, max = PAGE_FIELD_MAX_WIDTH)
                .height(PAGE_FIELD_HEIGHT)
                .clip(fieldShape)
                .background(palette.fill)
                .border(ToolbarSize.swatchRing, palette.text, fieldShape)
                .padding(horizontal = Space.s8),
            contentAlignment = Alignment.CenterEnd,
        ) {
            BasicTextField(
                value = value,
                onValueChange = { next ->
                    if (next.text.length <= 12) onValueChange(next)
                },
                singleLine = true,
                textStyle = titleStyle.copy(
                    color = palette.text,
                    fontSize = TextSize.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.End,
                    fontFeatureSettings = "tnum",
                ),
                cursorBrush = SolidColor(palette.text),
                keyboardOptions = KeyboardOptions(
                    keyboardType = if (allowRoman) KeyboardType.Text else KeyboardType.Number,
                    imeAction = ImeAction.Go,
                ),
                keyboardActions = KeyboardActions(
                    onGo = { onSubmit() },
                    onDone = { onSubmit() },
                ),
                modifier = Modifier
                    .widthIn(min = Space.s32, max = PAGE_FIELD_MAX_WIDTH - Space.s16)
                    .focusRequester(focus)
                    .onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown) {
                            when (event.key) {
                                Key.Enter, Key.NumPadEnter -> {
                                    onSubmit()
                                    true
                                }
                                Key.Escape -> {
                                    onCancel()
                                    true
                                }
                                else -> false
                            }
                        } else {
                            false
                        }
                    },
            )
        }
        BasicText(
            "/ $totalLabel",
            style = titleStyle.copy(
                color = palette.secondary,
                fontSize = TextSize.body,
                fontFeatureSettings = "tnum",
            ),
        )
        Box(
            Modifier
                .heightIn(min = MinTouchTarget)
                .clickable(role = Role.Button, onClick = onSubmit),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .height(ToolbarSize.circle)
                    .clip(CircleShape)
                    .background(palette.selectionBackground)
                    .padding(horizontal = Space.s12),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text("page_jump_go"),
                    maxLines = 1,
                    style = titleStyle.copy(
                        color = palette.selectionForeground,
                        fontSize = TextSize.body,
                        fontWeight = FontWeight.Medium,
                    ),
                )
            }
        }
    }
}

/** Monochrome horizontal page scrubber supporting tap and drag with real-time page jumping. */
@Composable
private fun ReadingPageScrubber(
    index: Int,
    lastIndex: Int,
    scrubbing: Boolean,
    label: String,
    total: String,
    palette: ToolbarPalette,
    onScrub: (Int) -> Unit,
    onLetGo: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val thumbDiameter by animateDpAsState(
        targetValue = if (scrubbing) 18.dp else 14.dp,
        animationSpec = tween(120),
        label = "readingScrubThumb",
    )
    val latestScrub by rememberUpdatedState(onScrub)
    val latestLetGo by rememberUpdatedState(onLetGo)
    val pageCaption = text("page_label")
    val density = LocalDensity.current
    val maxOvershootPx = with(density) { SliderSpringMath.MAX_OVERSHOOT_DP.dp.toPx() }
    val targetFraction = if (lastIndex <= 0) 0f else (index / lastIndex.toFloat()).coerceIn(0f, 1f)

    val animFraction = remember { Animatable(targetFraction) }
    val animOvershootPx = remember { Animatable(0f) }
    var dragging by remember { mutableStateOf(false) }
    var movedDuringDrag by remember { mutableStateOf(false) }
    var rawPointerX by remember { mutableStateOf<Float?>(null) }
    var trackLeftPx by remember { mutableFloatStateOf(0f) }
    var trackRightPx by remember { mutableFloatStateOf(1f) }

    LaunchedEffect(targetFraction, dragging, movedDuringDrag, rawPointerX) {
        val x = rawPointerX
        if (dragging && x != null) {
            val overshoot = SliderSpringMath.overshootPx(x, targetFraction, trackLeftPx, trackRightPx, maxOvershootPx)
            if (movedDuringDrag) {
                animFraction.snapTo(targetFraction)
                animOvershootPx.snapTo(overshoot)
            } else {
                launch { animFraction.animateTo(targetFraction, animationSpec = sliderReleaseSpring()) }
                launch { animOvershootPx.animateTo(overshoot, animationSpec = sliderReleaseSpring()) }
            }
        } else {
            launch {
                if (abs(animOvershootPx.value) > 0.05f) {
                    animOvershootPx.animateTo(0f, animationSpec = sliderReleaseSpring())
                } else {
                    animOvershootPx.snapTo(0f)
                }
            }
            launch {
                if (abs(animFraction.value - targetFraction) > 1e-4f) {
                    animFraction.animateTo(targetFraction, animationSpec = sliderReleaseSpring())
                } else {
                    animFraction.snapTo(targetFraction)
                }
            }
        }
    }

    Canvas(
        modifier
            .height(MinTouchTarget)
            .semantics {
                contentDescription = pageCaption
                stateDescription = "$label / $total"
                progressBarRangeInfo = ProgressBarRangeInfo(
                    current = index.toFloat(),
                    range = 0f..lastIndex.toFloat().coerceAtLeast(1f),
                    steps = (lastIndex - 1).coerceAtLeast(0),
                )
                setProgress { value ->
                    val target = value.roundToInt().coerceIn(0, lastIndex)
                    latestScrub(target)
                    latestLetGo()
                    true
                }
            }
            .pointerInput(lastIndex) {
                val insetPx = SCRUB_INSET.toPx()
                fun pageAt(x: Float): Int {
                    if (lastIndex <= 0) return 0
                    val trackW = (size.width - 2f * insetPx).coerceAtLeast(1f)
                    val fraction = ((x - insetPx) / trackW).coerceIn(0f, 1f)
                    return (fraction * lastIndex).roundToInt().coerceIn(0, lastIndex)
                }
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    trackLeftPx = insetPx
                    trackRightPx = (size.width - insetPx).coerceAtLeast(insetPx + 1f)
                    movedDuringDrag = false
                    dragging = true
                    rawPointerX = down.position.x
                    latestScrub(pageAt(down.position.x))
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            change.consume()
                            if (!change.pressed) break
                            movedDuringDrag = true
                            rawPointerX = change.position.x
                            latestScrub(pageAt(change.position.x))
                        }
                    } finally {
                        dragging = false
                        movedDuringDrag = false
                        rawPointerX = null
                        latestLetGo()
                    }
                }
            },
    ) {
        val insetPx = SCRUB_INSET.toPx()
        val trackHeight = MenuSize.track.toPx()
        val trackWidth = (size.width - 2f * insetPx).coerceAtLeast(0f)
        val centerY = size.height / 2f
        val top = centerY - trackHeight / 2f
        val overshoot = animOvershootPx.value
        val trackExt = SliderSpringMath.trackExtensionPx(overshoot)
        val railLeft = insetPx + trackExt.coerceAtMost(0f)
        val railRight = (insetPx + trackWidth) + trackExt.coerceAtLeast(0f)
        val railWidth = (railRight - railLeft).coerceAtLeast(0f)
        val fraction = animFraction.value.coerceIn(0f, 1f)
        val thumbX = insetPx + trackWidth * fraction + overshoot
        val activeWidth = (thumbX - railLeft).coerceAtLeast(0f)
        val corner = CornerRadius(trackHeight / 2f, trackHeight / 2f)

        drawRoundRect(
            color = palette.border,
            topLeft = Offset(railLeft, top),
            size = Size(railWidth, trackHeight),
            cornerRadius = corner,
        )
        drawRoundRect(
            color = palette.text,
            topLeft = Offset(railLeft, top),
            size = Size(activeWidth, trackHeight),
            cornerRadius = corner,
        )
        val thumbRadius = thumbDiameter.toPx() / 2f
        drawCircle(color = palette.menu, radius = thumbRadius + Space.s2.toPx(), center = Offset(thumbX, centerY))
        drawCircle(color = palette.text, radius = thumbRadius, center = Offset(thumbX, centerY))
    }
}
