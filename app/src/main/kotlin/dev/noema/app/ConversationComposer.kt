package dev.noema.app

import androidx.compose.ui.platform.LocalContext

import androidx.compose.ui.res.stringResource

import android.content.res.Configuration
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.maxLength
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.noema.agent.DeepSeekReasoning
import dev.noema.agent.EffectiveReasoning
import dev.noema.agent.EffortTier
import dev.noema.agent.ModelCapabilities
import dev.noema.agent.ReasoningEffort
import dev.noema.agent.ReasoningSupport
import dev.noema.design.IconGlyph
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaIcon
import dev.noema.design.NoemaShapes
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography
import kotlinx.coroutines.launch

@Composable
internal fun ConversationComposer(
    draft: TextFieldState,
    effort: ReasoningEffort,
    model: ModelCapabilities?,
    temporary: Boolean,
    enabled: Boolean,
    busy: Boolean,
    onEffortChange: (ReasoningEffort) -> Unit,
    onSubmit: (String) -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
    modelChoices: List<ConversationModelChoice> = emptyList(),
    onSelectModel: (String) -> Unit = {},
    onSubmitWithImages: (suspend (String, List<ConversationImage>) -> Boolean)? = null,
    cameraTrigger: Int = 0,
    intake: ConversationIntake? = null,
) {
    val labelContext = LocalContext.current
    var effortOpen by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    var restoreFocus by remember { mutableStateOf(false) }
    var cropImage by remember { mutableStateOf<ConversationImage?>(null) }
    val effortFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    val compact = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val photos = if (onSubmitWithImages != null) {
        rememberDraftPhotos(temporary, enabled && !busy && !sending, model?.supportsImages == true, model)
    } else null
    val request = intake?.pending
    var shortcut by remember { mutableStateOf<EntryAction?>(null) }
    var voiceMenu by remember { mutableStateOf(false) }
    LaunchedEffect(request?.id) {
        if (request == null || temporary) return@LaunchedEffect
        try {
            when (request.action) {
                EntryAction.New -> {
                    draft.edit { replace(0, length, "") }
                    photos?.images = emptyList()
                }
                EntryAction.Photo -> shortcut = request.action
                EntryAction.Voice -> voiceMenu = true
                EntryAction.Draft -> {
                    require(draft.text.length + request.text.length + (if (draft.text.isBlank()) 0 else 1) <= ConversationRuntime.MaxInputChars)
                    if (request.uris.isNotEmpty()) {
                        require(photos != null && !photos.loading && photos.images.size + request.uris.size <= dev.noema.storage.MaxTurnImages)
                        photos.loading = true
                        try {
                            val files = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                request.uris.map { uri ->
                                    if (labelContext.contentResolver.getType(uri)?.startsWith("image/") == true) importSharedImage(labelContext, uri)
                                    else importConversationDocument(labelContext, uri)
                                }
                            }
                            photos.images += files
                        } finally { photos.loading = false }
                    }
                    if (request.text.isNotBlank()) draft.prefill(request.text)
                }
                EntryAction.Private -> Unit
            }
            intake?.consume(request.id)
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) {
            android.widget.Toast.makeText(labelContext, R.string.sys_share_bad, android.widget.Toast.LENGTH_SHORT).show()
            intake?.consume(request.id)
        }
    }
    if (shortcut == EntryAction.Photo) {
        androidx.compose.material3.AlertDialog(onDismissRequest = { shortcut = null },
            title = { Text(stringResource(R.string.sys_photo)) },
            confirmButton = { androidx.compose.material3.TextButton(onClick = {
                shortcut = null
                photos?.takePicture?.invoke()
            }) { Text(stringResource(R.string.sys_confirm_photo)) } },
            dismissButton = { androidx.compose.material3.TextButton(onClick = { shortcut = null }) { Text(stringResource(R.string.sys_dismiss)) } })
    }
    var lastCameraTrigger by remember { mutableIntStateOf(cameraTrigger) }
    LaunchedEffect(cameraTrigger) {
        if (cameraTrigger != lastCameraTrigger) {
            lastCameraTrigger = cameraTrigger
            photos?.takePicture?.invoke()
        }
    }
    val pendingCrop = cropImage?.takeIf { photos?.images?.contains(it) == true }
    val canSubmit = enabled && (!busy || (draft.text.isNotBlank() && photos?.images.isNullOrEmpty())) && !sending && pendingCrop == null && photos?.loading != true &&
        (draft.text.isNotBlank() || photos?.images?.isNotEmpty() == true)
    val allSupported = photos?.images.orEmpty().all { supportsUserAttachment(it.mime, model) }
    val submit: () -> Unit = {
        if (canSubmit && allSupported) {
            val text = draft.text.toString()
            keyboard?.hide()
            if (onSubmitWithImages == null) {
                draft.edit { replace(0, length, "") }
                onSubmit(text)
            } else {
                val attachments = photos?.images.orEmpty()
                sending = true
                scope.launch {
                    try {
                        if (onSubmitWithImages(text, attachments)) {
                            if (draft.text.toString() == text) draft.edit { replace(0, length, "") }
                            if (photos != null) {
                                photos.images = photos.images - attachments.toSet()
                                photos.message = null
                            }
                        }
                    } finally {
                        sending = false
                    }
                }
            }
        }
    }
    LaunchedEffect(effortOpen) {
        if (!effortOpen && restoreFocus) {
            restoreFocus = false
            effortFocus.requestFocus()
        }
    }

    Box(modifier.padding(horizontal = NoemaSpacing.Content, vertical = NoemaSpacing.Small)) {
        val border = when (effort.tier) {
            EffortTier.Light -> SolidColor(NoemaColors.Hairline)
            EffortTier.Standard -> Brush.horizontalGradient(listOf(NoemaColors.Focus.copy(alpha = 0.36f), NoemaColors.Hairline))
            EffortTier.High, EffortTier.Ultra -> Brush.horizontalGradient(
                listOf(NoemaColors.EffortStart, NoemaColors.EffortMid, NoemaColors.EffortEnd),
            )
        }
        val container = Modifier.fillMaxWidth().background(NoemaColors.Surface, NoemaShapes.Floating)
            .border(NoemaSpacing.Hairline, border, NoemaShapes.Floating)
            .padding(horizontal = NoemaSpacing.Medium, vertical = NoemaSpacing.ExtraSmall)
        val input: @Composable (Modifier) -> Unit = { inputModifier ->
            if (temporary) {
                TemporaryInputPrivacy(inputModifier) { isolated ->
                    ComposerInput(draft, enabled && !sending, true, compact, submit, isolated)
                }
            } else {
                ComposerInput(draft, enabled && !sending, false, compact, submit, inputModifier)
            }
        }
        val effortButton: @Composable () -> Unit = {
            Surface(
                onClick = { effortOpen = true },
                enabled = enabled,
                modifier = Modifier.focusRequester(effortFocus)
                    .sizeIn(minWidth = NoemaSpacing.TouchTarget, minHeight = NoemaSpacing.TouchTarget)
                    .semantics {
                        contentDescription = labelContext.getString(R.string.label_adjust_reasoning_effort)
                        stateDescription = labelContext.getString(effort.tier.labelResource())
                    },
                color = NoemaColors.Canvas,
                shape = NoemaShapes.Pill,
                border = BorderStroke(NoemaSpacing.Hairline, NoemaColors.Focus.copy(alpha = 0.4f)),
            ) {
                Row(
                    Modifier.padding(horizontal = NoemaSpacing.Medium, vertical = NoemaSpacing.Small),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.ExtraSmall),
                ) {
                    NavIcon(NavShape.Bolt, Modifier.size(16.dp), color = NoemaColors.Focus)
                    Text(labelContext.getString(effort.tier.labelResource()), style = NoemaTypography.Action, color = NoemaColors.Focus, maxLines = 1)
                }
            }
        }
        val sendOrStopButton: @Composable () -> Unit = {
            val showStop = busy && !canSubmit
            IconButton(
                onClick = if (showStop) onStop else submit,
                enabled = busy || (canSubmit && allSupported),
                modifier = Modifier.semantics {
                    contentDescription = if (showStop) labelContext.getString(R.string.label_stop_current_task) else if (busy) labelContext.getString(R.string.label_add_a_steering_message) else labelContext.getString(R.string.label_send_task)
                },
            ) {
                val background = when {
                    showStop -> NoemaColors.Danger
                    canSubmit -> NoemaColors.Ink
                    else -> NoemaColors.Hairline
                }
                Box(
                    Modifier.size(36.dp).background(background, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    NavIcon(
                        if (showStop) NavShape.Stop else NavShape.Send,
                        color = if (busy || canSubmit) NoemaColors.Canvas else NoemaColors.InkMuted,
                    )
                }
            }
        }
        val photoButtons: @Composable () -> Unit = {
            if (photos != null) {
                VoiceComposerAction(draft, photos, model, temporary, enabled && !busy && !sending, voiceMenu, { voiceMenu = it })
                PhotoAction(NoemaIcon.Camera, labelContext.getString(R.string.label_take_photo), enabled && !busy && !sending, photos.takePicture)
                PhotoAction(NoemaIcon.Document, labelContext.getString(R.string.label_attach_file), enabled && !busy && !sending, photos.pickDocument)
                PhotoAction(NoemaIcon.Gallery, labelContext.getString(R.string.label_choose_photo), enabled && !busy && !sending, photos.pickImages)
            }
        }
        Column(container) {
            if (!allSupported) Text(stringResource(R.string.sys_attach_unsupported), style = NoemaTypography.Micro)
            if (draft.text.length >= ConversationRuntime.MaxInputChars * 9 / 10) {
                Text("${draft.text.length} / ${ConversationRuntime.MaxInputChars}", style = NoemaTypography.Micro)
            }
            if (photos != null) {
                if (photos.images.isNotEmpty()) DraftImageStrip(
                    photos.images, enabled && !busy && !sending && !photos.loading, photos::remove,
                    onCrop = { image ->
                        keyboard?.hide()
                        cropImage = image
                    },
                )
                val notice = if (photos.loading) labelContext.getString(R.string.label_preparing_attachments) else photos.message
                if (notice != null) Text(notice, Modifier.padding(NoemaSpacing.Small),
                    color = NoemaColors.InkMuted, style = NoemaTypography.BodySmall)
            }
            if (compact) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    effortButton()
                    photoButtons()
                    input(Modifier.weight(1f))
                    sendOrStopButton()
                }
            } else {
                input(Modifier.fillMaxWidth())
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    effortButton()
                    photoButtons()
                    Spacer(Modifier.weight(1f))
                    sendOrStopButton()
                }
            }
        }
        if (effortOpen) {
            val profileId = model?.profile?.profileId
            EffortPopover(
                effort = effort,
                modelLabel = modelChoices.firstOrNull { it.profileId == profileId }?.title
                    ?: model?.profile?.modelId ?: labelContext.getString(R.string.label_no_model_configured),
                effectiveLabel = nextReasoningLabel(labelContext, model, effort),
                onEffortChange = onEffortChange,
                onDismissRequest = {
                    restoreFocus = true
                    effortOpen = false
                },
                compact = compact,
                selectedProfileId = profileId,
                modelChoices = modelChoices,
                onSelectModel = onSelectModel,
            )
        }
    }
    pendingCrop?.let { original ->
        ConversationCropDialog(original, onCancel = { cropImage = null }) { cropped ->
            photos?.replace(original, cropped)
            cropImage = null
        }
    }
}

