package dev.noema.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.noema.agent.AgentTurnState
import dev.noema.agent.DeliveryOutcome
import dev.noema.agent.PauseReason
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaShapes
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography
import dev.noema.design.SkillCard
import dev.noema.skills.DeepLinkTarget
import dev.noema.skills.GalleryImage
import dev.noema.skills.TurnRef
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
) {
    val scroll = if (temporary) remember { LazyListState() } else rememberLazyListState()
    val thumbnail: (@Composable (String, GalleryImage, Modifier) -> Unit)? =
        if (onImage == null) null else { galleryId, image, placement ->
            ArtifactThumbnail(galleryId, image, placement, onImage)
        }
    LaunchedEffect(turns.lastOrNull()?.turnId) {
        if (turns.isNotEmpty()) scroll.scrollToItem(turns.lastIndex)
    }
    LazyColumn(
        modifier,
        state = scroll,
        contentPadding = PaddingValues(NoemaSpacing.Content),
        verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Large),
    ) {
        items(turns, key = ConversationTurn::turnId) { turn ->
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Medium)) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                    Text(
                        turn.input,
                        Modifier.fillMaxWidth(0.82f).background(
                            NoemaColors.Surface,
                            RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomEnd = 5.dp, bottomStart = 20.dp),
                        ).padding(horizontal = NoemaSpacing.Content, vertical = NoemaSpacing.Small),
                        style = NoemaTypography.Body,
                        color = NoemaColors.Ink,
                    )
                }
                ThinkingCapsule(turn)
                if (onResumeTurn != null && turn.turnId == turns.lastOrNull()?.turnId && turn.state is AgentTurnState.Paused) {
                    Row(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                        TextButton(onClick = { onResumeTurn(turn.turnId) }) { Text("继续任务") }
                        if (!temporary && (turn.state.reason == PauseReason.EffectUnknown || turn.resumeMessage != null)) {
                            TextButton(onClick = { onOpen(DeepLinkTarget.TurnAudit(turn.turnId)) }) { Text("查看本轮审计") }
                        }
                    }
                    turn.resumeMessage?.let {
                        Text(it, color = NoemaColors.InkMuted, style = NoemaTypography.BodySmall)
                    }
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
                    Surface(Modifier.fillMaxWidth(), color = NoemaColors.Surface, shape = NoemaShapes.Card) {
                        Column(Modifier.padding(NoemaSpacing.Content)) {
                            Text("此版本无法预览", style = NoemaTypography.BodySmall, color = NoemaColors.Ink)
                            TextButton(onClick = { onOpen(audit) }) { Text("查看本轮审计") }
                        }
                    }
                }
                if (turn.assistantText.isNotEmpty()) {
                    Text(turn.assistantText, style = NoemaTypography.Body, color = NoemaColors.Ink)
                }
            }
        }
    }
}

@Composable
private fun ThinkingCapsule(turn: ConversationTurn) {
    var expanded by remember { mutableStateOf(false) }
    val state = turn.state
    val running = state is AgentTurnState.Input || state is AgentTurnState.Reasoning ||
        state is AgentTurnState.Tooling || state is AgentTurnState.Executing
    val status = turnStatus(state)
    val elapsed = turn.elapsedMs?.let(::formatElapsed)
    val stroke = if (running) {
        Brush.horizontalGradient(listOf(NoemaColors.EffortStart, NoemaColors.EffortMid, NoemaColors.EffortEnd))
    } else {
        SolidColor(NoemaColors.Hairline)
    }
    Column(
        Modifier.fillMaxWidth().clip(NoemaShapes.Card)
            .background(if (running) NoemaColors.Canvas else NoemaColors.Surface)
            .border(NoemaSpacing.Hairline, stroke, NoemaShapes.Card),
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = NoemaSpacing.TouchTarget)
                .clickable(role = Role.Button, onClickLabel = if (expanded) "收起思考记录" else "展开思考记录") {
                    expanded = !expanded
                }
                .semantics { stateDescription = if (expanded) "已展开" else "已收起" }
                .padding(horizontal = NoemaSpacing.Medium, vertical = NoemaSpacing.Small),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
        ) {
            Box(
                Modifier.size(14.dp).background(
                    if (running) Brush.sweepGradient(listOf(
                        NoemaColors.EffortStart, NoemaColors.EffortEnd, NoemaColors.EffortStart,
                    )) else SolidColor(NoemaColors.InkMuted),
                    CircleShape,
                ),
            )
            Text(
                if (elapsed != null) "$status · $elapsed" else status,
                Modifier.weight(1f),
                style = NoemaTypography.Action,
                color = NoemaColors.Ink,
            )
            NavIcon(NavShape.Back, Modifier.rotate(if (expanded) 90f else -90f), color = NoemaColors.InkMuted)
        }
        if (expanded) {
            HorizontalDivider(color = NoemaColors.Hairline)
            Column(
                Modifier.fillMaxWidth().padding(NoemaSpacing.Medium),
                verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
            ) {
                if (turn.modelId != null) {
                    val effective = turn.effectiveReasoning?.let(::reasoningLabel)
                    val configuration = listOfNotNull(turn.modelId, turn.effort.tier.name, effective).joinToString(" · ")
                    Text(configuration, style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
                }
                turn.publicSummaries.forEach { summary ->
                    Text(summary, style = NoemaTypography.BodySmall, color = NoemaColors.Ink)
                }
                turn.steps.forEach { step ->
                    val time = step.elapsedMs?.let(::formatElapsed)
                    Text(
                        if (time == null) step.label else "${step.label} · $time",
                        style = NoemaTypography.Micro,
                        color = NoemaColors.InkMuted,
                    )
                }
                if (turn.failureMessage != null && turn.failureMessage != status) {
                    Text(turn.failureMessage, style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
                }
            }
        }
    }
}

private fun formatElapsed(ms: Long): String =
    if (ms < 1000) "$ms ms" else String.format(Locale.ROOT, "%.1f 秒", ms / 1000.0)

private fun turnStatus(state: AgentTurnState): String = when (state) {
    AgentTurnState.Input, is AgentTurnState.Reasoning -> "思考中"
    is AgentTurnState.Tooling -> "检查工具调用"
    is AgentTurnState.Executing -> "执行中"
    is AgentTurnState.AwaitingApproval -> "等待本机确认"
    is AgentTurnState.Delivered -> if (state.outcome == DeliveryOutcome.Completed) "已完成" else "部分完成"
    is AgentTurnState.Cancelled -> "已停止"
    is AgentTurnState.Failed -> state.safeMessage.ifBlank { "运行失败" }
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
    }
}
