package dev.noema.app

import dev.noema.cua.AssertConditionCommand
import dev.noema.cua.CuaPoint
import dev.noema.cua.CuaScript
import dev.noema.cua.CuaScriptCommand
import dev.noema.cua.CuaScriptTarget
import dev.noema.cua.CuaSwipeDirection
import dev.noema.cua.CuaSystemAction
import dev.noema.cua.ElementSelector
import dev.noema.cua.InputTextCommand
import dev.noema.cua.SwipeCommand
import dev.noema.cua.SystemActionCommand
import dev.noema.cua.TapOnElementCommand
import dev.noema.cua.WaitCommand
import dev.noema.skills.LocalJsonSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.util.Locale

internal object CuaScriptJson {
    val schema = Json.parseToJsonElement(
        """{
            "type":"object","required":["steps"],"additionalProperties":false,
            "properties":{
                "snapshotId":{"type":"string","minLength":1,"maxLength":64},
                "steps":{"type":"array","minItems":1,"maxItems":30,"items":{
                    "type":"object","required":["action"],"additionalProperties":false,
                    "properties":{
                        "action":{"type":"string","enum":["tap","input_text","swipe","wait","wait_for","back","home"]},
                        "selector":{"type":"object","additionalProperties":false,"properties":{
                            "text":{"type":"string","minLength":1,"maxLength":240},
                            "textContains":{"type":"string","minLength":1,"maxLength":240},
                            "contentDesc":{"type":"string","minLength":1,"maxLength":240},
                            "id":{"type":"string","minLength":1,"maxLength":240},
                            "role":{"type":"string","minLength":1,"maxLength":24},
                            "index":{"type":"integer","minimum":0,"maximum":119}
                        }},
                        "nodeId":{"type":"string","minLength":2,"maxLength":4},
                        "x":{"type":"integer","minimum":0,"maximum":1000},
                        "y":{"type":"integer","minimum":0,"maximum":1000},
                        "direction":{"type":"string","enum":["up","down","left","right"]},
                        "startX":{"type":"integer","minimum":0,"maximum":1000},
                        "startY":{"type":"integer","minimum":0,"maximum":1000},
                        "endX":{"type":"integer","minimum":0,"maximum":1000},
                        "endY":{"type":"integer","minimum":0,"maximum":1000},
                        "text":{"type":"string","minLength":1,"maxLength":1000},
                        "retries":{"type":"integer","minimum":0,"maximum":2},
                        "durationMs":{"type":"integer","minimum":120,"maximum":5000},
                        "timeoutMs":{"type":"integer","minimum":120,"maximum":10000}
                    }
                }}
            }
        }""",
    ).jsonObject

    fun decode(args: JsonObject): CuaScript? {
        if (!LocalJsonSchema.accepts(schema, args)) return null
        val steps = (args["steps"] as JsonArray).map { step ->
            val parsed = runCatching { decodeCommand(step.jsonObject) }.getOrNull()
            parsed ?: return null
        }
        val retries = (args["steps"] as JsonArray).mapIndexedNotNull { index, obj ->
            obj.jsonObject.int("retries")?.takeIf { it > 0 }?.let { index to it }
        }.toMap()
        return runCatching { CuaScript(steps, retries) }.getOrNull()
    }

    private fun decodeCommand(args: JsonObject): CuaScriptCommand? {
        val action = args.string("action")
        val allowed = when (action) {
            "tap" -> targets
            "input_text" -> targets + "text"
            "swipe" -> targets + setOf("direction", "startX", "startY", "endX", "endY")
            "wait" -> setOf("durationMs")
            "wait_for" -> targets + "timeoutMs"
            "back", "home" -> emptySet()
            else -> return null
        }
        if (args.keys.any { it != "action" && it != "retries" && it !in allowed }) return null
        val selector = args["selector"] as? JsonObject
        val node = args.string("nodeId")?.let(CuaScriptTarget::Node)
        val point = if ("x" in args || "y" in args) {
            CuaScriptTarget.Point(args.point("x", "y") ?: return null)
        } else null
        val selected = selector?.let {
            val index = if ("index" in it) it.int("index") ?: return null else null
            CuaScriptTarget.Element(ElementSelector(it.string("text"), it.string("textContains"), it.string("contentDesc"),
                it.string("id"), it.string("role"), index))
        }
        val offered = listOfNotNull(selected, node, point)
        if (offered.size > 1) return null
        val target = offered.singleOrNull()
        return when (action) {
            "tap" -> TapOnElementCommand(target ?: return null)
            "input_text" -> InputTextCommand(target ?: return null, args.string("text") ?: return null)
            "swipe" -> {
                val direction = CuaSwipeDirection.entries.firstOrNull { it.name.equals(args.string("direction"), ignoreCase = true) }
                if (direction != null) {
                    if (args.keys.any { it in endpoints }) return null
                    SwipeCommand(direction, target)
                } else {
                    if (target != null) return null
                    SwipeCommand(start = args.point("startX", "startY") ?: return null,
                        end = args.point("endX", "endY") ?: return null)
                }
            }
            "wait" -> WaitCommand(args.int("durationMs")?.toLong() ?: return null)
            "wait_for" -> AssertConditionCommand(target ?: return null,
                if ("timeoutMs" in args) args.int("timeoutMs")?.toLong() ?: return null else 2_000L)
            "back" -> SystemActionCommand(CuaSystemAction.Back)
            "home" -> SystemActionCommand(CuaSystemAction.Home)
            else -> null
        }
    }

    fun encode(script: CuaScript) = buildJsonObject {
        put("steps", JsonArray(script.steps.mapIndexed { index, step ->
            buildJsonObject {
                put("action", step.action)
                script.retries[index]?.let { put("retries", it) }
                when (val target = step.target) {
                    is CuaScriptTarget.Element -> put("selector", buildJsonObject {
                        val selector = target.selector
                        selector.text?.let { put("text", it) }
                        selector.textContains?.let { put("textContains", it) }
                        selector.contentDesc?.let { put("contentDesc", it) }
                        selector.id?.let { put("id", it) }
                        selector.role?.let { put("role", it) }
                        selector.index?.let { put("index", it) }
                    })
                    is CuaScriptTarget.Node -> put("nodeId", target.nodeId)
                    is CuaScriptTarget.Point -> putPoint(target.point, "x", "y")
                    null -> Unit
                }
                when (step) {
                    is InputTextCommand -> put("text", step.text)
                    is WaitCommand -> put("durationMs", step.durationMs)
                    is AssertConditionCommand -> put("timeoutMs", step.timeoutMs)
                    is SwipeCommand -> {
                        step.direction?.let { put("direction", it.name.lowercase(Locale.ROOT)) }
                        step.start?.let { putPoint(it, "startX", "startY") }
                        step.end?.let { putPoint(it, "endX", "endY") }
                    }
                    else -> Unit
                }
            }
        }))
    }

    private fun JsonObject.int(field: String) = (get(field) as? JsonPrimitive)?.intOrNull
    private fun JsonObject.point(x: String, y: String): CuaPoint? =
        int(x)?.let { left -> int(y)?.let { top -> CuaPoint(left, top) } }

    private fun JsonObjectBuilder.putPoint(point: CuaPoint, x: String, y: String) {
        put(x, point.x)
        put(y, point.y)
    }

    private val targets = setOf("selector", "nodeId", "x", "y")
    private val endpoints = setOf("startX", "startY", "endX", "endY")
}
