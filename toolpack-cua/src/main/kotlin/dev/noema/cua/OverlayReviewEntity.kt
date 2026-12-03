package dev.noema.cua

import dev.noema.skills.CuaActionClass

// Send and delete must name the actual recipient/object in the same locally read control.
// A bare verb, truncated label, or a generic confirmation leaves the action to the user.
private val explicitEntity = Regex(
    """(?:send to|share with|submit to|upload to|delete file|remove file|delete message|delete contact)\s+(.+)|""" +
        """(?:发送给|分享给|提交给|上传到|删除文件|删除联系人|删除消息|移除文件)\s*[「“"]?(.+?)[」”"]?""",
    RegexOption.IGNORE_CASE,
)
private val genericEntities = setOf("all", "selected", "this", "current", "全部", "所选", "当前", "该文件", "所有人")

internal fun overlayReviewEntity(effect: CuaActionClass, label: String, description: String?): String? {
    fun visible(value: String) = value.isNotBlank() && value.length < 80 &&
        value.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() } &&
        '\\' !in value && !value.endsWith("…") && !value.endsWith("...")
    if (effect !in setOf(CuaActionClass.Send, CuaActionClass.Delete)) return label.takeIf(::visible)
    for (text in listOfNotNull(description, label).distinct().filter(::visible)) {
        if (CuaNodePolicy.hazard(text) != effect) continue
        val entity = explicitEntity.matchEntire(text)?.groupValues?.drop(1)?.firstOrNull { it.isNotBlank() }?.trim() ?: continue
        if (entity.length in 2..64 && entity.lowercase() !in genericEntities && entity.any(Char::isLetterOrDigit)) return text
    }
    return null
}
