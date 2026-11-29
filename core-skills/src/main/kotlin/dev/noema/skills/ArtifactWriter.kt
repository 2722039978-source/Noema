package dev.noema.skills

/** Persist or retain a bounded artifact in the calling session, then verify the delivered bytes. */
fun interface ArtifactWriter {
    suspend fun write(
        context: ToolExecutionContext<*>, name: String, mime: String, previewKind: PreviewKind, bytes: ByteArray,
    ): SkillUiPayload.DeliverableFile
}
