package dev.noema.device

import dev.noema.skills.ArtifactWriter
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
import dev.noema.skills.SkillUiPayload
import dev.noema.skills.ToolEffectState
import dev.noema.skills.ToolExecutionContext
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

@Serializable
data class CalendarQueryArgs(val calendarRef: String, val fromUtc: Long, val toUtc: Long)

@Serializable
data class CalendarCreateArgs(val calendarRef: String, val event: CalendarEventInput)

@Serializable
data class CalendarUpdateArgs(val calendarRef: String, val eventRef: String, val event: CalendarEventInput)

@Serializable
data class CalendarDeleteArgs(val calendarRef: String, val eventRef: String)

@Serializable
data object ClipboardReadArgs

@Serializable
data class DeviceTextArgs(val text: String)

@Serializable
data class DeviceShareFileArgs(val artifactId: String)

fun interface VerifiedShareResolver {
    suspend fun resolve(context: ToolExecutionContext<*>, artifactId: String): VerifiedShareFile?
}

data class DeviceToolBinding<A : Any>(
    val tool: SkillTool<A>,
    val title: String,
    val purpose: String,
    val schema: JsonObject,
    val effect: SkillEffect,
    val resultKind: PayloadKind,
)

/** Installed through the app's registry and dispatched only behind its local permission gate. */
class DeviceTools(
    private val calendar: AndroidCalendarPort,
    private val foreground: AndroidForegroundDevicePort,
    private val artifacts: ArtifactWriter,
    shareFiles: VerifiedShareResolver? = null,
) {
    val bindings: List<DeviceToolBinding<*>> = buildList {
        add(binding(
            id = "device.calendar_query", title = "查询日历", purpose = "查询当前授权日历的时间范围，获取事件引用",
            schema = calendarQuerySchema, effect = SkillEffect.Read, kind = PayloadKind.CalendarReceipt,
            serializer = CalendarQueryArgs.serializer(),
        ) { args, scope, context -> calendarResult(context, calendar.query(scope, args)) })
        add(binding(
            id = "device.calendar_create", title = "新建日历提醒", purpose = "在当前授权日历创建事件及可选提醒并回读",
            schema = calendarCreateSchema, effect = SkillEffect.DeviceWrite, kind = PayloadKind.CalendarReceipt,
            serializer = CalendarCreateArgs.serializer(),
        ) { args, scope, context -> calendarResult(context, calendar.create(scope, args)) })
        add(binding(
            id = "device.calendar_update", title = "更新日历提醒", purpose = "核对并更新已查询的日历事件和提醒",
            schema = calendarUpdateSchema, effect = SkillEffect.DeviceWrite, kind = PayloadKind.CalendarReceipt,
            serializer = CalendarUpdateArgs.serializer(),
        ) { args, scope, context -> calendarResult(context, calendar.update(scope, args)) })
        add(binding(
            id = "device.calendar_delete", title = "删除日历提醒", purpose = "核对并删除已查询事件，再检查事件缺席",
            schema = calendarDeleteSchema, effect = SkillEffect.Delete, kind = PayloadKind.CalendarReceipt,
            serializer = CalendarDeleteArgs.serializer(),
        ) { args, scope, context -> calendarResult(context, calendar.delete(scope, args)) })
        add(binding(
            id = "device.clipboard_read", title = "读取剪贴板", purpose = "在解锁前台读取一条普通文本",
            schema = clipboardReadSchema, effect = SkillEffect.Disclose, kind = PayloadKind.DeliverableFile,
            serializer = ClipboardReadArgs.serializer(),
        ) { _, _, context ->
            when (val result = foreground.readClipboard()) {
                is ForegroundDeviceResult.Failed -> result.failure()
                is ForegroundDeviceResult.Ready ->
                    deviceReceipt(context, "clipboard-read", "已读取一条普通文本", result.effect, result.value)
            }
        })
        add(binding(
            id = "device.clipboard_write", title = "复制到剪贴板", purpose = "在解锁前台复制指定文本并回读",
            schema = textSchema, effect = SkillEffect.DeviceWrite, kind = PayloadKind.DeliverableFile,
            serializer = DeviceTextArgs.serializer(),
        ) { args, _, context ->
            foregroundResult(context, "clipboard-write", "已回读核验", foreground.writeClipboard(args.text))
        })
        add(binding(
            id = "device.share_text", title = "分享文本", purpose = "打开 Android 系统分享面板交给用户选择",
            schema = textSchema, effect = SkillEffect.Disclose, kind = PayloadKind.DeliverableFile,
            serializer = DeviceTextArgs.serializer(),
        ) { args, _, context ->
            foregroundResult(context, "share-text", "已打开系统分享面板", foreground.shareText(args.text))
        })
        if (shareFiles != null) add(binding(
            id = "device.share_file", title = "分享交付件", purpose = "在系统分享面板交付当前会话的核验文件",
            schema = shareFileSchema, effect = SkillEffect.Disclose, kind = PayloadKind.DeliverableFile,
            serializer = DeviceShareFileArgs.serializer(),
        ) { args, _, context ->
            val file = shareFiles.resolve(context, args.artifactId)
                ?: return@binding SkillResult.Failure(SkillFailureCode.Unavailable, "没有可分享的已核验文件", ToolEffectState.NotDispatched)
            foregroundResult(context, "share-file", "已打开系统分享面板", foreground.shareFile(file))
        })
    }

    private fun calendarResult(context: ToolExecutionContext<*>, action: CalendarActionResult): SkillResult = when (action) {
        is CalendarActionResult.Failed -> SkillResult.Failure(action.code, action.message, action.effect)
        is CalendarActionResult.Receipt -> {
            val receipt = action.receipt
            val projection = Json.encodeToString(SkillUiPayload.CalendarReceipt.serializer(), receipt)
            success(context, receipt, receipt.receiptRef, projection, "device:calendar:${receipt.receiptRef}")
        }
    }

    private suspend fun foregroundResult(
        context: ToolExecutionContext<*>, operation: String, status: String, result: ForegroundDeviceResult<Unit>,
    ): SkillResult = when (result) {
        is ForegroundDeviceResult.Failed -> result.failure()
        is ForegroundDeviceResult.Ready -> deviceReceipt(context, operation, status, result.effect)
    }

    private suspend fun deviceReceipt(
        context: ToolExecutionContext<*>,
        operation: String,
        status: String,
        effect: ToolEffectState,
        clipboardText: String? = null,
    ): SkillResult {
        val receipt = UUID.randomUUID().toString()
        val body = "$operation\n${Instant.now()}\n${effect.name}\n$status\n".encodeToByteArray()
        val file = try {
            artifacts.write(context, "$operation.txt", "text/plain", PreviewKind.Text, body)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return SkillResult.Failure(SkillFailureCode.VerificationFailed, "未能核验本地操作回执", effect, receiptRef = receipt)
        }
        if (file.verification != dev.noema.skills.Verification.Verified) {
            return SkillResult.Failure(SkillFailureCode.VerificationFailed, "未能核验本地操作回执", effect, receiptRef = receipt)
        }
        val modelFacts = buildJsonObject {
            put("operation", operation)
            put("outcome", effect.name)
            if (clipboardText != null) put("text", clipboardText)
        }.toString()
        val source = if (clipboardText != null) "device:clipboard:$receipt" else "device:receipt:$receipt"
        return success(context, file, receipt, modelFacts, source)
    }

    private fun success(
        context: ToolExecutionContext<*>, payload: SkillUiPayload, receipt: String, facts: String, source: String,
    ): SkillResult.Success {
        val turn = context.scope.turn
        val card = CardEnvelope(1, 0, payload.kind, UUID.randomUUID().toString(), 0,
            turn.turnId, turn.runId, context.callId, context.key.skillId, payload)
        return SkillResult.Success(ModelResult(facts, listOf(source)), listOf(card), receipt)
    }

    private fun ForegroundDeviceResult.Failed.failure() = SkillResult.Failure(code, message, effect)
}

