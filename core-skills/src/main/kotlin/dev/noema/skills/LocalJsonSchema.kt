package dev.noema.skills

import kotlinx.serialization.json.*
import java.math.BigDecimal
import java.net.URI
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.OffsetTime
import java.util.regex.Pattern

/** Bounded local validator. References never cause I/O. Unsupported assertion keywords fail registration. */
object LocalJsonSchema {
    private val types = setOf("object", "array", "string", "integer", "number", "boolean", "null")
    private val fields = setOf("\$schema", "\$defs", "definitions", "\$ref", "type", "properties", "required",
        "additionalProperties", "items", "minItems", "maxItems", "minLength", "maxLength", "minimum", "maximum",
        "exclusiveMinimum", "exclusiveMaximum", "anyOf", "allOf", "oneOf", "format", "pattern", "uniqueItems",
        "examples", "description", "title", "enum", "const", "default")
    private val dialects = setOf("https://json-schema.org/draft/2020-12/schema", "http://json-schema.org/draft-07/schema#",
        "https://json-schema.org/draft-07/schema#")

    fun acceptsDefinition(schema: JsonObject): Boolean = validate(schema, null)
    fun accepts(schema: JsonObject, value: JsonElement): Boolean = validate(schema, value)

    private fun validate(schema: JsonObject, value: JsonElement?): Boolean = try {
        require(schema.toString().encodeToByteArray().size <= 65536)
        val validator = Validator(schema)
        validator.definition(schema, 0)
        value == null || validator.matches(schema, value, 0)
    } catch (_: IllegalArgumentException) { false }

