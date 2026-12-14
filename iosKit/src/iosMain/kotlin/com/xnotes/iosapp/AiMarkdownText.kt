package com.xnotes.iosapp

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xnotes.ai.AiMarkdown
import com.xnotes.core.text.ParaAlign
import com.xnotes.core.text.Paragraph
import com.xnotes.iosapp.math.MathPicture
import com.xnotes.iosapp.math.mathPicture
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext
import platform.UIKit.UIPasteboard

/** Formulas read slightly small beside the words around them, as on Android. */
private const val MATH_SCALE = 1.2

private fun blocksOf(source: String): List<AiMarkdown.Block> =
    runCatching { AiMarkdown.parse(source) }.getOrElse { listOf(AiMarkdown.Block.Code(source, "")) }

/** An answer set as reading text: selectable, with nothing fetched and nothing run. */
@Composable
internal fun AiMarkdownText(source: String, palette: ToolbarPalette, onCopied: () -> Unit) {
    val latest by rememberUpdatedState(source)
    // While an answer streams in, the newest text is parsed at a steady pace rather than per token.
    val blocks by produceState<List<AiMarkdown.Block>?>(null) {
        snapshotFlow { latest }.conflate().collect { text ->
            value = withContext(Dispatchers.Default) { blocksOf(text) }
            delay(60)
        }
    }
    val selection = remember(palette) { TextSelectionColors(palette.text, palette.text.copy(alpha = 0.2f)) }
    CompositionLocalProvider(LocalTextSelectionColors provides selection) {
        SelectionContainer {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.s8)) {
                val shown = blocks
                if (shown == null) BasicText(source, style = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge))
                else shown.forEach { Block(it, palette, onCopied) }
            }
        }
    }
}

