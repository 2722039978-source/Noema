package dev.noema.workspace

import dev.noema.skills.CardEnvelope
import dev.noema.skills.ChangeKind
import dev.noema.skills.DiffRepresentation
import dev.noema.skills.DiffStatus
import dev.noema.skills.LocationState
import dev.noema.skills.ManagedWorkspaceTextLimit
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
import dev.noema.skills.managedWorkspaceIsText
import dev.noema.skills.managedWorkspacePathParts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID

data class SearchableWorkspaceFile(val ref: WorkspaceFileRef, val displayName: String, val relativePath: String = displayName)
data class WorkspaceToolArtifact(
    val payload: SkillUiPayload.DeliverableFile,
    val receiptRef: String,
    val sourceRef: String,
)

/** The app supplies the scoped, re-opened artifact and actual staged base/proposed snapshot. */
interface WorkspaceToolOutput {
    val strings: WorkspaceStrings get() = WorkspaceStrings.Default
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
data class WorkspaceReadArguments(val workspaceId: String, val resourceId: String, val offset: Int = 0)

class WorkspaceReadTool(override val key: SkillKey, private val output: WorkspaceToolOutput) : SkillTool<WorkspaceReadArguments> {
    override val arguments = WorkspaceReadArguments.serializer()

    override suspend fun execute(
        arguments: WorkspaceReadArguments, context: ToolExecutionContext<*>,
    ): SkillResult = withWorkspace(context, key, output.strings) { workspace ->
        require(arguments.workspaceId.isNotBlank() && arguments.resourceId.isNotBlank() && arguments.offset >= 0)
        val ref = WorkspaceFileRef(arguments.workspaceId, arguments.resourceId)
        val entry = output.describe(context.scope, ref)?.takeIf { it.ref == ref }
            ?: return@withWorkspace failure(SkillFailureCode.Unavailable, message(WorkspaceMessage.FileInaccessible))
        val bytes = workspace.readBounded(ref)
        val readable = WorkspaceDiff.readText(bytes)
        val excerpt = readable?.let { text ->
            val start = arguments.offset
            require(start <= text.length && (start == text.length || !Character.isLowSurrogate(text[start])))
            val end = text.offsetByCodePoints(start, minOf(1_800, text.codePointCount(start, text.length)))
            if (text.isEmpty()) message(WorkspaceMessage.EmptyFile)
            else buildString {
                appendLine(text.substring(start, end))
                if (end < text.length) append(message(WorkspaceMessage.ContinueRead, end))
            }
        }
        val sources = listOf(WorkspaceContentSource(ref, bytes.digest().sha256))
        val artifact = output.recordArtifact(
            context, ref.workspaceId, entry.displayName, when {
                readable == null -> "application/octet-stream"
                entry.displayName.substringAfterLast('.').lowercase() in setOf("html", "htm") -> "text/html"
                else -> "text/plain"
            },
            bytes, sources,
        )
        artifact?.verifiedResult(bytes.digest(), context, excerpt ?: message(WorkspaceMessage.BinaryRead), sources)
            ?: failure(SkillFailureCode.VerificationFailed, message(WorkspaceMessage.FileReadbackFailed))
    }
}

@Serializable
data class WorkspaceListArguments(val workspaceId: String, val directoryId: String? = null, val offset: Int = 0)

class WorkspaceListTool(override val key: SkillKey, private val output: WorkspaceToolOutput) : SkillTool<WorkspaceListArguments> {
    override val arguments = WorkspaceListArguments.serializer()

