package dev.noema.app

internal enum class TaskNoticeStage { Preparing, Reasoning, Tooling, Executing, Downloading }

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
    val title: String,
    val body: String,
    val verified: Int,
    val total: Int,
    val indeterminate: Boolean,
)

internal fun taskNoticeContent(notice: TaskForegroundNotice): TaskNoticeContent {
    if (notice.temporary) return TaskNoticeContent("Noema 正在运行任务", "任务运行中", 0, 0, true)
    val stage = when (notice.stage) {
        TaskNoticeStage.Preparing -> "准备任务"
        TaskNoticeStage.Reasoning -> "等待模型结果"
        TaskNoticeStage.Tooling -> "核对工具与权限"
        TaskNoticeStage.Executing -> "执行与回读核验"
        TaskNoticeStage.Downloading -> "正在下载并校验文件"
    }
    val verified = notice.verifiedCount.coerceAtLeast(0)
    val total = notice.totalCount?.takeIf { it > 0 && it >= verified } ?: 0
    return TaskNoticeContent(
        "Noema 任务进行中",
        if (verified == 0) stage else "$stage · 已核验 $verified 项",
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
