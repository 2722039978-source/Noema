package dev.noema.office

import dev.noema.skills.PreviewKind
import kotlinx.serialization.Serializable

@Serializable
enum class OfficeFormat(val extension: String, val mime: String, val previewKind: PreviewKind) {
    Pptx("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation", PreviewKind.Slides),
    Docx("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", PreviewKind.Document),
    Xlsx("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", PreviewKind.Workbook);

    companion object {
        fun fromMime(mime: String): OfficeFormat? = entries.firstOrNull { it.mime == mime }
    }
}

@Serializable
data class OfficePage(val title: String, val rows: List<List<String>>)

@Serializable
data class OfficeArguments(val format: OfficeFormat, val name: String, val pages: List<OfficePage>)

data class OfficePreview(val format: OfficeFormat, val pages: List<OfficePage>)
