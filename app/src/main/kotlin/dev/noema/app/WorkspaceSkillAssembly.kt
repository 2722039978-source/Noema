package dev.noema.app

import dev.noema.skills.PayloadKind
import dev.noema.skills.PreviewKind
import dev.noema.skills.SessionScope
import dev.noema.skills.SkillEffect
import dev.noema.skills.ToolDraftRef
import dev.noema.skills.WorkspaceFileRef
import dev.noema.skills.WorkspaceContentSource
import dev.noema.skills.ToolExecutionContext
import dev.noema.skills.managedWorkspacePathParts
import dev.noema.storage.AndroidWorkspaceStore
import dev.noema.storage.PersistentArtifactRepository
import dev.noema.storage.WorkspaceArtifactParents
import dev.noema.storage.fileCard
import dev.noema.workspace.SearchableWorkspaceFile
import dev.noema.workspace.WorkspaceMessage
import dev.noema.workspace.WorkspaceStrings
import dev.noema.workspace.WorkspaceDiff
import dev.noema.workspace.WorkspacePathTool
import dev.noema.workspace.WorkspaceStatTool
import dev.noema.workspace.WorkspaceEditTool
import dev.noema.workspace.WorkspaceDraftTool
import dev.noema.workspace.WorkspaceListTool
import dev.noema.workspace.WorkspaceReadTool
import dev.noema.workspace.WorkspaceSearchTool
import dev.noema.workspace.WorkspaceWriteTool
import dev.noema.workspace.WorkspaceToolArtifact
import dev.noema.workspace.WorkspaceToolOutput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

internal fun AppSkillRuntime.installWorkspace(store: AndroidWorkspaceStore, artifacts: PersistentArtifactRepository) =
    installWorkspace(WorkspaceSkillOutput(store, artifacts, WorkspaceStrings { key, args ->
        requireNotNull(resources).getString(key.label, *args)
    }))

