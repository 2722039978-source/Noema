package dev.noema.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DrawerState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.noema.agent.ReasoningEffort
import dev.noema.agent.httpsOrigin
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaShapes
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography
import dev.noema.skills.DeepLinkTarget
import kotlinx.coroutines.launch

@Composable
internal fun ConversationScreen(
    state: ConversationSessionState,
    conversationId: String?,
    onToggleTemporary: () -> Unit,
    onNewConversation: () -> Unit,
    onOpen: (DeepLinkTarget) -> Unit,
    onEffortChange: (ReasoningEffort) -> Unit,
    onSubmit: (String) -> Unit,
    onStop: () -> Unit,
    onImage: ArtifactImageLoader? = null,
    onOpenCuaCenter: (() -> Unit)? = null,
    onOpenCalendar: ((turnId: String, eventRef: String) -> Unit)? = null,
    onResumeTurn: ((String) -> Unit)? = null,
    onSelectModel: (String) -> Unit = {},
) {
    val temporary = state.temporary
    val conversation = state.conversation(conversationId)
    val isMissing = conversationId != null && conversation == null
    val draft = remember(conversationId) { TextFieldState() }
    val newConversation = {
        draft.edit { replace(0, length, "") }
        onNewConversation()
    }
    val drawer = remember { DrawerState(DrawerValue.Closed) }
    val scope = rememberCoroutineScope()
    BackHandler(drawer.isOpen) { scope.launch { drawer.close() } }

    ModalNavigationDrawer(
        drawerState = drawer,
        drawerContent = {
            ModalDrawerSheet(
                modifier = Modifier.widthIn(max = 308.dp),
                drawerContainerColor = NoemaColors.Surface,
                windowInsets = WindowInsets.safeDrawing,
            ) {
                val closeThen: (() -> Unit) -> Unit = { action ->
                    scope.launch {
                        drawer.close()
                        action()
                    }
                }
                if (temporary) {
                    Column(Modifier.verticalScroll(remember { ScrollState(0) }).padding(NoemaSpacing.Content)) {
                        DrawerAction("新建临时对话") { closeThen(newConversation) }
                        DrawerAction("退出临时对话") { closeThen(onToggleTemporary) }
                    }
                } else {
                    val select: (DeepLinkTarget) -> Unit = { route ->
                        closeThen { onOpen(route) }
                    }
                    TaskDrawer(state.history, conversationId, { closeThen(newConversation) }, select)
                }
            }
        },
    ) {
        Column(
            Modifier.fillMaxSize().background(NoemaColors.Canvas).windowInsetsPadding(WindowInsets.safeDrawing),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                Modifier.widthIn(max = NoemaSpacing.ReadingWidth).fillMaxWidth()
                    .heightIn(min = 56.dp).padding(horizontal = NoemaSpacing.Small),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier.heightIn(min = NoemaSpacing.TouchTarget)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(role = Role.Button) { scope.launch { drawer.open() } }
                        .semantics { contentDescription = "打开任务抽屉" }
                        .padding(horizontal = NoemaSpacing.Small),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    NavIcon(NavShape.Menu)
                    Spacer(Modifier.size(NoemaSpacing.Small))
                    Image(painterResource(R.drawable.ic_noema_brand), null, Modifier.size(NoemaSpacing.Large))
                    Spacer(Modifier.size(NoemaSpacing.ExtraSmall))
                    Text("Noema", style = NoemaTypography.Title, color = NoemaColors.Ink)
                }
                Spacer(Modifier.weight(1f))
                TopAction(
                    NavShape.Temporary, "临时对话", onToggleTemporary, temporary,
                    if (temporary) "已开启" else "已关闭",
                )
                TopAction(NavShape.New, "新对话", newConversation)
            }
            if (temporary) {
                Text("临时对话 · 不写入历史", style = NoemaTypography.Micro, color = NoemaColors.Focus)
                state.model?.profile?.let { profile ->
                    Text("${httpsOrigin(profile.endpoint)} · 服务端保留按该服务政策",
                        style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
                }
            }
            val historyError = state.historyError?.takeIf { conversation == null }
            if (historyError != null || (isMissing && !state.loadingHistory)) {
                Text(
                    historyError ?: "此对话已删除或不可访问",
                    Modifier.padding(NoemaSpacing.Content),
                    color = NoemaColors.InkMuted,
                    style = NoemaTypography.BodySmall,
                )
            }
            val body = Modifier.weight(1f).widthIn(max = NoemaSpacing.ReadingWidth).fillMaxWidth()
            if (conversation?.turns.isNullOrEmpty() && !isMissing && !state.loadingHistory && state.historyError == null) {
                ConversationWelcome(body)
            } else {
                ConversationTranscriptView(
                    turns = conversation?.turns.orEmpty(),
                    temporary = temporary,
                    conversationId = conversation?.conversationId,
                    onOpen = onOpen,
                    modifier = body,
                    onImage = onImage,
                    onOpenCuaCenter = onOpenCuaCenter,
                    onOpenCalendar = onOpenCalendar,
                    onResumeTurn = onResumeTurn,
                )
            }
            ConversationComposer(
                draft = draft,
                effort = state.effortFor(conversationId),
                model = state.model,
                temporary = temporary,
                enabled = !isMissing,
                busy = conversation?.busy == true,
                onEffortChange = onEffortChange,
                onSubmit = onSubmit,
                onStop = onStop,
                modifier = Modifier.widthIn(max = NoemaSpacing.ReadingWidth).fillMaxWidth(),
                modelChoices = state.modelChoices,
                onSelectModel = onSelectModel,
            )
        }
    }
}

