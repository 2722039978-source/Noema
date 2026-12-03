package dev.noema.office

import java.nio.ByteBuffer
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.Inflater

internal fun checkPageContent(format: OfficeFormat, page: OfficePage) {
    require(page.notes == null || (format == OfficeFormat.Pptx && page.notes.length in 1..4096))
    require(page.image == null || (format == OfficeFormat.Pptx && page.layout in setOf(null, SlideLayout.Picture)))
    require(page.layout != SlideLayout.Picture || page.image != null)
    require(page.paragraphs.isEmpty() || format == OfficeFormat.Docx)
    require(page.paragraphs.size <= page.rows.size && page.paragraphs.distinctBy { it.row }.size == page.paragraphs.size)
    for (paragraph in page.paragraphs) {
        val value = requireNotNull(page.rows.getOrNull(paragraph.row - 1)?.singleOrNull())
        require(paragraph.runs.size <= 64 && paragraph.runs.all { it.text.isNotEmpty() })
        require(paragraph.list != null || paragraph.runs.isNotEmpty())
        if (paragraph.runs.isNotEmpty()) {
            require(paragraph.runs.joinToString("") { it.text } == value)
            require(paragraph.runs.size > 1 || paragraph.runs.single().let { it.bold || it.italic })
        }
    }
}

internal fun styledParagraph(value: String, paragraph: WordParagraph): String = buildString {
    append("<w:p>")
    paragraph.list?.let {
        val id = if (it == WordList.Number) 2 else 1
        append("""<w:pPr><w:numPr><w:ilvl w:val="0"/><w:numId w:val="$id"/></w:numPr></w:pPr>""")
    }
    for (run in paragraph.runs.ifEmpty { listOf(WordTextRun(value)) }) {
        append("<w:r>")
        if (run.bold || run.italic) {
            append("<w:rPr>")
            if (run.bold) append("<w:b/>")
            if (run.italic) append("<w:i/>")
            append("</w:rPr>")
        }
        append("""<w:t xml:space="preserve">${xmlText(run.text)}</w:t></w:r>""")
    }
    append("</w:p>")
}

internal fun wordNumbering(): String = buildString {
    append("""<w:numbering xmlns:w="$WORD">""")
    for ((index, style) in listOf("bullet" to "•", "decimal" to "%1.").withIndex()) {
        append("""<w:abstractNum w:abstractNumId="$index"><w:multiLevelType w:val="singleLevel"/><w:lvl w:ilvl="0">
            <w:start w:val="1"/><w:numFmt w:val="${style.first}"/><w:lvlText w:val="${style.second}"/><w:lvlJc w:val="left"/>
            <w:pPr><w:tabs><w:tab w:val="num" w:pos="720"/></w:tabs><w:ind w:left="720" w:hanging="360"/></w:pPr></w:lvl></w:abstractNum>""")
    }
    for (index in 0..1) append("""<w:num w:numId="${index + 1}"><w:abstractNumId w:val="$index"/></w:num>""")
    append("</w:numbering>")
}

internal val wordFooter = """<w:ftr xmlns:w="$WORD"><w:p><w:pPr><w:jc w:val="center"/></w:pPr>
    <w:fldSimple w:instr="PAGE"><w:r><w:t>1</w:t></w:r></w:fldSimple></w:p></w:ftr>"""

internal fun notesSlide(notes: String): String {
    val paragraphs = notes.split('\n').joinToString("") { """<a:p><a:r><a:t>${xmlText(it)}</a:t></a:r></a:p>""" }
    return """<p:notes xmlns:p="$PML" xmlns:a="$DRAW"><p:cSld><p:spTree>$groupShape
        <p:sp><p:nvSpPr><p:cNvPr id="2" name="Slide Image"/><p:cNvSpPr/><p:nvPr><p:ph type="sldImg" idx="1"/></p:nvPr></p:nvSpPr><p:spPr/></p:sp>
        <p:sp><p:nvSpPr><p:cNvPr id="3" name="Notes"/><p:cNvSpPr/><p:nvPr><p:ph type="body" idx="2"/></p:nvPr></p:nvSpPr>
        <p:spPr/><p:txBody><a:bodyPr/><a:lstStyle/>$paragraphs</p:txBody></p:sp></p:spTree></p:cSld>
        <p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:notes>"""
}

internal val notesMaster = """<p:notesMaster xmlns:p="$PML" xmlns:a="$DRAW"><p:cSld><p:spTree>$groupShape
    <p:sp><p:nvSpPr><p:cNvPr id="2" name="Slide Image"/><p:cNvSpPr/><p:nvPr><p:ph type="sldImg" idx="1"/></p:nvPr></p:nvSpPr>
    <p:spPr><a:xfrm><a:off x="457200" y="457200"/><a:ext cx="5943600" cy="3343275"/></a:xfrm></p:spPr></p:sp>
    <p:sp><p:nvSpPr><p:cNvPr id="3" name="Notes"/><p:cNvSpPr/><p:nvPr><p:ph type="body" idx="2"/></p:nvPr></p:nvSpPr>
    <p:spPr><a:xfrm><a:off x="457200" y="4114800"/><a:ext cx="5943600" cy="4572000"/></a:xfrm></p:spPr>
    <p:txBody><a:bodyPr/><a:lstStyle/><a:p/></p:txBody></p:sp></p:spTree></p:cSld>
    <p:clrMap bg1="lt1" tx1="dk1" bg2="lt2" tx2="dk2" accent1="accent1" accent2="accent2" accent3="accent3"
    accent4="accent4" accent5="accent5" accent6="accent6" hlink="hlink" folHlink="folHlink"/></p:notesMaster>"""

