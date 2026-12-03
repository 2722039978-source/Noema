package dev.noema.agent

import dev.noema.skills.wire.WireJsonException
import dev.noema.skills.wire.parseWireJsonObject
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Response
import java.io.IOException
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

/** Provider metadata reduced to allowlisted codes and local copy before it can reach events or logs. */
@ConsistentCopyVisibility
data class ModelHttpFailure internal constructor(
    val statusCode: Int,
    val errorCode: String?,
    val errorType: String?,
    val summary: String?,
    private val invalidModel: Boolean,
    private val safeModelId: String?,
    private val deepSeek: Boolean,
    internal val catalogUnsupported: Boolean = false,
    internal val setupSummary: SetupMessage? = null,
) {
    fun userMessage(): String = when (statusCode) {
        400 -> if (invalidModel) {
            val model = safeModelId?.let { "模型 ID「$it」" } ?: "所选模型 ID"
            val example = if (deepSeek) "（如 deepseek-flash）" else ""
            "${model}不存在或不可用，请在模型设置中选择正确模型$example（HTTP 400）"
        } else "${summary ?: "请求参数不符合服务商要求"}（HTTP 400）"
        401, 403 -> "API Key 无效、已过期或无权访问该模型（HTTP $statusCode）"
        402 -> "服务商账户余额不足，请充值后重试（HTTP 402）"
        404 -> if (invalidModel) "所选模型不存在或不可用（HTTP 404）" else "API 接口地址不正确（HTTP 404），请检查服务地址"
        407 -> "${HttpsConnectionFailure.ProxyAuthentication.userMessage}（HTTP 407）"
        429 -> "请求过于频繁或额度超限（HTTP 429）"
        else -> "HTTP $statusCode · ${summary ?: "服务商未能处理请求"}"
    }

    internal fun setupMessage(labels: ModelSetupLabels): String {
        val issue = if (invalidModel) SetupMessage.ModelUnavailable else when (statusCode) {
            401, 403 -> SetupMessage.Authentication
            402 -> SetupMessage.Payment
            404 -> SetupMessage.NotFound
            407 -> SetupMessage.Proxy
            429 -> SetupMessage.RateLimited
            else -> setupSummary ?: if (statusCode == 400) SetupMessage.UnsupportedParams else SetupMessage.Provider
        }
        val detail = if (invalidModel && safeModelId != null) labels.text(SetupMessage.NamedUnavailable, safeModelId)
            else labels.text(issue)
        val example = if (invalidModel && deepSeek) labels.text(SetupMessage.DeepSeekExample) else null
        return listOfNotNull(detail, example, "HTTP $statusCode", errorCode ?: errorType).joinToString(" · ")
    }
}

/** The journal stores the original local HTTP diagnostic. Match it exactly before rendering it in another locale. */
fun localizedModelHttpFailure(message: String, labels: ModelSetupLabels): String? {
    if (message.length > 512) return null
    val marker = httpStatusInDiagnostic.find(message) ?: return null
    val status = marker.groupValues[1].toInt()
    val namedModel = message.substringAfter("模型 ID「", "").substringBefore('」').takeIf { it.isDisplayableModelId() }
    val invalidModel = message.contains(DefaultSetupLabels.text(SetupMessage.ModelUnavailable)) ||
        (status == 400 && (namedModel != null || message.startsWith("所选模型 ID不存在或不可用")))
    val detail = modelHttpSummaries.firstOrNull { message.contains(DefaultSetupLabels.text(it)) }
    val failure = ModelHttpFailure(status, null, null, detail?.let { DefaultSetupLabels.text(it) },
        invalidModel, namedModel, message.contains("（如 deepseek-flash）"), setupSummary = detail)
    return if (failure.userMessage() == message) failure.setupMessage(labels) else null
}

private val httpStatusInDiagnostic = Regex("""HTTP ([1-5][0-9]{2})(?:）| · |$)""")
private val modelHttpSummaries = listOf(
    SetupMessage.ModelUnavailable, SetupMessage.ContextLimit, SetupMessage.Overload, SetupMessage.Quota,
    SetupMessage.Timeout, SetupMessage.TooLarge, SetupMessage.UnsupportedParams, SetupMessage.Internal, SetupMessage.ServiceUnavailable,
)

