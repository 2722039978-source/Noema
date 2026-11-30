package dev.noema.app

import dev.noema.agent.ModelDisclosure
import dev.noema.skills.CardEnvelope
import dev.noema.skills.ModelResult
import dev.noema.skills.PayloadKind
import dev.noema.skills.PreviewKind
import dev.noema.skills.SessionScope
import dev.noema.skills.SkillEffect
import dev.noema.skills.SkillFailureCode
import dev.noema.skills.SkillKey
import dev.noema.skills.SkillResult
import dev.noema.skills.SkillTool
import dev.noema.skills.ToolEffectState
import dev.noema.skills.ToolExecutionContext
import dev.noema.storage.RoomMemoryBlockStore
import dev.noema.storage.PersistentArtifactRepository
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

internal fun AppSkillRuntime.installMemory(store: RoomMemoryBlockStore, artifacts: PersistentArtifactRepository) {
    val readPolicy = AppToolPolicy("MemoryRead", { args, _, scope ->
        val key = args.string("key")
        if (scope !is SessionScope.Persistent || (key != null && !RoomMemoryBlockStore.validKey(key))) null
        else key?.let { "本地记忆 $it" } ?: "已启用的本地记忆"
    }, disclosure = ModelDisclosure.AlreadyAuthorized)
    val writePolicy = AppToolPolicy("MemoryUpsert", { args, _, scope ->
        args.string("key")?.takeIf { scope is SessionScope.Persistent && RoomMemoryBlockStore.validKey(it) }
            ?.let { "本地记忆 $it" }
    }, confirm = true, disclosure = ModelDisclosure.AlreadyAuthorized)
    val tags = setOf("记忆", "记住", "偏好", "memory")
    val kinds = setOf(PayloadKind.DeliverableFile)
    install("memory", listOf(
        packSkill("memory", "memory.list", "查看本地记忆", "读取已启用区块的列表或指定区块正文", tags, SkillEffect.Read,
            kinds, listMemorySchema, "可用 key 查单块，按 nextOffset 读取后续内容。停用区块不返回给模型。", readPolicy) { key ->
            memoryTool(key, MemoryListArgs.serializer()) { args, context ->
                val rows = store.enabled()
                val facts = buildJsonObject {
                    if (args.key == null) {
                        val page = rows.drop(args.offset).take(5)
                        put("blocks", JsonArray(page.map { block -> buildJsonObject {
                            put("key", block.key)
                            put("title", block.title)
                            put("preview", block.content.take(96).trimEnd { it.isHighSurrogate() })
                            put("length", block.content.length)
                        } }))
                        val next = args.offset + page.size
                        if (next < rows.size) put("nextOffset", next)
                    } else {
                        val block = rows.firstOrNull { it.key == args.key }
                        put("found", block != null)
                        if (block != null) {
                            val part = block.content.drop(args.offset).take(800).trimEnd { it.isHighSurrogate() }
                            put("key", block.key)
                            put("title", block.title)
                            put("content", part.trimStart { it.isLowSurrogate() })
                            val next = args.offset + part.length
                            if (next < block.content.length) put("nextOffset", next)
                        }
                    }
                }
                artifacts.memoryReceipt(context, "读取记忆", "已读取本地启用区块。", facts)
            }
        },
        packSkill("memory", "memory.upsert", "保存本地记忆", "在用户明确提出记忆需求时按 key 创建或更新", tags, SkillEffect.DeviceWrite,
            kinds, upsertMemorySchema, "仅保存用户明确要求记住的信息。使用 memory.list 查已有 key。保存要经本机确认。", writePolicy) { key ->
            memoryTool(key, MemoryUpsertArgs.serializer()) { args, context ->
                store.transaction {
                    val block = store.upsert(args.key, args.title, args.content) ?: return@transaction SkillResult.Failure(
                        SkillFailureCode.InvalidArguments, "记忆区块已达上限，或标识、标题、正文长度无效", ToolEffectState.NotDispatched)
                    artifacts.memoryReceipt(context, "保存记忆", "记忆区块已保存，可在任务抽屉中查看。", buildJsonObject {
                        put("saved", true)
                        put("key", block.key)
                        put("enabled", block.enabled)
                    })
                }
            }
        },
        packSkill("memory", "memory.delete", "删除本地记忆", "删除用户明确指定的一个记忆区块", tags + "忘记", SkillEffect.Delete,
            kinds, deleteMemorySchema, "仅删除明确指定的 key。删除要经本机确认。", writePolicy.copy(action = "MemoryDelete")) { key ->
            memoryTool(key, MemoryKeyArgs.serializer()) { args, context ->
                store.transaction {
                    if (!store.delete(args.key)) return@transaction SkillResult.Failure(
                        SkillFailureCode.Unavailable, "未找到要删除的记忆区块", ToolEffectState.NotDispatched)
                    artifacts.memoryReceipt(context, "删除记忆", "记忆区块已删除。", buildJsonObject { put("deleted", true) })
                }
            }
        },
    ))
}

private fun <A : Any> memoryTool(
    key: SkillKey, arguments: DeserializationStrategy<A>, perform: suspend (A, ToolExecutionContext<*>) -> SkillResult,
) = object : SkillTool<A> {
    override val key = key
    override val arguments = arguments
    override suspend fun execute(arguments: A, context: ToolExecutionContext<*>): SkillResult =
        if (context.scope is SessionScope.Persistent) perform(arguments, context)
        else SkillResult.Failure(SkillFailureCode.Denied, "临时对话不访问记忆区块", ToolEffectState.NotDispatched)
}

private suspend fun PersistentArtifactRepository.memoryReceipt(
    context: ToolExecutionContext<*>, action: String, message: String, facts: JsonObject,
): SkillResult.Success {
    val file = write(context, "$action.txt", "text/plain", PreviewKind.Text, message.toByteArray())
    val card = CardEnvelope(1, 0, file.kind, file.artifactId, 0, context.scope.turn.turnId, context.scope.turn.runId,
        context.callId, context.key.skillId, file)
    val result = ModelResult(facts.toString(), listOf("local-memory-result:${file.artifactId}"))
    return SkillResult.Success(result, listOf(card), file.artifactId)
}

@Serializable private data class MemoryListArgs(val key: String? = null, val offset: Int = 0)
@Serializable private data class MemoryUpsertArgs(val key: String, val title: String, val content: String)
@Serializable private data class MemoryKeyArgs(val key: String)

private val listMemorySchema = Json.parseToJsonElement(
    """{"type":"object","properties":{"key":{"type":"string","minLength":1,"maxLength":64},"offset":{"type":"integer","minimum":0,"maximum":4000}},"additionalProperties":false}""",
).jsonObject
private val upsertMemorySchema = Json.parseToJsonElement(
    """{"type":"object","properties":{"key":{"type":"string","minLength":1,"maxLength":64},"title":{"type":"string","minLength":1,"maxLength":80},"content":{"type":"string","maxLength":4000}},"required":["key","title","content"],"additionalProperties":false}""",
).jsonObject
private val deleteMemorySchema = Json.parseToJsonElement(
    """{"type":"object","properties":{"key":{"type":"string","minLength":1,"maxLength":64}},"required":["key"],"additionalProperties":false}""",
).jsonObject