    override suspend fun execute(
        arguments: WorkspaceListArguments, context: ToolExecutionContext<*>,
    ): SkillResult = withWorkspace(context, key, output.strings) { workspace ->
        if (context.scope !is SessionScope.Persistent) {
            return@withWorkspace failure(SkillFailureCode.Denied, message(WorkspaceMessage.TemporaryListDenied))
        }
        require(arguments.workspaceId.isNotBlank() && arguments.directoryId?.isBlank() != true && arguments.offset >= 0)
        val pending = ArrayDeque<Directory>()
        pending.add(Directory(arguments.directoryId, "", 0))
        val seen = mutableSetOf<String?>()
        val entries = mutableListOf<JsonObject>()
        var availableBytes = 7_400
        var truncated = false
        var nextOffset: Int? = null
        var index = 0
        listing@ while (pending.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val directory = pending.removeFirst()
            if (!seen.add(directory.id)) continue
            for (entry in workspace.list(arguments.workspaceId, directory.id)) {
                if (entry.resourceId.length > 1024) {
                    truncated = true
                    continue
                }
                val name = entry.name.replace('\r', ' ').replace('\n', ' ')
                val relativePath = entry.path ?: if (directory.path.isEmpty()) name else "${directory.path}/$name"
                if (entry.directory && directory.depth < 5) {
                    pending.add(Directory(entry.resourceId, relativePath, directory.depth + 1))
                } else if (entry.directory) truncated = true
                if (index++ < arguments.offset) continue
                val row = buildJsonObject {
                    put("resourceId", entry.resourceId)
                    put("path", relativePath)
                    put("directory", entry.directory)
                    entry.byteCount?.let { put("byteCount", it) }
                }
                availableBytes -= row.toString().encodeToByteArray().size + 1
                if (availableBytes < 0) {
                    nextOffset = index - 1
                    break@listing
                }
                entries.add(row)
            }
        }
        val facts = buildJsonObject {
            put("entries", JsonArray(entries))
            put("truncated", truncated || nextOffset != null)
            nextOffset?.let { put("nextOffset", it) }
        }.toString()
        val bytes = facts.encodeToByteArray()
        output.recordArtifact(context, arguments.workspaceId, message(WorkspaceMessage.ListingName), "application/json", bytes, emptyList())
            ?.verifiedResult(bytes.digest(), context, facts, emptyList())
            ?: failure(SkillFailureCode.VerificationFailed, message(WorkspaceMessage.ListingFailed))
    }

    private data class Directory(val id: String?, val path: String, val depth: Int)
}

@Serializable
data class WorkspaceWriteArguments(val workspaceId: String, val path: String, val content: String)

class WorkspaceWriteTool(override val key: SkillKey, private val output: WorkspaceToolOutput) : SkillTool<WorkspaceWriteArguments> {
    override val arguments = WorkspaceWriteArguments.serializer()

    override suspend fun execute(
        arguments: WorkspaceWriteArguments, context: ToolExecutionContext<*>,
    ): SkillResult = withWorkspace(context, key, output.strings) { workspace ->
        if (context.scope !is SessionScope.Persistent) {
            return@withWorkspace failure(SkillFailureCode.Denied, message(WorkspaceMessage.TemporaryWriteDenied))
        }
        require(arguments.workspaceId.isNotBlank() && managedWorkspacePathParts(arguments.path) != null)
        val bytes = arguments.content.encodeToByteArray(throwOnInvalidSequence = true)
        if (bytes.size > ManagedWorkspaceTextLimit) throw WorkspaceLimit()
        require(managedWorkspaceIsText(bytes))
        val receipt = workspace.writeText(arguments.workspaceId, arguments.path, bytes, context.callId)
            ?: return@withWorkspace failure(SkillFailureCode.VerificationFailed, message(WorkspaceMessage.WriteConflict))
        if (receipt.sha256 != bytes.digest().sha256 || receipt.opId.isBlank() || receipt.receiptRef.isBlank()) {
            return@withWorkspace SkillResult.Failure(SkillFailureCode.EffectUnknown,
                message(WorkspaceMessage.UnverifiedWrite), ToolEffectState.EffectUnknown)
        }
        val comparison = try {
            output.compareDraft(context.scope, ToolDraftRef(receipt.opId, receipt.sha256, receipt.opId)) as? WorkspaceComparison.Text
        } catch (_: IOException) {
            null
        }
        val summary = SkillUiPayload.CodeDiffSummary(
            arguments.workspaceId, receipt.opId, if (receipt.baseHash == null) ChangeKind.Create else ChangeKind.Replace,
            receipt.baseHash, receipt.sha256, comparison?.addedLines, comparison?.removedLines,
            if (comparison == null) DiffRepresentation.Binary else DiffRepresentation.Text, DiffStatus.AppliedVerified,
        )
        success(context, summary, receipt.receiptRef, "workspace-write:${receipt.receiptRef}",
            message(WorkspaceMessage.WriteVerified, arguments.path, bytes.size), emptyList(),
            historySummary = message(WorkspaceMessage.WriteSummary, arguments.path.take(108).trimEnd { it.isHighSurrogate() }))
    }
}

@Serializable
data class WorkspaceSearchArguments(val workspaceId: String, val query: String, val ignoreCase: Boolean = false,
    val regex: Boolean = false, val glob: String? = null, val fileOffset: Int = 0, val lineOffset: Int = 0)

class WorkspaceSearchTool(override val key: SkillKey, private val output: WorkspaceToolOutput) : SkillTool<WorkspaceSearchArguments> {
    override val arguments = WorkspaceSearchArguments.serializer()

