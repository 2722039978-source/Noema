package dev.noema.skills

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

class InstalledSkill<A : Any>(
    val manifest: SkillManifest,
    private val tool: SkillTool<A>,
    internal val details: suspend () -> SkillDetail,
) {
    init { require(manifest.index.key == tool.key) }

    fun plan(args: JsonElement): suspend (ToolExecutionContext<*>) -> SkillResult {
        val parsed = Json.decodeFromJsonElement(tool.arguments, args)
        return { context ->
            require(context.key == manifest.index.key)
            tool.execute(parsed, context)
        }
    }
}

/** Installation and removal update one complete snapshot. Details are loaded only for a pinned selection. */
class SkillRegistry : SkillCatalog {
    private val lock = Any()
    private var installed = emptyMap<String, InstalledSkill<*>>()
    private val detailCache = mutableMapOf<SkillKey, SkillDetail>()
    private val mutableIndex = MutableStateFlow<List<SkillIndexEntry>>(emptyList())
    override val index = mutableIndex.asStateFlow()

    fun install(packId: String, skills: List<InstalledSkill<*>>): Boolean = synchronized(lock) {
        require(packId.isNotBlank() && skills.isNotEmpty() && skills.all { it.manifest.packId == packId })
        val fresh = skills.associateBy { it.manifest.index.key.skillId }
        if (fresh.size != skills.size) return@synchronized false
        val others = installed.filterValues { it.manifest.packId != packId }
        if (fresh.keys.any(others::containsKey)) return@synchronized false
        if (skills.any { it.manifest.manifestVersion != 1 || it.manifest.detailRef.isBlank() }) return@synchronized false
        val keys = (others + fresh).values.mapTo(mutableSetOf()) { it.manifest.index.key }
        detailCache.keys.retainAll(keys)
        installed = others + fresh
        updateIndex()
        true
    }

    fun disable(packId: String): Boolean = synchronized(lock) {
        val removed = installed.values.filter { it.manifest.packId == packId }
        if (removed.isEmpty()) return@synchronized false
        removed.forEach { detailCache.remove(it.manifest.index.key) }
        installed = installed.filterValues { it.manifest.packId != packId }
        updateIndex()
        true
    }

    fun discover(mode: SessionMode, text: String, explicit: Set<String> = emptySet(), available: (SkillIndexEntry) -> Boolean = { true }): List<SkillIndexEntry> {
        val candidates = synchronized(lock) {
            installed.values.filter { it.manifest.permits(mode) }.map { it.manifest.index }
        }
        var budget = 2_000
        val ranked = candidates.filter(available).sortedWith(
            compareByDescending<SkillIndexEntry> { it.key.skillId in explicit }
                .thenByDescending { entry -> entry.tags.count { token -> text.contains(token, ignoreCase = true) } }
                .thenBy { it.key.skillId },
        )
        return ranked.mapNotNull { entry ->
            val roughTokens = 12 + (entry.shortTitle.length + entry.oneLinePurpose.length + entry.key.skillId.length +
                entry.tags.sumOf(String::length))
            if (roughTokens > budget) null else entry.also { budget -= roughTokens }
        }.take(24)
    }

    fun active(key: SkillKey, mode: SessionMode): InstalledSkill<*>? = synchronized(lock) {
        installed[key.skillId]?.takeIf { it.manifest.index.key == key && it.manifest.permits(mode) }
    }

    internal fun current(id: String, mode: SessionMode): SkillManifest? = synchronized(lock) {
        installed[id]?.manifest?.takeIf { it.permits(mode) }
    }

    override suspend fun manifest(key: SkillKey): SkillManifest? = synchronized(lock) {
        installed[key.skillId]?.manifest?.takeIf { it.index.key == key }
    }

    override suspend fun loadDetails(manifest: SkillManifest): SkillDetail? {
        val key = manifest.index.key
        val source = synchronized(lock) {
            val current = installed[key.skillId]?.takeIf { it.manifest == manifest } ?: return null
            detailCache[key]?.let { return it }
            current
        }
        val detail = source.details()
        if (detail.key != key || detail.instructions.toByteArray(Charsets.UTF_8).size > 32 * 1024 ||
            detail.maxResultBytes !in 1..4 * 1024 * 1024 || !LocalJsonSchema.acceptsDefinition(detail.inputSchema) ||
            !LocalJsonSchema.acceptsDefinition(detail.outputSchema)
        ) return null
        return synchronized(lock) {
            if (installed[key.skillId] !== source) null
            else detail.also { detailCache[key] = it }
        }
    }

    private fun updateIndex() {
        mutableIndex.value = installed.values.map { it.manifest.index }.sortedBy { it.key.skillId }
    }
}

data class DisclosedSkill(val wireName: String, val manifest: SkillManifest, val detail: SkillDetail)

/** One alias domain per provider protocol session. An alias is never reused for another revision. */
class SkillSelection(private val registry: SkillRegistry, private val mode: SessionMode) {
    private val aliases = linkedMapOf<SkillKey, String>()

    suspend fun select(ids: List<String>): List<DisclosedSkill> {
        if (ids.isEmpty() || ids.size > 4 || ids.distinct().size != ids.size) return emptyList()
        val result = mutableListOf<DisclosedSkill>()
        for (id in ids) {
            val manifest = registry.current(id, mode) ?: return emptyList()
            val detail = registry.loadDetails(manifest) ?: return emptyList()
            val wireName = aliases.getOrPut(detail.key) { "noema_t" + (aliases.size + 1).toString().padStart(4, '0') }
            result += DisclosedSkill(wireName, manifest, detail)
        }
        return result
    }
}

private fun SkillManifest.permits(mode: SessionMode): Boolean =
    mode in supportedModes && index.availability == Availability.Available
