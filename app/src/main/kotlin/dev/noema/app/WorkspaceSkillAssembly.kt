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
import dev.noema.workspace.WorkspaceDiff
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
    installWorkspace(WorkspaceSkillOutput(store, artifacts))

internal fun AppSkillRuntime.installWorkspace(output: WorkspaceToolOutput) {
    val target = AppToolPolicy("WorkspaceRead", { args, roots, _ ->
        args.string("workspaceId")?.takeIf(roots::contains)?.let { root ->
            val member = args.string("resourceId") ?: args.string("directoryId") ?: args.string("path")
            "工作区 $root" + (member?.let { " · $it" } ?: "")
        }
    })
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
            SkillEffect.Read, setOf(PayloadKind.DeliverableFile), searchSchema, "使用文本查询并核对返回的文件标识。", target) {
            WorkspaceSearchTool(it, output)
        },
        packSkill("workspace", "workspace.draft", "暂存文件草稿", "生成工作区文件的变更草稿与差异", setOf("改", "草稿", "diff"),
            SkillEffect.PrivateDraft, setOf(PayloadKind.CodeDiffSummary), draftSchema,
            "把完整候选正文暂存在私有草稿。原件发布需本机确认。", target.copy(action = "PrivateDraft")) {
            WorkspaceDraftTool(it, output)
        },
        packSkill("workspace", "workspace.write", "写入自管工作区", "在会话绑定的自管工作区创建或更新文本文件", setOf("写", "代码", "网页", "write"),
            SkillEffect.Publish, setOf(PayloadKind.CodeDiffSummary), writeSchema,
            "提供相对路径和完整 UTF-8 文件内容，每个文件最多 128 KiB。先核对现有路径和文件内容。适用于文本、代码、HTML、JSON、Markdown。" +
                "系统目录只能走草稿流程。只有已核验的写入回执才能作为完成依据。", writeTarget) {
            WorkspaceWriteTool(it, output)
        },
    ))
}

private class WorkspaceSkillOutput(
    private val workspaces: AndroidWorkspaceStore, private val artifacts: PersistentArtifactRepository,
) : WorkspaceToolOutput {
    override suspend fun describe(scope: SessionScope, ref: WorkspaceFileRef): SearchableWorkspaceFile? {
        val owner = scope as? SessionScope.Persistent ?: return null
        val file = workspaces.describeFile(owner, ref) ?: return null
        return SearchableWorkspaceFile(ref, file.name)
    }

    override suspend fun searchFiles(scope: SessionScope, workspaceId: String, limit: Int): List<SearchableWorkspaceFile> {
        if (scope !is SessionScope.Persistent) return emptyList()
        val queued = ArrayDeque<Directory>()
        queued.add(Directory(null, 0))
        val seen = mutableSetOf<String?>()
        val files = mutableListOf<SearchableWorkspaceFile>()
        while (queued.isNotEmpty() && files.size < limit && seen.size < 128) {
            val directory = queued.removeFirst()
            if (!seen.add(directory.id)) continue
            for (entry in workspaces.files(workspaceId, directory.id)) {
                if (entry.directory && directory.depth < 4) {
                    if (queued.size < 128) queued.add(Directory(entry.resourceId, directory.depth + 1))
                } else if (!entry.directory) {
                    files.add(SearchableWorkspaceFile(WorkspaceFileRef(workspaceId, entry.resourceId), entry.name))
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
        val safeName = displayName.replace(Regex("[\\\\/\\p{Cntrl}]"), "_").take(220).ifBlank { "工作区产物" }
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

    private data class Directory(val id: String?, val depth: Int)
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
    """{"type":"object","properties":{"workspaceId":{"type":"string","maxLength":120},"query":{"type":"string","minLength":1,"maxLength":160},"ignoreCase":{"type":"boolean"}},"required":["workspaceId","query"],"additionalProperties":false}""",
).jsonObject

private val draftSchema: JsonObject = Json.parseToJsonElement(
    """{"type":"object","properties":{"workspaceId":{"type":"string","maxLength":120},"resourceId":{"type":"string","maxLength":1024},"content":{"type":"string","maxLength":131000}},"required":["workspaceId","resourceId","content"],"additionalProperties":false}""",
).jsonObject
