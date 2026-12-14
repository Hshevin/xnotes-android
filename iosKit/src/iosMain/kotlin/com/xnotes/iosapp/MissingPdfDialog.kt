package com.xnotes.iosapp

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.uikit.LocalUIViewController
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.xnotes.iosapp.home.DialogButton
import com.xnotes.iosapp.home.FilePicker
import com.xnotes.iosapp.home.Label
import com.xnotes.iosapp.home.LocalHome
import com.xnotes.iosapp.ui.theme.HomeSize
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.kio.KFiles
import com.xnotes.storage.lite.LiteRelink
import kotlinx.coroutines.launch
import platform.UniformTypeIdentifiers.UTType
import platform.UniformTypeIdentifiers.UTTypePDF

/** Looks for the note's PDF in the work folder first; only when it is nowhere does it ask. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MissingPdfDialog(window: WindowWorkspace, note: MissingPdf) {
    val p = LocalHome.current
    val controller = LocalUIViewController.current
    val scope = rememberCoroutineScope()
    val picker = remember { FilePicker() }
    var working by remember { mutableStateOf(true) }
    var problem by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(note) { if (!window.findPdf(note)) working = false }
    val shape = RoundedCornerShape(HomeSize.sheetCorner)
    Dialog(onDismissRequest = { window.dismissMissing(note) }) {
        Column(Modifier.width(HomeSize.dialogWidth + 80.dp).clip(shape).background(p.sheet).border(HomeSize.hairline, p.border, shape).padding(Space.s24)) {
            Label(text("missing_pdf_title"), p.text, TextSize.heading, Modifier.semantics { heading() }, FontWeight.Medium, lines = 2)
            Spacer(Modifier.height(Space.s12))
            Label(text(if (working) "missing_pdf_searching" else problem ?: "missing_pdf_body"), p.textDim, TextSize.bodyLarge, lines = 6)
            Spacer(Modifier.height(Space.s24))
            FlowRow(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(Space.s8, Alignment.End), verticalArrangement = Arrangement.spacedBy(Space.s8)) {
                DialogButton(text("cancel"), primary = false, enabled = true) { window.dismissMissing(note) }
                if (!working) {
                    DialogButton(text("open_ink_only"), primary = false, enabled = true) {
                        working = true
                        scope.launch { if (!window.openInkOnly(note)) { problem = "ink_only_failed"; working = false } }
                    }
                    DialogButton(text("choose_pdf"), primary = true, enabled = true) {
                        picker.pick(controller, listOfNotNull(UTTypePDF, UTType.typeWithFilenameExtension("xnote"))) { paths ->
                            val file = paths.firstOrNull() ?: return@pick
                            working = true
                            scope.launch {
                                val result = try { window.relinkPdf(note, file) } finally { runCatching { KFiles.system.delete(file) } }
                                problem = when (result) {
                                    LiteRelink.RELINKED -> null
                                    LiteRelink.MISMATCH -> "missing_pdf_wrong"
                                    LiteRelink.FAILED -> "missing_pdf_failed"
                                }
                                working = false
                            }
                        }
                    }
                }
            }
        }
    }
}