    override suspend fun execute(
        arguments: WorkspaceSearchArguments, context: ToolExecutionContext<*>,
    ): SkillResult = withWorkspace(context, key, output.strings) { workspace ->
        require(arguments.workspaceId.isNotBlank() && arguments.query.isNotBlank() && arguments.query.length <= 160)
        val maxFiles = 64
        require(arguments.fileOffset in 0..100_000 && arguments.lineOffset in 0..WorkspaceDiff.MaxTextBytes)
        val maxMatches = 20
        val regex = if (arguments.regex) safeSearchPattern(arguments.query, arguments.ignoreCase) else null
        val glob = arguments.glob
        require(glob == null || glob.length in 1..160)
        val patternBudget = PatternBudget()
        var nextFile: Int? = null
        var nextLine = 0
        val discovered = output.searchFiles(context.scope, arguments.workspaceId, arguments.fileOffset + maxFiles + 1)
        require(discovered.all { it.ref.workspaceId == arguments.workspaceId })
        val checkedSources = mutableListOf<WorkspaceContentSource>()
        var textFiles = 0
        val matches = mutableListOf<String>()
        var skipped = 0
        val candidates = discovered.distinctBy { it.ref }.drop(arguments.fileOffset)
        fileLoop@ for ((indexInPage, file) in candidates.take(maxFiles).withIndex()) {
            val fileIndex = indexInPage + arguments.fileOffset
            if (glob != null && !workspaceGlob(glob, if ('/' in glob) file.relativePath else file.displayName)) continue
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
                if (indexInPage == 0 && lineNo < arguments.lineOffset) continue
                if (matches.size >= maxMatches) {
                    nextFile = fileIndex
                    nextLine = lineNo
                    break@fileLoop
                }
                val index = if (regex == null) line.indexOf(arguments.query, ignoreCase = arguments.ignoreCase)
                    else regex.find(patternBudget.limit(line))?.range?.first ?: -1
                if (index >= 0) {
                    val start = maxOf(0, index - 40)
                    val end = minOf(line.length, index + arguments.query.length + 40)
                    matches += "$name:${lineNo + 1}  ${line.substring(start, end)}"
                }
            }
        }
        if (nextFile == null && candidates.size > maxFiles) nextFile = arguments.fileOffset + maxFiles
        val cursor = nextFile?.let { message(WorkspaceMessage.ContinueSearch, it, nextLine) + "\n" }.orEmpty()
        val stats = message(WorkspaceMessage.SearchStats, textFiles, matches.size) +
            if (skipped > 0) " " + message(WorkspaceMessage.SearchSkipped, skipped) else ""
        val receiptText = buildString {
            appendLine(stats)
            append(cursor)
            matches.forEach { appendLine(it) }
        }
        val bytes = receiptText.encodeToByteArray()
        val artifact = output.recordArtifact(
            context, arguments.workspaceId, message(WorkspaceMessage.SearchName), "text/plain", bytes, checkedSources.toList(),
        )
        artifact?.verifiedResult(bytes.digest(), context, cursor + receiptText.prefix(1200), checkedSources.toList())
            ?: failure(SkillFailureCode.VerificationFailed, message(WorkspaceMessage.SearchFailed))
    }
}

@Serializable
data class WorkspaceDraftArguments(val workspaceId: String, val resourceId: String, val content: String)

class WorkspaceDraftTool(override val key: SkillKey, private val output: WorkspaceToolOutput) : SkillTool<WorkspaceDraftArguments> {
    override val arguments = WorkspaceDraftArguments.serializer()

