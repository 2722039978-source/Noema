package dev.noema.app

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
) {
    var effortOpen by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    var restoreFocus by remember { mutableStateOf(false) }
    var cropImage by remember { mutableStateOf<ConversationImage?>(null) }
    val effortFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    val compact = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val photos = if (onSubmitWithImages != null) {
        rememberDraftPhotos(temporary, enabled && !busy && !sending, model?.supportsImages == true)
    } else null
    var lastCameraTrigger by remember { mutableIntStateOf(cameraTrigger) }
    LaunchedEffect(cameraTrigger) {
        if (cameraTrigger != lastCameraTrigger) {
            lastCameraTrigger = cameraTrigger
            photos?.takePicture?.invoke()
        }
    }
    val pendingCrop = cropImage?.takeIf { photos?.images?.contains(it) == true }
    val canSubmit = enabled && !busy && !sending && pendingCrop == null && photos?.loading != true &&
        (draft.text.isNotBlank() || photos?.images?.isNotEmpty() == true)
    val submit: () -> Unit = {
        if (canSubmit) {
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
                        contentDescription = "调节推理强度"
                        stateDescription = effort.tier.name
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
                    Text(effort.tier.name, style = NoemaTypography.Action, color = NoemaColors.Focus, maxLines = 1)
                }
            }
        }
        val sendOrStopButton: @Composable () -> Unit = {
            IconButton(
                onClick = if (busy) onStop else submit,
                enabled = busy || canSubmit,
                modifier = Modifier.semantics {
                    contentDescription = if (busy) "停止当前任务" else "发送任务"
                },
            ) {
                val background = when {
                    busy -> NoemaColors.Danger
                    canSubmit -> NoemaColors.Ink
                    else -> NoemaColors.Hairline
                }
                Box(
                    Modifier.size(36.dp).background(background, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    NavIcon(
                        if (busy) NavShape.Stop else NavShape.Send,
                        color = if (busy || canSubmit) NoemaColors.Canvas else NoemaColors.InkMuted,
                    )
                }
            }
        }
        val photoButtons: @Composable () -> Unit = {
            if (photos != null) {
                PhotoAction(NoemaIcon.Camera, "拍照", enabled && !busy && !sending, photos.takePicture)
                PhotoAction(NoemaIcon.Gallery, "相册选图", enabled && !busy && !sending, photos.pickImages)
            }
        }
        Column(container) {
            if (photos != null) {
                if (photos.images.isNotEmpty()) DraftImageStrip(
                    photos.images, enabled && !busy && !sending && !photos.loading, photos::remove,
                    onCrop = { image ->
                        keyboard?.hide()
                        cropImage = image
                    },
                )
                val notice = if (photos.loading) "正在准备图片…" else photos.message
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
                    ?: model?.profile?.modelId ?: "未配置模型",
                effectiveLabel = nextReasoningLabel(model, effort),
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
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = NoemaSpacing.Small),
        horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        images.forEachIndexed { index, image ->
            key(image) {
                val read: suspend (Int) -> ImageBitmap? = remember(image) {
                    { edge -> previewConversationImage(image.bytes, edge) }
                }
                Box(Modifier.size(96.dp).clip(RoundedCornerShape(12.dp))) {
                    ImageTile("待发送图片 ${index + 1}", read, Modifier.fillMaxSize())
                    IconButton(onClick = { onRemove(image) }, enabled = enabled, modifier = Modifier.align(Alignment.TopEnd)
                        .semantics { contentDescription = "移除图片 ${index + 1}" }) {
                        Box(Modifier.size(27.dp).background(NoemaColors.Canvas, CircleShape), contentAlignment = Alignment.Center) {
                            IconGlyph(NoemaIcon.Close, color = NoemaColors.InkMuted)
                        }
                    }
                    Surface(
                        onClick = { onCrop(image) }, enabled = enabled,
                        modifier = Modifier.align(Alignment.BottomStart).padding(NoemaSpacing.ExtraSmall)
                            .sizeIn(minWidth = NoemaSpacing.TouchTarget, minHeight = NoemaSpacing.TouchTarget)
                            .semantics { contentDescription = "裁切图片 ${index + 1}" },
                        shape = NoemaShapes.Pill, color = NoemaColors.Canvas,
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text("裁切", color = NoemaColors.Ink, style = NoemaTypography.Action)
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
    val label = if (temporary) "输入临时任务" else "输入任务"
    val hint = if (temporary) "临时对话…" else "说一句，剩下的交给我…"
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

private fun nextReasoningLabel(model: ModelCapabilities?, effort: ReasoningEffort): String {
    if (model == null) return "选择模型后显示有效参数"
    if (model.reasoning == ReasoningSupport.DeepSeek(DeepSeekReasoning.Fixed)) return "模型固定"
    return model.effective(effort)?.let(::reasoningLabel) ?: "当前输出预算不足"
}

internal fun reasoningLabel(reasoning: EffectiveReasoning): String = when (reasoning) {
    EffectiveReasoning.EndpointDefault -> "端点默认"
    is EffectiveReasoning.OpenAiEffort -> reasoning.value
    is EffectiveReasoning.DeepSeekThinking -> reasoning.effort ?: if (reasoning.enabled) "推理已启用" else "推理已停用"
    is EffectiveReasoning.AnthropicBudget -> "${reasoning.tokens} tokens"
    is EffectiveReasoning.AnthropicAdaptive -> reasoning.effort
}
