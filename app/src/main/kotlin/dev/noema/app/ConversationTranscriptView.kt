package dev.noema.app

import androidx.compose.animation.core.animateFloat
import androidx.compose.ui.platform.LocalContext

import androidx.compose.ui.res.stringResource

import android.content.ClipData
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.noema.agent.AgentTurnState
import dev.noema.agent.DeliveryOutcome
import dev.noema.agent.LlmStreamEvent
import dev.noema.agent.PauseReason
import dev.noema.agent.RunFailure
import dev.noema.agent.StreamFailure
import dev.noema.design.IconGlyph
import dev.noema.design.NoemaAction
import dev.noema.design.NoemaActionVariant
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaIcon
import dev.noema.design.NoemaShapes
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography
import dev.noema.design.SkillCard
import dev.noema.design.StatusTone
import dev.noema.skills.DeepLinkTarget
import dev.noema.skills.GalleryImage
import dev.noema.skills.TurnRef
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
internal fun ConversationTranscriptView(
    turns: List<ConversationTurn>,
    temporary: Boolean,
    conversationId: String?,
    onOpen: (DeepLinkTarget) -> Unit,
    modifier: Modifier = Modifier,
    onImage: ArtifactImageLoader? = null,
    onOpenCuaCenter: (() -> Unit)? = null,
    onOpenCalendar: ((turnId: String, eventRef: String) -> Unit)? = null,
    onResumeTurn: ((String) -> Unit)? = null,
    onConversationImage: ConversationImageLoader? = null,
    onRetryTurn: ((String) -> Unit)? = null,
    onCheckModelConfig: ((String?) -> Unit)? = null,
    editInput: ((String) -> Unit)? = null,
    branch: ((String) -> Unit)? = null,
) = key(temporary, conversationId) {
    val scroll = if (temporary) remember { LazyListState() } else rememberLazyListState()
    val following = if (temporary) remember { mutableStateOf(true) } else rememberSaveable { mutableStateOf(true) }
    val tail by rememberUpdatedState(turns.lastOrNull())
    val turnCount by rememberUpdatedState(turns.size)
    var ownScroll by remember { mutableStateOf(false) }
    var previousTurnId by remember { mutableStateOf(tail?.turnId) }
    val manualScroll = remember(scroll) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y > 0 && scroll.canScrollBackward) {
                    following.value = false
                }
                return Offset.Zero
            }

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && consumed.y < 0 && !scroll.canScrollForward) {
                    following.value = true
                }
                return Offset.Zero
            }
        }
    }
    LaunchedEffect(tail?.turnId) {
        if (previousTurnId != null && tail?.turnId != null && previousTurnId != tail?.turnId) following.value = true
        previousTurnId = tail?.turnId
    }
    LaunchedEffect(scroll) {
        var manualMovement = false
        snapshotFlow { Triple(scroll.isScrollInProgress, scroll.canScrollForward, ownScroll) }
            .collect { (moving, canMoveForward, automatic) ->
                if (automatic) return@collect
                if (moving) {
                    manualMovement = true
                    if (canMoveForward) following.value = false
                } else if (manualMovement) {
                    manualMovement = false
                    if (!canMoveForward) following.value = true
                }
            }
    }
    LaunchedEffect(scroll) {
        var initialPlacement = following.value && scroll.firstVisibleItemIndex == 0 && scroll.firstVisibleItemScrollOffset == 0
        snapshotFlow {
            if (following.value && turnCount > 0) Triple(turnCount, tail, scroll.layoutInfo.viewportSize.height) else null
        }.filterNotNull().collect { (endIndex, _, _) ->
            withFrameNanos { }
            if (!following.value) return@collect
            ownScroll = true
            try {
                // User input can interrupt the animation while the collector keeps observing new tokens.
                coroutineScope {
                    launch {
                        if (initialPlacement) scroll.scrollToItem(endIndex) else scroll.animateScrollToItem(endIndex)
                    }
                }
            } finally {
                initialPlacement = false
                ownScroll = false
            }
        }
    }
    val thumbnail: (@Composable (String, GalleryImage, Modifier) -> Unit)? =
        if (onImage == null) null else { galleryId, image, placement ->
            ArtifactThumbnail(galleryId, image, placement, onImage)
        }
    val context = LocalContext.current
    val reader = remember(context, temporary) { if (temporary) null else MessageReader(context) }
    androidx.lifecycle.compose.LifecycleStartEffect(reader) { onStopOrDispose { reader?.stop() } }
    val copy = if (temporary) null else transcriptClipboard()
    val openModelConfig: ((String?) -> Unit)? = onCheckModelConfig ?: if (!temporary) {
        { id -> onOpen(if (id == null) DeepLinkTarget.Connections else DeepLinkTarget.ModelDetail(id)) }
    } else null
    Box(modifier) {
        LazyColumn(
            Modifier.fillMaxSize().nestedScroll(manualScroll),
            state = scroll,
            contentPadding = PaddingValues(NoemaSpacing.Content),
            verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Large),
        ) {
            items(turns, key = { "turn:${it.turnId}" }) { turn ->
                val latest = turn.turnId == turns.lastOrNull()?.turnId
                val checkConfig: (() -> Unit)? = openModelConfig?.let { callback -> { callback(turn.modelProfile?.profileId) } }
                val failure = (turn.state as? AgentTurnState.Failed)?.takeIf { it.isModelFailure }
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Medium)) {
                    SelectableMessage(temporary) { UserBubble(turn, onConversationImage) }
                    if (editInput != null && !turn.busy && turn.input.isNotBlank()) {
                        Row(Modifier.align(Alignment.End)) {
                            ConversationIconButton(NoemaIcon.Pencil, stringResource(R.string.sys_edit_send)) { editInput(turn.input) }
                            if (!temporary && branch != null) ConversationIconButton(NoemaIcon.Diff, stringResource(R.string.sys_branch)) { branch(turn.turnId) }
                        }
                    }
                    ThinkingCapsule(turn)
                    if (failure != null) ModelFailureCard(failure, checkConfig)
                    if (latest && turn.state is AgentTurnState.Paused) {
                        PausedTurn(turn, temporary, onOpen, onResumeTurn, checkConfig)
                    }
                    if (conversationId != null) {
                        turn.cards.forEach { card ->
                            SkillCard(
                                card, TurnRef(conversationId, turn.turnId, card.runId), onOpen,
                                galleryThumbnail = thumbnail,
                                onOpenCuaCenter = onOpenCuaCenter,
                                onOpenCalendar = onOpenCalendar?.let { openEvent -> { ref -> openEvent(turn.turnId, ref) } },
                            )
                        }
                    }
                    turn.unavailableCards.forEach { audit ->
                        Surface(
                            Modifier.fillMaxWidth(), color = NoemaColors.Canvas, shape = NoemaShapes.Card,
                            border = BorderStroke(NoemaSpacing.Hairline, NoemaColors.Hairline),
                        ) {
                            Column(Modifier.padding(NoemaSpacing.Content)) {
                                Text(stringResource(R.string.ui_preview_unavailable_for_this_version), style = NoemaTypography.BodySmall, color = NoemaColors.Ink)
                                NoemaAction(stringResource(R.string.ui_view_turn_audit), { onOpen(audit) })
                            }
                        }
                    }
                    val answer = if (turn.busy) turn.streamingAnswer?.collectAsState()?.value
                        ?.takeIf { it.length >= turn.assistantText.length } ?: turn.assistantText else turn.assistantText
                    var offset = 0
                    for (correction in turn.steering) {
                        val end = correction.answerOffset.coerceIn(offset, answer.length)
                        val segment = answer.substring(offset, end)
                        if (segment.isNotEmpty()) SelectableMessage(temporary) {
                            ConversationMarkdownView(segment, copy, turn.turnId.takeUnless { temporary })
                        }
                        SelectableMessage(temporary) { UserBubble(turn.copy(input = correction.text, attachments = emptyList()), null) }
                        offset = end
                    }
                    if (answer.length > offset) SelectableMessage(temporary) {
                        ConversationMarkdownView(answer.substring(offset), copy, turn.turnId.takeUnless { temporary })
                    }
                    val retry = onRetryTurn?.takeIf { latest && !turn.busy && turn.canRetry }
                    if (!turn.busy && (turn.assistantText.isNotEmpty() || retry != null)) {
                        ResponseActions(turn, copy, retry, reader)
                    }
                }
            }
            if (turns.isNotEmpty()) item(key = "transcriptEnd") { Spacer(Modifier.height(1.dp)) }
        }
        if (!following.value && scroll.canScrollForward) {
            Surface(
                onClick = { following.value = true },
                modifier = Modifier.align(Alignment.BottomEnd).padding(NoemaSpacing.Content),
                shape = NoemaShapes.Pill,
                color = NoemaColors.Canvas,
                border = BorderStroke(NoemaSpacing.Hairline, NoemaColors.Hairline),
            ) {
                Row(
                    Modifier.padding(horizontal = NoemaSpacing.Medium, vertical = NoemaSpacing.Small),
                    horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.ExtraSmall),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconGlyph(NoemaIcon.ChevronDown, Modifier.size(16.dp))
                    Text(stringResource(R.string.ui_back_to_latest), style = NoemaTypography.Micro, color = NoemaColors.Ink)
                }
            }
        }
    }
}

