/*
 * Copyright (c) 2022 mobile.dev inc.
 * Licensed under the Apache License, Version 2.0.
 *
 * Adapted from Maestro's ElementSelector.kt, MaestroCommand.kt and Commands.kt.
 * This port uses typed commands against a single verified Android window.
 */
package dev.noema.cua

data class ElementSelector(
    val text: String? = null,
    val textContains: String? = null,
    val contentDesc: String? = null,
    val id: String? = null,
    val role: String? = null,
    val index: Int? = null,
) {
    init {
        val properties = listOfNotNull(text, textContains, contentDesc, id, role)
        require((index != null || properties.isNotEmpty()) &&
            properties.all { it.isNotBlank() && it.length <= 240 && it.none(Char::isISOControl) })
        require(index == null || index in 0..119)
        require(role == null || CuaNodeRole.entries.any { it.name.equals(role, ignoreCase = true) })
    }
}

sealed interface CuaScriptTarget {
    data class Element(val selector: ElementSelector) : CuaScriptTarget
    data class Node(val nodeId: String) : CuaScriptTarget {
        init { require(nodeId.matches(Regex("n[1-9][0-9]{0,2}"))) }
    }
    data class Point(val point: CuaPoint) : CuaScriptTarget {
        init { require(point.normalized) }
    }
}

sealed interface CuaScriptCommand {
    val action: String
    val target: CuaScriptTarget? get() = null
}

data class TapOnElementCommand(override val target: CuaScriptTarget) : CuaScriptCommand {
    override val action get() = "tap"
}

class InputTextCommand(override val target: CuaScriptTarget, val text: String) : CuaScriptCommand {
    override val action get() = "input_text"
    init { require(text.isNotBlank() && text.length <= 1_000) }
}

data class SwipeCommand(
    val direction: CuaSwipeDirection? = null,
    override val target: CuaScriptTarget? = null,
    val start: CuaPoint? = null,
    val end: CuaPoint? = null,
) : CuaScriptCommand {
    override val action get() = "swipe"
    init {
        require(if (direction != null) start == null && end == null
            else target == null && start?.normalized == true && end?.normalized == true && start != end)
    }
}

data class AssertConditionCommand(override val target: CuaScriptTarget, val timeoutMs: Long) : CuaScriptCommand {
    override val action get() = "wait_for"
    init { require(timeoutMs in 120..10_000) }
}

data class WaitCommand(val durationMs: Long) : CuaScriptCommand {
    override val action get() = "wait"
    init { require(durationMs in 120..5_000) }
}

data class SystemActionCommand(val systemAction: CuaSystemAction) : CuaScriptCommand {
    override val action get() = if (systemAction == CuaSystemAction.Back) "back" else "home"
}

class CuaScript(commands: List<CuaScriptCommand>, retries: Map<Int, Int> = emptyMap()) {
    val steps: List<CuaScriptCommand> = commands.toList()
    val retries: Map<Int, Int> = retries.toMap()
    init {
        require(steps.size in 1..30)
        require(retries.all { (index, count) -> index in steps.indices && count in 1..2 &&
            steps[index].target is CuaScriptTarget.Element })
    }

    val parameterNames: Set<String> get() = steps.filterIsInstance<InputTextCommand>().flatMap { step ->
        parameter.findAll(step.text).map { it.groupValues[1] }.toList()
    }.toSet()

    fun bindInputs(values: Map<String, String>): CuaScript? {
        if (values.keys != parameterNames || values.size > 12) return null
        if (values.values.any { !CuaNodePolicy.ordinaryText(it) || "{{" in it || "}}" in it }) return null
        return CuaScript(steps.map { step ->
            if (step !is InputTextCommand) return@map step
            val value = parameter.replace(step.text) { values.getValue(it.groupValues[1]) }
            if ("{{" in value || "}}" in value || value.length > 1_000) return null
            InputTextCommand(step.target, value)
        }, retries)
    }

    fun parameterizeInputs(names: Map<Int, String>): CuaScript? {
        if (names.size > 12 || names.any { (index, name) ->
                steps.getOrNull(index) !is InputTextCommand || !parameterName.matches(name)
            }) return null
        return CuaScript(steps.mapIndexed { index, step ->
            if (step is InputTextCommand && index in names) InputTextCommand(step.target, "{{${names.getValue(index)}}}")
            else step
        }, retries)
    }

    private companion object {
        val parameterName = Regex("[a-zA-Z][a-zA-Z0-9_]{0,31}")
        val parameter = Regex("""\{\{([a-zA-Z][a-zA-Z0-9_]{0,31})}}""")
    }

    internal fun withReplayTargets(resolve: (Int, String) -> ElementSelector?): CuaScript? {
        val replay = steps.mapIndexed { index, step ->
            val target = step.target as? CuaScriptTarget.Node ?: return@mapIndexed step
            val stable = CuaScriptTarget.Element(resolve(index, target.nodeId) ?: return null)
            when (step) {
                is TapOnElementCommand -> step.copy(target = stable)
                is InputTextCommand -> InputTextCommand(stable, step.text)
                is SwipeCommand -> step.copy(target = stable)
                is AssertConditionCommand -> step.copy(target = stable)
                is SystemActionCommand, is WaitCommand -> return null
            }
        }
        return CuaScript(replay, retries)
    }
}

class CuaReplayableScript(val targetPackage: String, val signerSetSha256: String, val script: CuaScript) {
    init { require(signerSetSha256.matches(Regex("[0-9a-f]{64}"))) }
}

internal fun CuaScriptCommand.operation(): CuaOperation = when (this) {
    is TapOnElementCommand -> CuaOperation.Tap(target.nodeId, target.point, target.selector)
    is InputTextCommand -> CuaOperation.InputText(target.nodeId, text, target.point, target.selector)
    is SwipeCommand -> CuaOperation.Swipe(direction, target.nodeId, start, end, target.point, target.selector)
    is SystemActionCommand -> CuaOperation.SystemAction(systemAction)
    is AssertConditionCommand, is WaitCommand -> CuaOperation.Observe
}

private val CuaScriptTarget?.nodeId get() = (this as? CuaScriptTarget.Node)?.nodeId
private val CuaScriptTarget?.point get() = (this as? CuaScriptTarget.Point)?.point
private val CuaScriptTarget?.selector get() = (this as? CuaScriptTarget.Element)?.selector