private fun <A : Any> binding(
    id: String,
    title: String,
    purpose: String,
    schema: JsonObject,
    effect: SkillEffect,
    kind: PayloadKind,
    serializer: KSerializer<A>,
    operation: suspend (A, SessionScope.Persistent, ToolExecutionContext<*>) -> SkillResult,
): DeviceToolBinding<A> {
    val digest = MessageDigest.getInstance("SHA-256")
        .digest("$id\n$title\n$purpose\n$effect\n$kind\n$schema".encodeToByteArray())
        .joinToString("") { "%02x".format(it) }
    val tool = object : SkillTool<A> {
        override val key = SkillKey(id, "1", digest)
        override val arguments = serializer

        override suspend fun execute(arguments: A, context: ToolExecutionContext<*>): SkillResult {
            val owner = context.scope as? SessionScope.Persistent
            if (owner == null || context.key != key) {
                return SkillResult.Failure(SkillFailureCode.Denied, "当前会话不允许此设备操作", ToolEffectState.NotDispatched)
            }
            return operation(arguments, owner, context)
        }
    }
    return DeviceToolBinding(tool, title, purpose, schema, effect, kind)
}

private const val refProperty = """{"type":"string","minLength":1,"maxLength":128}"""
private const val eventProperty = """
    {"type":"object","additionalProperties":false,"required":["title","startUtc","endUtc","zoneId"],"properties":{
        "title":{"type":"string","minLength":1,"maxLength":256},
        "startUtc":{"type":"integer"},"endUtc":{"type":"integer"},"zoneId":{"type":"string","maxLength":64},
        "allDay":{"type":"boolean"},"reminderMinutes":{"type":"integer","minimum":0,"maximum":10080},
        "repeat":{"type":"object","additionalProperties":false,"required":["frequency","count"],"properties":{
            "frequency":{"type":"string","enum":["Daily","Weekly"]},"count":{"type":"integer","minimum":2,"maximum":366}
        }}
    }}
"""

private fun schema(required: List<String>, properties: String) = Json.parseToJsonElement(
    """{"type":"object","additionalProperties":false,"required":${Json.encodeToString(required)},"properties":{$properties}}""",
).jsonObject

private val calendarQuerySchema = schema(
    listOf("calendarRef", "fromUtc", "toUtc"),
    """"calendarRef":$refProperty,"fromUtc":{"type":"integer"},"toUtc":{"type":"integer"}""",
)
private val calendarCreateSchema = schema(listOf("calendarRef", "event"), """"calendarRef":$refProperty,"event":$eventProperty""")
private val calendarUpdateSchema = schema(
    listOf("calendarRef", "eventRef", "event"), """"calendarRef":$refProperty,"eventRef":$refProperty,"event":$eventProperty""",
)
private val calendarDeleteSchema = schema(listOf("calendarRef", "eventRef"), """"calendarRef":$refProperty,"eventRef":$refProperty""")
internal val clipboardReadSchema = schema(emptyList(), "")
private val textSchema = schema(listOf("text"), """"text":{"type":"string","minLength":1,"maxLength":16384}""")
private val shareFileSchema = schema(listOf("artifactId"), """"artifactId":$refProperty""")