/** Images remain inside the package. Read chunk lengths and checksums before accepting dimensions. */
internal data class OfficePng(val bytes: ByteArray, val width: Int, val height: Int) {
    companion object {
        fun decode(image: SlideImage): OfficePng {
            require(image.alt.length in 1..256 && image.pngBase64.length in 1..1_398_104)
            val bytes = Base64.getDecoder().decode(image.pngBase64)
            require(Base64.getEncoder().encodeToString(bytes) == image.pngBase64 && bytes.size <= 1_048_576)
            return read(bytes)
        }

        fun read(bytes: ByteArray): OfficePng {
            require(bytes.size <= 1_048_576)
            val input = ByteBuffer.wrap(bytes)
            require(input.remaining() >= 33 && input.long == 0x89504e470d0a1a0aUL.toLong())
            var width = 0
            var height = 0
            var bitsPerPixel = 0
            var interlaced = false
            var indexed = false
            var palette = false
            val pixels = ByteArrayOutputStream()
            while (input.remaining() >= 12) {
                val size = input.int
                require(size in 0..(input.remaining() - 8))
                val start = input.position()
                val type = input.int
                if (width == 0) require(type == 0x49484452)
                when (type) {
                    0x49484452 -> {
                        require(width == 0 && size == 13)
                        width = input.int
                        height = input.int
                        require(width in 1..8192 && height in 1..8192 && width.toLong() * height <= 16_777_216)
                        val depth = input.get().toInt()
                        val color = input.get().toInt()
                        val channels = when (color) {
                            0 -> 1
                            2 -> 3
                            3 -> 1
                            4 -> 2
                            6 -> 4
                            else -> throw IllegalArgumentException("Unknown PNG color type")
                        }
                        indexed = color == 3
                        require(depth in setOf(1, 2, 4, 8, 16) && (depth >= 8 || color == 0 || indexed) && !(depth == 16 && indexed))
                        bitsPerPixel = depth * channels
                        require(input.get().toInt() == 0 && input.get().toInt() == 0)
                        val method = input.get().toInt()
                        require(method in 0..1)
                        interlaced = method == 1
                    }
                    0x504c5445 -> {
                        require(!palette && pixels.size() == 0 && size in 3..768 && size % 3 == 0)
                        palette = true
                    }
                    0x49444154 -> {
                        require(!indexed || palette)
                        pixels.write(bytes, start + 4, size)
                    }
                    0x49454e44 -> Unit
                    else -> require((type ushr 24 and 32) != 0) { "Unsupported critical PNG chunk" }
                }
                input.position(start + 4 + size)
                require(CRC32().apply { update(bytes, start, 4 + size) }.value.toInt() == input.int)
                if (type == 0x49454e44) {
                    require(size == 0 && pixels.size() > 0 && !input.hasRemaining())
                    verifyScanlines(pixels.toByteArray(), width, height, bitsPerPixel, interlaced)
                    return OfficePng(bytes, width, height)
                }
            }
            throw IllegalArgumentException("Incomplete PNG")
        }

        private fun verifyScanlines(data: ByteArray, width: Int, height: Int, bits: Int, interlaced: Boolean) {
            val passes = if (interlaced) listOf(
                intArrayOf(0, 0, 8, 8), intArrayOf(4, 0, 8, 8), intArrayOf(0, 4, 4, 8),
                intArrayOf(2, 0, 4, 4), intArrayOf(0, 2, 2, 4), intArrayOf(1, 0, 2, 2), intArrayOf(0, 1, 1, 2)
            ) else listOf(intArrayOf(0, 0, 1, 1))
            val inflater = Inflater()
            val buffer = ByteArray(8192)
            try {
                inflater.setInput(data)
                for ((x, y, dx, dy) in passes) {
                    if (x >= width || y >= height) continue
                    val rowBytes = (((width - x + dx - 1) / dx) * bits + 7) / 8
                    repeat((height - y + dy - 1) / dy) {
                        require(inflater.inflate(buffer, 0, 1) == 1 && buffer[0] in 0..4)
                        var left = rowBytes
                        while (left > 0) {
                            val received = inflater.inflate(buffer, 0, minOf(buffer.size, left))
                            require(received > 0)
                            left -= received
                        }
                    }
                }
                require(inflater.inflate(buffer, 0, 1) == 0 && inflater.finished() && inflater.remaining == 0)
            } catch (invalid: java.util.zip.DataFormatException) {
                throw IllegalArgumentException("Invalid PNG pixels", invalid)
            } finally {
                inflater.end()
            }
        }
    }
}