@Composable
private fun PhotoAction(icon: NoemaIcon, label: String, enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled,
        modifier = Modifier.size(NoemaSpacing.TouchTarget).semantics { contentDescription = label }) {
        IconGlyph(icon, color = NoemaColors.InkMuted)
    }
}

@Composable
private fun DraftImageStrip(
    images: List<ConversationImage>, enabled: Boolean, onRemove: (ConversationImage) -> Unit,
    onCrop: (ConversationImage) -> Unit,
) {
    val labelContext = LocalContext.current
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = NoemaSpacing.Small),
        horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        images.forEachIndexed { index, image ->
            key(image) {
                val read: suspend (Int) -> ImageBitmap? = remember(image) {
                    { edge -> previewConversationImage(image.bytes, edge) }
                }
                Box(Modifier.size(96.dp).clip(RoundedCornerShape(12.dp))) {
                    if (!image.mime.startsWith("image/")) Text(image.displayName ?: labelContext.getString(R.string.label_file), Modifier.align(Alignment.Center), maxLines = 2)
                    else ImageTile(labelContext.getString(R.string.detail_attachment, index + 1), read, Modifier.fillMaxSize())
                    IconButton(onClick = { onRemove(image) }, enabled = enabled, modifier = Modifier.align(Alignment.TopEnd)
                        .semantics { contentDescription = labelContext.getString(R.string.detail_remove_attachment, index + 1) }) {
                        Box(Modifier.size(27.dp).background(NoemaColors.Canvas, CircleShape), contentAlignment = Alignment.Center) {
                            IconGlyph(NoemaIcon.Close, color = NoemaColors.InkMuted)
                        }
                    }
                    if (image.mime.startsWith("image/")) Surface(
                        onClick = { onCrop(image) }, enabled = enabled,
                        modifier = Modifier.align(Alignment.BottomStart).padding(NoemaSpacing.ExtraSmall)
                            .sizeIn(minWidth = NoemaSpacing.TouchTarget, minHeight = NoemaSpacing.TouchTarget)
                            .semantics { contentDescription = labelContext.getString(R.string.detail_crop_image, index + 1) },
                        shape = NoemaShapes.Pill, color = NoemaColors.Canvas,
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(stringResource(R.string.ui_crop), color = NoemaColors.Ink, style = NoemaTypography.Action)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ComposerInput(
    draft: TextFieldState,
    enabled: Boolean,
    temporary: Boolean,
    compact: Boolean,
    onSubmit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val labelContext = LocalContext.current
    val label = if (temporary) labelContext.getString(R.string.label_temporary_task_input) else labelContext.getString(R.string.label_task_input)
    val hint = if (temporary) labelContext.getString(R.string.label_temporary_chat_3501) else labelContext.getString(R.string.label_what_would_you_like_to_do)
    BasicTextField(
        state = draft,
        modifier = modifier.semantics { contentDescription = label },
        enabled = enabled,
        textStyle = NoemaTypography.Body.copy(color = NoemaColors.Ink),
        inputTransformation = InputTransformation.maxLength(ConversationRuntime.MaxInputChars),
        scrollState = remember { ScrollState(0) },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send, autoCorrectEnabled = !temporary),
        onKeyboardAction = { onSubmit() },
        lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = if (compact) 1 else 4),
        cursorBrush = SolidColor(NoemaColors.Focus),
        decorator = { inner ->
            Box(
                Modifier.fillMaxWidth().heightIn(min = NoemaSpacing.TouchTarget)
                    .padding(horizontal = NoemaSpacing.ExtraSmall, vertical = NoemaSpacing.Small),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (draft.text.isEmpty()) {
                    Text(
                        hint,
                        style = NoemaTypography.Body,
                        color = NoemaColors.InkMuted,
                        maxLines = if (compact) 1 else Int.MAX_VALUE,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                inner()
            }
        },
    )
}

private fun nextReasoningLabel(context: android.content.Context, model: ModelCapabilities?, effort: ReasoningEffort): String {
    if (model == null) return context.getString(R.string.state_choose_a_model_to_see_effective_parameters)
    if (model.reasoning == ReasoningSupport.DeepSeek(DeepSeekReasoning.Fixed)) return context.getString(R.string.state_fixed_by_model)
    return model.effective(effort)?.let { reasoningLabel(it, context) } ?: context.getString(R.string.state_insufficient_output_budget)
}

internal fun reasoningLabel(reasoning: EffectiveReasoning, context: android.content.Context): String = when (reasoning) {
    EffectiveReasoning.EndpointDefault -> context.getString(R.string.state_endpoint_default)
    is EffectiveReasoning.OpenAiEffort -> reasoning.value
    is EffectiveReasoning.DeepSeekThinking -> reasoning.effort ?: if (reasoning.enabled) context.getString(R.string.state_reasoning_enabled) else context.getString(R.string.state_reasoning_disabled)
    is EffectiveReasoning.GeminiThinking -> "${reasoning.tokens} tokens"
    is EffectiveReasoning.AnthropicBudget -> "${reasoning.tokens} tokens"
    is EffectiveReasoning.AnthropicAdaptive -> reasoning.effort
}