    override suspend fun execute(
        arguments: WorkspaceDraftArguments, context: ToolExecutionContext<*>,
    ): SkillResult = withWorkspace(context, key, output.strings) { workspace ->
        require(arguments.workspaceId.isNotBlank() && arguments.resourceId.isNotBlank())
        val bytes = arguments.content.encodeToByteArray()
        if (bytes.size > WorkspaceDiff.MaxTextBytes) throw WorkspaceLimit()
        val target = WorkspaceFileRef(arguments.workspaceId, arguments.resourceId)
        val draft = bytes.inputStream().use { workspace.stage(UUID.randomUUID().toString(), target, it) }
        val comparison = output.compareDraft(context.scope, draft)
            ?: return@withWorkspace failure(SkillFailureCode.VerificationFailed, message(WorkspaceMessage.DraftFailed))
        val proposed = comparison.after
        if (draft.opId.isBlank() || draft.previewRef.isBlank() || proposed == null ||
            proposed.sha256 != draft.sha256 || proposed != bytes.digest()
        ) {
            return@withWorkspace failure(SkillFailureCode.VerificationFailed, message(WorkspaceMessage.DraftFailed))
        }
        val base = comparison.before
        val text = comparison as? WorkspaceComparison.Text
        val summary = SkillUiPayload.CodeDiffSummary(
            target.workspaceId, draft.opId, if (base == null) ChangeKind.Create else ChangeKind.Replace,
            base?.sha256, proposed.sha256, text?.addedLines, text?.removedLines,
            if (text == null) DiffRepresentation.Binary else DiffRepresentation.Text, DiffStatus.Draft,
        )
        success(context, summary, draft.previewRef, draft.previewRef, message(WorkspaceMessage.DraftStaged),
            listOf(WorkspaceContentSource(target, base?.sha256)))
    }
}

