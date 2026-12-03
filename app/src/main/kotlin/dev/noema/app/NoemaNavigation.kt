package dev.noema.app

import androidx.compose.foundation.layout.*
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.activity.compose.PredictiveBackHandler
import dev.noema.design.IconGlyph
import dev.noema.design.NoemaIcon
import android.content.ActivityNotFoundException
import android.content.Context
import android.widget.Toast
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import dev.noema.skills.DeepLinkTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@kotlinx.serialization.Serializable
private data object AppSettingsDestination

@Composable
internal fun NoemaNavigation(app: NoemaApplication, runtime: ConversationRuntime, intake: ConversationIntake? = null, onOpenTemporary: () -> Unit) {
    val labelContext = androidx.compose.ui.platform.LocalContext.current
    val navController = rememberNavController()
    val state = runtime.state.collectAsStateWithLifecycle()
    val taskRequest = app.taskForeground.openRequests.collectAsStateWithLifecycle()
    val coroutine = rememberCoroutineScope()
    val context = LocalContext.current
    val images = remember(app) { app.artifactImages() }
    val conversationImages = remember(runtime) { runtime.imageLoader() }
    var workspaceOrigin by remember { mutableStateOf<NavBackStackEntry?>(null) }
    var cuaOrigin by remember { mutableStateOf<VisibleConversationPage?>(null) }
    DisposableEffect(navController, runtime) {
        val listener = NavController.OnDestinationChangedListener { _, destination, _ ->
            val currentId = navController.currentBackStackEntry?.id
            runtime.retainWorkspacePage(currentId)
            val cuaCenter = destination.hasRoute<DeepLinkTarget.CuaCenter>()
            if (!cuaCenter) app.flavorHost.stopProjection()
            if (!destination.hasRoute<DeepLinkTarget.Workspaces>() && !destination.hasRoute<DeepLinkTarget.WorkspaceFiles>()) {
                workspaceOrigin = null
            }
            cuaOrigin?.takeIf { it.id != currentId && !cuaCenter }?.let {
                app.flavorHost.abandonVisiblePage(it)
                cuaOrigin = null
            }
        }
        navController.addOnDestinationChangedListener(listener)
        onDispose {
            navController.removeOnDestinationChangedListener(listener)
            runtime.retainWorkspacePage(null)
            app.flavorHost.stopProjection()
            cuaOrigin?.let(app.flavorHost::abandonVisiblePage)
        }
    }
    LifecycleResumeEffect(runtime) { onPauseOrDispose { runtime.retainWorkspacePage(null) } }
    val availableWidth = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp().value }
    val rail = availableWidth >= 600
    val wide = availableWidth >= 720
    val previewSaver = remember { androidx.compose.runtime.saveable.Saver<DeepLinkTarget?, String>(
        save = { it?.let { target -> kotlinx.serialization.json.Json.encodeToString(DeepLinkTarget.serializer(), target) } },
        restore = { encoded -> runCatching { kotlinx.serialization.json.Json.decodeFromString(DeepLinkTarget.serializer(), encoded) }.getOrNull() },
    ) }
    var preview by androidx.compose.runtime.saveable.rememberSaveable(stateSaver = previewSaver) { mutableStateOf<DeepLinkTarget?>(null) }
    var backFraction by remember { mutableFloatStateOf(0f) }
    val newConversation = {
        preview = null
        cuaOrigin?.let(app.flavorHost::abandonVisiblePage)
        cuaOrigin = null
        runtime.reset()
        navController.navigate(DeepLinkTarget.Home) {
            popUpTo<DeepLinkTarget.Home>()
            launchSingleTop = true
        }
    }
    val back: () -> Unit = { navController.popBackStack() }
    val open: (DeepLinkTarget) -> Unit = { target ->
        if (target == DeepLinkTarget.Workspaces) {
            workspaceOrigin = navController.currentBackStackEntry?.takeIf { it.visiblePage(navController)?.isVisible() == true }
        }
        if (target == DeepLinkTarget.CuaCenter) {
            cuaOrigin = navController.currentBackStackEntry?.visiblePage(navController)?.takeIf { it.isVisible() }
        }
        if (wide && (target is DeepLinkTarget.ArtifactPreview || target is DeepLinkTarget.Lightbox || target is DeepLinkTarget.Diff)) {
            preview = target
        } else {
            preview = null
            if (target == DeepLinkTarget.Home) newConversation() else navController.open(target)
        }
    }
    val deleteConversation: suspend (String) -> Boolean = { id ->
        val deleted = runtime.deleteConversation(id)
        val current = navController.currentBackStackEntry
        if (deleted && current?.destination?.hasRoute<DeepLinkTarget.Chat>() == true &&
            current.toRoute<DeepLinkTarget.Chat>().conversationId == id) newConversation()
        deleted
    }
    val activated: (Long?) -> Unit = { elapsed ->
        if (elapsed != null) Toast.makeText(context, labelContext.getString(R.string.detail_connected_ms, elapsed), Toast.LENGTH_SHORT).show()
        back()
        if (navController.currentDestination?.hasRoute<DeepLinkTarget.Connections>() == true) back()
    }
    LaunchedEffect(intake?.pending?.id) {
        if (intake?.pending != null && navController.currentDestination?.hasRoute<DeepLinkTarget.Home>() != true) newConversation()
    }
    LaunchedEffect(taskRequest.value) {
        taskRequest.value?.let { id ->
            open(DeepLinkTarget.Chat(id))
            app.taskForeground.consumeOpenRequest(id)
        }
    }
    LaunchedEffect(wide) {
        if (!wide) preview?.let { preview = null; navController.open(it) }
    }
    val current by navController.currentBackStackEntryAsState()
    Row(Modifier.fillMaxSize()) {
        if (rail) {
            NavigationRail {
                val chat = current?.destination?.let { it.hasRoute<DeepLinkTarget.Chat>() || it.hasRoute<DeepLinkTarget.Home>() } == true
                NavigationRailItem(selected = chat, onClick = {
                    if (!chat && !navController.popBackStack<DeepLinkTarget.Chat>(false)) navController.popBackStack<DeepLinkTarget.Home>(false)
                    preview = null
                }, icon = { IconGlyph(NoemaIcon.Model) }, label = { Text(stringResource(R.string.sys_rail_chat)) })
                NavigationRailItem(selected = current?.destination?.hasRoute<DeepLinkTarget.Library>() == true,
                    onClick = { open(DeepLinkTarget.Library) }, icon = { IconGlyph(NoemaIcon.Document) },
                    label = { Text(stringResource(R.string.sys_library)) })
                NavigationRailItem(selected = current?.destination?.hasRoute<DeepLinkTarget.Workspaces>() == true,
                    onClick = { open(DeepLinkTarget.Workspaces) }, icon = { IconGlyph(NoemaIcon.Folder) },
                    label = { Text(stringResource(R.string.sys_workspace)) })
            }
        }
        Box(Modifier.weight(1f).fillMaxHeight()) {
    NavHost(
        navController, startDestination = DeepLinkTarget.Home,
        enterTransition = { fadeIn(tween(155)) + slideInHorizontally(tween(185)) { it / 18 } },
        exitTransition = { fadeOut(tween(115)) + slideOutHorizontally(tween(145)) { -it / 32 } },
        popEnterTransition = { fadeIn(tween(155)) + slideInHorizontally(tween(185)) { -it / 32 } },
        popExitTransition = { fadeOut(tween(115)) + slideOutHorizontally(tween(145)) { it / 18 } },
    ) {
        composable<DeepLinkTarget.Home> { entry ->
            val page = remember(entry) { requireNotNull(entry.visiblePage(navController)) }
            val context = LocalContext.current
            ConversationScreen(
                state = state.value,
                conversationId = null,
                intake = intake,
                onToggleTemporary = onOpenTemporary,
                onNewConversation = newConversation,
                onOpen = open,
                onEffortChange = { runtime.setEffort(null, it) },
                onSubmit = { text ->
                    coroutine.launch {
                        val id = runtime.submit(null, text, page)
                        if (id != null && page.isVisible()) {
                            open(DeepLinkTarget.Chat(id))
                        }
                    }
                },
                onSubmitWithImages = { text, photos ->
                    when (val result = runtime.submitWithImages(null, text, photos, page)) {
                        is ConversationSubmission.Accepted -> {
                            result.conversationId?.takeIf { page.isVisible() }?.let { open(DeepLinkTarget.Chat(it)) }
                            true
                        }
                        is ConversationSubmission.Rejected -> context.showSubmission(result)
                    }
                },
                onConversationImage = conversationImages,
                onStop = { runtime.stop(null) },
                onSelectModel = { id -> coroutine.launch { app.models.select(id) } },
                onImage = images,
                onOpenCuaCenter = navController.liveCuaEntry()?.let { { open(DeepLinkTarget.CuaCenter) } },
                workspaceCapsule = { WorkspaceBindingCapsule(app.workspaces, app.workspaceAuthorization, page) { open(DeepLinkTarget.Workspaces) } },
                onLoadMoreHistory = runtime::loadMoreHistory,
                searchHistory = { query, limit -> app.database.searchDao().conversations(query, limit).map {
                    ConversationHistoryItem(it.conversationId, it.title, it.lastActiveAt)
                } },
                quickText = remember(app) { QuickTextActions(app) },
                onSettings = { navController.navigate(AppSettingsDestination) },
                onRenameConversation = runtime::renameConversation,
                onDeleteConversation = deleteConversation,
            )
            RunApprovalDialog(state.value.conversation(null), runtime, null)
        }
        composable<DeepLinkTarget.Chat> { entry ->
            val target = entry.toRoute<DeepLinkTarget.Chat>()
            val page = remember(entry) { requireNotNull(entry.visiblePage(navController)) }
            val local = LocalContext.current
            LaunchedEffect(target.conversationId) { runtime.restore(target.conversationId) }
            ConversationScreen(
                state = state.value,
                conversationId = target.conversationId,
                onToggleTemporary = onOpenTemporary,
                onNewConversation = newConversation,
                onOpen = open,
                onEffortChange = { runtime.setEffort(target.conversationId, it) },
                onSubmit = { text -> coroutine.launch { runtime.submit(target.conversationId, text, page) } },
                onSubmitWithImages = { text, photos ->
                    local.showSubmission(runtime.submitWithImages(target.conversationId, text, photos, page))
                },
                onConversationImage = conversationImages,
                onBranch = { turnId -> coroutine.launch {
                    val title = local.getString(R.string.sys_branch_title, state.value.conversation(target.conversationId)?.title.orEmpty())
                    val branchId = try { runtime.branchConversation(target.conversationId, turnId, title) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { null }
                    if (page.isVisible()) {
                        if (branchId != null) open(DeepLinkTarget.Chat(branchId))
                        else Toast.makeText(local, R.string.sys_branch_failed, Toast.LENGTH_SHORT).show()
                    }
                } },
                onRetryTurn = { turnId -> coroutine.launch {
                    local.showSubmission(runtime.retryVisible(target.conversationId, turnId, page))
                } },
                onStop = { runtime.stop(target.conversationId) },
                onSelectModel = { id -> coroutine.launch { app.models.select(id) } },
                onResumeTurn = { turnId -> coroutine.launch { runtime.resumeVisible(target.conversationId, turnId, page) } },
                onImage = images,
                onOpenCuaCenter = navController.liveCuaEntry()?.let { { open(DeepLinkTarget.CuaCenter) } },
                workspaceCapsule = { WorkspaceBindingCapsule(app.workspaces, app.workspaceAuthorization, page) { open(DeepLinkTarget.Workspaces) } },
                onLoadMoreHistory = runtime::loadMoreHistory,
                searchHistory = { query, limit -> app.database.searchDao().conversations(query, limit).map {
                    ConversationHistoryItem(it.conversationId, it.title, it.lastActiveAt)
                } },
                quickText = remember(app) { QuickTextActions(app) },
                onSettings = { navController.navigate(AppSettingsDestination) },
                onRenameConversation = runtime::renameConversation,
                onDeleteConversation = deleteConversation,
                onOpenCalendar = { turnId, eventRef ->
                    coroutine.launch {
                        if (!page.isVisible()) return@launch
                        val intent = try {
                            app.calendarCardIntent(runtime.turnAudit(turnId), target.conversationId, eventRef)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            null
                        }
                        if (!page.isVisible()) return@launch
                        try {
                            if (intent != null) local.startActivity(intent)
                            else Toast.makeText(local, CalendarCardExpired, Toast.LENGTH_SHORT).show()
                        } catch (_: ActivityNotFoundException) {
                            Toast.makeText(local, CalendarCardExpired, Toast.LENGTH_SHORT).show()
                        } catch (_: SecurityException) {
                            Toast.makeText(local, CalendarCardExpired, Toast.LENGTH_SHORT).show()
                        }
                    }
                },
            )
            RunApprovalDialog(state.value.conversation(target.conversationId), runtime, target.conversationId)
        }
        composable<AppSettingsDestination> { ApplicationSettingsScreen(app, back) }
        composable<DeepLinkTarget.Library> {
            LibraryRoute(app, back, open)
        }
        composable<DeepLinkTarget.Workspaces> {
            AuthorizedWorkspaceList(app.workspaces, back) { open(DeepLinkTarget.WorkspaceFiles(it)) }
        }
        composable<DeepLinkTarget.MemoryBlocks> {
            MemoryBlocksRoute(app.memoryBlocks, back)
        }
        composable<DeepLinkTarget.Connections> {
            val servers = app.mcp.settings.collectAsStateWithLifecycle(emptyList())
            ConnectionOverview(app, back, modelSettings = {
                ModelSettingsContent(app.models, app.credentials,
                    onOpenModel = { open(DeepLinkTarget.ModelDetail(it)) }, onActivated = activated)
            }, mcpSettings = {
                McpSettingsSection(servers.value, app.credentials, app.mcp::save, app.mcp::probe,
                    app.mcp::setEnabled, app.mcp::remove, app.mcp::credentialChanged)
            })
        }
        composable<DeepLinkTarget.ArtifactPreview> { entry ->
            ArtifactRoute(entry.toRoute<DeepLinkTarget.ArtifactPreview>(), app, back, open)
        }
        composable<DeepLinkTarget.WorkspaceFiles> { entry ->
            val origin = workspaceOrigin
            WorkspaceFilesRoute(entry.toRoute<DeepLinkTarget.WorkspaceFiles>(), app, back, open,
                onUseForNextTask = origin?.visiblePage(navController)?.let { page ->
                    { root ->
                        if (navController.currentBackStackEntry !== entry || workspaceOrigin !== origin ||
                            entry.lifecycle.currentState != Lifecycle.State.RESUMED) {
                            false
                        } else if (navController.popBackStack(origin.destination.id, inclusive = false) &&
                            navController.currentBackStackEntry === origin) {
                            runtime.authorizeNextWorkspace(page, root)
                            true
                        } else false
                    }
                },
            )
        }
        composable<DeepLinkTarget.ModelDetail> { entry ->
            val target = entry.toRoute<DeepLinkTarget.ModelDetail>()
            ModelDetailRoute(target.profileId, app.models, app.credentials, state.value.draftEffort, back,
                onTestedActivation = { activated(it) },
                onProfileReplaced = { newId ->
                    navController.navigate(DeepLinkTarget.ModelDetail(newId)) {
                        popUpTo<DeepLinkTarget.ModelDetail> { inclusive = true }
                    }
                })
        }
        composable<DeepLinkTarget.Diff> { entry ->
            WorkspaceDiffRoute(entry.toRoute<DeepLinkTarget.Diff>(), app, back)
        }
        composable<DeepLinkTarget.TurnAudit> { entry ->
            WorkspaceAuditRoute(entry.toRoute<DeepLinkTarget.TurnAudit>(), app, back, open)
        }
        composable<DeepLinkTarget.NodeAudit> { entry ->
            CuaAuditRoute(entry.toRoute<DeepLinkTarget.NodeAudit>().snapshotId, app, back)
        }
        composable<DeepLinkTarget.Lightbox> { entry ->
            LightboxRoute(entry.toRoute<DeepLinkTarget.Lightbox>(), app, back)
        }
        registerFlavorDestinations(app, back, open, currentCuaOrigin = { cuaOrigin })
    }
        }
        if (wide && preview != null) {
            val close = { preview = null }
            val currentPreview = preview
            Box(Modifier.weight(1f).fillMaxHeight().graphicsLayer {
                translationX = size.width * backFraction / 5
                alpha = 1f - backFraction * 0.35f
            }) {
                when (currentPreview) {
                    is DeepLinkTarget.ArtifactPreview -> ArtifactRoute(currentPreview, app, close, open)
                    is DeepLinkTarget.Lightbox -> LightboxRoute(currentPreview, app, close)
                    is DeepLinkTarget.Diff -> WorkspaceDiffRoute(currentPreview, app, close)
                    else -> Unit
                }
            }
            PredictiveBackHandler { events ->
                try {
                    events.collect { backFraction = it.progress }
                    close()
                } finally { backFraction = 0f }
            }
        }
    }
}

