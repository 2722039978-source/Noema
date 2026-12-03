package dev.noema.app

import dev.noema.agent.ModelProfile
import dev.noema.skills.SessionScope
import kotlinx.coroutines.CoroutineScope

internal class AppFlavorHost(app: NoemaApplication, scope: CoroutineScope) {
    fun installSkills(registry: AppSkillRuntime) = Unit
    fun onAppHidden() = Unit
    fun stopProjection() = Unit
    fun bindVisibleTurn(page: VisibleConversationPage, turn: SessionScope.Persistent, profile: ModelProfile?) = Unit
    fun abandonVisiblePage(page: VisibleConversationPage) = Unit
    fun abandonConversation(conversationId: String) = Unit
    fun ownsInteractiveTurn(turn: SessionScope.Persistent) = false
}

internal const val ShowDeviceWelcome = false
