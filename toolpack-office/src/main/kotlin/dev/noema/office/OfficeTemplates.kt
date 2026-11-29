package dev.noema.office

// Office structural templates v1. Slide coordinates are in EMU and paper measurements in twips.
internal fun presentationSlide(page: OfficePage): String = buildString {
    append("<p:sld xmlns:p=\"$PML\" xmlns:a=\"$DRAW\"><p:cSld><p:spTree>$groupShape</p:spTree></p:cSld>")
    val title = textShape(2, "Title", page.title, 500000, 370000, 11192000, 690000, 3100)
    var id = 3
    val rows = buildString {
        val cellHeight = minOf(650000, 5_200_000 / page.rows.size)
        for ((rowIndex, row) in page.rows.withIndex()) {
            val width = 11_192_000 / row.size
            for ((column, value) in row.withIndex()) append(textShape(
                id++, "row-$rowIndex-col-$column", value, 500000 + column * width,
                1_200_000 + rowIndex * cellHeight, width, cellHeight, if (page.rows.size > 10) 1200 else 2000,
            ))
        }
    }
    insert(indexOf("</p:spTree>"), title + rows)
    append("<p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sld>")
}

internal fun presentationMaster(): String = """
    <p:sldMaster xmlns:p="$PML" xmlns:a="$DRAW" xmlns:r="$REL">
      <p:cSld name="Noema"><p:spTree>$groupShape</p:spTree></p:cSld>
      <p:clrMap bg1="lt1" tx1="dk1" bg2="lt2" tx2="dk2" accent1="accent1" accent2="accent2" accent3="accent3"
        accent4="accent4" accent5="accent5" accent6="accent6" hlink="hlink" folHlink="folHlink"/>
      <p:sldLayoutIdLst><p:sldLayoutId id="2147483649" r:id="rId1"/></p:sldLayoutIdLst>
      <p:txStyles><p:titleStyle/><p:bodyStyle/><p:otherStyle/></p:txStyles>
    </p:sldMaster>
""".trimIndent()

internal fun presentationLayout(): String = """
    <p:sldLayout xmlns:p="$PML" xmlns:a="$DRAW" type="blank" preserve="1">
      <p:cSld name="Noema Blank"><p:spTree>$groupShape</p:spTree></p:cSld>
      <p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr>
    </p:sldLayout>
""".trimIndent()

internal fun presentationTheme(): String {
    val scheme = linkedMapOf(
        "dk1" to "0E0F12", "lt1" to "FFFFFF", "dk2" to "25263A", "lt2" to "F4F4F6", "accent1" to "1346C9",
        "accent2" to "735BF5", "accent3" to "9F5EF8", "accent4" to "14613B", "accent5" to "795000",
        "accent6" to "A72C3B", "hlink" to "1346C9", "folHlink" to "735BF5",
    ).entries.joinToString("") { (name, color) -> "<a:$name><a:srgbClr val=\"$color\"/></a:$name>" }
    val fill = "<a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill>"
    val lines = listOf(6350, 12700, 19050).joinToString("") { "<a:ln w=\"$it\">$fill<a:prstDash val=\"solid\"/></a:ln>" }
    val effects = "<a:effectStyle><a:effectLst/></a:effectStyle>".repeat(3)
    val fonts = "<a:latin typeface=\"Aptos\"/><a:ea typeface=\"\"/><a:cs typeface=\"\"/>"
    return """<a:theme xmlns:a="$DRAW" name="Noema"><a:themeElements><a:clrScheme name="Noema">$scheme</a:clrScheme>
        <a:fontScheme name="Noema"><a:majorFont>$fonts</a:majorFont><a:minorFont>$fonts</a:minorFont></a:fontScheme>
        <a:fmtScheme name="Noema"><a:fillStyleLst>${fill.repeat(3)}</a:fillStyleLst><a:lnStyleLst>$lines</a:lnStyleLst>
        <a:effectStyleLst>$effects</a:effectStyleLst><a:bgFillStyleLst>${fill.repeat(3)}</a:bgFillStyleLst></a:fmtScheme>
        </a:themeElements></a:theme>"""
}

internal fun wordHeading(value: String): String = """<w:p><w:pPr><w:pStyle w:val="Heading1"/><w:keepNext/></w:pPr>
    <w:r><w:rPr><w:b/><w:sz w:val="36"/></w:rPr>${wordText(value)}</w:r></w:p>"""

internal fun wordParagraph(value: String): String = "<w:p><w:r>${wordText(value)}</w:r></w:p>"

internal fun wordTable(values: List<String>): String {
    val columns = "<w:gridCol w:w=\"${9000 / values.size}\"/>".repeat(values.size)
    val cells = values.joinToString("") { "<w:tc>${wordParagraph(it)}</w:tc>" }
    return "<w:tbl><w:tblPr><w:tblW w:w=\"0\" w:type=\"auto\"/></w:tblPr><w:tblGrid>$columns</w:tblGrid><w:tr>$cells</w:tr></w:tbl>"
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

private fun wordText(value: String) = "<w:t xml:space=\"preserve\">${xmlText(value)}</w:t>"

private fun textShape(id: Int, name: String, value: String, x: Int, y: Int, width: Int, height: Int, font: Int) = """
    <p:sp><p:nvSpPr><p:cNvPr id="$id" name="$name"/><p:cNvSpPr txBox="1"/><p:nvPr/></p:nvSpPr>
    <p:spPr><a:xfrm><a:off x="$x" y="$y"/><a:ext cx="$width" cy="$height"/></a:xfrm>
    <a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:noFill/></p:spPr>
    <p:txBody><a:bodyPr wrap="square"/><a:lstStyle/><a:p><a:r><a:rPr lang="zh-CN" sz="$font"/>
    <a:t xml:space="preserve">${xmlText(value)}</a:t></a:r></a:p></p:txBody></p:sp>
""".trimIndent()

private const val groupShape = """<p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>
    <p:grpSpPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="0" cy="0"/><a:chOff x="0" y="0"/><a:chExt cx="0" cy="0"/></a:xfrm></p:grpSpPr>"""