    private fun JsonElement?.text() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonElement?.number(): BigDecimal? = (this as? JsonPrimitive)?.takeIf { !it.isString && it.content.length <= 128 }
        ?.content?.toBigDecimalOrNull()?.takeIf { it.scale() in -4096..4096 && it.toDouble().isFinite() }
    private fun JsonElement?.sizeBound() = (this as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
    private fun JsonElement?.flag() = (this as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
    private fun JsonElement?.strings() = (this as? JsonArray)?.map { it.text() }
    private fun JsonElement?.typeNames() = if (this is JsonArray) strings().orEmpty() else listOf(text())
    private fun JsonElement.obj() = this as? JsonObject ?: throw IllegalArgumentException()

    private class Validator(private val root: JsonObject) {
        private var definitions = 4096
        private var evaluations = 256 * 1024
        private var regexReads = 512 * 1024
        private val patterns = mutableMapOf<String, Pattern>()
        private val draft7 = root["\$schema"].text()?.contains("draft-07") == true

        private fun ref(value: JsonElement): JsonObject {
            val path = requireNotNull(value.text())
            require(path.startsWith("#/") && path.length <= 1024 && '%' !in path)
            var node: JsonElement = root
            for (segment in path.drop(2).split('/')) {
                require(!Regex("~(?![01])").containsMatchIn(segment))
                node = requireNotNull(node.obj()[segment.replace("~1", "/").replace("~0", "~")])
            }
            return node.obj()
        }

        fun definition(s: JsonObject, depth: Int) {
            require(depth <= 24 && --definitions >= 0 && s.keys.all { it in fields })
            s["\$schema"]?.let { require(it.text() in dialects) }
            s["\$ref"]?.let { definition(ref(it), depth + 1) }
            s["type"]?.typeNames()?.let { require(it.isNotEmpty() && it.all { t -> t in types } && it.distinct() == it) }
            for (key in listOf("title", "description", "format")) s[key]?.let { require(it.text() != null) }
            for (key in listOf("enum", "examples")) s[key]?.let { require(it is JsonArray && it.size <= 128 && (key != "enum" || it.isNotEmpty())) }
            s["uniqueItems"]?.let { require(it.flag() != null) }
            for (key in listOf("minItems", "maxItems", "minLength", "maxLength")) s[key]?.let { require(it.sizeBound() in 0..131072) }
            for ((lo, hi) in listOf("minItems" to "maxItems", "minLength" to "maxLength"))
                require((s[lo].sizeBound() ?: 0) <= (s[hi].sizeBound() ?: 131072))
            for (lo in listOf("minimum", "exclusiveMinimum")) for (hi in listOf("maximum", "exclusiveMaximum")) {
                val a = s[lo]?.let { requireNotNull(it.number()) }
                val b = s[hi]?.let { requireNotNull(it.number()) }
                if (a != null && b != null) require(a < b || a.compareTo(b) == 0 && lo == "minimum" && hi == "maximum")
            }
            for (key in listOf("\$defs", "definitions", "properties")) s[key]?.let { map ->
                require(map is JsonObject && map.size <= 128)
                map.values.forEach { definition(it.obj(), depth + 1) }
            }
            for (key in listOf("anyOf", "oneOf", "allOf")) s[key]?.let { branches ->
                require(branches is JsonArray && branches.size in 1..32)
                branches.forEach { definition(it.obj(), depth + 1) }
            }
            s["required"]?.let { names ->
                val list = requireNotNull(names.strings())
                require(list.size <= 128 && list.none { it.isNullOrBlank() } && list.distinct() == list)
            }
            s["items"]?.let { definition(it.obj(), depth + 1) }
            s["additionalProperties"]?.let { if (it.flag() == null) definition(it.obj(), depth + 1) }
            s["pattern"]?.let {
                val p = requireNotNull(it.text())
                // Flat character/escape patterns have bounded Java stack use. Reject grouping and backreferences.
                require(acceptsFlatPattern(p, 256))
                patterns.getOrPut(p) { Pattern.compile(p) }
            }
        }

        fun matches(s: JsonObject, v: JsonElement, depth: Int): Boolean {
            require(depth <= 48 && --evaluations >= 0)
            s["\$ref"]?.let {
                val ok = matches(ref(it), v, depth + 1)
                if (!ok || draft7) return ok
            }
            fun branch(key: String) = s[key] as? JsonArray
            if (branch("anyOf")?.none { matches(it.obj(), v, depth + 1) } == true ||
                branch("allOf")?.any { !matches(it.obj(), v, depth + 1) } == true ||
                branch("oneOf")?.count { matches(it.obj(), v, depth + 1) }?.let { it != 1 } == true) return false
            if (s["const"]?.let { canonical(it) != canonical(v) } == true ||
                (s["enum"] as? JsonArray)?.none { canonical(it) == canonical(v) } == true) return false
            val allowed = s["type"]?.typeNames()
            val type = when {
                v is JsonObject -> "object"
                v is JsonArray -> "array"
                v == JsonNull -> "null"
                v.text() != null -> "string"
                v.flag() != null -> "boolean"
                else -> "number"
            }
            if (allowed != null && type !in allowed && !(type == "number" && "integer" in allowed &&
                    v.number()?.stripTrailingZeros()?.scale()?.let { it <= 0 } == true)) return false
            return when (v) {
                is JsonObject -> v.size <= 256 && s["required"].strings().orEmpty().all { it in v } && v.all { (k, child) ->
                    val rule = (s["properties"] as? JsonObject)?.get(k) ?: s["additionalProperties"]
                    when (rule) {
                        is JsonObject -> matches(rule, child, depth + 1)
                        else -> rule.flag() != false
                    }
                }
                is JsonArray -> bounded(s, v.size, "minItems", "maxItems") &&
                    (s["uniqueItems"].flag() != true || v.map(::canonical).distinct().size == v.size) &&
                    (s["items"] as? JsonObject)?.let { item -> v.all { matches(item, it, depth + 1) } } != false
                is JsonPrimitive -> when (type) {
                    "string" -> bounded(s, v.content.codePointCount(0, v.content.length), "minLength", "maxLength") &&
                        s["pattern"].text()?.let { p -> patterns.getValue(p).matcher(object : CharSequence by v.content {
                            override fun get(index: Int): Char { require(--regexReads >= 0); return v.content[index] }
                        }).find() } != false && format(s["format"].text(), v.content)
                    "number" -> v.number()?.let { n ->
                        s["minimum"].number()?.let { n < it } != true && s["maximum"].number()?.let { n > it } != true &&
                            s["exclusiveMinimum"].number()?.let { n <= it } != true && s["exclusiveMaximum"].number()?.let { n >= it } != true
                    } == true
                    else -> true
                }
            }
        }

        private fun bounded(s: JsonObject, n: Int, lo: String, hi: String) =
            n in (s[lo].sizeBound() ?: 0)..(s[hi].sizeBound() ?: 131072)
        private fun format(format: String?, text: String): Boolean = try {
            when (format) {
                "uri" -> URI(text).isAbsolute
                "uri-reference" -> { URI(text); true }
                "date-time" -> { OffsetDateTime.parse(text); true }
                "date" -> { LocalDate.parse(text); true }
                "time" -> { OffsetTime.parse(text); true }
                "uuid" -> Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}").matches(text)
                "email" -> text.length <= 254 && Regex("""[^\s@]+@[^\s@]+""").matches(text)
                else -> true // custom formats are annotations
            }
        } catch (_: Exception) { false }

        private fun canonical(v: JsonElement): Any {
            require(--evaluations >= 0)
            return when (v) {
                is JsonObject -> v.mapValues { canonical(it.value) }
                is JsonArray -> v.map(::canonical)
                is JsonPrimitive -> v.number()?.stripTrailingZeros() ?: v
            }
        }
    }
}

/** The two local regex consumers share the same bounded, flat grammar. */
fun acceptsFlatPattern(pattern: String, maxLength: Int): Boolean {
    if (pattern.length > maxLength || pattern.any { it in "()" }) return false
    var index = 0
    var classDepth = 0
    while (index < pattern.length) {
        val ch = pattern[index++]
        val assertion = when (ch) {
            '\\' -> {
                val escaped = pattern.getOrNull(index++) ?: return false
                if (escaped in '1'..'9') return false
                when (escaped) {
                    'Q' -> {
                        val end = pattern.indexOf("\\E", index)
                        index = if (end < 0) pattern.length else end + 2
                        false
                    }
                    'c' -> { if (index >= pattern.length) return false; index++; false }
                    else -> classDepth == 0 && escaped in "AZzGbB"
                }
            }
            '[' -> { classDepth++; false }
            ']' -> { if (classDepth > 0) classDepth--; false }
            else -> classDepth == 0 && (ch == '^' || ch == '$')
        }
        if (assertion && index < pattern.length && pattern[index] in "?*+{") return false
    }
    return true
}
