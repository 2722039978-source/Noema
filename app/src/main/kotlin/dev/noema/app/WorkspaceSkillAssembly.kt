package dev.noema.app

import dev.noema.skills.PayloadKind
import dev.noema.skills.PreviewKind
import dev.noema.skills.SessionScope
import dev.noema.skills.SkillEffect
import dev.noema.skills.ToolDraftRef
import dev.noema.skills.WorkspaceFileRef
import dev.noema.skills.WorkspaceContentSource
import dev.noema.skills.ToolExecutionContext
import dev.noema.storage.AndroidWorkspaceStore
import dev.noema.storage.PersistentArtifactRepository
import dev.noema.storage.WorkspaceArtifactParents
import dev.noema.storage.fileCard
import dev.noema.workspace.SearchableWorkspaceFile
import dev.noema.workspace.WorkspaceDiff
import dev.noema.workspace.WorkspaceDraftTool
import dev.noema.workspace.WorkspaceReadTool
import dev.noema.workspace.WorkspaceSearchTool
import dev.noema.workspace.WorkspaceToolArtifact
import dev.noema.workspace.WorkspaceToolOutput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

internal fun AppSkillRuntime.installWorkspace(store: AndroidWorkspaceStore, artifacts: PersistentArtifactRepository) {
    val output = WorkspaceSkillOutput(store, artifacts)
    val target = AppToolPolicy("WorkspaceRead", { args, roots, _ ->
        args.string("workspaceId")?.takeIf(roots::contains)?.let { root ->
            "工作区 $root" + (args.string("resourceId")?.let { " · 文件 $it" } ?: "")
        }
    })
    install("workspace", listOf(
        packSkill("workspace", "workspace.read", "读取工作区文件", "打开当前选定工作区中的文件", setOf("文件", "工作区", "read"),
            SkillEffect.Read, setOf(PayloadKind.DeliverableFile), readSchema, "根据已确认的文件标识读取。文件正文需要出站确认。", target) {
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
            if (mime == "text/plain") PreviewKind.Text else PreviewKind.Binary, bytes,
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
    """{"type":"object","properties":{"workspaceId":{"type":"string","maxLength":120},"resourceId":{"type":"string","maxLength":1024}},"required":["workspaceId","resourceId"],"additionalProperties":false}""",
).jsonObject

private val searchSchema = Json.parseToJsonElement(
    """{"type":"object","properties":{"workspaceId":{"type":"string","maxLength":120},"query":{"type":"string","minLength":1,"maxLength":160},"ignoreCase":{"type":"boolean"}},"required":["workspaceId","query"],"additionalProperties":false}""",
).jsonObject

private val draftSchema: JsonObject = Json.parseToJsonElement(
    """{"type":"object","properties":{"workspaceId":{"type":"string","maxLength":120},"resourceId":{"type":"string","maxLength":1024},"content":{"type":"string","maxLength":131000}},"required":["workspaceId","resourceId","content"],"additionalProperties":false}""",
).jsonObject
