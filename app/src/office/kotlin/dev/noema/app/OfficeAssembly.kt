package dev.noema.app

import dev.noema.office.OfficeEngine
import dev.noema.office.OfficeFormat
import dev.noema.office.OfficeGenerateSkill
import dev.noema.skills.ArtifactWriter
import dev.noema.skills.Availability
import dev.noema.skills.InstalledSkill
import dev.noema.skills.PayloadKind
import dev.noema.skills.SessionMode
import dev.noema.skills.SkillDetail
import dev.noema.skills.SkillEffect
import dev.noema.skills.SkillIndexEntry
import dev.noema.skills.SkillManifest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

internal fun AppSkillRuntime.installOffice(artifacts: ArtifactWriter) {
    val tool = OfficeGenerateSkill(artifacts)
    val key = tool.key
    val title = "制作可编辑 Office 文件"
    val purpose = "生成并核验可编辑的 PPTX、DOCX 或 XLSX"
    val rules = "每页提供真实标题和行数据。产物写入私有草稿，返回 SHA-256 和核验回执。"
    val index = SkillIndexEntry(key, title, purpose, setOf("PPT", "文档", "表格", "Office", "汇报"),
        SkillEffect.PrivateDraft, Availability.Available)
    val manifest = SkillManifest(index, 1, "office", setOf("office.generate"), setOf(SkillEffect.PrivateDraft),
        setOf(SessionMode.Persistent), setOf(PayloadKind.DeliverableFile), "office.generate/v1")
    val policy = AppToolPolicy("PrivateDraft", { args, _, _ ->
        val format = args.string("format")
        val name = args.string("name")
        if (format != null && !name.isNullOrBlank()) "$format · $name · 私有草稿" else null
    })
    install("office", listOf(PackSkill(InstalledSkill(manifest, tool) {
        SkillDetail(key, rules, officeSchema, JsonObject(emptyMap()), "仅返回已核验交付事实", key.skillId, 4_000)
    }, policy)))
}

internal suspend fun verifyDeliveredFormat(mime: String, data: ByteArray): Boolean {
    val format = OfficeFormat.fromMime(mime) ?: return true
    return withContext(Dispatchers.IO) {
        runCatching { OfficeEngine.verify(format, data) }.isSuccess
    }
}

internal suspend fun officePreview(mime: String, data: ByteArray): ArtifactPreviewContent? {
    val format = OfficeFormat.fromMime(mime) ?: return null
    return withContext(Dispatchers.IO) {
        val pages = OfficeEngine.verify(format, data).pages
        when (format) {
            OfficeFormat.Pptx -> ArtifactPreviewContent.Slides(pages.map { page ->
                listOf(page.title) + page.rows.map { it.joinToString(" · ") }
            })
            OfficeFormat.Docx -> ArtifactPreviewContent.Document(
                paragraphs = pages.map { it.title },
                tables = pages.map { it.rows },
            )
            OfficeFormat.Xlsx -> ArtifactPreviewContent.Workbook(pages.map { ArtifactSheet(it.title, it.rows) })
        }
    }
}

private val officeSchema = Json.parseToJsonElement(
    """{"type":"object","properties":{"format":{"type":"string","enum":["Pptx","Docx","Xlsx"]},"name":{"type":"string","minLength":1,"maxLength":120},"pages":{"type":"array","minItems":1,"maxItems":20,"items":{"type":"object","properties":{"title":{"type":"string","minLength":1,"maxLength":120},"rows":{"type":"array","maxItems":200,"items":{"type":"array","maxItems":24,"items":{"type":"string","maxLength":2000}}}},"required":["title","rows"],"additionalProperties":false}}},"required":["format","name","pages"],"additionalProperties":false}""",
).jsonObject