internal fun AppSkillRuntime.installWorkspace(output: WorkspaceToolOutput) {
    // Older pending approvals bind to this prefix. Only the displayed label follows the app language.
    val boundPrefix = WorkspaceStrings.Default.message(WorkspaceMessage.WorkspaceTarget, "")
    val target = AppToolPolicy("WorkspaceRead", { args, roots, _ ->
        args.string("workspaceId")?.takeIf(roots::contains)?.let { root ->
            val member = args.string("resourceId") ?: args.string("directoryId") ?: args.string("path")
            boundPrefix + root + (member?.let { " · $it" } ?: "")
        }
    }, approvalTarget = { output.strings.message(WorkspaceMessage.WorkspaceTarget, it.removePrefix(boundPrefix)) })
    val writeTarget = target.copy(action = "ManagedWorkspaceWrite", verifyTarget = { args, roots, scope ->
        if (scope !is SessionScope.Persistent || args.string("path")?.let(::managedWorkspacePathParts) == null) null
        else target.verifyTarget(args, roots, scope)
    })
    install("workspace", listOf(
        packSkill("workspace", "workspace.list", "列出工作区文件", "列出目录、相对路径及文件大小", setOf("文件树", "目录", "list"),
            SkillEffect.Read, setOf(PayloadKind.DeliverableFile), listSchema,
            "先列出实际目录和稳定 resourceId，读取时使用文件的 resourceId。出现 nextOffset 时传入 offset 翻页。" +
                "也可传入目录条目的 resourceId 作为 directoryId 查看其下级。", target) {
            WorkspaceListTool(it, output)
        },
        packSkill("workspace", "workspace.read", "读取工作区文件", "打开当前选定工作区中的文件", setOf("文件", "工作区", "read"),
            SkillEffect.Read, setOf(PayloadKind.DeliverableFile), readSchema,
            "根据已确认的文件标识读取。较长的文件使用返回的 offset 继续读取。用当前会话授权核对正文的出站规则。", target) {
            WorkspaceReadTool(it, output)
        },
        packSkill("workspace", "workspace.search", "搜索工作区", "查找当前选定工作区的文本匹配", setOf("搜", "工作区", "search"),
            SkillEffect.Read, setOf(PayloadKind.DeliverableFile), searchSchema, "可指定 regex、glob 和 fileOffset/lineOffset。glob 支持 * 和 ?。", target) {
            WorkspaceSearchTool(it, output)
        },
        packSkill("workspace", "workspace.draft", "暂存文件草稿", "生成工作区文件的变更草稿与差异", setOf("改", "草稿", "diff"),
            SkillEffect.PrivateDraft, setOf(PayloadKind.CodeDiffSummary), draftSchema,
            "把完整候选正文暂存在私有草稿。原件发布需本机确认。", target.copy(action = "PrivateDraft")) {
            WorkspaceDraftTool(it, output)
        },
        packSkill("workspace", "workspace.stat", "查看工作区文件属性", "核验文件大小、名称和当前 SHA-256",
            setOf("文件", "哈希", "stat"), SkillEffect.Read, setOf(PayloadKind.DeliverableFile), statSchema,
            "使用 workspace.list 返回的 resourceId。", target) { WorkspaceStatTool(it, output) },
        packSkill("workspace", "workspace.edit", "精准修改工作区文件", "按唯一原文或行号区间生成可核验的草稿",
            setOf("修改", "编辑", "替换", "edit"), SkillEffect.PrivateDraft, setOf(PayloadKind.CodeDiffSummary), editSchema,
            "用 old_text 唯一匹配原文，或用从 1 开始的 startLine 和 endLine 指定闭区间。new_text 为替换正文，行模式保留末行换行。",
            target.copy(action = "PrivateDraft")) { WorkspaceEditTool(it, output) },
        packSkill("workspace", "workspace.write", "写入自管工作区", "在会话绑定的自管工作区创建或更新文本文件", setOf("写", "代码", "网页", "write"),
            SkillEffect.Publish, setOf(PayloadKind.CodeDiffSummary), writeSchema,
            "提供相对路径和完整 UTF-8 文件内容，每个文件最多 128 KiB。先核对现有路径和文件内容。适用于文本、代码、HTML、JSON、Markdown。" +
                "系统目录只能走草稿流程。只有已核验的写入回执才能作为完成依据。", writeTarget) {
            WorkspaceWriteTool(it, output)
        },
    ) + listOf("delete" to "删除", "rename" to "重命名", "mkdir" to "创建目录").map { (op, label) ->
        val required = when (op) {
            "delete" -> ""","expectedSha256","expectedRevision""""
            "rename" -> ""","expectedSha256","expectedRevision","destination""""
            else -> ""
        }
        val schema = Json.parseToJsonElement("""{"type":"object","additionalProperties":false,"properties":{
            "workspaceId":{"type":"string","maxLength":120},"path":{"type":"string","minLength":1,"maxLength":240},
            "destination":{"type":"string","maxLength":240},"expectedRevision":{"type":"string","minLength":64,"maxLength":64},"expectedSha256":{"type":"string","minLength":64,"maxLength":64}},
            "required":["workspaceId","path"$required]}""").jsonObject
        val policy = writeTarget.copy(action = "ManagedWorkspacePath", confirm = true, verifyTarget = { args, roots, scope ->
            writeTarget.verifyTarget(args, roots, scope)?.let { base ->
                if (op == "rename") args.string("destination")?.takeIf { managedWorkspacePathParts(it) != null }?.let { "$base → $it" }
                else base
            }
        })
        packSkill("workspace", "workspace.$op", "工作区$label", "经本机审批后在绑定的自管工作区$label",
            setOf("文件", label, op), if (op == "delete") SkillEffect.Delete else SkillEffect.Publish,
            setOf(PayloadKind.CodeDiffSummary), schema,
            "使用相对路径。删除和重命名先用 workspace.stat 读取 expectedSha256 和 expectedRevision。已存在目标不可覆盖。", policy) { WorkspacePathTool(it, output.strings) }
    })
}

