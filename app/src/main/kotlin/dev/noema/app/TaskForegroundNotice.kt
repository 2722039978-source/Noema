package dev.noema.app

internal enum class TaskNoticeStage { Preparing, Reasoning, Tooling, Executing, Downloading, AwaitingApproval }

/** A service-facing projection. IDs are volatile leases, and the payload has no run content. */
internal data class TaskForegroundNotice(
    val leaseId: String,
    val epoch: Long,
    val temporary: Boolean,
    val stage: TaskNoticeStage,
    val verifiedCount: Int = 0,
    val totalCount: Int? = null,
    val replyNonce: String? = null,
)

internal data class TaskNoticeContent(
    val title: Int,
    val stage: Int,
    val verified: Int,
    val total: Int,
    val indeterminate: Boolean,
)

internal fun taskNoticeContent(notice: TaskForegroundNotice): TaskNoticeContent {
    if (notice.temporary) return TaskNoticeContent(R.string.notice_temp_title, R.string.notice_temp_body, 0, 0, true)
    val stage = when (notice.stage) {
        TaskNoticeStage.Preparing -> R.string.notice_prepare
        TaskNoticeStage.Reasoning -> R.string.notice_model
        TaskNoticeStage.Tooling -> R.string.notice_tools
        TaskNoticeStage.Executing -> R.string.notice_execution
        TaskNoticeStage.AwaitingApproval -> R.string.notice_approval
        TaskNoticeStage.Downloading -> R.string.notice_download
    }
    val verified = notice.verifiedCount.coerceAtLeast(0)
    val total = notice.totalCount?.takeIf { it > 0 && it >= verified } ?: 0
    return TaskNoticeContent(
        R.string.notice_title,
        stage,
        verified,
        total,
        total == 0,
    )
}

/** The receiver can only forward this as new user text. */
internal fun taskReplyText(value: CharSequence?): String? {
    if (value == null || value.length > 2048) return null
    val text = value.toString().trim()
    if (text.isEmpty() || text.any { it.isISOControl() && it !in "\r\n\t" }) return null
    return text.takeIf { it.encodeToByteArray().size <= 2048 }
}