@Composable
private fun ConversationWelcome(modifier: Modifier) {
    Box(modifier.clipToBounds(), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier.padding(horizontal = NoemaSpacing.Content),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Medium),
        ) {
            Image(painterResource(R.drawable.ic_noema_brand), null, Modifier.size(64.dp))
            Text("今天想从哪里开始？", style = NoemaTypography.Title, color = NoemaColors.Ink)
        }
    }
}

@Composable
private fun TaskDrawer(
    history: List<ConversationHistoryItem>,
    conversationId: String?,
    onNewConversation: () -> Unit,
    onOpen: (DeepLinkTarget) -> Unit,
) {
    val query = remember { TextFieldState() }
    val search = query.text.toString().trim()
    val visibleHistory = if (search.isEmpty()) history else history.filter { it.title.contains(search, ignoreCase = true) }
    LazyColumn(contentPadding = PaddingValues(NoemaSpacing.Content)) {
        item {
            BasicTextField(
                state = query,
                modifier = Modifier.fillMaxWidth().heightIn(min = NoemaSpacing.TouchTarget)
                    .background(NoemaColors.Canvas, NoemaShapes.Pill)
                    .semantics { contentDescription = "搜索任务" },
                textStyle = NoemaTypography.BodySmall.copy(color = NoemaColors.Ink),
                lineLimits = TextFieldLineLimits.SingleLine,
                decorator = { inner ->
                    Box(
                        Modifier.fillMaxWidth().heightIn(min = NoemaSpacing.TouchTarget)
                            .padding(horizontal = NoemaSpacing.Content),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (query.text.isEmpty()) {
                            Text("搜索任务", color = NoemaColors.InkMuted, style = NoemaTypography.BodySmall)
                        }
                        inner()
                    }
                },
            )
        }
        item {
            Spacer(Modifier.size(NoemaSpacing.Small))
            DrawerAction("新对话", onClick = onNewConversation)
            FlavorDrawerItems(onOpen)
            DrawerItem("图像与产物库", DeepLinkTarget.Library, onOpen)
            DrawerItem("授权工作区", DeepLinkTarget.Workspaces, onOpen)
            DrawerItem("模型与远程 MCP", DeepLinkTarget.Connections, onOpen)
        }
        if (visibleHistory.isNotEmpty()) {
            item {
                HorizontalDivider(Modifier.padding(vertical = NoemaSpacing.Medium), color = NoemaColors.Hairline)
            }
        } else if (search.isNotEmpty() && history.isNotEmpty()) {
            item {
                Text(
                    "没有匹配的任务",
                    Modifier.padding(NoemaSpacing.Medium),
                    style = NoemaTypography.Micro,
                    color = NoemaColors.InkMuted,
                )
            }
        }
        items(visibleHistory, key = ConversationHistoryItem::conversationId) { item ->
            DrawerAction(item.title, selected = item.conversationId == conversationId) {
                onOpen(DeepLinkTarget.Chat(item.conversationId))
            }
        }
    }
}

@Composable
internal fun DrawerItem(label: String, target: DeepLinkTarget, onOpen: (DeepLinkTarget) -> Unit) =
    DrawerAction(label) { onOpen(target) }

@Composable
private fun DrawerAction(label: String, selected: Boolean = false, onClick: () -> Unit) {
    Text(
        label,
        Modifier.fillMaxWidth().heightIn(min = NoemaSpacing.TouchTarget)
            .clip(NoemaShapes.Control)
            .background(if (selected) NoemaColors.Canvas else Color.Transparent)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(NoemaSpacing.Medium),
        style = NoemaTypography.BodySmall,
        color = NoemaColors.Ink,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
internal fun DestinationScreen(title: String, onBack: () -> Unit, emptyText: String) {
    Column(
        Modifier.fillMaxSize().background(NoemaColors.Canvas).windowInsetsPadding(WindowInsets.safeDrawing),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            Modifier.widthIn(max = NoemaSpacing.ReadingWidth).fillMaxWidth()
                .heightIn(min = 56.dp).padding(horizontal = NoemaSpacing.Small),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack, modifier = Modifier.semantics { contentDescription = "返回" }) {
                NavIcon(NavShape.Back)
            }
            Text(title, style = NoemaTypography.Title, color = NoemaColors.Ink, modifier = Modifier.weight(1f))
        }
        HorizontalDivider(color = NoemaColors.Hairline)
        Box(Modifier.widthIn(max = NoemaSpacing.ReadingWidth).fillMaxWidth().padding(NoemaSpacing.Content)) {
            Text(emptyText, style = NoemaTypography.BodySmall, color = NoemaColors.InkMuted)
        }
    }
}