@Composable
private fun SelectableMessage(temporary: Boolean, content: @Composable () -> Unit) {
    if (temporary) content() else androidx.compose.foundation.text.selection.SelectionContainer(content = content)
}

@Composable
private fun transcriptClipboard(): (String) -> Unit {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    return { value ->
        scope.launch {
            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Noema", value)))
            if (android.os.Build.VERSION.SDK_INT < 33) android.widget.Toast.makeText(context, R.string.sys_copied, android.widget.Toast.LENGTH_SHORT).show()
        }
    }
}

@Composable
private fun UserBubble(turn: ConversationTurn, onImage: ConversationImageLoader?) {
    val shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomStart = 18.dp, bottomEnd = 6.dp)
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Column(
            Modifier.widthIn(max = maxWidth * 0.82f).clip(shape).background(NoemaColors.UserMessage)
                .border(NoemaSpacing.Hairline, NoemaColors.Hairline, shape)
                .padding(horizontal = NoemaSpacing.Content, vertical = NoemaSpacing.Small),
            verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
        ) {
            if (turn.attachments.isNotEmpty()) {
                val owner = turn.registeredTurn
                if (onImage != null && owner != null) ConversationAttachmentStrip(turn.attachments, owner, onImage)
                else Text(stringResource(R.string.attachment_count, turn.attachments.size), style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
            }
            if (turn.input.isNotEmpty()) Text(turn.input, style = NoemaTypography.Body, color = NoemaColors.Ink)
        }
    }
}