@Composable
private fun Block(block: AiMarkdown.Block, palette: ToolbarPalette, onCopied: () -> Unit) {
    when (block) {
        is AiMarkdown.Block.Prose -> {
            val p = block.paragraph
            // The column already spaces the blocks; a blank line adds only a little more.
            if (!p.rule && block.marker.isEmpty() && p.length == 0) Spacer(Modifier.height(Space.s2))
            else if (p.rule) Spacer(Modifier.fillMaxWidth().height(MenuSize.hairline).background(palette.border))
            else Quoted(p, palette) {
                if (block.marker.isNotEmpty()) BasicText(block.marker + " ", style = TextStyle(color = palette.text, fontSize = TextSize.bodyLarge))
                MarkdownParagraph(p, palette, Modifier.weight(1f))
            }
        }
        is AiMarkdown.Block.Math -> Quoted(block.paragraph, palette) { DisplayMath(block.latex, block.pending, palette, Modifier.weight(1f)) }
        is AiMarkdown.Block.Code -> CodeBlock(block, palette, onCopied)
        is AiMarkdown.Block.Table -> {
            val columns = block.rows.maxOfOrNull { it.size } ?: return
            Column(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                block.rows.forEachIndexed { index, row ->
                    Row(Modifier.height(IntrinsicSize.Min)) {
                        repeat(columns) { at ->
                            Column(Modifier.width(160.dp).fillMaxHeight().background(if (index == 0) palette.fill else Color.Transparent)
                                .border(MenuSize.hairline, palette.border).padding(Space.s8)) {
                                row.getOrNull(at)?.forEach { MarkdownParagraph(it, palette, Modifier.fillMaxWidth(), header = index == 0) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Quoted(p: Paragraph, palette: ToolbarPalette, content: @Composable RowScope.() -> Unit) {
    val bar = if (p.quote == null) Modifier else Modifier.drawBehind {
        drawRect(palette.border, size = Size(Space.s2.toPx(), size.height))
    }.padding(start = Space.s12)
    Row(Modifier.fillMaxWidth().padding(start = Space.s12 * p.indent).then(bar)) {
        content()
    }
}

@Composable
private fun CodeBlock(block: AiMarkdown.Block.Code, palette: ToolbarPalette, onCopied: () -> Unit) {
    val dark = palette.menu == Color.Black
    val theme = CodeColors.active(dark)
    val colored by produceState(AnnotatedString(block.text), block.text, block.language, theme) {
        value = withContext(Dispatchers.Default) { coloredCode(block.text, block.language, dark) }
    }
    Column(Modifier.fillMaxWidth().clip(uiShape(Space.s8)).background(palette.fill).padding(start = Space.s12, bottom = Space.s12)) {
        DisableSelection {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                BasicText(block.language.ifBlank { text("ai_code") }, Modifier.weight(1f), style = TextStyle(color = palette.secondary, fontSize = TextSize.caption))
                AiIconAction(XnotesIcons.copy, text("ai_copy_code"), palette) { UIPasteboard.generalPasteboard.string = block.text; onCopied() }
            }
        }
        BasicText(colored, Modifier.horizontalScroll(rememberScrollState()).padding(end = Space.s12), softWrap = false,
            style = TextStyle(color = palette.text, fontSize = TextSize.body, fontFamily = FontFamily.Monospace))
    }
}

private fun coloredCode(source: String, language: String, dark: Boolean): AnnotatedString {
    val theme = CodeColors.active(dark) ?: return AnnotatedString(source)
    val spans = runCatching { IosCodeHighlighter.highlight(source, language.lowercase()) }.getOrNull() ?: return AnnotatedString(source)
    return buildAnnotatedString {
        append(source)
        for (span in spans) theme.colorFor(span.capture)?.let { addStyle(SpanStyle(color = Color(it.r, it.g, it.b)), span.start, span.end) }
    }
}

/** A formula as a picture, remembered for as long as the text it belongs to stays the same. */
@Composable
private fun rememberMath(latex: String, size: TextUnit, display: Boolean, palette: ToolbarPalette): MathPicture? {
    val density = LocalDensity.current
    val scale = (density.density * density.fontScale).toDouble()
    val color = if (palette.menu == Color.Black) white else black
    return remember(latex, size, display, color, scale) { mathPicture(latex, size.value * MATH_SCALE, display, color, scale) }
}

@Composable
private fun DisplayMath(latex: String, pending: Boolean, palette: ToolbarPalette, modifier: Modifier) {
    val picture = if (pending) null else rememberMath(latex, TextSize.bodyLarge, display = true, palette)
    if (picture == null) {
        BasicText(latex.trim(), modifier.padding(vertical = Space.s4), style = TextStyle(color = palette.secondary, fontSize = TextSize.body, fontFamily = FontFamily.Monospace))
        return
    }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val wide = maxWidth
        Box(Modifier.horizontalScroll(rememberScrollState())) {
            Box(Modifier.widthIn(min = wide).padding(vertical = Space.s4), contentAlignment = Alignment.Center) {
                val density = LocalDensity.current
                Image(picture.image, latex, with(density) { Modifier.size(picture.width.sp.toDp(), picture.height.sp.toDp()) }, contentScale = ContentScale.FillBounds)
            }
        }
    }
}

@Composable
private fun MarkdownParagraph(p: Paragraph, palette: ToolbarPalette, modifier: Modifier = Modifier, header: Boolean = false) {
    val size = when (p.headingLevel) { 1 -> TextSize.display; 2 -> TextSize.heading; 3 -> TextSize.title; else -> TextSize.bodyLarge }
    val strong = header || p.headingLevel > 0
    val inline = mutableMapOf<String, InlineTextContent>()
    p.runs.forEachIndexed { index, run ->
        if (!run.style.math) return@forEachIndexed
        val bold = run.style.bold || strong
        val picture = (if (bold) rememberMath("\\boldsymbol{${run.text}}", size, false, palette) else null) ?: rememberMath(run.text, size, false, palette)
            ?: return@forEachIndexed
        inline["math$index"] = InlineTextContent(Placeholder(picture.width.sp, picture.height.sp, PlaceholderVerticalAlign.TextCenter)) {
            Image(picture.image, run.text, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
        }
    }
    val words = buildAnnotatedString {
        p.runs.forEachIndexed { index, run ->
            val style = run.style
            // The source stands in when the text is copied.
            if ("math$index" in inline) { appendInlineContent("math$index", run.text); return@forEachIndexed }
            withStyle(SpanStyle(
                fontWeight = if (style.bold || strong) FontWeight.SemiBold else null,
                fontStyle = if (style.italic) FontStyle.Italic else null,
                fontFamily = if (style.code || style.math) FontFamily.Monospace else null,
                background = if (style.code || style.highlight != null) palette.fill else Color.Unspecified,
                textDecoration = TextDecoration.combine(buildList {
                    if (style.strike) add(TextDecoration.LineThrough)
                    if (style.underline || style.link != null) add(TextDecoration.Underline)
                }),
            )) {
                val url = style.link?.takeIf { it.startsWith("https://") || it.startsWith("http://") || it.startsWith("mailto:") }
                if (url == null) append(run.text) else withLink(LinkAnnotation.Url(url)) { append(run.text) }
            }
        }
    }
    BasicText(words, modifier.semantics { if (p.headingLevel > 0) heading() }, inlineContent = inline,
        style = TextStyle(color = palette.text, fontSize = size, textAlign = when (p.align) {
            ParaAlign.CENTER -> TextAlign.Center
            ParaAlign.RIGHT -> TextAlign.Right
            else -> TextAlign.Start
        }))
}
