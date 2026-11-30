package dev.noema.app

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

@Composable
internal fun NoemaNavigation(app: NoemaApplication, runtime: ConversationRuntime, onOpenTemporary: () -> Unit) {
    val navController = rememberNavController()
    val state = runtime.state.collectAsStateWithLifecycle()
    val auditRequest = app.flavorHost.auditRequests.collectAsStateWithLifecycle()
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
    val newConversation = {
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
        if (target == DeepLinkTarget.Home) newConversation() else navController.open(target)
    }
    val deleteConversation: suspend (String) -> Boolean = { id ->
        val deleted = runtime.deleteConversation(id)
        val current = navController.currentBackStackEntry
        if (deleted && current?.destination?.hasRoute<DeepLinkTarget.Chat>() == true &&
            current.toRoute<DeepLinkTarget.Chat>().conversationId == id) newConversation()
        deleted
    }
    val activated: (Long?) -> Unit = { elapsed ->
        if (elapsed != null) Toast.makeText(context, "连接成功 · $elapsed ms", Toast.LENGTH_SHORT).show()
        back()
        if (navController.currentDestination?.hasRoute<DeepLinkTarget.Connections>() == true) back()
    }
    LaunchedEffect(auditRequest.value) {
        auditRequest.value?.let { id ->
            open(DeepLinkTarget.NodeAudit(id))
            app.flavorHost.consumeAudit(id)
        }
    }
    LaunchedEffect(taskRequest.value) {
        taskRequest.value?.let { id ->
            open(DeepLinkTarget.Chat(id))
            app.taskForeground.consumeOpenRequest(id)
        }
    }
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
                onRetryTurn = { turnId -> coroutine.launch {
                    local.showSubmission(runtime.retryVisible(target.conversationId, turnId, page))
                } },
                onStop = { runtime.stop(target.conversationId) },
                onSelectModel = { id -> coroutine.launch { app.models.select(id) } },
                onResumeTurn = { turnId -> coroutine.launch { runtime.resumeVisible(target.conversationId, turnId, page) } },
                onImage = images,
                onOpenCuaCenter = navController.liveCuaEntry()?.let { { open(DeepLinkTarget.CuaCenter) } },
                workspaceCapsule = { WorkspaceBindingCapsule(app.workspaces, app.workspaceAuthorization, page) { open(DeepLinkTarget.Workspaces) } },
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

internal fun Context.showSubmission(result: ConversationSubmission): Boolean = when (result) {
    is ConversationSubmission.Accepted -> true
    is ConversationSubmission.Rejected -> {
        Toast.makeText(this, result.message, Toast.LENGTH_SHORT).show()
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

