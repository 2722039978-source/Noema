package dev.noema.office

// Adapted from PptxGenJS (c) 2015-2022 Brent Ely, MIT, revision 3c9ec1b.
// gen-objects.ts supplies the preset-shape and table objects. gen-xml.ts emits their
// transforms, fills, text, slide numbers and table cells. Dimensions here use 1016 EMU per unit.
internal data class SlideBox(val x: Int, val y: Int, val width: Int, val height: Int) {
    fun inset(padding: Int): SlideBox = SlideBox(x + padding, y + padding, width - 2 * padding, height - 2 * padding)
}

internal class SlideXml(private val output: StringBuilder) {
    private var nextId = 2

    fun picture(png: OfficePng, alt: String, area: SlideBox) = with(output) {
        val scale = minOf(area.width.toDouble() / png.width, area.height.toDouble() / png.height)
        val width = (png.width * scale).toInt().coerceAtLeast(1)
        val height = (png.height * scale).toInt().coerceAtLeast(1)
        val box = SlideBox(area.x + (area.width - width) / 2, area.y + (area.height - height) / 2, width, height)
        append("""<p:pic><p:nvPicPr><p:cNvPr id="${nextId++}" name="Noema picture" descr="${xmlText(alt)}"/>""")
        append("""<p:cNvPicPr><a:picLocks noChangeAspect="1"/></p:cNvPicPr><p:nvPr/></p:nvPicPr>
            <p:blipFill><a:blip r:embed="rIdImage"/><a:stretch><a:fillRect/></a:stretch></p:blipFill><p:spPr>""")
        append(transform("a:xfrm", box))
        append("""<a:prstGeom prst="rect"><a:avLst/></a:prstGeom></p:spPr></p:pic>""")
    }

    fun fill(name: String, box: SlideBox, color: String, geometry: String = "rect", radius: Int? = null) =
        shape("decor-$name", box, geometry, color, body = "", radius = radius)

    fun text(
        name: String,
        value: String,
        box: SlideBox,
        size: Int,
        color: String,
        bold: Boolean = false,
        align: String = "l",
        anchor: String = "ctr",
    ) = shape(name, box, "rect", null, textBody("p:txBody", run(value, size, color, bold), align, anchor))

    fun pageNumber(number: Int, box: SlideBox, color: String) {
        val fieldId = "{E9391C58-62EB-4E6A-B25D-${number.toString().padStart(12, '0')}}"
        val field = """<a:fld id="$fieldId" type="slidenum">${runProperties(1100, color, true)}<a:t>$number</a:t></a:fld>"""
        shape("decor-page-number", box, "rect", null, textBody("p:txBody", field, "r"))
    }

