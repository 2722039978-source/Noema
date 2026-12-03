package dev.noema.app

import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import dev.noema.skills.DeepLinkTarget
import dev.noema.cua.CuaRuntime

@Composable
internal fun FlavorDrawerItems(onOpen: (DeepLinkTarget) -> Unit) {
    DrawerItem(stringResource(R.string.full_screen_access_and_control), DeepLinkTarget.CuaCenter, onOpen)
    DrawerItem(stringResource(R.string.full_linux_environment), DeepLinkTarget.LinuxCenter, onOpen)
}

internal fun NavGraphBuilder.registerFlavorDestinations(
    app: NoemaApplication, onBack: () -> Unit, onOpen: (DeepLinkTarget) -> Unit,
    currentCuaOrigin: () -> VisibleConversationPage?,
) {
    composable<DeepLinkTarget.CuaCenter> {
        CuaCenterRoute(app, onBack, onOpen, currentCuaOrigin())
    }
    composable<DeepLinkTarget.LinuxCenter> { LinuxCenterRoute(app, onBack) }
}

internal fun NavHostController.openFlavorDestination(target: DeepLinkTarget) {
    when (target) {
        DeepLinkTarget.CuaCenter -> navigate(DeepLinkTarget.CuaCenter) { launchSingleTop = true }
        DeepLinkTarget.LinuxCenter -> navigate(DeepLinkTarget.LinuxCenter) { launchSingleTop = true }
        else -> Unit
    }
}

internal fun NavHostController.liveCuaEntry(): (() -> Unit) = { openFlavorDestination(DeepLinkTarget.CuaCenter) }

@Composable
internal fun flavorCuaAudit(app: NoemaApplication, snapshotId: String): CuaAuditDisplay? {
    val audits by CuaRuntime.audit.collectAsStateWithLifecycle()
    val item = audits.lastOrNull { it.snapshotId == snapshotId } ?: return null
    return item.safeDisplay(app.cuaTargetLabel(item.targetPackage))
}