private class WorkspaceSkillOutput(
    private val workspaces: AndroidWorkspaceStore, private val artifacts: PersistentArtifactRepository,
    override val strings: WorkspaceStrings,
) : WorkspaceToolOutput {
    override suspend fun describe(scope: SessionScope, ref: WorkspaceFileRef): SearchableWorkspaceFile? {
        val owner = scope as? SessionScope.Persistent ?: return null
        val file = workspaces.describeFile(owner, ref) ?: return null
        return SearchableWorkspaceFile(ref, file.name)
    }

    override suspend fun searchFiles(scope: SessionScope, workspaceId: String, limit: Int): List<SearchableWorkspaceFile> {
        if (scope !is SessionScope.Persistent) return emptyList()
        val queued = ArrayDeque<Directory>()
        queued.add(Directory(null, ""))
        val seen = mutableSetOf<String?>()
        val files = mutableListOf<SearchableWorkspaceFile>()
        while (queued.isNotEmpty() && files.size < limit && seen.size < 100_000) {
            val directory = queued.removeFirst()
            if (!seen.add(directory.id)) continue
            for (entry in workspaces.files(workspaceId, directory.id).sortedWith(compareBy({ it.name }, { it.resourceId }))) {
                val path = directory.prefix + entry.name
                if (entry.directory) {
                    if (queued.size < 100_000 && path.length <= 2048) queued.add(Directory(entry.resourceId, "$path/"))
                } else if (!entry.directory) {
                    files.add(SearchableWorkspaceFile(WorkspaceFileRef(workspaceId, entry.resourceId), entry.name, path))
                    if (files.size >= limit) break
                }
            }
        }
        return files
    }

    override suspend fun recordArtifact(
        context: ToolExecutionContext<*>, workspaceId: String, displayName: String, mime: String,
        bytes: ByteArray, sources: List<WorkspaceContentSource>,
    ): WorkspaceToolArtifact? {
        val owner = context.scope as? SessionScope.Persistent ?: return null
        val safeName = displayName.replace(Regex("[\\\\/\\p{Cntrl}]"), "_").take(220).ifBlank { strings.message(WorkspaceMessage.UnnamedArtifact) }
        val artifact = artifacts.writeOwned(owner, context.callId, safeName, mime,
            if (mime.startsWith("text/") || mime == "application/json") PreviewKind.Text else PreviewKind.Binary, bytes,
            parents = WorkspaceArtifactParents(workspaceId, sources.toList(), context.inputSourceRefs.sorted()))
        return WorkspaceToolArtifact(artifact.fileCard(), artifact.artifactId, "artifact:${artifact.artifactId}")
    }

    override suspend fun compareDraft(scope: SessionScope, draft: ToolDraftRef) =
        (scope as? SessionScope.Persistent)?.let {
            val snapshot = workspaces.snapshotDraft(it, draft.opId)
            if (snapshot.operation.proposedHash != draft.sha256) null
            else withContext(Dispatchers.Default) { WorkspaceDiff.compare(snapshot.before, snapshot.after) }
        }

    private data class Directory(val id: String?, val prefix: String)
}

private val readSchema = Json.parseToJsonElement(
    """{"type":"object","properties":{"workspaceId":{"type":"string","maxLength":120},"resourceId":{"type":"string","maxLength":1024},"offset":{"type":"integer","minimum":0,"maximum":524288}},"required":["workspaceId","resourceId"],"additionalProperties":false}""",
).jsonObject

private val listSchema = Json.parseToJsonElement(
    """{"type":"object","properties":{"workspaceId":{"type":"string","maxLength":120},"directoryId":{"type":"string","minLength":1,"maxLength":1024},"offset":{"type":"integer","minimum":0,"maximum":12000}},"required":["workspaceId"],"additionalProperties":false}""",
).jsonObject

private val writeSchema = Json.parseToJsonElement(
    """{"type":"object","properties":{"workspaceId":{"type":"string","maxLength":120},"path":{"type":"string","minLength":1,"maxLength":240},"content":{"type":"string","maxLength":131072}},"required":["workspaceId","path","content"],"additionalProperties":false}""",
).jsonObject

private val searchSchema = Json.parseToJsonElement(
    """{"type":"object","properties":{"workspaceId":{"type":"string","maxLength":120},"query":{"type":"string","minLength":1,"maxLength":160},"ignoreCase":{"type":"boolean"},"regex":{"type":"boolean"},"glob":{"type":"string","maxLength":160},"fileOffset":{"type":"integer","minimum":0,"maximum":100000},"lineOffset":{"type":"integer","minimum":0,"maximum":524288}},"required":["workspaceId","query"],"additionalProperties":false}""",
).jsonObject

private val draftSchema: JsonObject = Json.parseToJsonElement(
    """{"type":"object","properties":{"workspaceId":{"type":"string","maxLength":120},"resourceId":{"type":"string","maxLength":1024},"content":{"type":"string","maxLength":131000}},"required":["workspaceId","resourceId","content"],"additionalProperties":false}""",
).jsonObject

private val editSchema = Json.parseToJsonElement(
    """{"type":"object","properties":{"workspaceId":{"type":"string","minLength":1,"maxLength":120},"resourceId":{"type":"string","minLength":1,"maxLength":1024},
    "old_text":{"type":"string","minLength":1,"maxLength":65536},"new_text":{"type":"string","maxLength":65536},"startLine":{"type":"integer","minimum":1},"endLine":{"type":"integer","minimum":1}},
    "required":["workspaceId","resourceId","new_text"],"additionalProperties":false}""",
).jsonObject

private val statSchema = Json.parseToJsonElement(
    """{"type":"object","properties":{"workspaceId":{"type":"string","maxLength":120},"resourceId":{"type":"string","maxLength":1024}},
    "required":["workspaceId","resourceId"],"additionalProperties":false}""",
).jsonObject
