package dev.noema.skills

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/** Supported local Schema subset. Unsupported constraints prevent registration, so they cannot be bypassed. */
object LocalJsonSchema {
    private val types = setOf("object", "array", "string", "integer", "number", "boolean", "null")
    private val fields = setOf(
        "\$schema", "title", "description", "type", "properties", "required", "additionalProperties",
        "items", "minItems", "maxItems", "minLength", "maxLength", "minimum", "maximum", "enum", "const", "default",
    )
    private val dialects = setOf(
        "https://json-schema.org/draft/2020-12/schema", "http://json-schema.org/draft-07/schema#",
        "https://json-schema.org/draft-07/schema#",
    )

    fun acceptsDefinition(schema: JsonObject): Boolean =
        schema.toString().toByteArray(Charsets.UTF_8).size <= 64 * 1024 && checkDefinition(schema, 0)

    fun accepts(schema: JsonObject, value: JsonElement): Boolean =
        acceptsDefinition(schema) && checkValue(schema, value, 0)

    private fun checkDefinition(schema: JsonObject, depth: Int): Boolean {
        if (depth > 16 || schema.keys.any { it !in fields }) return false
        val dialect = schema["\$schema"]
        if (dialect != null && (dialect as? JsonPrimitive)?.stringValue() !in dialects) return false
        val type = schema["type"]
        if (type != null && (type as? JsonPrimitive)?.stringValue() !in types) return false
        for (key in listOf("title", "description")) {
            val text = schema[key]
            if (text != null && (text as? JsonPrimitive)?.stringValue() == null) return false
        }
        for (key in listOf("minItems", "maxItems", "minLength", "maxLength")) {
            val value = schema[key]
            if (value != null && ((value as? JsonPrimitive)?.intOrNull ?: -1) !in 0..131_072) return false
        }
        for (key in listOf("minimum", "maximum")) {
            val value = schema[key]
            if (value != null && (value as? JsonPrimitive)?.number() == null) return false
        }
        if (schema["enum"] != null && ((schema["enum"] as? JsonArray)?.size ?: 0) !in 1..128) return false
        val properties = schema["properties"]
        if (properties != null && (properties !is JsonObject || properties.size > 128 ||
                properties.values.any { it !is JsonObject || !checkDefinition(it, depth + 1) })) return false
        val required = schema["required"]
        if (required != null && (required !is JsonArray || required.size > 128 ||
                required.any { (it as? JsonPrimitive)?.stringValue().isNullOrBlank() } ||
                required.distinct().size != required.size)) return false
        val items = schema["items"]
        if (items != null && (items !is JsonObject || !checkDefinition(items, depth + 1))) return false
        val additional = schema["additionalProperties"]
        if (additional != null && when (additional) {
                is JsonObject -> !checkDefinition(additional, depth + 1)
                is JsonPrimitive -> additional.isString || additional.booleanOrNull == null
                else -> true
            }) return false
        return true
    }

    private fun checkValue(schema: JsonObject, value: JsonElement, depth: Int): Boolean {
        if (depth > 20) return false
        if (schema["const"]?.let { !jsonEqual(value, it) } == true) return false
        if ((schema["enum"] as? JsonArray)?.none { jsonEqual(value, it) } == true) return false
        val type = (schema["type"] as? JsonPrimitive)?.stringValue()
        return when (value) {
            is JsonObject -> (type == null || type == "object") && checkObject(schema, value, depth)
            is JsonArray -> (type == null || type == "array") &&
                bounded(schema, value.size, "minItems", "maxItems") &&
                (schema["items"] as? JsonObject)?.let { item -> value.all { checkValue(item, it, depth + 1) } } != false
            is JsonPrimitive -> checkPrimitive(schema, value, type)
        }
    }

    private fun checkObject(schema: JsonObject, value: JsonObject, depth: Int): Boolean {
        if (value.size > 256) return false
        val required = (schema["required"] as? JsonArray).orEmpty()
        if (required.any { (it as JsonPrimitive).content !in value }) return false
        val properties = schema["properties"] as? JsonObject
        val additional = schema["additionalProperties"]
        return value.all { (key, entry) ->
            when (val property = properties?.get(key) ?: additional) {
                is JsonObject -> checkValue(property, entry, depth + 1)
                is JsonPrimitive -> property.booleanOrNull == true
                else -> true
            }
        }
    }

    private fun checkPrimitive(schema: JsonObject, value: JsonPrimitive, type: String?): Boolean {
        if (value == JsonNull) return type == null || type == "null"
        if (value.isString) return (type == null || type == "string") &&
            bounded(schema, value.content.codePointCount(0, value.content.length), "minLength", "maxLength")
        if (value.booleanOrNull != null) return type == null || type == "boolean"
        val numeric = value.number() ?: return false
        if (type == "integer" && numeric.stripTrailingZeros().scale() > 0) return false
        val min = (schema["minimum"] as? JsonPrimitive)?.number()
        val max = (schema["maximum"] as? JsonPrimitive)?.number()
        return (type == null || type == "integer" || type == "number") &&
            (min == null || numeric >= min) && (max == null || numeric <= max)
    }

    private fun bounded(schema: JsonObject, size: Int, low: String, high: String) =
        size >= ((schema[low] as? JsonPrimitive)?.intOrNull ?: 0) &&
            size <= ((schema[high] as? JsonPrimitive)?.intOrNull ?: 131_072)

    private fun jsonEqual(left: JsonElement, right: JsonElement): Boolean {
        if (left == right) return true
        val a = (left as? JsonPrimitive)?.number() ?: return false
        val b = (right as? JsonPrimitive)?.number() ?: return false
        return a.compareTo(b) == 0
    }

    private fun JsonPrimitive.stringValue() = content.takeIf { isString }
    private fun JsonPrimitive.number() = content.takeIf { !isString && it.length <= 128 }?.toBigDecimalOrNull()
        ?.takeIf { it.toDouble().isFinite() }
}
