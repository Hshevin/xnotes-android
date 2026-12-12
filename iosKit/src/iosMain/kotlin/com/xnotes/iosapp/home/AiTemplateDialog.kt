package com.xnotes.iosapp.home

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import com.xnotes.ai.*
import com.xnotes.core.template.TemplateCatalog
import com.xnotes.core.template.TemplateKind
import com.xnotes.iosapp.*
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

private data class Choice(val provider: AiProviderConfig, val model: String) {
    val label get() = provider.label + " · " + model
}

@Composable
internal fun AiTemplateDialog(
    kind: TemplateKind,
    library: IosTemplateLibrary,
    dark: Boolean,
    onImported: (TemplateCatalog.Entry) -> Unit,
    onDismiss: () -> Unit,
) {
    val controller = sharedAiController
    val palette = ToolbarPalette.forTheme(dark)
    val settings = controller.settings
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    val progress = remember { MutableStateFlow<AiTemplateSpec.Stage?>(null) }
    val stage by progress.collectAsState()
    val cover = kind == TemplateKind.COVER
    var request by remember { mutableStateOf("") }
    var failure by remember { mutableStateOf<String?>(null) }
    var showSettings by remember { mutableStateOf(false) }
    var chooseImage by remember { mutableStateOf<Boolean?>(null) }
    val writers = remember(settings) { settings.providers.flatMap { p -> p.modelChoices.map { Choice(p, it) } } }
    val painters = remember(settings) { settings.providers.flatMap { p -> p.imageChoices.map { Choice(p, it) } } }
    var pickedWriter by remember { mutableStateOf<Choice?>(null) }
    var pickedPainter by remember { mutableStateOf<Choice?>(null) }
    var paint by remember { mutableStateOf<Boolean?>(null) }
    val withImage = cover && (paint ?: settings.imageModel.isNotBlank())

    fun selected(pick: Choice?, choices: List<Choice>, id: String?, model: String) = choices.firstOrNull {
        if (pick == null) it.provider.id == id && it.model == model
        else it.provider.id == pick.provider.id && it.provider.baseUrl == pick.provider.baseUrl && it.model == pick.model
    }
    val writer = selected(pickedWriter, writers, settings.activeProviderId, settings.activeModel)
    val painter = if (withImage) selected(pickedPainter, painters, settings.imageProviderId, settings.imageModel) else null

    fun generate() {
        if (job != null || writer == null || withImage && painter == null || request.isBlank()) return
        fun route(choice: Choice): AiTemplateRoute {
            require(controller.settings.providerOf(choice.provider.id) == choice.provider)
            return AiTemplateRoute(choice.provider, choice.model, controller.keyFor(choice.provider.id))
        }
        val routes = try {
            route(writer) to painter?.let(::route)
        } catch (_: Exception) {
            failure = text("ai_need_key")
            return
        }
        val ask = request.trim()
        failure = null
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val entry = withContext(Dispatchers.Default) {
                    val made = IosAiTemplates().generate(ask, kind, routes.first, routes.second, settings.thinkingEffort) {
                        progress.value = it
                    }
                    ensureActive()
                    library.install(made)
                }
                onImported(entry)
            } catch (e: CancellationException) { throw e }
            catch (e: AiTemplateSpec.Invalid) { failure = text("ai_template_invalid") }
            catch (e: InvalidCoverImage) { failure = text("ai_template_bad_image") }
            catch (e: AiRequestError) { failure = controller.humanizeError(e.status, e.message.orEmpty()) }
            catch (_: Exception) { failure = text("ai_template_error") }
            finally {
                progress.value = null
                job = null
            }
        }
        job?.start()
    }

    val title = text(if (cover) "ai_cover_title" else "ai_template_title")
    val detail = TextStyle(color = palette.secondary, fontSize = TextSize.body)
    AiChoiceDialog(title, palette, { job?.cancel(); onDismiss() }) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.s8)) {
            if (job != null) {
                val label = when (val s = stage) {
                    null -> fmt("ai_template_writing", 0)
                    is AiTemplateSpec.Stage.Writing -> if (s.attempt == 1) fmt("ai_template_writing", s.chars)
                        else fmt("ai_template_correcting", s.attempt, AiTemplateSpec.MAX_ATTEMPTS)
                    is AiTemplateSpec.Stage.Checking -> text("ai_template_checking")
                    AiTemplateSpec.Stage.Painting -> text("ai_template_painting")
                }
                BasicText(label, style = detail)
                AiActionButton(text("ai_stop"), palette, Modifier.fillMaxWidth()) { job?.cancel() }
            } else {
                AiTextFieldBox(text("ai_template_prompt"), request,
                    { request = it.take(AiTemplateSpec.MAX_REQUEST); failure = null },
                    text(if (cover) "ai_cover_hint" else "ai_template_hint"), palette,
                    Modifier.heightIn(max = 164.dp), singleLine = false, minHeight = 88.dp)
                BasicText(text("ai_template_writer"), style = detail)
                AiCompactPill(writer?.label ?: text("ai_choose_model"), palette, trailing = XnotesIcons.chevronDown) {
                    if (writers.isEmpty()) showSettings = true else chooseImage = false
                }
                if (cover) AiSwitchRow(text("ai_template_paint"), null, withImage, palette) { paint = it; failure = null }
                if (withImage) AiCompactPill(painter?.label ?: text("ai_template_painter"), palette, trailing = XnotesIcons.chevronDown) {
                    if (painters.isEmpty()) showSettings = true else chooseImage = true
                }
                BasicText(failure ?: text(if (withImage) "ai_template_image_note" else "ai_template_request_note"), style = detail)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
                    AiActionButton(text("ai_settings"), palette, Modifier.weight(1f)) { showSettings = true }
                    AiActionButton(text("ai_template_action"), palette, Modifier.weight(1f), primary = true,
                        enabled = request.isNotBlank() && writer != null && (!withImage || painter != null)) { generate() }
                }
            }
        }
    }
    chooseImage?.let { image ->
        AiChoiceDialog(text(if (image) "ai_template_painter" else "ai_template_writer"), palette, { chooseImage = null }) {
            for (choice in if (image) painters else writers) {
                AiSelectListRow(choice.label, choice == (if (image) painter else writer), palette) {
                    if (image) pickedPainter = choice else pickedWriter = choice
                    failure = null
                    chooseImage = null
                }
            }
        }
    }
    if (showSettings) AiSettingsDialog(controller, palette) { showSettings = false; failure = null }
}
