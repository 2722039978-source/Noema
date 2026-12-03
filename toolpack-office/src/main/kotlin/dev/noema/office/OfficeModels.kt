package dev.noema.office

import dev.noema.skills.PreviewKind
import kotlinx.serialization.SerialName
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
enum class OfficeTheme {
    @SerialName("editorial_blue") EditorialBlue,
    @SerialName("midnight_indigo") MidnightIndigo,
    @SerialName("warm_terracotta") WarmTerracotta,
    @SerialName("forest_slate") ForestSlate,
}

@Serializable
enum class SlideLayout(internal val wireName: String) {
    @SerialName("cover") Cover("cover"),
    @SerialName("cards") Cards("cards"),
    @SerialName("timeline") Timeline("timeline"),
    @SerialName("split") Split("split"),
    @SerialName("table") Table("table"),
    @SerialName("picture") Picture("picture"),
}

@Serializable
enum class ExcelValueType { Number, Date, Formula }

@Serializable
data class ExcelCellType(val row: Int, val column: Int, val type: ExcelValueType)

@Serializable
enum class ExcelStyle { Header, Decimal, Percent }

@Serializable
data class ExcelCellStyle(val row: Int, val column: Int, val style: ExcelStyle)

@Serializable
enum class WordList { Bullet, Number }

@Serializable
data class WordTextRun(val text: String, val bold: Boolean = false, val italic: Boolean = false)

@Serializable
data class WordParagraph(val row: Int, val runs: List<WordTextRun> = emptyList(), val list: WordList? = null)

@Serializable
data class SlideImage(val pngBase64: String, val alt: String)

@Serializable
data class OfficePage(
    val title: String,
    val rows: List<List<String>>,
    val layout: SlideLayout? = null,
    val subtitle: String? = null,
    val cellTypes: List<ExcelCellType> = emptyList(),
    val paragraphs: List<WordParagraph> = emptyList(),
    val image: SlideImage? = null,
    val notes: String? = null,
    val cellStyles: List<ExcelCellStyle> = emptyList(),
)

@Serializable
data class OfficeArguments(
    val format: OfficeFormat,
    val name: String,
    val pages: List<OfficePage>,
    val theme: OfficeTheme = OfficeTheme.EditorialBlue,
)

data class OfficePreview(val format: OfficeFormat, val pages: List<OfficePage>)
