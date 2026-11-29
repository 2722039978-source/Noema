package dev.noema.workspace

import dev.noema.skills.CardEnvelope
import dev.noema.skills.ChangeKind
import dev.noema.skills.DiffRepresentation
import dev.noema.skills.DiffStatus
import dev.noema.skills.LocationState
import dev.noema.skills.ModelResult
import dev.noema.skills.SessionScope
import dev.noema.skills.SkillFailureCode
import dev.noema.skills.SkillKey
import dev.noema.skills.SkillResult
import dev.noema.skills.SkillTool
import dev.noema.skills.SkillUiPayload
import dev.noema.skills.ToolDraftRef
import dev.noema.skills.ToolEffectState
import dev.noema.skills.ToolExecutionContext
import dev.noema.skills.ToolWorkspaceAccess
import dev.noema.skills.Verification
import dev.noema.skills.WorkspaceFileRef
import dev.noema.skills.WorkspaceContentSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID

data class SearchableWorkspaceFile(val ref: WorkspaceFileRef, val displayName: String)
data class WorkspaceToolArtifact(
    val payload: SkillUiPayload.DeliverableFile,
    val receiptRef: String,
    val sourceRef: String,
)

/** The app supplies the scoped, re-opened artifact and actual staged base/proposed snapshot. */
interface WorkspaceToolOutput {
    suspend fun describe(scope: SessionScope, ref: WorkspaceFileRef): SearchableWorkspaceFile?
    suspend fun searchFiles(scope: SessionScope, workspaceId: String, limit: Int): List<SearchableWorkspaceFile>
    suspend fun recordArtifact(
        context: ToolExecutionContext<*>,
        workspaceId: String,
        displayName: String,
        mime: String,
        bytes: ByteArray,
        sources: List<WorkspaceContentSource>,
    ): WorkspaceToolArtifact?
    suspend fun compareDraft(scope: SessionScope, draft: ToolDraftRef): WorkspaceComparison?
}

@Serializable
data class WorkspaceReadArguments(val workspaceId: String, val resourceId: String)

class WorkspaceReadTool(override val key: SkillKey, private val output: WorkspaceToolOutput) : SkillTool<WorkspaceReadArguments> {
    override val arguments = WorkspaceReadArguments.serializer()

    override suspend fun execute(
        arguments: WorkspaceReadArguments, context: ToolExecutionContext<*>,
    ): SkillResult = withWorkspace(context, key) { workspace ->
        require(arguments.workspaceId.isNotBlank() && arguments.resourceId.isNotBlank())
        val ref = WorkspaceFileRef(arguments.workspaceId, arguments.resourceId)
        val entry = output.describe(context.scope, ref)?.takeIf { it.ref == ref }
            ?: return@withWorkspace failure(SkillFailureCode.Unavailable, "此文件不可访问")
        val bytes = workspace.readBounded(ref)
        val readable = WorkspaceDiff.readText(bytes)
        val sources = listOf(WorkspaceContentSource(ref, bytes.digest().sha256))
        val artifact = output.recordArtifact(
            context, ref.workspaceId, entry.displayName, if (readable == null) "application/octet-stream" else "text/plain",
            bytes, sources,
        )
        artifact?.verifiedResult(bytes.digest(), context, readable?.let {
            it.takeIf(String::isNotEmpty)?.prefix(1000) ?: "文件为空"
        } ?: "已读取二进制文件", sources)
            ?: failure(SkillFailureCode.VerificationFailed, "文件产物回读校验失败")
    }
}

@Serializable
data class WorkspaceSearchArguments(val workspaceId: String, val query: String, val ignoreCase: Boolean = false)

class WorkspaceSearchTool(override val key: SkillKey, private val output: WorkspaceToolOutput) : SkillTool<WorkspaceSearchArguments> {
    override val arguments = WorkspaceSearchArguments.serializer()

