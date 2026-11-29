package dev.noema.skills

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject

enum class SessionMode { Persistent, Ephemeral }
enum class SkillEffect { Read, PrivateDraft, Publish, Delete, Disclose, DeviceWrite, Unknown }
enum class Availability { Available, Disabled, MissingPermission, UnsupportedOutput, ExcludedByFlavor }

data class SkillKey(val skillId: String, val revision: String, val manifestDigest: String) {
    init { require(skillId.isNotBlank() && revision.isNotBlank() && SHA256_HEX.matches(manifestDigest)) }
}

/** The only discovery data eligible for the initial model prompt. */
data class SkillIndexEntry(
    val key: SkillKey, val shortTitle: String, val oneLinePurpose: String, val tags: Set<String>,
    val effectClass: SkillEffect, val availability: Availability,
) {
    init {
        require(shortTitle.codePointCount(0, shortTitle.length) in 1..40)
        require(oneLinePurpose.codePointCount(0, oneLinePurpose.length) in 1..96)
    }
}

data class SkillManifest(
    val index: SkillIndexEntry, val manifestVersion: Int, val packId: String,
    val capabilityIds: Set<String>, val declaredEffects: Set<SkillEffect>, val supportedModes: Set<SessionMode>,
    val resultKinds: Set<PayloadKind>, val detailRef: String,
) {
    init { require(manifestVersion > 0 && resultKinds.isNotEmpty() && supportedModes.isNotEmpty()) }
}

data class SkillDetail(
    val key: SkillKey, val instructions: String, val inputSchema: JsonObject, val outputSchema: JsonObject,
    val modelResultProjection: String, val uiAdapterId: String, val maxResultBytes: Int,
) {
    init { require(maxResultBytes > 0) }
}

/** Resolve a pinned revision only after selection. A missing/withdrawn revision returns null. */
interface SkillCatalog {
    val index: Flow<List<SkillIndexEntry>>
    suspend fun manifest(key: SkillKey): SkillManifest?
    suspend fun loadDetails(manifest: SkillManifest): SkillDetail?
}