internal fun Response.modelFailure(profile: ModelProfile, secret: String): LlmStreamEvent.Failed {
    val error = readModelJson(MAX_ERROR_BYTES)?.get("error") as? JsonObject
    // Do not copy remote text, even after replacing obvious tokens. A relay could echo part of a
    // prompt or a transformed credential. Only recognize known signals and emit local wording.
    val providerCode = error?.errorField("code")
    val providerType = error?.errorField("type")
    val message = error?.errorField("message").orEmpty()
    val invalidModel = providerCode in modelErrorCodes || providerType in modelErrorCodes ||
        "invalid model" in message || "未知模型" in message || "模型不存在" in message || "模型不可用" in message ||
        (modelWord.containsMatchIn(message) && modelUnavailable.any { it in message })
    val summaryKey = when {
        invalidModel -> SetupMessage.ModelUnavailable
        providerCode == "context_length_exceeded" || providerType == "context_length_exceeded" ||
            "context length" in message || "context window" in message -> SetupMessage.ContextLimit
        providerCode == "overloaded_error" || providerType == "overloaded_error" || "overload" in message -> SetupMessage.Overload
        providerCode == "insufficient_quota" || providerType == "insufficient_quota" -> SetupMessage.Quota
        code == 408 || code == 504 || "timed out" in message || "timeout" in message -> SetupMessage.Timeout
        code == 413 -> SetupMessage.TooLarge
        code == 422 -> SetupMessage.UnsupportedParams
        code == 500 -> SetupMessage.Internal
        code == 502 || code == 503 -> SetupMessage.ServiceUnavailable
        else -> null
    }
    val retry = if (code in retryableHttpCodes) retryAfterMillis(header("Retry-After")) else null
    val reason = when (code) {
        401, 403 -> StreamFailure.Authentication
        407 -> StreamFailure.ProxyAuthentication
        429 -> StreamFailure.RateLimited
        408, 500, 502, 503, 504, 529 -> StreamFailure.Network
        else -> StreamFailure.Provider
    }
    val safeModelId = profile.modelId.takeIf {
        code == 400 && invalidModel && it.isDisplayableModelId() && !it.contains(secret, ignoreCase = true)
    }
    val catalogUnsupported = code in missingCatalogRoutes && !invalidModel &&
        providerCode !in rejectedCatalogRequests && providerType !in rejectedCatalogRequests
    return LlmStreamEvent.Failed(reason, retry, ModelHttpFailure(
        code, providerCode?.safeErrorField(secret), providerType?.safeErrorField(secret), summaryKey?.let { DefaultSetupLabels.text(it) },
        invalidModel, safeModelId, profile.protocol == LlmProtocol.DeepSeekChat, catalogUnsupported, summaryKey,
    ))
}

internal fun Response.readModelJson(maxBytes: Long): JsonObject? = try {
    val bytes = peekBody(maxBytes + 1).bytes()
    if (bytes.size > maxBytes) null else parseWireJsonObject(bytes.decodeToString(throwOnInvalidSequence = true))
} catch (_: IOException) {
    null
} catch (_: WireJsonException) {
    null
}

internal fun String.isDisplayableModelId(): Boolean =
    length in 1..160 && all { it.isLetterOrDigit() || it in "._:/@+-" }

private fun JsonObject.errorField(key: String): String? = (get(key) as? JsonPrimitive)
    ?.takeIf { it.isString }?.content?.trim()?.lowercase(Locale.ROOT)

private fun String.safeErrorField(secret: String): String? = takeIf {
    (it in publicErrorCodes || it in modelErrorCodes) && !it.contains(secret, ignoreCase = true)
}

private fun retryAfterMillis(value: String?): Long? {
    val header = value?.trim() ?: return null
    header.toLongOrNull()?.let { return it.coerceIn(0, Long.MAX_VALUE / 1000) * 1000 }
    return try {
        val deadline = ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
        (deadline.toEpochMilli() - Instant.now().toEpochMilli()).coerceAtLeast(0)
    } catch (_: DateTimeParseException) {
        null
    } catch (_: ArithmeticException) {
        null
    }
}

private const val MAX_ERROR_BYTES = 16_384L
private val modelWord = Regex("\\bmodel\\b")
private val modelUnavailable = listOf("not found", "not exist", "unknown model", "is not valid", "is invalid", "not available", "no access")
private val retryableHttpCodes = setOf(408, 429, 500, 502, 503, 504, 529)
private val missingCatalogRoutes = setOf(404, 405, 501)
private val rejectedCatalogRequests = setOf("authentication_error", "invalid_api_key", "permission_error", "insufficient_quota", "rate_limit_error", "rate_limit_exceeded")
private val modelErrorCodes = setOf("invalid_model", "invalid_model_id", "model_not_found", "model_not_available", "unsupported_model")
private val publicErrorCodes = setOf(
    "api_error", "authentication_error", "billing_hard_limit_reached", "context_length_exceeded",
    "insufficient_quota", "internal_error", "invalid_api_key", "invalid_request_error", "not_found_error",
    "overloaded_error", "permission_error", "rate_limit_error", "rate_limit_exceeded", "request_too_large",
    "server_error", "service_unavailable",
)