    override suspend fun execute(
        arguments: WorkspaceSearchArguments, context: ToolExecutionContext<*>,
    ): SkillResult = withWorkspace(context, key) { workspace ->
        require(arguments.workspaceId.isNotBlank() && arguments.query.isNotBlank() && arguments.query.length <= 160)
        val maxFiles = 64
        val maxMatches = 200
        val discovered = output.searchFiles(context.scope, arguments.workspaceId, maxFiles + 1)
        require(discovered.all { it.ref.workspaceId == arguments.workspaceId })
        val checkedSources = mutableListOf<WorkspaceContentSource>()
        var textFiles = 0
        val matches = mutableListOf<String>()
        var skipped = 0
        for (file in discovered.distinctBy { it.ref }.take(maxFiles)) {
            if (matches.size >= maxMatches) break
            currentCoroutineContext().ensureActive()
            val content = try {
                workspace.readBounded(file.ref)
            } catch (_: WorkspaceLimit) {
                null
            }
            checkedSources += WorkspaceContentSource(file.ref, content?.digest()?.sha256)
            val text = content?.let(WorkspaceDiff::readText)
            if (text == null) {
                skipped++
                continue
            }
            textFiles++
            val name = file.displayName.replace('\r', ' ').replace('\n', ' ').prefix(160)
            for ((lineNo, line) in text.lineSequence().withIndex()) {
                if (matches.size >= maxMatches) break
                val index = line.indexOf(arguments.query, ignoreCase = arguments.ignoreCase)
                if (index >= 0) {
                    val start = maxOf(0, index - 40)
                    val end = minOf(line.length, index + arguments.query.length + 40)
                    matches += "$name:${lineNo + 1}  ${line.substring(start, end)}"
                }
            }
        }
        val limited = discovered.size > maxFiles || matches.size >= maxMatches
        val stats = "搜索了 $textFiles 个文本文件，${matches.size} 条匹配。" +
            if (skipped > 0) " 有 $skipped 个文件无法按文本预览。" else ""
        val receiptText = buildString {
            appendLine(stats)
            if (limited) appendLine("已达到本次搜索范围或匹配上限。")
            matches.forEach { appendLine(it) }
        }
        val bytes = receiptText.encodeToByteArray()
        val artifact = output.recordArtifact(
            context, arguments.workspaceId, "工作区搜索.txt", "text/plain", bytes, checkedSources.toList(),
        )
        artifact?.verifiedResult(bytes.digest(), context, receiptText.prefix(1000), checkedSources.toList())
            ?: failure(SkillFailureCode.VerificationFailed, "搜索清单回读校验失败")
    }
}

@Serializable
data class WorkspaceDraftArguments(val workspaceId: String, val resourceId: String, val content: String)

class WorkspaceDraftTool(override val key: SkillKey, private val output: WorkspaceToolOutput) : SkillTool<WorkspaceDraftArguments> {
    override val arguments = WorkspaceDraftArguments.serializer()

    override suspend fun execute(
        arguments: WorkspaceDraftArguments, context: ToolExecutionContext<*>,
    ): SkillResult = withWorkspace(context, key) { workspace ->
        require(arguments.workspaceId.isNotBlank() && arguments.resourceId.isNotBlank())
        val bytes = arguments.content.encodeToByteArray()
        if (bytes.size > WorkspaceDiff.MaxTextBytes) throw WorkspaceLimit()
        val target = WorkspaceFileRef(arguments.workspaceId, arguments.resourceId)
        val draft = bytes.inputStream().use { workspace.stage(UUID.randomUUID().toString(), target, it) }
        val comparison = output.compareDraft(context.scope, draft)
            ?: return@withWorkspace failure(SkillFailureCode.VerificationFailed, "草稿回读校验失败")
        val proposed = comparison.after
        if (draft.opId.isBlank() || draft.previewRef.isBlank() || proposed == null ||
            proposed.sha256 != draft.sha256 || proposed != bytes.digest()
        ) {
            return@withWorkspace failure(SkillFailureCode.VerificationFailed, "草稿回读校验失败")
        }
        val base = comparison.before
        val text = comparison as? WorkspaceComparison.Text
        val summary = SkillUiPayload.CodeDiffSummary(
            target.workspaceId, draft.opId, if (base == null) ChangeKind.Create else ChangeKind.Replace,
            base?.sha256, proposed.sha256, text?.addedLines, text?.removedLines,
            if (text == null) DiffRepresentation.Binary else DiffRepresentation.Text, DiffStatus.Draft,
        )
        success(context, summary, draft.previewRef, draft.previewRef, "已暂存草稿，待本机确认发布。",
            listOf(WorkspaceContentSource(target, base?.sha256)))
    }
}

