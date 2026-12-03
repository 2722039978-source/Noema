package dev.noema.app

import dev.noema.office.OfficeEngine
import dev.noema.office.OfficeFormat
import dev.noema.office.OfficeGenerateSkill
import dev.noema.storage.PersistentArtifactRepository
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

internal fun AppSkillRuntime.installOffice(artifacts: PersistentArtifactRepository) {
    val strings = toolStrings()
    val tool = OfficeGenerateSkill(artifacts, dev.noema.office.OfficeStrings(strings::text))
    val key = tool.key
    val title = "制作可编辑 Office 文件"
    val purpose = "生成并核验可编辑的 PPTX、DOCX 或 XLSX"
    val rules = """
        每页提供真实标题和行数据。Pptx 和 Docx 可选择主题，可为每页补充副标题。
        PPTX 的 cover 适合封面和元信息，cards 每行是一张卡片（第一项为标题），timeline 每行的第一项写年份或阶段，
        split 首行写重点指标（名称、数值、补充说明），table 首行写列标题。省略 layout 会根据标题顺序及行数据选择版式。
        PPTX 每页最多 18 行。DOCX 相邻的多列行会组成一张表，首行为表头，单列行是正文。XLSX 页标题最长 31 字。用 cellTypes 指定从 1 开始的行列，Number 使用十进制数，Date 使用 YYYY-MM-DD，Formula 写以 = 开头的 SUM、AVERAGE、IF、VLOOKUP 公式。
        产物写入私有草稿，返回 SHA-256 和核验回执。
        DOCX 页脚自动编号。paragraphs 指定单列正文行的样式，row 从 1 起，runs 中的 text 拼接必须等于该行原文。
        可给段落设置 Bullet 或 Number 列表。PPTX 的 notes 为演讲者备注，picture 版式接受内嵌 PNG 和替代文本。
        XLSX 的 cellStyles 支持 Header 表头、Decimal 两位小数或 Percent 百分比。日期单元格自动设置日期显示格式。
    """.trimIndent()
    val index = SkillIndexEntry(key, title, purpose, setOf("PPT", "文档", "表格", "Office", "汇报"),
        SkillEffect.PrivateDraft, Availability.Available)
    val manifest = SkillManifest(index, 1, "office", setOf("office.generate"), setOf(SkillEffect.PrivateDraft),
        setOf(SessionMode.Persistent), setOf(PayloadKind.DeliverableFile), "office.generate/v3")
    val policy = AppToolPolicy("PrivateDraft", { args, _, _ ->
        val format = args.string("format")
        val name = args.string("name")
        if (format != null && !name.isNullOrBlank()) strings.text(R.string.office_draft_target, format, name) else null
    })
    install("office", listOf(PackSkill(InstalledSkill(manifest, tool) {
        SkillDetail(key, rules, officeSchema, JsonObject(emptyMap()), "仅返回已核验交付事实", key.skillId, 4_000)
    }, policy)) + officeWorkspaceSkills(artifacts, toolStrings()))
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
                listOfNotNull(page.title, page.subtitle) + page.rows.map { it.joinToString(" · ") } + listOfNotNull(page.image?.alt, page.notes)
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
                    "layout":{"type":"string","enum":["cover","cards","timeline","split","table","picture"],"description":"PPTX 版式，省略时自动选择"},
                    "image":{"type":"object","properties":{"pngBase64":{"type":"string","maxLength":64000},
                        "alt":{"type":"string","minLength":1,"maxLength":256}},"required":["pngBase64","alt"],"additionalProperties":false},
                    "notes":{"type":"string","minLength":1,"maxLength":4096},
                    "paragraphs":{"type":"array","maxItems":128,"items":{"type":"object","properties":{
                        "row":{"type":"integer","minimum":1,"maximum":128},"list":{"type":"string","enum":["Bullet","Number"]},
                        "runs":{"type":"array","maxItems":64,"items":{"type":"object","properties":{"text":{"type":"string","minLength":1,"maxLength":512},
                        "bold":{"type":"boolean"},"italic":{"type":"boolean"}},"required":["text"],"additionalProperties":false}}
                    },"required":["row"],"additionalProperties":false}},
                    "cellTypes":{"type":"array","maxItems":2048,"items":{"type":"object","properties":{
                        "row":{"type":"integer","minimum":1,"maximum":128},"column":{"type":"integer","minimum":1,"maximum":16},
                        "type":{"type":"string","enum":["Number","Date","Formula"]}},"required":["row","column","type"],"additionalProperties":false}},
                    "cellStyles":{"type":"array","maxItems":2048,"items":{"type":"object","properties":{
                        "row":{"type":"integer","minimum":1,"maximum":128},"column":{"type":"integer","minimum":1,"maximum":16},
                        "style":{"type":"string","enum":["Header","Decimal","Percent"]}},"required":["row","column","style"],"additionalProperties":false}},
                    "rows":{"type":"array","minItems":1,"maxItems":128,"items":{
                        "type":"array","minItems":1,"maxItems":16,"items":{"type":"string","maxLength":512}
                    }}
                },"required":["title","rows"],"additionalProperties":false
            }}
        },"required":["format","name","pages"],"additionalProperties":false
    }""",
).jsonObject

internal fun extractOfficeAttachment(mime: String, bytes: ByteArray): String? = OfficeFormat.fromMime(mime)?.let { format ->
    OfficeEngine.verify(format, bytes).pages.joinToString("\n\n") { page ->
        (listOfNotNull(page.title, page.subtitle) + page.rows.map { it.joinToString("\t") } + listOfNotNull(page.image?.alt, page.notes)).joinToString("\n")
    }
}

internal const val ShowOfficeWelcome = true
