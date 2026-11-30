package dev.noema.app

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
                    UserBubble(turn, onConversationImage)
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
                                Text("此版本无法预览", style = NoemaTypography.BodySmall, color = NoemaColors.Ink)
                                NoemaAction("查看本轮审计", { onOpen(audit) })
                            }
                        }
                    }
                    if (turn.assistantText.isNotEmpty()) ConversationMarkdownView(turn.assistantText, copy)
                    val retry = onRetryTurn?.takeIf { latest && !turn.busy && turn.canRetry }
                    if (!turn.busy && (turn.assistantText.isNotEmpty() || retry != null)) {
                        ResponseActions(turn, copy, retry)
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
                    Text("回到底部", style = NoemaTypography.Micro, color = NoemaColors.Ink)
                }
            }
        }
    }
}

@Composable
private fun transcriptClipboard(): (String) -> Unit {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    return { value ->
        scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Noema", value))) }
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
                else Text("图片附件 · ${turn.attachments.size} 张", style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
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
    val reason = (turn.state as AgentTurnState.Paused).reason
    val config = onCheckModelConfig?.takeIf {
        reason == PauseReason.MissingCredential || reason == PauseReason.ModelRequestEncoding || reason == PauseReason.Budget
    }
    Column(verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
            if (config != null) NoemaAction("检查模型配置", config, NoemaActionVariant.Primary)
            if (onResumeTurn != null && reason != PauseReason.ModelContinuationUnavailable) {
                NoemaAction("继续任务", { onResumeTurn(turn.turnId) },
                    if (config == null) NoemaActionVariant.Primary else NoemaActionVariant.Outlined)
            }
            if (!temporary && (reason == PauseReason.EffectUnknown || reason == PauseReason.ModelContinuationUnavailable ||
                    turn.resumeMessage != null)) {
                NoemaAction("查看本轮审计", { onOpen(DeepLinkTarget.TurnAudit(turn.turnId)) })
            }
        }
        val guidance = turn.resumeMessage ?: when (reason) {
            PauseReason.ModelRequestEncoding -> "请检查模型配置和本轮输入。"
            PauseReason.ModelContinuationUnavailable -> "请核对本轮状态，再发送新消息。"
            else -> null
        }
        guidance?.let { Text(it, color = NoemaColors.InkMuted, style = NoemaTypography.BodySmall) }
    }
}

@Composable
private fun ModelFailureCard(state: AgentTurnState.Failed, onCheckModelConfig: (() -> Unit)?) {
    val oldPrefix = "模型流未成功完成 · "
    val legacyReason = StreamFailure.entries.firstOrNull { state.safeMessage == oldPrefix + it.name }
    val message = legacyReason?.let { LlmStreamEvent.Failed(it).userMessage() }
        ?: state.safeMessage.ifBlank { LlmStreamEvent.Failed(StreamFailure.Provider).userMessage() }
    Surface(Modifier.fillMaxWidth(), color = StatusTone.Danger.background, shape = NoemaShapes.Card) {
        Column(Modifier.padding(NoemaSpacing.Content), verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
            Text(message, style = NoemaTypography.BodySmall, color = StatusTone.Danger.foreground)
            if (onCheckModelConfig != null) NoemaAction("检查模型配置", onCheckModelConfig, NoemaActionVariant.Primary)
        }
    }
}

private val AgentTurnState.Failed.isModelFailure: Boolean
    get() = reason == RunFailure.Provider || reason == RunFailure.Protocol

@Composable
private fun ResponseActions(turn: ConversationTurn, copy: ((String) -> Unit)?, retry: ((String) -> Unit)?) {
    if (turn.modelId == null && copy == null && retry == null) return
    Column(Modifier.fillMaxWidth()) {
        HorizontalDivider(color = NoemaColors.Hairline)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (turn.modelId != null) {
                IconGlyph(NoemaIcon.Model, Modifier.padding(end = NoemaSpacing.Small).size(16.dp))
                Text(turn.modelId, Modifier.weight(1f), style = NoemaTypography.Hash, color = NoemaColors.InkMuted)
            } else {
                Spacer(Modifier.weight(1f))
            }
            if (copy != null && turn.assistantText.isNotEmpty()) {
                ConversationIconButton(NoemaIcon.Clipboard, "复制回复") { copy(turn.assistantText) }
            }
            if (retry != null) ConversationIconButton(NoemaIcon.Retry, "重试回复") { retry(turn.turnId) }
        }
    }
}

