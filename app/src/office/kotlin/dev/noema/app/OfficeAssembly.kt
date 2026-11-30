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
    val rules = """
        每页提供真实标题和行数据。Pptx 和 Docx 可选择主题，可为每页补充副标题。
        PPTX 的 cover 适合封面和元信息，cards 每行是一张卡片（第一项为标题），timeline 每行的第一项写年份或阶段，
        split 首行写重点指标（名称、数值、补充说明），table 首行写列标题。省略 layout 会根据标题顺序及行数据选择版式。
        PPTX 每页最多 18 行。DOCX 相邻的多列行会组成一张表，首行为表头，单列行是正文。XLSX 页标题最长 31 字。
        产物写入私有草稿，返回 SHA-256 和核验回执。
    """.trimIndent()
    val index = SkillIndexEntry(key, title, purpose, setOf("PPT", "文档", "表格", "Office", "汇报"),
        SkillEffect.PrivateDraft, Availability.Available)
    val manifest = SkillManifest(index, 1, "office", setOf("office.generate"), setOf(SkillEffect.PrivateDraft),
        setOf(SessionMode.Persistent), setOf(PayloadKind.DeliverableFile), "office.generate/v2")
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
                listOfNotNull(page.title, page.subtitle) + page.rows.map { it.joinToString(" · ") }
            })
            OfficeFormat.Docx -> ArtifactPreviewContent.Document(
                paragraphs = pages.flatMap { listOfNotNull(it.title, it.subtitle) },
                tables = pages.map { it.rows },
            )
            OfficeFormat.Xlsx -> ArtifactPreviewContent.Workbook(pages.map { ArtifactSheet(it.title, it.rows) })
        }
    }
}

private val officeSchema = Json.parseToJsonElement(
    """{
        "type":"object","properties":{
            "format":{"type":"string","enum":["Pptx","Docx","Xlsx"]},
            "name":{"type":"string","minLength":1,"maxLength":96},
            "theme":{"type":"string","enum":["editorial_blue","midnight_indigo","warm_terracotta","forest_slate"],"description":"PPTX 和 DOCX 主题"},
            "pages":{"type":"array","minItems":1,"maxItems":24,"items":{
                "type":"object","properties":{
                    "title":{"type":"string","minLength":1,"maxLength":96},
                    "subtitle":{"type":"string","maxLength":160,"description":"PPTX 和 DOCX 副标题"},
                    "layout":{"type":"string","enum":["cover","cards","timeline","split","table"],"description":"PPTX 版式，省略时自动选择"},
                    "rows":{"type":"array","minItems":1,"maxItems":128,"items":{
                        "type":"array","minItems":1,"maxItems":16,"items":{"type":"string","maxLength":512}
                    }}
                },"required":["title","rows"],"additionalProperties":false
            }}
        },"required":["format","name","pages"],"additionalProperties":false
    }""",
).jsonObject
