package dev.noema.skills

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class SkillRegistryTest {
    private val registry = SkillRegistry()
    private val schema = Json.parseToJsonElement("""{"type":"string","maxLength":16}""").jsonObject
    private var loads = 0

    private fun entry(id: String, revision: String = "1"): InstalledSkill<String> {
        val key = SkillKey(id, revision, revision.padStart(64, '0'))
        val index = SkillIndexEntry(key, id, "Inspect a workspace file", setOf("workspace"), SkillEffect.Read, Availability.Available)
        val manifest = SkillManifest(index, 1, "workspace", setOf("file.read"), setOf(SkillEffect.Read),
            setOf(SessionMode.Persistent), setOf(PayloadKind.DeliverableFile), "details/$id/$revision")
        val tool = object : SkillTool<String> {
            override val key = key
            override val arguments = String.serializer()
            override suspend fun execute(arguments: String, context: ToolExecutionContext<*>): SkillResult =
                SkillResult.Failure(SkillFailureCode.Denied, "fixture", ToolEffectState.NotDispatched)
        }
        return InstalledSkill(manifest, tool) {
            loads++
            SkillDetail(key, "Read only the locally authorized file.", schema, JsonObject(emptyMap()), "path", "file", 2048)
        }
    }

    @Test fun discoveryAndForbiddenSelectionDoNotLoadRules() = runBlocking {
        assertTrue(registry.install("workspace", listOf(entry("workspace.read"), entry("workspace.search"))))
        assertEquals(2, registry.discover(SessionMode.Persistent, "workspace").size)
        assertTrue(registry.discover(SessionMode.Ephemeral, "workspace").isEmpty())
        assertEquals(0, loads)
        val selected = SkillSelection(registry, SessionMode.Persistent).select(listOf("workspace.read"))
        assertEquals(1, loads)
        assertEquals(listOf("workspace.read"), selected.map { it.detail.key.skillId })
        assertTrue(selected.single().wireName.matches(Regex("noema_t[0-9]+")))
    }

    @Test fun disablingOrRevisingARegistrationInvalidatesOldBindings() = runBlocking {
        assertTrue(registry.install("workspace", listOf(entry("workspace.read"))))
        val selected = SkillSelection(registry, SessionMode.Persistent)
        val one = selected.select(listOf("workspace.read")).single()
        assertTrue(registry.disable("workspace"))
        assertNull(registry.active(one.detail.key, SessionMode.Persistent))
        assertTrue(registry.install("workspace", listOf(entry("workspace.read", "2"))))
        val two = selected.select(listOf("workspace.read")).single()
        assertNotEquals(one.wireName, two.wireName)
        assertNull(registry.active(one.detail.key, SessionMode.Persistent))
    }
}