    fun table(rows: List<List<String>>, box: SlideBox, palette: OfficePalette) = with(output) {
        val columns = rows.maxOf { it.size }
        // gen-tables.ts distributes the available width across columns and sizes rows within the slide margin.
        val rowHeight = minOf(800, box.height / rows.size)
        val baseWidth = box.width / columns
        val font = minOf(1700, rowHeight * 4, baseWidth * 2).coerceAtLeast(850)
        val margin = minOf(55, rowHeight / 8, baseWidth / 8) * EMU
        val borders = listOf("lnL", "lnR", "lnT", "lnB").joinToString("") { tag ->
            """<a:$tag w="6350" cap="flat" cmpd="sng" algn="ctr">${solidFill(palette.border)}<a:prstDash val="solid"/></a:$tag>"""
        }
        append("""<p:graphicFrame><p:nvGraphicFramePr><p:cNvPr id="${nextId++}" name="Content table"/>""")
        append("<p:cNvGraphicFramePr><a:graphicFrameLocks noGrp=\"1\"/></p:cNvGraphicFramePr><p:nvPr/></p:nvGraphicFramePr>")
        append(transform("p:xfrm", box.copy(height = rowHeight * rows.size)))
        append("""<a:graphic><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/table"><a:tbl>""")
        append("<a:tblPr firstRow=\"1\" bandRow=\"1\"/><a:tblGrid>")
        repeat(columns) { index ->
            val width = if (index == columns - 1) box.width - (columns - 1) * baseWidth else baseWidth
            append("""<a:gridCol w="${width * EMU}"/>""")
        }
        append("</a:tblGrid>")
        for ((index, row) in rows.withIndex()) {
            val header = index == 0
            val fill = if (header) palette.accent else if (index % 2 == 0) palette.paper else WHITE
            val color = if (header) WHITE else palette.ink
            append("""<a:tr h="${rowHeight * EMU}">""")
            for ((column, value) in row.withIndex()) {
                val span = if (column == row.lastIndex) columns - row.size + 1 else 1
                append(if (span > 1) """<a:tc gridSpan="$span">""" else "<a:tc>")
                append(textBody("a:txBody", run(value, font, color, header), "l"))
                // Border children must precede the fill and remain in L/R/T/B order in PowerPoint.
                append("""<a:tcPr marL="$margin" marR="$margin" marT="$margin" marB="$margin" anchor="ctr">""")
                append(borders).append(solidFill(fill)).append("</a:tcPr></a:tc>")
                // PptxGenJS fills each skipped grid position after a spanning cell with an hMerge continuation.
                repeat(span - 1) { append("<a:tc hMerge=\"1\"><a:tcPr/></a:tc>") }
            }
            append("</a:tr>")
        }
        append("</a:tbl></a:graphicData></a:graphic></p:graphicFrame>")
    }

    private fun shape(name: String, box: SlideBox, geometry: String, color: String?, body: String, radius: Int? = null) = with(output) {
        val txBox = if (body.isEmpty()) "" else " txBox=\"1\""
        append("""<p:sp><p:nvSpPr><p:cNvPr id="${nextId++}" name="$name"/><p:cNvSpPr$txBox/><p:nvPr/></p:nvSpPr>""")
        append("<p:spPr>").append(transform("a:xfrm", box))
        append("""<a:prstGeom prst="$geometry"><a:avLst>""")
        radius?.let {
            val shortSide = minOf(box.width, box.height)
            val adjustment = ((it * 100000 + shortSide / 2) / shortSide).coerceIn(0, 50000)
            append("""<a:gd name="adj" fmla="val $adjustment"/>""")
        }
        append("</a:avLst></a:prstGeom>")
        append(color?.let(::solidFill) ?: "<a:noFill/>")
        append("<a:ln><a:noFill/></a:ln></p:spPr>").append(body).append("</p:sp>")
    }

    private fun textBody(tag: String, content: String, align: String, anchor: String = "ctr"): String = """<$tag>
        <a:bodyPr wrap="square" lIns="0" tIns="0" rIns="0" bIns="0" anchor="$anchor"><a:normAutofit/></a:bodyPr>
        <a:lstStyle/><a:p><a:pPr algn="$align" eaLnBrk="1" hangingPunct="1"/>$content<a:endParaRPr lang="zh-CN"/></a:p>
        </$tag>""".trimIndent()

    private fun run(value: String, size: Int, color: String, bold: Boolean): String =
        "<a:r>${runProperties(size, color, bold)}<a:t>${xmlText(value)}</a:t></a:r>"
}

internal const val EAST_ASIAN_FONT = "Microsoft YaHei"
internal const val WHITE = "FFFFFF"
internal const val EMU = 1016

internal fun solidFill(color: String) = """<a:solidFill><a:srgbClr val="$color"/></a:solidFill>"""

internal fun runProperties(size: Int, color: String, bold: Boolean): String =
    """<a:rPr lang="zh-CN" sz="$size" b="${if (bold) 1 else 0}">${solidFill(color)}<a:latin typeface="Aptos"/><a:ea typeface="$EAST_ASIAN_FONT"/><a:cs typeface="Arial"/></a:rPr>"""

private fun transform(tag: String, box: SlideBox): String =
    """<$tag><a:off x="${box.x * EMU}" y="${box.y * EMU}"/><a:ext cx="${box.width * EMU}" cy="${box.height * EMU}"/></$tag>"""
