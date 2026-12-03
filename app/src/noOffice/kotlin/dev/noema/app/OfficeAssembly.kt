package dev.noema.app

import dev.noema.skills.ArtifactWriter

internal fun AppSkillRuntime.installOffice(artifacts: ArtifactWriter) = Unit

internal suspend fun verifyDeliveredFormat(mime: String, data: ByteArray): Boolean =
    !mime.startsWith("application/vnd.openxmlformats-officedocument.")

internal suspend fun officePreview(mime: String, data: ByteArray): ArtifactPreviewContent? = null

internal fun extractOfficeAttachment(mime: String, bytes: ByteArray): String? = null

internal const val ShowOfficeWelcome = false
