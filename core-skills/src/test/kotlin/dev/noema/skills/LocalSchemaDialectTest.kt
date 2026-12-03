package dev.noema.skills

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class LocalSchemaDialectTest {
    private fun schema(raw: String) = Json.parseToJsonElement(raw.replace('@', '$')).jsonObject
    @Test fun definitionsAndCombinatorsValidateLocallyAndRejectCycles() {
        val s = schema("""{"@defs":{"word":{"type":["string","null"],"pattern":"^[a-z]+$"}},"oneOf":[{"@ref":"#/@defs/word"},{"type":"integer","exclusiveMinimum":2}]}""")
        for (raw in listOf("\"hello\"", "null", "3")) assertTrue(LocalJsonSchema.accepts(s, Json.parseToJsonElement(raw)))
        for (raw in listOf("\"A\"", "2", "false")) assertFalse(LocalJsonSchema.accepts(s, Json.parseToJsonElement(raw)))
        assertFalse(LocalJsonSchema.acceptsDefinition(schema("""{"definitions":{"x":{"@ref":"#/definitions/x"}}}""")))
        assertFalse(LocalJsonSchema.acceptsDefinition(schema("""{"@ref":"https://example.org/schema"}""")))
    }
    @Test fun arrayUniquenessUsesNumericAndDeepEquality() {
        val s = schema("""{"type":"array","uniqueItems":true,"examples":[[1,2]]}""")
        assertFalse(LocalJsonSchema.accepts(s, Json.parseToJsonElement("""[{"a":1,"b":2},{"b":2.0,"a":1.0}]""")))
        assertTrue(LocalJsonSchema.accepts(s, Json.parseToJsonElement("""[1,"1"]""")))
    }
    @Test fun repeatedOptionalAssertionsAreRejectedDuringDefinitionChecking() {
        fun definition(pattern: String) = buildJsonObject { put("type", "string"); put("pattern", pattern) }
        assertFalse(LocalJsonSchema.acceptsDefinition(definition("\\A?".repeat(40) + "x")))
        assertTrue(LocalJsonSchema.acceptsDefinition(definition("^x+$")))
    }
    @Test fun boundsFormatsAndRegexWorkLimitsFailClosed() {
        for (raw in listOf("""{"minimum":2,"exclusiveMaximum":2}""", """{"minLength":3,"maxLength":2}""",
            """{"pattern":"(a+)+$"}""", """{"minItems":"4"}"""))
            assertFalse(LocalJsonSchema.acceptsDefinition(schema(raw)))
        assertFalse(LocalJsonSchema.accepts(schema("""{"format":"date"}"""), JsonPrimitive("2026-02-30")))
        assertFalse(LocalJsonSchema.accepts(schema("""{"pattern":"a*a*a*b"}"""), JsonPrimitive("a".repeat(8000))))
    }
}