private suspend fun withWorkspace(
    context: ToolExecutionContext<*>,
    key: SkillKey,
    strings: WorkspaceStrings,
    operation: suspend WorkspaceStrings.(ToolWorkspaceAccess<*>) -> SkillResult,
): SkillResult {
    if (context.key != key) return failure(SkillFailureCode.Denied, strings.message(WorkspaceMessage.StaleSkill))
    val workspace = context.workspace ?: return failure(SkillFailureCode.Unavailable, strings.message(WorkspaceMessage.WorkspaceMissing))
    return try {
        withContext(Dispatchers.Default) { strings.operation(workspace) }
    } catch (_: SecurityException) {
        failure(SkillFailureCode.Denied, strings.message(WorkspaceMessage.AccessDenied))
    } catch (_: WorkspaceLimit) {
        failure(SkillFailureCode.LimitExceeded, strings.message(WorkspaceMessage.LimitExceeded))
    } catch (_: IOException) {
        failure(SkillFailureCode.Unavailable, strings.message(WorkspaceMessage.FileUnreadable))
    } catch (_: IllegalArgumentException) {
        failure(SkillFailureCode.InvalidArguments, strings.message(WorkspaceMessage.InvalidArguments))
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
    historySummary: String? = null,
): SkillResult.Success {
    val turn = context.scope.turn
    val envelope = CardEnvelope(
        1, 0, payload.kind, "${context.callId}:workspace", 0, turn.turnId, turn.runId,
        context.callId, context.key.skillId, payload,
    )
    return SkillResult.Success(ModelResult(facts, listOf(sourceRef), sources, historySummary = historySummary), listOf(envelope), receiptRef)
}

private fun failure(code: SkillFailureCode, message: String) =
    SkillResult.Failure(code, message, ToolEffectState.NotDispatched)

private class WorkspaceLimit : RuntimeException()

private suspend fun ToolWorkspaceAccess<*>.readBounded(ref: WorkspaceFileRef): ByteArray =
    withContext(Dispatchers.IO) { read(ref).use { it.readBounded() } }

private suspend fun InputStream.readBounded(maxBytes: Int = WorkspaceDiff.MaxTextBytes): ByteArray {
    val buffer = ByteArray(8192)
    val sink = ByteArrayOutputStream()
    while (true) {
        currentCoroutineContext().ensureActive()
        val count = read(buffer)
        if (count < 0) break
        if (count == 0) throw IOException("Input stream made no progress")
        if (sink.size() + count > maxBytes) throw WorkspaceLimit()
        sink.write(buffer, 0, count)
    }
    return sink.toByteArray()
}

private fun String.prefix(maxCodePoints: Int): String =
    if (codePointCount(0, length) <= maxCodePoints) this else substring(0, offsetByCodePoints(0, maxCodePoints))

@Serializable
data class WorkspaceEditArguments(
    val workspaceId: String, val resourceId: String, val new_text: String,
    val old_text: String? = null, val startLine: Int? = null, val endLine: Int? = null,
)

private const val EditBytes = 4 * 1024 * 1024

internal fun applyWorkspaceEdit(original: String, args: WorkspaceEditArguments): String {
    val old = args.old_text
    if (old != null) {
        require(old.isNotEmpty() && args.startLine == null && args.endLine == null)
        val start = original.indexOf(old)
        require(start >= 0 && original.indexOf(old, start + 1) == -1) { "Expected one exact match" }
        return original.replaceRange(start, start + old.length, args.new_text)
    }
    val first = requireNotNull(args.startLine)
    val last = requireNotNull(args.endLine)
    require(first in 1..last)
    var line = 1
    var at = 0
    var begin = -1
    val breaks = charArrayOf('\r', '\n')
    while (at < original.length) {
        if (line == first) begin = at
        val end = original.indexOfAny(breaks, at).let { if (it == -1) original.length else it }
        if (line == last) return original.replaceRange(begin, end, args.new_text)
        at = end + if (original.getOrNull(end) == '\r' && original.getOrNull(end + 1) == '\n') 2 else 1
        line++
    }
    throw IllegalArgumentException("Line range outside file")
}

class WorkspaceEditTool(override val key: SkillKey, private val output: WorkspaceToolOutput) : SkillTool<WorkspaceEditArguments> {
    override val arguments = WorkspaceEditArguments.serializer()

    override suspend fun execute(arguments: WorkspaceEditArguments, context: ToolExecutionContext<*>): SkillResult =
        withWorkspace(context, key, output.strings) { workspace ->
            require(context.scope is SessionScope.Persistent)
            val target = WorkspaceFileRef(arguments.workspaceId, arguments.resourceId)
            val original = withContext(Dispatchers.IO) { workspace.read(target).use { it.readBounded(EditBytes) } }
            val text = requireNotNull(WorkspaceDiff.readText(original)) { "Unsupported text encoding" }
            val patched = applyWorkspaceEdit(text, arguments)
            val edited = when {
                original.size >= 2 && original[0] == 0xff.toByte() && original[1] == 0xfe.toByte() ->
                    original.copyOfRange(0, 2) + patched.toByteArray(Charsets.UTF_16LE)
                original.size >= 2 && original[0] == 0xfe.toByte() && original[1] == 0xff.toByte() ->
                    original.copyOfRange(0, 2) + patched.toByteArray(Charsets.UTF_16BE)
                original.take(3) == listOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()) ->
                    original.copyOfRange(0, 3) + patched.encodeToByteArray(throwOnInvalidSequence = true)
                else -> patched.encodeToByteArray(throwOnInvalidSequence = true)
            }
            if (edited.size > EditBytes) throw WorkspaceLimit()
            val before = original.digest()
            val after = edited.digest()
            val draft = edited.inputStream().use {
                workspace.stageIfUnchanged(UUID.randomUUID().toString(), target, it, before.sha256)
            } ?: return@withWorkspace failure(SkillFailureCode.VerificationFailed, message(WorkspaceMessage.FileChanged))
            val comparison = output.compareDraft(context.scope, draft)
            if (draft.sha256 != after.sha256 || comparison?.before != before || comparison.after != after) {
                return@withWorkspace failure(SkillFailureCode.VerificationFailed, message(WorkspaceMessage.EditedDraftUnverified))
            }
            val diff = comparison as? WorkspaceComparison.Text
            val card = SkillUiPayload.CodeDiffSummary(target.workspaceId, draft.opId, ChangeKind.Replace,
                before.sha256, after.sha256, diff?.addedLines, diff?.removedLines,
                if (diff == null) DiffRepresentation.Binary else DiffRepresentation.Text, DiffStatus.Draft)
            success(context, card, draft.opId, draft.previewRef, message(WorkspaceMessage.EditsStaged), listOf(WorkspaceContentSource(target, before.sha256)))
        }
}

@Serializable
data class WorkspacePathArgs(val workspaceId: String, val path: String, val expectedSha256: String? = null, val destination: String? = null, val expectedRevision: String? = null)

