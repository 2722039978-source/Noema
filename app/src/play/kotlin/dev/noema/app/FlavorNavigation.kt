package dev.noema.app

import androidx.compose.runtime.Composable
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import dev.noema.skills.DeepLinkTarget

@Composable
internal fun FlavorDrawerItems(onOpen: (DeepLinkTarget) -> Unit) = Unit

internal fun NavGraphBuilder.registerFlavorDestinations(
    app: NoemaApplication, onBack: () -> Unit, onOpen: (DeepLinkTarget) -> Unit,
    currentCuaOrigin: () -> VisibleConversationPage?,
) = Unit

@Composable
internal fun flavorCuaAudit(app: NoemaApplication, snapshotId: String): CuaAuditDisplay? = null

internal fun NavHostController.openFlavorDestination(target: DeepLinkTarget) = Unit

internal fun NavHostController.liveCuaEntry(): (() -> Unit)? = null