internal fun Context.showSubmission(result: ConversationSubmission): Boolean = when (result) {
    is ConversationSubmission.Accepted -> true
    is ConversationSubmission.Rejected -> {
        val message = result.limit?.let { getString(result.message, it) } ?: getString(result.message)
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        false
    }
}

private fun NavBackStackEntry.visiblePage(navController: NavHostController): VisibleConversationPage? {
    val conversationId = when {
        destination.hasRoute<DeepLinkTarget.Chat>() -> toRoute<DeepLinkTarget.Chat>().conversationId
        destination.hasRoute<DeepLinkTarget.Home>() -> null
        else -> return null
    }
    return VisibleConversationPage(id, conversationId) {
        navController.currentBackStackEntry === this && lifecycle.currentState == Lifecycle.State.RESUMED
    }
}

private fun NavHostController.open(target: DeepLinkTarget) {
    when (target) {
        is DeepLinkTarget.Chat,
        DeepLinkTarget.Library,
        DeepLinkTarget.Workspaces,
        DeepLinkTarget.MemoryBlocks,
        DeepLinkTarget.Connections,
        is DeepLinkTarget.ArtifactPreview,
        is DeepLinkTarget.WorkspaceFiles,
        is DeepLinkTarget.ModelDetail,
        is DeepLinkTarget.Diff,
        is DeepLinkTarget.TurnAudit,
        is DeepLinkTarget.NodeAudit,
        is DeepLinkTarget.Lightbox,
        -> navigate(target) { launchSingleTop = true }
        else -> openFlavorDestination(target)
    }
}

