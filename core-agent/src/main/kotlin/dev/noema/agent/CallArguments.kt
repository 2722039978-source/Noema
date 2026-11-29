package dev.noema.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.erdtman.jcs.JsonCanonicalizer
import java.io.IOException
import java.security.MessageDigest

data class CanonicalCallArguments(val text: String, val sha256: String)

/** Invoke on a strict JSON object before binding a typed plan to its permission request. */
fun canonicalCallArguments(arguments: JsonObject): CanonicalCallArguments {
    val original = arguments.toString()
    require(original.toByteArray(Charsets.UTF_8).size <= 128 * 1024)
    val canonical = try {
        JsonCanonicalizer(original).encodedString
    } catch (error: IOException) {
        throw IllegalArgumentException("Arguments cannot be canonicalized", error)
    }
    // Do not authorize a lower-precision representation of a different value that a tool may read exactly.
    require(sameValues(arguments, Json.parseToJsonElement(canonical).jsonObject, 0))
    return CanonicalCallArguments(canonical, sha256Hex(canonical.toByteArray(Charsets.UTF_8)))
}

private fun sameValues(left: JsonElement, right: JsonElement, depth: Int): Boolean {
    if (depth > 40) return false
    return when (left) {
        is JsonObject -> right is JsonObject && left.keys == right.keys && left.all { (key, value) ->
            sameValues(value, right.getValue(key), depth + 1)
        }
        is JsonArray -> right is JsonArray && left.size == right.size && left.indices.all {
            sameValues(left[it], right[it], depth + 1)
        }
        is JsonPrimitive -> if (left == JsonNull || left.isString || left.content in listOf("true", "false")) {
            left == right
        } else {
            val original = left.content.toBigDecimalOrNull()
            val canonical = (right as? JsonPrimitive)?.content?.toBigDecimalOrNull()
            original != null && canonical != null && original.compareTo(canonical) == 0
        }
    }
}

internal fun sha256Hex(bytes: ByteArray): String {
    val digits = "0123456789abcdef"
    return buildString(64) {
        for (byte in MessageDigest.getInstance("SHA-256").digest(bytes)) {
            append(digits[(byte.toInt() ushr 4) and 15])
            append(digits[byte.toInt() and 15])
        }
    }
}
