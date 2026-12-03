package dev.noema.app

import dev.noema.skills.*
import dev.noema.storage.PersistentArtifactRepository
import dev.noema.storage.fileCard
import kotlinx.serialization.json.*
import java.util.UUID

internal data class ArtifactPage(val start: Int, val next: Int?, val text: String)

/** Offsets count Unicode code points. A supplied query seeks to the next match at or after the offset. */
internal fun artifactPage(text: String, offset: Int, limit: Int, query: String?): ArtifactPage? {
    if (offset < 0 || limit !in 1..4000 || offset > text.codePointCount(0, text.length)) return null
    val start = text.offsetByCodePoints(0, offset)
    val found = if (query == null) start else text.indexOf(query, start, ignoreCase = true)
    if (found < 0) return ArtifactPage(offset, null, "")
    val chars = minOf(limit, text.codePointCount(found, text.length))
    val end = text.offsetByCodePoints(found, chars)
    val actual = offset + text.codePointCount(start, found)
    return ArtifactPage(actual, (actual + chars).takeIf { end < text.length }, text.substring(found, end))
}

internal fun AppSkillRuntime.installArtifactRead(artifacts: PersistentArtifactRepository) =
    installArtifactRead(toolStrings(), artifacts::openForTurn)

internal fun AppSkillRuntime.installArtifactRead(strings: ToolStrings, openOwned: suspend (String, String) -> dev.noema.storage.VerifiedArtifact?) {
    val schema = Json.parseToJsonElement("""{"type":"object","properties":{"artifactId":{"type":"string","maxLength":160},
        "offset":{"type":"integer","minimum":0,"maximum":33554432},"limit":{"type":"integer","minimum":1,"maximum":4000},
        "query":{"type":"string","minLength":1,"maxLength":256}},"required":["artifactId","offset","limit"],"additionalProperties":false}""").jsonObject
    val registration = packSkill("artifact", "artifact.read", strings.text(R.string.artifact_page_title), strings.text(R.string.artifact_page_purpose),
        setOf("artifact", "分页", "回读", "全文", "日志"), SkillEffect.Read, setOf(PayloadKind.DeliverableFile), schema,
        "artifactId 取自本轮已核验文件。offset、limit 和 nextOffset 均以 Unicode 码点计数，query 从 offset 向后定位。",
        AppToolPolicy("ReadVerifiedArtifact", { args, _, _ -> args.string("artifactId") }, resultPermitsOtherDestinations = false,
            indexWhenAvailable = true),
        maxResultBytes = 18000) { key ->
        object : SkillTool<JsonObject> {
            override val key = key
            override val arguments = JsonObject.serializer()
            override suspend fun execute(arguments: JsonObject, context: ToolExecutionContext<*>): SkillResult {
                fun unavailable() = SkillResult.Failure(SkillFailureCode.Unavailable, strings.text(R.string.artifact_page_unavailable), ToolEffectState.NotDispatched)
                if (context.scope !is SessionScope.Persistent) return unavailable()
                val id = arguments.string("artifactId") ?: return unavailable()
                val owned = openOwned(id, context.scope.turn.turnId) ?: return unavailable()
                if (owned.entry.previewKind != PreviewKind.Text.name) return unavailable()
                val content = try { owned.bytes.decodeToString(throwOnInvalidSequence = true) }
                    catch (_: java.nio.charset.CharacterCodingException) { return unavailable() }
                val page = artifactPage(content, arguments.getValue("offset").jsonPrimitive.int,
                    arguments.getValue("limit").jsonPrimitive.int, arguments.string("query")) ?: return unavailable()
                val file = owned.entry.fileCard()
                val body = "artifactId=$id offset=" + page.start + " nextOffset=" + page.next + "\n" + page.text
                return SkillResult.Success(ModelResult(body, listOf("artifact-page:" + context.callId)),
                    listOf(CardEnvelope(1, 0, file.kind, UUID.randomUUID().toString(), 0, context.scope.turn.turnId,
                        context.scope.turn.runId, context.callId, key.skillId, file)), id)
            }
        }
    }
    install("artifact", listOf(registration))
}

