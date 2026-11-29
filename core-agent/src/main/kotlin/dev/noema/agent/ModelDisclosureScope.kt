package dev.noema.agent

import dev.noema.skills.SessionScope

enum class ModelDisclosure { AlreadyAuthorized, ConfirmForRequest, LocalOnly }

/** A run's local source ledger is bound to the exact selected model profile. */
class ModelDisclosureScope(
    private val scope: SessionScope,
    private val profile: ModelProfile,
    private val sourceIsCurrent: suspend (String) -> Boolean = { true },
    private val activeEpoch: () -> Long?,
) : PermissionFactsProvider {
    private data class Source(
        val disclosure: ModelDisclosure?, val parents: Set<String>, val depth: Int, val permitsOtherDestinations: Boolean,
    )
    private val sources = mutableMapOf<String, Source>()

    @Synchronized
    fun register(sourceRef: String, disclosure: ModelDisclosure, permitsOtherDestinations: Boolean = true) {
        require(sourceRef.isNotBlank())
        record(sourceRef, Source(disclosure, emptySet(), 0, permitsOtherDestinations))
    }

    @Synchronized
    fun derive(
        sourceRef: String,
        parents: Set<String>,
        minimumDisclosure: ModelDisclosure? = null,
        permitsOtherDestinations: Boolean = true,
    ) {
        require(sourceRef.isNotBlank() && parents.isNotEmpty() && sourceRef !in parents)
        val depth = parents.maxOf { requireNotNull(sources[it]).depth } + 1
        require(depth <= 32)
        record(sourceRef, Source(minimumDisclosure, parents.toSet(), depth,
            permitsOtherDestinations && parents.all { requireNotNull(sources[it]).permitsOtherDestinations }))
    }

    @Synchronized
    fun withdraw(sourceRef: String) {
        sources[sourceRef]?.let {
            sources[sourceRef] = it.copy(disclosure = ModelDisclosure.LocalOnly, permitsOtherDestinations = false)
        }
    }

    /** Recursively revalidate all sources through the resource owner before an outbound request. */
    suspend fun revalidateSources(sourceRefs: Set<String>): Boolean {
        val closure = synchronized(this) {
            if (activeEpoch() == null || sourceRefs.isEmpty()) return false
            val visited = linkedSetOf<String>()
            fun visit(ref: String): Boolean {
                if (!visited.add(ref)) return true
                val source = sources[ref] ?: return false
                return source.disclosure != ModelDisclosure.LocalOnly && source.parents.all(::visit)
            }
            if (!sourceRefs.all(::visit)) return false
            visited
        }
        return closure.all { sourceIsCurrent(it) }
    }

    /** A separate destination always requires its own approval. This check never grants one. */
    @Synchronized
    fun canRequestExternalDisclosure(sourceRefs: Set<String>): Boolean {
        if (scope !is SessionScope.Persistent || activeEpoch() == null || sourceRefs.isEmpty()) return false
        val resolved = mutableMapOf<String, ModelDisclosure>()
        return sourceRefs.all { ref ->
            val access = disclosure(ref, resolved)
            sources[ref]?.permitsOtherDestinations == true && access != null && access != ModelDisclosure.LocalOnly
        }
    }

    @Synchronized
    override fun current(request: PermissionRequest): PermissionFacts? {
        val egress = request.subject as? PermissionSubject.Egress ?: return null
        if (request.gate != PermissionGate.ModelEgress || request.scope != scope || egress.orderedSourceRefs.isEmpty()) return null
        val epoch = activeEpoch() ?: return null
        val expected = modelEgressPermission(
            scope, profile, egress.requestId, egress.orderedSourceRefs.toSet(), egress.bodyDigest, request.epoch,
        )
        if (request != expected) return null
        val resolved = mutableMapOf<String, ModelDisclosure>()
        val sourceAccess = egress.orderedSourceRefs.map { disclosure(it, resolved) ?: return null }.maxBy { it.ordinal }
        return PermissionFacts(
            epoch = epoch,
            privacyAllows = sourceAccess != ModelDisclosure.LocalOnly,
            requiresConfirmation = sourceAccess == ModelDisclosure.ConfirmForRequest,
            lowRisk = sourceAccess == ModelDisclosure.AlreadyAuthorized,
            humanSummary = "向 ${egress.origin} 发送本次请求涉及的 ${egress.orderedSourceRefs.size} 项数据来源",
        )
    }

    private fun record(sourceRef: String, source: Source) {
        val previous = sources[sourceRef]
        require(previous == null || previous == source) { "Source already registered with different provenance" }
        sources[sourceRef] = source
    }

    private fun disclosure(sourceRef: String, resolved: MutableMap<String, ModelDisclosure>): ModelDisclosure? {
        resolved[sourceRef]?.let { return it }
        val source = sources[sourceRef] ?: return null
        val inherited = source.parents.map { disclosure(it, resolved) ?: return null }
        val access = (inherited + listOfNotNull(source.disclosure)).maxBy { it.ordinal }
        resolved[sourceRef] = access
        return access
    }
}
