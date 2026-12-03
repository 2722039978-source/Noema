package dev.noema.app

import androidx.annotation.StringRes

internal fun interface ToolStrings {
    fun text(@StringRes id: Int, vararg args: Any): String
}

internal fun AppSkillRuntime.toolStrings() = ToolStrings { id, arguments ->
    requireNotNull(resources).getString(id, *arguments)
}
