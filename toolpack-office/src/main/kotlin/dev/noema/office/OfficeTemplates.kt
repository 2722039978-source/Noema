package dev.noema.office

internal data class OfficePalette(
    val accent: String,
    val dark: String,
    val highlight: String,
    val paper: String,
    val tint: String,
    val border: String,
    val muted: String,
    val ink: String = "202635",
)

internal fun OfficeTheme.palette(): OfficePalette = when (this) {
    OfficeTheme.EditorialBlue -> OfficePalette("2454A3", "142341", "8EB8FA", "F3F5F8", "E3ECFA", "CFD9E8", "4C627E")
    OfficeTheme.MidnightIndigo -> OfficePalette("5342A1", "201839", "B9A7FF", "F5F3F9", "EBE5F7", "D9D1E9", "625579")
    OfficeTheme.WarmTerracotta -> OfficePalette("9E432E", "3B241F", "F4B089", "F8F4F1", "F5E4DB", "E6D3C8", "765346")
    OfficeTheme.ForestSlate -> OfficePalette("276550", "182E2C", "9BD4B2", "F2F6F4", "E0EEE7", "CFDFD7", "4A665B")
}

// Master, layout and theme structure adapted from PptxGenJS gen-xml.ts (c) 2015-2022 Brent Ely, MIT.
internal fun presentationMaster(palette: OfficePalette): String = """
    <p:sldMaster xmlns:p="$PML" xmlns:a="$DRAW" xmlns:r="$REL">
      <p:cSld name="Noema"><p:spTree>$groupShape</p:spTree></p:cSld>
      <p:clrMap bg1="lt1" tx1="dk1" bg2="lt2" tx2="dk2" accent1="accent1" accent2="accent2" accent3="accent3"
        accent4="accent4" accent5="accent5" accent6="accent6" hlink="hlink" folHlink="folHlink"/>
      <p:sldLayoutIdLst><p:sldLayoutId id="2147483649" r:id="rId1"/></p:sldLayoutIdLst>
      <p:hf sldNum="0" hdr="0" ftr="0" dt="0"/>
      <p:txStyles><p:titleStyle>${masterTextStyle(3200, palette.ink, true)}</p:titleStyle>
        <p:bodyStyle>${masterTextStyle(1800, palette.ink, false)}</p:bodyStyle>
        <p:otherStyle>${masterTextStyle(1800, palette.ink, false)}</p:otherStyle></p:txStyles>
    </p:sldMaster>
""".trimIndent()

internal fun presentationLayout(): String = """
    <p:sldLayout xmlns:p="$PML" xmlns:a="$DRAW" type="blank" preserve="1">
      <p:cSld name="Noema Blank"><p:spTree>$groupShape</p:spTree></p:cSld>
      <p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr>
    </p:sldLayout>
""".trimIndent()

internal fun presentationTheme(palette: OfficePalette): String {
    val scheme = linkedMapOf(
        "dk1" to palette.ink, "lt1" to WHITE, "dk2" to palette.dark, "lt2" to palette.paper, "accent1" to palette.accent,
        "accent2" to palette.highlight, "accent3" to palette.muted, "accent4" to palette.tint, "accent5" to "795000",
        "accent6" to "A72C3B", "hlink" to palette.accent, "folHlink" to "6E427B",
    ).entries.joinToString("") { (name, color) -> "<a:$name><a:srgbClr val=\"$color\"/></a:$name>" }
    val fill = "<a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill>"
    val lines = listOf(6350, 12700, 19050).joinToString("") { "<a:ln w=\"$it\">$fill<a:prstDash val=\"solid\"/></a:ln>" }
    val effects = "<a:effectStyle><a:effectLst/></a:effectStyle>".repeat(3)
    val fonts = """<a:latin typeface="Aptos"/><a:ea typeface="$EAST_ASIAN_FONT"/><a:cs typeface="Arial"/>"""
    return """<a:theme xmlns:a="$DRAW" name="Noema"><a:themeElements><a:clrScheme name="Noema">$scheme</a:clrScheme>
        <a:fontScheme name="Noema"><a:majorFont>$fonts</a:majorFont><a:minorFont>$fonts</a:minorFont></a:fontScheme>
        <a:fmtScheme name="Noema"><a:fillStyleLst>${fill.repeat(3)}</a:fillStyleLst><a:lnStyleLst>$lines</a:lnStyleLst>
        <a:effectStyleLst>$effects</a:effectStyleLst><a:bgFillStyleLst>${fill.repeat(3)}</a:bgFillStyleLst></a:fmtScheme>
        </a:themeElements></a:theme>"""
}

private fun masterTextStyle(size: Int, color: String, bold: Boolean): String =
    """<a:lvl1pPr algn="l" eaLnBrk="1" latinLnBrk="0" hangingPunct="1"><a:buNone/>
        ${runProperties(size, color, bold).replace("a:rPr", "a:defRPr")}</a:lvl1pPr>"""

internal fun wordHeading(value: String, palette: OfficePalette): String = """<w:p><w:pPr><w:pStyle w:val="Heading1"/><w:keepNext/>
    <w:pBdr><w:bottom w:val="single" w:sz="12" w:space="6" w:color="${palette.accent}"/></w:pBdr>
    <w:spacing w:after="220"/></w:pPr>${wordRun(value, 40, palette.accent, bold = true)}</w:p>"""