@Composable
private fun TopAction(
    shape: NavShape,
    description: String,
    onClick: () -> Unit,
    active: Boolean = false,
    state: String? = null,
) {
    IconButton(
        onClick = onClick,
        modifier = Modifier.semantics {
            contentDescription = description
            if (state != null) stateDescription = state
        },
    ) {
        val tile = RoundedCornerShape(12.dp)
        Box(
            Modifier.size(36.dp)
                .background(if (active) NoemaColors.EffortEnd.copy(alpha = 0.09f) else NoemaColors.Canvas, tile)
                .border(NoemaSpacing.Hairline, if (active) NoemaColors.Focus else NoemaColors.Hairline, tile),
            contentAlignment = Alignment.Center,
        ) {
            NavIcon(shape, color = if (active) NoemaColors.Focus else NoemaColors.InkMuted)
        }
    }
}

internal enum class NavShape { Menu, Temporary, New, Back, Bolt, Send, Stop }

@Composable
internal fun NavIcon(shape: NavShape, modifier: Modifier = Modifier, color: Color = NoemaColors.Ink) {
    Canvas(modifier.size(20.dp)) {
        val unit = size.width / 24f
        fun at(x: Float, y: Float) = Offset(x * unit, y * unit)
        val width = 1.8f * unit
        when (shape) {
            NavShape.Menu -> {
                drawLine(color, at(4f, 8f), at(20f, 8f), width, StrokeCap.Round)
                drawLine(color, at(4f, 15f), at(16f, 15f), width, StrokeCap.Round)
            }
            NavShape.Back -> {
                drawLine(color, at(14f, 5f), at(7f, 12f), width, StrokeCap.Round)
                drawLine(color, at(7f, 12f), at(14f, 19f), width, StrokeCap.Round)
            }
            NavShape.New -> {
                val path = Path().apply {
                    moveTo(4f * unit, 20f * unit)
                    lineTo(5f * unit, 15f * unit)
                    lineTo(16f * unit, 4f * unit)
                    lineTo(20f * unit, 8f * unit)
                    lineTo(9f * unit, 19f * unit)
                    close()
                }
                drawPath(path, color, style = Stroke(width))
                drawLine(color, at(13f, 20f), at(20f, 20f), width, StrokeCap.Round)
            }
            NavShape.Temporary -> {
                val path = Path().apply {
                    moveTo(6.8f * unit, 18.1f * unit)
                    lineTo(4f * unit, 20f * unit)
                    lineTo(4.9f * unit, 16.3f * unit)
                    cubicTo(1.7f * unit, 8.1f * unit, 7.7f * unit, 4f * unit, 12.1f * unit, 4f * unit)
                    cubicTo(17.2f * unit, 4f * unit, 20f * unit, 8f * unit, 20f * unit, 12.2f * unit)
                    cubicTo(20f * unit, 16.6f * unit, 15.9f * unit, 20.9f * unit, 6.8f * unit, 18.1f * unit)
                    close()
                }
                val dash = PathEffect.dashPathEffect(floatArrayOf(3.1f * unit, 2.3f * unit))
                drawPath(path, color, style = Stroke(width = width, cap = StrokeCap.Round, pathEffect = dash))
            }
            NavShape.Bolt -> {
                val path = Path().apply {
                    moveTo(13f * unit, 2f * unit)
                    lineTo(5f * unit, 13f * unit)
                    lineTo(11f * unit, 13f * unit)
                    lineTo(10f * unit, 22f * unit)
                    lineTo(19f * unit, 10f * unit)
                    lineTo(13f * unit, 10f * unit)
                    close()
                }
                drawPath(path, color)
            }
            NavShape.Send -> {
                drawLine(color, at(12f, 20f), at(12f, 5f), width, StrokeCap.Round)
                drawLine(color, at(12f, 5f), at(6f, 11f), width, StrokeCap.Round)
                drawLine(color, at(12f, 5f), at(18f, 11f), width, StrokeCap.Round)
            }
            NavShape.Stop -> drawRoundRect(
                color,
                topLeft = at(6f, 6f),
                size = androidx.compose.ui.geometry.Size(12f * unit, 12f * unit),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(2f * unit),
            )
        }
    }
}
