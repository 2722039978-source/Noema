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
        val disclosure: ModelDisclosure?, val parents: Set<String>, val permitsOtherDestinations: Boolean,
    )
    private val sources = mutableMapOf<String, Source>()

    private val untrusted = mutableSetOf<String>()
    private var liveUntrusted = false

    /** Only locally identified tool owners may mark a turn. Marks never expire during that turn. */
    @Synchronized
    fun markUntrusted(origin: String) = rememberUntrusted(origin, currentTurn = true)

    @Synchronized
    fun rememberUntrusted(origin: String, currentTurn: Boolean) {
        require(origin.substringBefore(':') in setOf("untrusted-web", "untrusted-mcp", "untrusted-cua", "untrusted-linux", "untrusted-history"))
        untrusted.add(origin)
        if (currentTurn) liveUntrusted = true
    }

    fun isSelectedProfile(candidate: ModelProfile?) = profile == candidate

    @Synchronized
    fun hasUntrustedInput() = untrusted.isNotEmpty()

    @Synchronized
    fun register(sourceRef: String, disclosure: ModelDisclosure, permitsOtherDestinations: Boolean = true) {
        require(sourceRef.isNotBlank())
        record(sourceRef, Source(disclosure, emptySet(), permitsOtherDestinations))
    }

    @Synchronized
    fun derive(
        sourceRef: String,
        parents: Set<String>,
        minimumDisclosure: ModelDisclosure? = null,
        permitsOtherDestinations: Boolean = true,
    ) {
        require(sourceRef.isNotBlank() && parents.isNotEmpty() && sourceRef !in parents)
        // Parents must already exist and their edges cannot be changed, so registration cannot create a cycle.
        val registeredParents = parents.toSet()
        require(registeredParents.all(sources::containsKey))
        record(sourceRef, Source(minimumDisclosure, registeredParents, permitsOtherDestinations))
    }

    @Synchronized
    fun withdraw(sourceRef: String) {
        sources[sourceRef]?.let {
            sources[sourceRef] = it.copy(disclosure = ModelDisclosure.LocalOnly, permitsOtherDestinations = false)
        }
    }

    /** Revalidate each unique ancestor through its resource owner before an outbound request. */
    suspend fun revalidateSources(sourceRefs: Set<String>): Boolean {
        val (epoch, refs) = synchronized(this) {
            val epoch = activeEpoch() ?: return false
            val access = sourceAccess(sourceRefs) ?: return false
            if (access.disclosure == ModelDisclosure.LocalOnly) return false
            epoch to access.refs
        }
        if (!refs.all { sourceIsCurrent(it) }) return false
        return synchronized(this) {
            activeEpoch() == epoch && refs.none { sources[it]?.disclosure == ModelDisclosure.LocalOnly }
        }
    }

    /** A separate destination always requires its own approval. This check never grants one. */
    @Synchronized
    fun canRequestExternalDisclosure(sourceRefs: Set<String>): Boolean {
        if (scope !is SessionScope.Persistent || activeEpoch() == null || sourceRefs.isEmpty()) return false
        val access = sourceAccess(sourceRefs) ?: return false
        return access.permitsOtherDestinations && access.disclosure != ModelDisclosure.LocalOnly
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
        val sourceAccess = sourceAccess(egress.orderedSourceRefs)?.disclosure ?: return null
        return PermissionFacts(
            epoch = epoch,
            privacyAllows = sourceAccess != ModelDisclosure.LocalOnly,
            requiresConfirmation = liveUntrusted || sourceAccess == ModelDisclosure.ConfirmForRequest,
            lowRisk = sourceAccess == ModelDisclosure.AlreadyAuthorized,
            humanSummary = "向 ${egress.origin} 发送本次请求涉及的 ${egress.orderedSourceRefs.size} 项数据来源",
        )
    }

    private fun record(sourceRef: String, source: Source) {
        val previous = sources[sourceRef]
        require(previous == null || previous == source) { "Source already registered with different provenance" }
        if (sourceRef.substringBefore(':') in setOf("untrusted-web", "untrusted-mcp", "untrusted-cua", "untrusted-linux", "untrusted-history")) {
            markUntrusted(sourceRef)
        }
        sources[sourceRef] = source
    }

    /** Call under the ledger monitor so withdrawal and the entire ancestry read are ordered. */
    private fun sourceAccess(sourceRefs: Collection<String>): SourceAccess? {
        if (sourceRefs.isEmpty()) return null
        val visited = linkedSetOf<String>()
        val pending = ArrayDeque(sourceRefs)
        var disclosure = ModelDisclosure.AlreadyAuthorized
        var permitsOtherDestinations = true
        while (pending.isNotEmpty()) {
            val ref = pending.removeFirst()
            if (!visited.add(ref)) continue
            val source = sources[ref] ?: return null
            source.disclosure?.let { disclosure = maxOf(disclosure, it) }
            permitsOtherDestinations = permitsOtherDestinations && source.permitsOtherDestinations
            pending.addAll(source.parents)
        }
        return SourceAccess(visited, disclosure, permitsOtherDestinations)
    }

    private data class SourceAccess(
        val refs: Set<String>, val disclosure: ModelDisclosure, val permitsOtherDestinations: Boolean,
    )
}
