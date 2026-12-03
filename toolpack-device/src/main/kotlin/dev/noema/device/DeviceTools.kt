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
data class CalendarQueryArgs(val calendarRef: String, val fromUtc: Long, val toUtc: Long, val offset: Int = 0)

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
data class ContactQueryArgs(val query: String, val offset: Int = 0)
@Serializable
data class DialDraftArgs(val number: String)
@Serializable
data class SmsDraftArgs(val number: String, val text: String)
@Serializable
data class EmailDraftArgs(val address: String, val subject: String, val text: String)
@Serializable
data class TimerArgs(val seconds: Int, val label: String = "")
@Serializable
data class OpenUrlArgs(val url: String)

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
            id = "device.calendar_query", title = R.string.dev_calendar_query, purpose = R.string.dev_calendar_query_desc,
            schema = calendarQuerySchema, effect = SkillEffect.Read, kind = PayloadKind.CalendarReceipt,
            serializer = CalendarQueryArgs.serializer(),
        ) { args, scope, context -> calendarResult(context, calendar.query(scope, args)) })
        add(binding(
            id = "device.calendar_create", title = R.string.dev_calendar_create, purpose = R.string.dev_calendar_create_desc,
            schema = calendarCreateSchema, effect = SkillEffect.DeviceWrite, kind = PayloadKind.CalendarReceipt,
            serializer = CalendarCreateArgs.serializer(),
        ) { args, scope, context -> calendarResult(context, calendar.create(scope, args)) })
        add(binding(
            id = "device.calendar_update", title = R.string.dev_calendar_update, purpose = R.string.dev_calendar_update_desc,
            schema = calendarUpdateSchema, effect = SkillEffect.DeviceWrite, kind = PayloadKind.CalendarReceipt,
            serializer = CalendarUpdateArgs.serializer(),
        ) { args, scope, context -> calendarResult(context, calendar.update(scope, args)) })
        add(binding(
            id = "device.calendar_delete", title = R.string.dev_calendar_delete, purpose = R.string.dev_calendar_delete_desc,
            schema = calendarDeleteSchema, effect = SkillEffect.Delete, kind = PayloadKind.CalendarReceipt,
            serializer = CalendarDeleteArgs.serializer(),
        ) { args, scope, context -> calendarResult(context, calendar.delete(scope, args)) })
        add(binding(
            id = "device.clipboard_read", title = R.string.dev_clipboard_read, purpose = R.string.dev_clipboard_read_desc,
            schema = clipboardReadSchema, effect = SkillEffect.Disclose, kind = PayloadKind.DeliverableFile,
            serializer = ClipboardReadArgs.serializer(),
        ) { _, _, context ->
            when (val result = foreground.readClipboard()) {
                is ForegroundDeviceResult.Failed -> result.failure()
                is ForegroundDeviceResult.Ready ->
                    deviceReceipt(context, "clipboard-read", calendar.text(R.string.dev_result_clipboard_read), result.effect, result.value)
            }
        })
        add(binding(
            id = "device.clipboard_write", title = R.string.dev_clipboard_write, purpose = R.string.dev_clipboard_write_desc,
            schema = textSchema, effect = SkillEffect.DeviceWrite, kind = PayloadKind.DeliverableFile,
            serializer = DeviceTextArgs.serializer(),
        ) { args, _, context ->
            foregroundResult(context, "clipboard-write", calendar.text(R.string.dev_result_clipboard_write), foreground.writeClipboard(args.text))
        })
        add(binding(
            id = "device.share_text", title = R.string.dev_share_text, purpose = R.string.dev_share_text_desc,
            schema = textSchema, effect = SkillEffect.Disclose, kind = PayloadKind.DeliverableFile,
            serializer = DeviceTextArgs.serializer(),
        ) { args, _, context ->
            foregroundResult(context, "share-text", calendar.text(R.string.dev_result_share), foreground.shareText(args.text))
        })
        add(binding("device.contacts_search", R.string.dev_contacts_search, R.string.dev_contacts_search_desc, contactSchema, SkillEffect.Disclose,
            PayloadKind.DeliverableFile, ContactQueryArgs.serializer()) { args, _, ctx ->
            when (val matches = foreground.searchContacts(args)) {
                is ForegroundDeviceResult.Ready -> deviceReceipt(ctx, "contacts-search", calendar.text(R.string.dev_result_contacts), matches.effect, matches.value)
                is ForegroundDeviceResult.Failed -> matches.failure()
            }
        })
        add(binding("device.dial_draft", R.string.dev_dial_draft, R.string.dev_dial_draft_desc, numberSchema, SkillEffect.Disclose,
            PayloadKind.DeliverableFile, DialDraftArgs.serializer()) { args, _, ctx ->
            foregroundResult(ctx, "dial-draft", calendar.text(R.string.dev_result_dial), foreground.dialDraft(args.number))
        })
        add(binding("device.compose_sms", R.string.dev_compose_sms, R.string.dev_compose_sms_desc, smsSchema, SkillEffect.Disclose,
            PayloadKind.DeliverableFile, SmsDraftArgs.serializer()) { args, _, ctx ->
            foregroundResult(ctx, "compose-sms", calendar.text(R.string.dev_result_sms), foreground.composeSms(args))
        })
        add(binding("device.compose_email", R.string.dev_compose_email, R.string.dev_compose_email_desc, emailSchema, SkillEffect.Disclose,
            PayloadKind.DeliverableFile, EmailDraftArgs.serializer()) { args, _, ctx ->
            foregroundResult(ctx, "compose-email", calendar.text(R.string.dev_result_email), foreground.composeEmail(args))
        })
        add(binding("device.alarm_timer", R.string.dev_alarm_timer, R.string.dev_alarm_timer_desc, timerSchema, SkillEffect.DeviceWrite,
            PayloadKind.DeliverableFile, TimerArgs.serializer()) { args, _, ctx ->
            foregroundResult(ctx, "alarm-timer", calendar.text(R.string.dev_result_clock), foreground.openTimer(args))
        })
        add(binding("device.open_url", R.string.dev_open_url, R.string.dev_open_url_desc, urlSchema, SkillEffect.Disclose,
            PayloadKind.DeliverableFile, OpenUrlArgs.serializer()) { args, _, ctx ->
            foregroundResult(ctx, "open-url", calendar.text(R.string.dev_result_browser), foreground.openUrl(args.url))
        })
        add(binding("device.system_status", R.string.dev_system_status, R.string.dev_system_status_desc, clipboardReadSchema, SkillEffect.Read,
            PayloadKind.DeliverableFile, ClipboardReadArgs.serializer()) { _, _, ctx ->
            when (val status = foreground.systemStatus()) {
                is ForegroundDeviceResult.Ready -> deviceReceipt(ctx, "system-status", calendar.text(R.string.dev_result_status), status.effect, status.value)
                is ForegroundDeviceResult.Failed -> status.failure()
            }
        })
        if (shareFiles != null) add(binding(
            id = "device.share_file", title = R.string.dev_share_file, purpose = R.string.dev_share_file_desc,
            schema = shareFileSchema, effect = SkillEffect.Disclose, kind = PayloadKind.DeliverableFile,
            serializer = DeviceShareFileArgs.serializer(),
        ) { args, _, context ->
            val file = shareFiles.resolve(context, args.artifactId)
                ?: return@binding SkillResult.Failure(SkillFailureCode.Unavailable, calendar.text(R.string.dev_result_no_file), ToolEffectState.NotDispatched)
            foregroundResult(context, "share-file", calendar.text(R.string.dev_result_share), foreground.shareFile(file))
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
        val effectLabel = when (effect) {
            ToolEffectState.NotDispatched -> R.string.dev_effect_not_dispatched
            ToolEffectState.Dispatched -> R.string.dev_effect_dispatched
            ToolEffectState.Verified -> R.string.dev_effect_verified
            ToolEffectState.HandedToUser -> R.string.dev_effect_handed
            ToolEffectState.EffectUnknown -> R.string.dev_effect_unknown
        }
        val body = (clipboardText ?: "$operation\n${Instant.now()}\n${calendar.text(effectLabel)}\n$status\n").encodeToByteArray()
        val file = try {
            artifacts.write(context, "$operation.txt", "text/plain", PreviewKind.Text, body)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return SkillResult.Failure(SkillFailureCode.VerificationFailed, calendar.text(R.string.dev_result_verify), effect, receiptRef = receipt)
        }
        if (file.verification != dev.noema.skills.Verification.Verified) {
            return SkillResult.Failure(SkillFailureCode.VerificationFailed, calendar.text(R.string.dev_result_verify), effect, receiptRef = receipt)
        }
        val modelFacts = buildJsonObject {
            put("operation", operation)
            put("outcome", effect.name)
            if (clipboardText != null) {
                val excerpt = clipboardText.take(1000).trimEnd { it.isHighSurrogate() }
                put("text", if (operation == "contacts-search") clipboardText else excerpt)
                put("truncated", operation != "contacts-search" && excerpt.length < clipboardText.length)
                put("artifactId", file.artifactId)
            }
        }.toString()
        val source = if (operation == "clipboard-read") "device:clipboard:$receipt" else "device:receipt:$receipt"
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

    private fun <A : Any> binding(
        id: String,
        title: Int,
        purpose: Int,
        schema: JsonObject,
        effect: SkillEffect,
        kind: PayloadKind,
        serializer: KSerializer<A>,
        operation: suspend (A, SessionScope.Persistent, ToolExecutionContext<*>) -> SkillResult,
    ): DeviceToolBinding<A> {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$id\n${calendar.contractText(title)}\n${calendar.contractText(purpose)}\n$effect\n$kind\n$schema".encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
        val tool = object : SkillTool<A> {
            override val key = SkillKey(id, "1", digest)
            override val arguments = serializer

            override suspend fun execute(arguments: A, context: ToolExecutionContext<*>): SkillResult {
                val owner = context.scope as? SessionScope.Persistent
                if (owner == null || context.key != key) {
                    return SkillResult.Failure(SkillFailureCode.Denied, calendar.text(R.string.dev_result_denied), ToolEffectState.NotDispatched)
                }
                return operation(arguments, owner, context)
            }
        }
        return DeviceToolBinding(tool, calendar.text(title), calendar.text(purpose), schema, effect, kind)
    }
}

private const val refProperty = """{"type":"string","minLength":1,"maxLength":128}"""
private const val eventProperty = """
    {"type":"object","additionalProperties":false,"required":["title","startUtc","endUtc","zoneId"],"properties":{
        "title":{"type":"string","minLength":1,"maxLength":256},
        "startUtc":{"type":"integer"},"endUtc":{"type":"integer"},"zoneId":{"type":"string","maxLength":64},
        "description":{"type":"string","maxLength":4000},"location":{"type":"string","maxLength":256},"allDay":{"type":"boolean"},"reminderMinutes":{"type":"integer","minimum":0,"maximum":10080},
        "repeat":{"type":"object","additionalProperties":false,"required":["frequency","count"],"properties":{
            "frequency":{"type":"string","enum":["Daily","Weekly","Monthly","Yearly"]},"count":{"type":"integer","minimum":2,"maximum":366}
        }}
    }}
"""

private fun schema(required: List<String>, properties: String) = Json.parseToJsonElement(
    """{"type":"object","additionalProperties":false,"required":${Json.encodeToString(required)},"properties":{$properties}}""",
).jsonObject

private val calendarQuerySchema = schema(
    listOf("calendarRef", "fromUtc", "toUtc"),
    """"calendarRef":$refProperty,"fromUtc":{"type":"integer"},"toUtc":{"type":"integer"},"offset":{"type":"integer","minimum":0,"maximum":2147483646}""",
)
private val calendarCreateSchema = schema(listOf("calendarRef", "event"), """"calendarRef":$refProperty,"event":$eventProperty""")
private val calendarUpdateSchema = schema(
    listOf("calendarRef", "eventRef", "event"), """"calendarRef":$refProperty,"eventRef":$refProperty,"event":$eventProperty""",
)
private val calendarDeleteSchema = schema(listOf("calendarRef", "eventRef"), """"calendarRef":$refProperty,"eventRef":$refProperty""")
internal val clipboardReadSchema = schema(emptyList(), "")
private val textSchema = schema(listOf("text"), """"text":{"type":"string","minLength":1,"maxLength":65536}""")
private val shareFileSchema = schema(listOf("artifactId"), """"artifactId":$refProperty""")


private const val numberField = """"number":{"type":"string","minLength":1,"maxLength":32}"""
private const val bodyField = """"text":{"type":"string","maxLength":4000}"""
private val numberSchema = schema(listOf("number"), numberField)
private val smsSchema = schema(listOf("number", "text"), "$numberField,$bodyField")
private val emailSchema = schema(listOf("address", "subject", "text"),
    """"address":{"type":"string","maxLength":254},"subject":{"type":"string","maxLength":256},$bodyField""")
private val timerSchema = schema(listOf("seconds"), """"seconds":{"type":"integer","minimum":1,"maximum":86400},"label":{"type":"string","maxLength":128}""")
private val urlSchema = schema(listOf("url"), """"url":{"type":"string","maxLength":2048}""")

private val contactSchema = schema(listOf("query"), """"query":{"type":"string","minLength":1,"maxLength":80},"offset":{"type":"integer","minimum":0,"maximum":1000000}""")