@Composable
private fun PausedTurn(
    turn: ConversationTurn,
    temporary: Boolean,
    onOpen: (DeepLinkTarget) -> Unit,
    onResumeTurn: ((String) -> Unit)?,
    onCheckModelConfig: (() -> Unit)?,
) {
    val labelContext = LocalContext.current
    val reason = (turn.state as AgentTurnState.Paused).reason
    val config = onCheckModelConfig?.takeIf {
        reason == PauseReason.MissingCredential || reason == PauseReason.ModelRequestEncoding || reason == PauseReason.Budget
    }
    Column(verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
            if (config != null) NoemaAction(stringResource(R.string.ui_check_model_settings), config, NoemaActionVariant.Primary)
            if (onResumeTurn != null && reason != PauseReason.ModelContinuationUnavailable) {
                NoemaAction(stringResource(R.string.ui_continue_task), { onResumeTurn(turn.turnId) },
                    if (config == null) NoemaActionVariant.Primary else NoemaActionVariant.Outlined)
            }
            if (!temporary && (reason == PauseReason.EffectUnknown || reason == PauseReason.ModelContinuationUnavailable ||
                    turn.resumeMessage != null || turn.resumeLabel != null)) {
                NoemaAction(stringResource(R.string.ui_view_turn_audit), { onOpen(DeepLinkTarget.TurnAudit(turn.turnId)) })
            }
        }
        val guidance = turn.resumeLabel?.let { stringResource(it) } ?: turn.resumeMessage?.let(labelContext::localizedRunDiagnostic) ?: when (reason) {
            PauseReason.ModelRequestEncoding -> labelContext.getString(R.string.label_check_the_model_configuration_and_this_turn)
            PauseReason.ModelContinuationUnavailable -> labelContext.getString(R.string.label_check_this_turn_s_status_before_sending)
            else -> null
        }
        guidance?.let { Text(it, color = NoemaColors.InkMuted, style = NoemaTypography.BodySmall) }
    }
}