private suspend fun withWorkspace(
    context: ToolExecutionContext<*>,
    key: SkillKey,
    operation: suspend (ToolWorkspaceAccess<*>) -> SkillResult,
): SkillResult {
    if (context.key != key) return failure(SkillFailureCode.Denied, "技能修订已失效")
    val workspace = context.workspace ?: return failure(SkillFailureCode.Unavailable, "当前会话未选择工作区")
    return try {
        withContext(Dispatchers.Default) { operation(workspace) }
    } catch (_: SecurityException) {
        failure(SkillFailureCode.Denied, "没有此工作区资源的访问权限")
    } catch (_: WorkspaceLimit) {
        failure(SkillFailureCode.LimitExceeded, "文件超过本次操作的读取或草稿上限")
    } catch (_: IOException) {
        failure(SkillFailureCode.Unavailable, "工作区文件暂时不可读取")
    } catch (_: IllegalArgumentException) {
        failure(SkillFailureCode.InvalidArguments, "工作区参数无效")
    }
}

private fun WorkspaceToolArtifact.verifiedResult(
    digest: FileDigest,
    context: ToolExecutionContext<*>,
    facts: String,
    sources: List<WorkspaceContentSource>,
): SkillResult? {
    if (payload.verification != Verification.Verified || payload.sha256 != digest.sha256 ||
        payload.byteCount != digest.byteCount || receiptRef.isBlank() || sourceRef.isBlank() ||
        (context.scope is SessionScope.Ephemeral && payload.locationState != LocationState.Memory)
    ) return null
    return success(context, payload, receiptRef, sourceRef, facts, sources)
}

private fun success(
    context: ToolExecutionContext<*>,
    payload: SkillUiPayload,
    receiptRef: String,
    sourceRef: String,
    facts: String,
    sources: List<WorkspaceContentSource>,
): SkillResult.Success {
    val turn = context.scope.turn
    val envelope = CardEnvelope(
        1, 0, payload.kind, "${context.callId}:workspace", 0, turn.turnId, turn.runId,
        context.callId, context.key.skillId, payload,
    )
    return SkillResult.Success(ModelResult(facts, listOf(sourceRef), sources), listOf(envelope), receiptRef)
}

private fun failure(code: SkillFailureCode, message: String) =
    SkillResult.Failure(code, message, ToolEffectState.NotDispatched)

private class WorkspaceLimit : RuntimeException()

private suspend fun ToolWorkspaceAccess<*>.readBounded(ref: WorkspaceFileRef): ByteArray =
    withContext(Dispatchers.IO) { read(ref).use { it.readBounded() } }

private suspend fun InputStream.readBounded(): ByteArray {
    val buffer = ByteArray(8192)
    val sink = ByteArrayOutputStream()
    while (true) {
        currentCoroutineContext().ensureActive()
        val count = read(buffer)
        if (count < 0) break
        if (count == 0) throw IOException("Input stream made no progress")
        if (sink.size() + count > WorkspaceDiff.MaxTextBytes) throw WorkspaceLimit()
        sink.write(buffer, 0, count)
    }
    return sink.toByteArray()
}

private fun String.prefix(maxCodePoints: Int): String =
    if (codePointCount(0, length) <= maxCodePoints) this else substring(0, offsetByCodePoints(0, maxCodePoints))
