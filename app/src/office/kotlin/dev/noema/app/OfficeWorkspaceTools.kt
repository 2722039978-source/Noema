package dev.noema.app

import dev.noema.office.OfficeEngine
import dev.noema.office.OfficeFormat
import dev.noema.skills.*
import dev.noema.storage.PersistentArtifactRepository
import dev.noema.storage.WorkspaceArtifactParents
import dev.noema.storage.fileCard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

@Serializable
private data class OfficeFileArgs(
    val workspaceId: String, val resourceId: String, val format: OfficeFormat,
    val section: Int = 1, val offset: Int = 0, val limit: Int = 1000,
    val replacement: String? = null, val cellRef: String? = null, val oldText: String? = null,
)

internal fun officeWorkspaceSkills(artifacts: PersistentArtifactRepository, strings: ToolStrings): List<PackSkill> =
    listOf(false, true).map { edit ->
        val id = if (edit) "office.edit" else "office.read"
        val title = if (edit) strings.text(R.string.office_workfile_edit_title) else strings.text(R.string.office_workfile_read_title)
        val rules = if (edit) "section 从 1 开始。DOCX/PPTX 默认改标题，提供 oldText 则在所选章节/页的正文段落或表格单元格中唯一匹配替换。XLSX 用 cellRef 指定已有单元格。结果另存为副本。"
            else "section 从 1 开始选择章节、幻灯片或工作表，offset 和 limit 按 Unicode 码点读取。使用 nextOffset 继续。"
        val policy = AppToolPolicy(title, { args, roots, _ ->
            args.string("workspaceId")?.takeIf(roots::contains)?.let { root -> args.string("resourceId")?.let { "$root · $it" } }
        }, workspaceInput = { args, _ -> args.string("workspaceId") }, resultPermitsOtherDestinations = false)
        packSkill("office", id, title, rules.substringBefore('。'), setOf("Office", "文档", "表格", "幻灯片"),
            if (edit) SkillEffect.PrivateDraft else SkillEffect.Read, setOf(PayloadKind.DeliverableFile),
            officeFileSchema(edit), rules, policy) { key ->
            object : SkillTool<OfficeFileArgs> {
                override val key = key
                override val arguments = OfficeFileArgs.serializer()
                override suspend fun execute(arguments: OfficeFileArgs, context: ToolExecutionContext<*>) =
                    executeOfficeFile(artifacts, arguments, context, edit, strings)
            }
        }
    }

private suspend fun executeOfficeFile(
    artifacts: PersistentArtifactRepository, args: OfficeFileArgs, context: ToolExecutionContext<*>, edit: Boolean, strings: ToolStrings,
): SkillResult = withContext(Dispatchers.IO) {
    val owner = context.scope as? SessionScope.Persistent ?: return@withContext invalidOfficeFile(strings)
    val access = context.workspace ?: return@withContext invalidOfficeFile(strings)
    val ref = WorkspaceFileRef(args.workspaceId, args.resourceId)
    try {
        val data = access.read(ref).use { input ->
            val buffer = ByteArray(8192)
            val output = ByteArrayOutputStream()
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                require(count > 0 && output.size() + count <= 8 * 1024 * 1024)
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
        val preview = OfficeEngine.verify(args.format, data)
        val page = requireNotNull(preview.pages.getOrNull(args.section - 1))
        val body: ByteArray
        val modelText: String
        if (edit) {
            body = OfficeEngine.edit(args.format, data, requireNotNull(args.replacement), args.section, args.cellRef, args.oldText)
            modelText = strings.text(R.string.office_section_verified, args.section)
        } else {
            val text = (listOfNotNull(page.title, page.subtitle) + page.rows.map { it.joinToString("\t") } +
                listOfNotNull(page.image?.alt, page.notes)).joinToString("\n")
            val length = text.codePointCount(0, text.length)
            require(args.offset in 0..length && args.limit in 1..1000)
            val end = minOf(length, args.offset + args.limit)
            modelText = buildJsonObject {
                put("sections", preview.pages.size)
                put("section", args.section)
                put("text", text.substring(text.offsetByCodePoints(0, args.offset), text.offsetByCodePoints(0, end)))
                if (end < length) put("nextOffset", end)
            }.toString()
            body = modelText.encodeToByteArray()
        }
        val sha = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
        val source = WorkspaceContentSource(ref, sha)
        val parents = WorkspaceArtifactParents(args.workspaceId, listOf(source), context.inputSourceRefs.sorted())
        val file = artifacts.writeOwned(owner, context.callId,
            if (edit) strings.text(R.string.office_copy_name, args.format.extension) else strings.text(R.string.office_extract_name),
            if (edit) args.format.mime else "application/json", if (edit) args.format.previewKind else PreviewKind.Text,
            body, parents = parents).fileCard()
        val card = CardEnvelope(1, 0, file.kind, file.artifactId, 0, owner.turn.turnId, owner.turn.runId,
            context.callId, context.key.skillId, file)
        SkillResult.Success(ModelResult(modelText, listOf("office-result:${file.artifactId}"), listOf(source)), listOf(card), file.artifactId)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        invalidOfficeFile(strings)
    }
}

private fun invalidOfficeFile(strings: ToolStrings) = SkillResult.Failure(SkillFailureCode.InvalidArguments,
    strings.text(R.string.office_workfile_error), ToolEffectState.NotDispatched)

private fun officeFileSchema(edit: Boolean): JsonObject {
    val mode = if (edit) """"replacement":{"type":"string","maxLength":512},"cellRef":{"type":"string","maxLength":10},"oldText":{"type":"string","minLength":1,"maxLength":512}"""
        else """"offset":{"type":"integer","minimum":0},"limit":{"type":"integer","minimum":1,"maximum":1000}"""
    val required = if (edit) ""","replacement"""" else ""
    return Json.parseToJsonElement("""{"type":"object","additionalProperties":false,
        "properties":{"workspaceId":{"type":"string"},"resourceId":{"type":"string"},"section":{"type":"integer","minimum":1,"maximum":24},
        "format":{"type":"string","enum":["Docx","Pptx","Xlsx"]},$mode},"required":["workspaceId","resourceId","format"$required]}""").jsonObject
}