class WorkspacePathTool(override val key: SkillKey, private val strings: WorkspaceStrings = WorkspaceStrings.Default) : SkillTool<WorkspacePathArgs> {
    override val arguments = WorkspacePathArgs.serializer()
    override suspend fun execute(arguments: WorkspacePathArgs, context: ToolExecutionContext<*>): SkillResult = withWorkspace(context, key, strings) { access ->
        val operation = key.skillId.removePrefix("workspace.")
        val changes = access.changeManagedPath(arguments.workspaceId, arguments.path, operation, arguments.destination,
            arguments.expectedSha256, context.callId, arguments.expectedRevision) ?: return@withWorkspace failure(SkillFailureCode.VerificationFailed,
            message(WorkspaceMessage.PathConflict))
        val cards = changes.map { change ->
            val kind = if (change.after == null) ChangeKind.Delete else ChangeKind.Create
            val card = SkillUiPayload.CodeDiffSummary(arguments.workspaceId, change.opId, kind, change.before, change.after,
                null, null, DiffRepresentation.Binary, DiffStatus.AppliedVerified)
            CardEnvelope(1, 0, card.kind, change.opId, 0, context.scope.turn.turnId, context.scope.turn.runId,
                context.callId, key.skillId, card)
        }
        SkillResult.Success(ModelResult(message(WorkspaceMessage.PathsVerified, changes.joinToString { it.path }), listOf("workspace-operation:${changes.first().opId}")),
            cards, changes.first().opId)
    }
}

@Serializable data class WorkspaceStatArgs(val workspaceId: String, val resourceId: String)

class WorkspaceStatTool(override val key: SkillKey, private val output: WorkspaceToolOutput) : SkillTool<WorkspaceStatArgs> {
    override val arguments = WorkspaceStatArgs.serializer()
    override suspend fun execute(arguments: WorkspaceStatArgs, context: ToolExecutionContext<*>): SkillResult = withWorkspace(context, key, output.strings) { access ->
        val ref = WorkspaceFileRef(arguments.workspaceId, arguments.resourceId)
        val file = output.describe(context.scope, ref) ?: return@withWorkspace failure(SkillFailureCode.Unavailable, message(WorkspaceMessage.FileUnavailable))
        val version = access.managedRevision(ref)
        val digest = withContext(Dispatchers.IO) {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            var count = 0L
            access.read(ref).use { stream ->
                val buffer = ByteArray(8192)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = stream.read(buffer)
                    if (n < 0) break
                    if (n == 0) throw IOException("No progress")
                    count += n
                    md.update(buffer, 0, n)
                }
            }
            FileDigest(count, md.digest().joinToString("") { "%02x".format(it) })
        }
        if (version != access.managedRevision(ref)) return@withWorkspace failure(SkillFailureCode.VerificationFailed, message(WorkspaceMessage.VersionChanged))
        val facts = buildJsonObject {
            version?.let { put("revision", it) }
            put("name", file.displayName); put("resourceId", ref.resourceId); put("bytes", digest.byteCount); put("sha256", digest.sha256)
        }.toString()
        val bytes = facts.encodeToByteArray()
        val sources = listOf(WorkspaceContentSource(ref, digest.sha256))
        output.recordArtifact(context, ref.workspaceId, message(WorkspaceMessage.PropertiesName), "application/json", bytes, sources)
            ?.verifiedResult(bytes.digest(), context, facts, sources) ?: failure(SkillFailureCode.VerificationFailed, message(WorkspaceMessage.PropertiesUnverified))
    }
}

private class PatternBudget {
    private var remaining = 2_000_000
    fun limit(text: String): CharSequence = object : CharSequence by text {
        override fun get(index: Int): Char {
            if (--remaining < 0) throw WorkspaceLimit()
            return text[index]
        }
    }
}

internal fun safeSearchPattern(pattern: String, ignoreCase: Boolean): Regex {
    require(pattern.isNotEmpty() && dev.noema.skills.acceptsFlatPattern(pattern, 160))
    return Regex(pattern, if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet())
}

// A wildcard consumes zero or more characters. Matching is iterative and bounded by the pattern and path lengths.
internal fun workspaceGlob(glob: String, path: String): Boolean {
    var cursor = 0
    var token = 0
    var star = -1
    var retry = 0
    while (cursor < path.length) {
        when {
            token < glob.length && glob[token] == '*' -> { star = token++; retry = cursor }
            token < glob.length && (glob[token] == '?' || glob[token] == path[cursor]) -> { cursor++; token++ }
            star >= 0 -> { token = star + 1; cursor = ++retry }
            else -> return false
        }
    }
    return glob.drop(token).all { it == '*' }
}