@Composable
private fun ModelFailureCard(state: AgentTurnState.Failed, onCheckModelConfig: (() -> Unit)?) {
    val oldPrefix = "模型流未成功完成 · "
    val legacyReason = StreamFailure.entries.firstOrNull { state.safeMessage == oldPrefix + it.name }
    val reason = legacyReason ?: StreamFailure.entries.firstOrNull { state.safeMessage == LlmStreamEvent.Failed(it).userMessage() }
    val message = when (reason) {
        StreamFailure.Authentication -> stringResource(R.string.model_error_authentication)
        StreamFailure.ProxyAuthentication -> stringResource(R.string.model_error_proxyauthentication)
        StreamFailure.Tls -> stringResource(R.string.model_error_tls)
        StreamFailure.Network -> stringResource(R.string.model_error_network)
        StreamFailure.RateLimited -> stringResource(R.string.model_error_ratelimited)
        StreamFailure.Malformed -> stringResource(R.string.model_error_malformed)
        StreamFailure.Truncated -> stringResource(R.string.model_error_truncated)
        StreamFailure.Filtered -> stringResource(R.string.model_error_filtered)
        StreamFailure.Provider -> stringResource(R.string.model_error_provider)
        else -> {
            val context = LocalContext.current
            dev.noema.agent.localizedModelHttpFailure(state.safeMessage, context.modelSetupLabels())
                ?: context.localizedRunDiagnostic(state.safeMessage).ifBlank { stringResource(R.string.model_error_provider) }
        }
    }
    Surface(Modifier.fillMaxWidth(), color = StatusTone.Danger.background, shape = NoemaShapes.Card) {
        Column(Modifier.padding(NoemaSpacing.Content), verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
            Text(message, style = NoemaTypography.BodySmall, color = StatusTone.Danger.foreground)
            if (onCheckModelConfig != null) NoemaAction(stringResource(R.string.ui_check_model_settings), onCheckModelConfig, NoemaActionVariant.Primary)
        }
    }
}

private val AgentTurnState.Failed.isModelFailure: Boolean
    get() = reason == RunFailure.Provider || reason == RunFailure.Protocol

@Composable
private fun ResponseActions(turn: ConversationTurn, copy: ((String) -> Unit)?, retry: ((String) -> Unit)?, reader: MessageReader?) {
    val labelContext = LocalContext.current

    Column(Modifier.fillMaxWidth()) {
        HorizontalDivider(color = NoemaColors.Hairline)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (turn.modelId != null) {
                IconGlyph(NoemaIcon.Model, Modifier.padding(end = NoemaSpacing.Small).size(16.dp))
                Text(turn.modelId, Modifier.weight(1f), style = NoemaTypography.Hash, color = NoemaColors.InkMuted)
            } else {
                Spacer(Modifier.weight(1f))
            }
            if (reader != null && turn.assistantText.isNotEmpty()) {
                val speaking = reader.speaking == turn.turnId
                ConversationIconButton(if (speaking) NoemaIcon.Stop else NoemaIcon.Speaker,
                    stringResource(if (speaking) R.string.sys_stop_speech else R.string.sys_speak)) { reader.toggle(turn.turnId, turn.assistantText) }
            }
            if (copy != null && turn.assistantText.isNotEmpty()) {
                ConversationIconButton(NoemaIcon.Clipboard, labelContext.getString(R.string.label_copy_reply)) { copy(turn.assistantText) }
            }
            if (retry != null) ConversationIconButton(NoemaIcon.Retry, labelContext.getString(R.string.label_retry_response)) { retry(turn.turnId) }
        }
    }
}