@Composable
private fun ThinkingCapsule(turn: ConversationTurn) {
    var expanded by remember { mutableStateOf(false) }
    val status = turnStatus(turn.state)
    val elapsed = turn.elapsedMs?.let(::formatElapsed)
    val tone = turnTone(turn.state)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        Row(
            Modifier.heightIn(min = NoemaSpacing.TouchTarget).clip(NoemaShapes.Pill)
                .clickable(role = Role.Button, onClickLabel = if (expanded) "收起思考记录" else "展开思考记录") {
                    expanded = !expanded
                }
                .semantics { stateDescription = if (expanded) "已展开" else "已收起" },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier.background(tone.background, NoemaShapes.Pill)
                    .padding(horizontal = NoemaSpacing.Medium, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
            ) {
                Box(Modifier.size(6.dp).background(tone.foreground, CircleShape))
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
                    val effective = turn.effectiveReasoning?.let(::reasoningLabel)
                    val configuration = listOfNotNull(turn.modelId, turn.effort.tier.name, effective).joinToString(" · ")
                    Text(configuration, style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
                }
                turn.modelOrigin?.let { Text(it, style = NoemaTypography.Hash, color = NoemaColors.InkMuted) }
                turn.publicSummaries.forEach { summary -> Text(summary, style = NoemaTypography.BodySmall, color = NoemaColors.Ink) }
                turn.steps.forEach { step ->
                    val time = step.elapsedMs?.let(::formatElapsed)
                    Text(
                        if (time == null) step.label else "${step.label} · $time",
                        style = NoemaTypography.Micro,
                        color = NoemaColors.InkMuted,
                    )
                }
                if (turn.failureMessage != null && turn.failureMessage != status) {
                    Text(turn.failureMessage, style = NoemaTypography.Micro, color = StatusTone.Danger.foreground)
                }
            }
        }
    }
}

private fun formatElapsed(ms: Long): String =
    if (ms < 1000) "$ms ms" else String.format(Locale.ROOT, "%.1f 秒", ms / 1000.0)

private fun turnTone(state: AgentTurnState): StatusTone = when (state) {
    AgentTurnState.Input, is AgentTurnState.Reasoning, is AgentTurnState.Tooling, is AgentTurnState.Executing -> StatusTone.Active
    is AgentTurnState.AwaitingApproval, is AgentTurnState.Paused -> StatusTone.Pending
    is AgentTurnState.Delivered -> if (state.outcome == DeliveryOutcome.Completed) StatusTone.Ready else StatusTone.Pending
    is AgentTurnState.Cancelled -> StatusTone.Neutral
    is AgentTurnState.Failed -> StatusTone.Danger
}

private fun turnStatus(state: AgentTurnState): String = when (state) {
    AgentTurnState.Input, is AgentTurnState.Reasoning -> "思考中"
    is AgentTurnState.Tooling -> "检查工具调用"
    is AgentTurnState.Executing -> "执行中"
    is AgentTurnState.AwaitingApproval -> "等待本机确认"
    is AgentTurnState.Delivered -> if (state.outcome == DeliveryOutcome.Completed) "已完成" else "部分完成"
    is AgentTurnState.Cancelled -> "已停止"
    is AgentTurnState.Failed -> if (state.isModelFailure) "模型请求失败" else state.safeMessage.ifBlank { "运行失败" }
    is AgentTurnState.Paused -> when (state.reason) {
        PauseReason.User -> "已暂停"
        PauseReason.MissingCredential -> "等待配置模型或密钥"
        PauseReason.MissingGrant -> "等待授权"
        PauseReason.ApprovalExpired -> "审批已过期"
        PauseReason.Budget -> "当前上下文超出模型预算"
        PauseReason.Conflict -> "检测到版本冲突"
        PauseReason.EffectUnknown -> "等待核对执行结果"
        PauseReason.ProcessDeath -> "运行已中断"
        PauseReason.BackgroundRestricted -> "等待前台继续"
        PauseReason.ModelRequestEncoding -> "[REQUEST-ENCODE] 模型请求编码失败"
        PauseReason.ModelContinuationUnavailable -> "模型工具续传信息已失效"
    }
}