internal fun wordSubtitle(value: String, palette: OfficePalette): String = """<w:p><w:pPr><w:pStyle w:val="Subtitle"/>
    <w:keepNext/><w:spacing w:after="180"/></w:pPr>${wordRun(value, 26, palette.muted)}</w:p>"""

internal fun wordStyles(palette: OfficePalette): String = """
    <w:styles xmlns:w="$WORD"><w:docDefaults><w:rPrDefault>${wordRunProperties(22, palette.ink, false)}</w:rPrDefault></w:docDefaults>
      <w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/><w:qFormat/></w:style>
      <w:style w:type="paragraph" w:styleId="Heading1"><w:name w:val="heading 1"/><w:basedOn w:val="Normal"/>
        <w:next w:val="Normal"/><w:qFormat/><w:pPr><w:outlineLvl w:val="0"/></w:pPr></w:style>
      <w:style w:type="paragraph" w:styleId="Subtitle"><w:name w:val="Subtitle"/><w:basedOn w:val="Normal"/>
        <w:next w:val="Normal"/><w:qFormat/></w:style>
    </w:styles>
""".trimIndent()

internal fun wordParagraph(value: String): String = "<w:p><w:r>${wordText(value)}</w:r></w:p>"

internal fun wordTable(rows: List<List<String>>, palette: OfficePalette): String = buildString {
    val count = rows.maxOf { it.size }
    val width = 9000 / count
    val borders = listOf("top", "left", "bottom", "right", "insideH", "insideV").joinToString("") {
        """<w:$it w:val="single" w:sz="4" w:space="0" w:color="${palette.border}"/>"""
    }
    val margins = listOf("top", "left", "bottom", "right").joinToString("") {
        val spacing = if (it == "top" || it == "bottom") 92 else 112
        """<w:$it w:w="$spacing" w:type="dxa"/>"""
    }
    append("""<w:tbl><w:tblPr><w:tblW w:w="${width * count}" w:type="dxa"/><w:tblBorders>$borders</w:tblBorders>""")
    append("<w:tblLayout w:type=\"fixed\"/><w:tblCellMar>$margins</w:tblCellMar></w:tblPr><w:tblGrid>")
    repeat(count) { append("""<w:gridCol w:w="$width"/>""") }
    append("</w:tblGrid>")
    for ((index, row) in rows.withIndex()) {
        val header = index == 0
        append("<w:tr><w:trPr><w:cantSplit/>")
        if (header) append("<w:tblHeader/>")
        append("</w:trPr>")
        for ((column, value) in row.withIndex()) {
            val span = if (column == row.lastIndex) count - row.size + 1 else 1
            append("<w:tc>")
            if (header || span > 1) {
                append("<w:tcPr>")
                if (span > 1) append("""<w:tcW w:w="${width * span}" w:type="dxa"/><w:gridSpan w:val="$span"/>""")
                if (header) {
                    append("""<w:shd w:val="clear" w:color="auto" w:fill="${palette.accent}"/><w:tcMar>$margins</w:tcMar>""")
                    append("<w:vAlign w:val=\"center\"/>")
                }
                append("</w:tcPr>")
            }
            if (header) {
                append("<w:p>").append(wordRun(value, 21, WHITE, bold = true)).append("</w:p>")
            } else {
                append(wordParagraph(value))
            }
            append("</w:tc>")
        }
        append("</w:tr>")
    }
    append("</w:tbl>")
}

internal fun xmlText(value: String): String = buildString {
    var offset = 0
    while (offset < value.length) {
        val code = value.codePointAt(offset)
        when (code) {
            9 -> append("&#9;")
            10 -> append("&#10;")
            13 -> append("&#13;")
            34 -> append("&quot;")
            38 -> append("&amp;")
            39 -> append("&apos;")
            60 -> append("&lt;")
            62 -> append("&gt;")
            in 0x20..0xD7FF, in 0xE000..0xFFFD, in 0x10000..0x10FFFF -> appendCodePoint(code)
            else -> throw IllegalArgumentException("Text contains an invalid XML character")
        }
        offset += Character.charCount(code)
    }
}

private fun wordRun(value: String, size: Int, color: String, bold: Boolean = false): String =
    "<w:r>${wordRunProperties(size, color, bold)}${wordText(value)}</w:r>"

private fun wordRunProperties(size: Int, color: String, bold: Boolean): String = """<w:rPr>
    <w:rFonts w:ascii="Aptos" w:hAnsi="Aptos" w:eastAsia="$EAST_ASIAN_FONT"/>${if (bold) "<w:b/>" else ""}
    <w:color w:val="$color"/><w:sz w:val="$size"/><w:lang w:eastAsia="zh-CN"/></w:rPr>"""

private fun wordText(value: String) = "<w:t xml:space=\"preserve\">${xmlText(value)}</w:t>"

internal const val groupShape = """<p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>
    <p:grpSpPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="0" cy="0"/><a:chOff x="0" y="0"/><a:chExt cx="0" cy="0"/></a:xfrm></p:grpSpPr>"""