@Composable
private fun ThinkingCapsule(turn: ConversationTurn) {
    val labelContext = LocalContext.current
    var expanded by remember { mutableStateOf(false) }
    val status = turnStatus(turn.state, labelContext)
    val elapsed = turn.elapsedMs?.let(::formatElapsed)
    val tone = turnTone(turn.state)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        Row(
            Modifier.heightIn(min = NoemaSpacing.TouchTarget).clip(NoemaShapes.Pill)
                .clickable(role = Role.Button, onClickLabel = if (expanded) labelContext.getString(R.string.label_collapse_reasoning_details) else labelContext.getString(R.string.label_expand_reasoning_details)) {
                    expanded = !expanded
                }
                .semantics { stateDescription = if (expanded) labelContext.getString(R.string.label_expanded) else labelContext.getString(R.string.label_collapsed) },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier.background(tone.background, NoemaShapes.Pill)
                    .padding(horizontal = NoemaSpacing.Medium, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
            ) {
                val pulse = if (tone == StatusTone.Active) {
                    val transition = androidx.compose.animation.core.rememberInfiniteTransition(label = "task")
                    transition.animateFloat(initialValue = 0.35f, targetValue = 1f,
                        animationSpec = androidx.compose.animation.core.infiniteRepeatable(
                            androidx.compose.animation.core.tween(850), androidx.compose.animation.core.RepeatMode.Reverse),
                        label = "pulse").value
                } else 1f
                Box(Modifier.size(6.dp).background(tone.foreground.copy(alpha = pulse), CircleShape))
                Text(
                    if (elapsed != null) "$status · $elapsed" else status,
                    Modifier.weight(1f, fill = false),
                    style = NoemaTypography.Micro,
                    color = tone.foreground,
                )
                IconGlyph(NoemaIcon.ChevronDown, Modifier.size(14.dp).rotate(if (expanded) 180f else 0f), tone.foreground)
            }
        }
        if (expanded) {
            Column(
                Modifier.fillMaxWidth().background(NoemaColors.Surface, NoemaShapes.Control)
                    .conversationLeadingRule(StatusTone.Active.foreground)
                    .padding(NoemaSpacing.Medium),
                verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
            ) {
                if (turn.modelId != null) {
                    val effective = turn.effectiveReasoning?.let { reasoningLabel(it, labelContext) }
                    val configuration = listOfNotNull(turn.modelId, labelContext.getString(turn.effort.tier.labelResource()), effective).joinToString(" · ")
                    Text(configuration, style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
                }
                val readings = turn.usageByAttempt.values
                if (readings.isNotEmpty()) {
                    val input = readings.sumIfComplete { it.inputTokens }
                    val output = readings.sumIfComplete { it.outputTokens }
                    Text(stringResource(R.string.sys_usage, input ?: "—", output ?: "—"), style = NoemaTypography.Micro)
                    if (readings.all { it.estimatedUsd != null }) {
                        Text(stringResource(R.string.sys_estimate, String.format(Locale.ROOT, "%.6f", readings.sumOf { it.estimatedUsd!! })),
                            style = NoemaTypography.Micro)
                    }
                }
                turn.modelOrigin?.let { Text(it, style = NoemaTypography.Hash, color = NoemaColors.InkMuted) }
                turn.publicSummaries.forEach { summary -> Text(summary, style = NoemaTypography.BodySmall, color = NoemaColors.Ink) }
                turn.steps.forEach { step ->
                    val label = step.argument?.let { stringResource(step.labelRes, it) } ?: stringResource(step.labelRes)
                    val time = step.elapsedMs?.let(::formatElapsed)
                    Text(
                        if (time == null) label else "$label · $time",
                        style = NoemaTypography.Micro,
                        color = NoemaColors.InkMuted,
                    )
                }
                if (turn.failureMessage != null && turn.failureMessage != status) {
                    Text(labelContext.localizedRunDiagnostic(turn.failureMessage), style = NoemaTypography.Micro, color = StatusTone.Danger.foreground)
                }
            }
        }
    }
}

