package dev.noema.app

import dev.noema.skills.SessionScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class AppFlavorHost(app: NoemaApplication, scope: CoroutineScope) {
    val auditRequests = MutableStateFlow<String?>(null).asStateFlow()
    fun installSkills(registry: AppSkillRuntime) = Unit
    fun consumeAudit(id: String) = Unit
    fun stopProjection() = Unit
    fun bindVisibleTurn(page: VisibleConversationPage, turn: SessionScope.Persistent) = Unit
    fun abandonVisiblePage(page: VisibleConversationPage) = Unit
    fun finishCuaTurn(turn: SessionScope.Persistent) = Unit
}