internal fun Collection<dev.noema.agent.ModelUsage>.sumIfComplete(read: (dev.noema.agent.ModelUsage) -> Int?): Long? {
    var total = 0L
    if (isEmpty()) return null
    for (usage in this) total += read(usage) ?: return null
    return total
}

private fun formatElapsed(ms: Long): String =
    if (ms < 1000) "$ms ms" else String.format(Locale.ROOT, "%.1f s", ms / 1000.0)

private fun turnTone(state: AgentTurnState): StatusTone = when (state) {
    AgentTurnState.Input, is AgentTurnState.Reasoning, is AgentTurnState.Tooling, is AgentTurnState.Executing -> StatusTone.Active
    is AgentTurnState.AwaitingApproval, is AgentTurnState.Paused -> StatusTone.Pending
    is AgentTurnState.Delivered -> if (state.outcome == DeliveryOutcome.Completed) StatusTone.Ready else StatusTone.Pending
    is AgentTurnState.Cancelled -> StatusTone.Neutral
    is AgentTurnState.Failed -> StatusTone.Danger
}

private fun turnStatus(state: AgentTurnState, context: android.content.Context): String = when (state) {
    AgentTurnState.Input, is AgentTurnState.Reasoning -> context.getString(R.string.sys_state_thinking)
    is AgentTurnState.Tooling -> context.getString(R.string.sys_state_tools)
    is AgentTurnState.Executing -> context.getString(R.string.sys_state_running)
    is AgentTurnState.AwaitingApproval -> context.getString(R.string.sys_state_approval)
    is AgentTurnState.Delivered -> if (state.outcome == DeliveryOutcome.Completed) context.getString(R.string.sys_state_done) else context.getString(R.string.sys_state_partial)
    is AgentTurnState.Cancelled -> context.getString(R.string.sys_state_stopped)
    is AgentTurnState.Failed -> if (state.isModelFailure) context.getString(R.string.sys_state_model_error) else context.conversationFailureText(state.safeMessage).ifBlank { context.getString(R.string.sys_state_run_error) }
    is AgentTurnState.Paused -> when (state.reason) {
        PauseReason.User -> context.getString(R.string.sys_state_paused)
        PauseReason.MissingCredential -> context.getString(R.string.sys_state_needs_model)
        PauseReason.MissingGrant -> context.getString(R.string.sys_state_grant)
        PauseReason.ApprovalExpired -> context.getString(R.string.sys_state_expired)
        PauseReason.Budget -> context.getString(R.string.sys_state_budget)
        PauseReason.Conflict -> context.getString(R.string.sys_state_conflict)
        PauseReason.EffectUnknown -> context.getString(R.string.sys_state_effect)
        PauseReason.ProcessDeath -> context.getString(R.string.sys_state_interrupted)
        PauseReason.BackgroundRestricted -> context.getString(R.string.sys_state_background)
        PauseReason.ModelRequestEncoding -> context.getString(R.string.sys_state_encode)
        PauseReason.ModelContinuationUnavailable -> context.getString(R.string.sys_state_unavailable)
    }
}

private fun android.content.Context.conversationFailureText(message: String): String = when (message) {
    "chat.attachment_unavailable", getString(R.string.legacy_chat_attachment_failure) -> getString(R.string.chat_attachment_unavailable)
    "chat.memory_unavailable", getString(R.string.legacy_chat_memory_failure) -> getString(R.string.chat_memory_unavailable)
    else -> localizedRunDiagnostic(message)
}
