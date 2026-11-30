package dev.noema.office

import org.apache.poi.openxml4j.opc.OPCPackage
import org.apache.poi.openxml4j.opc.PackagePart
import org.apache.poi.openxml4j.opc.PackagingURIHelper
import org.apache.poi.openxml4j.opc.TargetMode
import org.apache.xmlbeans.XmlObject
import org.apache.xmlbeans.XmlOptions
import org.openxmlformats.schemas.presentationml.x2006.main.PresentationDocument
import org.openxmlformats.schemas.presentationml.x2006.main.SldDocument
import org.openxmlformats.schemas.presentationml.x2006.main.SldLayoutDocument
import org.openxmlformats.schemas.presentationml.x2006.main.SldMasterDocument
import org.openxmlformats.schemas.spreadsheetml.x2006.main.WorkbookDocument
import org.openxmlformats.schemas.spreadsheetml.x2006.main.WorksheetDocument
import org.openxmlformats.schemas.wordprocessingml.x2006.main.DocumentDocument
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** Creates native OOXML text, shape and cell objects using POI OPC and its matching XMLBeans schemas. */
object OfficeEngine {
    @Synchronized
    fun generate(args: OfficeArguments): ByteArray {
        OfficeArchive.initialize()
        validate(args)
        val output = ByteArrayOutputStream()
        OPCPackage.create(output).use { pkg ->
            when (args.format) {
                OfficeFormat.Pptx -> createPresentation(pkg, args.pages, args.theme.palette())
                OfficeFormat.Docx -> createDocument(pkg, args.pages, args.theme.palette())
                OfficeFormat.Xlsx -> createWorkbook(pkg, args.pages)
            }
        }
        return output.toByteArray().also { check(verify(args.format, it).pages == args.pages) }
    }

    @Synchronized
    fun verify(format: OfficeFormat, bytes: ByteArray): OfficePreview = withPackage(bytes) { pkg ->
        val primary = primaryPart(pkg, format)
        val pages = when (format) {
            OfficeFormat.Pptx -> presentationPages(primary)
            OfficeFormat.Docx -> documentPages(primary)
            OfficeFormat.Xlsx -> workbookPages(primary)
        }
        require(pages.isNotEmpty()) { "No editable Office content" }
        OfficePreview(format, pages)
    }

    /** Changes the first title in a presentation or Word document, or the first workbook cell. */
    @Synchronized
    fun edit(format: OfficeFormat, bytes: ByteArray, replacement: String): ByteArray {
        require(replacement.length <= 512)
        xmlText(replacement)
        val result = withPackage(bytes) { pkg ->
            val primary = primaryPart(pkg, format)
            when (format) {
                OfficeFormat.Pptx -> {
                    val slide = presentationSlides(primary).first()
                    val typed = slide.read { SldDocument.Factory.parse(it, options()) }
                    val tree = typed.element().child(PML, "cSld").child(PML, "spTree")
                    tree.presentationTextShapes().presentationTitle().replaceTextRuns(DRAW, replacement)
                    slide.write(typed)
                }
                OfficeFormat.Docx -> {
                    val typed = primary.read { DocumentDocument.Factory.parse(it, options()) }
                    typed.element().child(WORD, "body").children(WORD, "p").first()
                        .replaceTextRuns(WORD, replacement)
                    primary.write(typed)
                }
                OfficeFormat.Xlsx -> {
                    val sheet = workbookSheets(primary).first().second
                    val typed = sheet.read { WorksheetDocument.Factory.parse(it, options()) }
                    typed.element().child(SHEET, "sheetData").children(SHEET, "row").first().children(SHEET, "c").first()
                        .child(SHEET, "is").child(SHEET, "t").replaceText(replacement)
                    sheet.write(typed)
                }
            }
            ByteArrayOutputStream().also { pkg.save(it) }.toByteArray()
        }
        verify(format, result)
        return result
    }

    private fun createPresentation(pkg: OPCPackage, pages: List<OfficePage>, palette: OfficePalette) {
        val main = pkg.part("/ppt/presentation.xml", presentationType)
        pkg.attachMain(main)
        val master = pkg.part("/ppt/slideMasters/slideMaster1.xml", "$OPEN_XML.presentationml.slideMaster+xml")
        val layout = pkg.part("/ppt/slideLayouts/slideLayout1.xml", "$OPEN_XML.presentationml.slideLayout+xml")
        val theme = pkg.part("/ppt/theme/theme1.xml", "$OPEN_XML.theme+xml")
        main.attach(master, "slideMaster", "rId1")
        master.attach(layout, "slideLayout", "rId1")
        master.attach(theme, "theme", "rId2")
        layout.attach(master, "slideMaster", "rId1")
        master.write(SldMasterDocument.Factory.parse(presentationMaster(palette), options()))
        layout.write(SldLayoutDocument.Factory.parse(presentationLayout(), options()))
        theme.outputStream.use { it.write(presentationTheme(palette).encodeToByteArray()) }

        val ids = buildString {
            for ((index, page) in pages.withIndex()) {
                val slide = pkg.part("/ppt/slides/slide${index + 1}.xml", "$OPEN_XML.presentationml.slide+xml")
                slide.attach(layout, "slideLayout", "rId1")
                val relation = "rId${index + 2}"
                main.attach(slide, "slide", relation)
                append("<p:sldId id=\"${256 + index}\" r:id=\"$relation\"/>")
                slide.write(SldDocument.Factory.parse(presentationSlide(page, index, palette), options()))
            }
        }
        val xml = """<p:presentation xmlns:p="$PML" xmlns:r="$REL">
            <p:sldMasterIdLst><p:sldMasterId id="2147483648" r:id="rId1"/></p:sldMasterIdLst>
            <p:sldIdLst>$ids</p:sldIdLst><p:sldSz cx="${SLIDE_WIDTH * EMU}" cy="${SLIDE_HEIGHT * EMU}" type="screen16x9"/>
            <p:notesSz cx="6858000" cy="9144000"/></p:presentation>"""
        main.write(PresentationDocument.Factory.parse(xml, options()))
    }

    private fun createDocument(pkg: OPCPackage, pages: List<OfficePage>, palette: OfficePalette) {
        val part = pkg.part("/word/document.xml", documentType)
        pkg.attachMain(part)
        val styles = pkg.part("/word/styles.xml", "$OPEN_XML.wordprocessingml.styles+xml")
        part.attach(styles, "styles", "rId1")
        styles.outputStream.use { it.write(wordStyles(palette).encodeToByteArray()) }
        val document = buildString {
            append("<w:document xmlns:w=\"$WORD\"><w:body>")
            for ((index, page) in pages.withIndex()) {
                if (index != 0) append("<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>")
                append(wordHeading(page.title, palette))
                page.subtitle?.let { append(wordSubtitle(it, palette)) }
                val table = mutableListOf<List<String>>()
                fun flushTable() {
                    if (table.isEmpty()) return
                    append(wordTable(table, palette))
                    table.clear()
                }
                for (row in page.rows) {
                    if (row.size == 1) {
                        flushTable()
                        append(wordParagraph(row.single()))
                    } else {
                        table += row
                    }
                }
                flushTable()
            }
            append("<w:sectPr><w:pgSz w:w=\"11906\" w:h=\"16838\"/>")
            append("<w:pgMar w:top=\"1440\" w:right=\"1440\" w:bottom=\"1440\" w:left=\"1440\" w:header=\"720\" w:footer=\"720\" w:gutter=\"0\"/>")
            append("</w:sectPr></w:body></w:document>")
        }
        part.write(DocumentDocument.Factory.parse(document, options()))
    }

    private fun createWorkbook(pkg: OPCPackage, pages: List<OfficePage>) {
        val book = pkg.part("/xl/workbook.xml", workbookType)
        pkg.attachMain(book)
        val sheets = buildString {
            for ((index, page) in pages.withIndex()) {
                val number = index + 1
                val sheet = pkg.part("/xl/worksheets/sheet$number.xml", "$OPEN_XML.spreadsheetml.worksheet+xml")
                book.attach(sheet, "worksheet", "rId$number")
                append("<sheet name=\"${xmlText(page.title)}\" sheetId=\"$number\" r:id=\"rId$number\"/>")
                val grid = buildString {
                    for ((rowIndex, row) in page.rows.withIndex()) {
                        val rowNumber = rowIndex + 1
                        append("<row r=\"$rowNumber\">")
                        for ((column, value) in row.withIndex()) {
                            val cell = "${'A' + column}$rowNumber"
                            append("<c r=\"$cell\" t=\"inlineStr\"><is><t xml:space=\"preserve\">${xmlText(value)}</t></is></c>")
                        }
                        append("</row>")
                    }
                }
                val xml = """<worksheet xmlns="$SHEET"><cols><col min="1" max="16" width="20" customWidth="1"/></cols><sheetData>$grid</sheetData></worksheet>"""
                sheet.write(WorksheetDocument.Factory.parse(xml, options()))
            }
        }
        book.write(WorkbookDocument.Factory.parse("<workbook xmlns=\"$SHEET\" xmlns:r=\"$REL\"><sheets>$sheets</sheets></workbook>", options()))
    }

    private fun presentationSlides(part: PackagePart): List<PackagePart> {
        val model = part.read { PresentationDocument.Factory.parse(it, options()) }
        return model.element().child(PML, "sldIdLst").children(PML, "sldId").map {
            part.related(it.getAttributeNS(REL, "id"), "slide", "$OPEN_XML.presentationml.slide+xml")
        }.also { require(it.size in 1..MAX_PAGES) }
    }

    private fun presentationPages(part: PackagePart): List<OfficePage> = presentationSlides(part).map { slide ->
        val content = slide.read { SldDocument.Factory.parse(it, options()) }.element().child(PML, "cSld")
        val tree = content.child(PML, "spTree")
        val shapes = tree.presentationTextShapes()
        val title = shapes.presentationTitle()
        val subtitle = shapes.firstOrNull { it.presentationShapeName() == "Subtitle" }
        val tables = tree.children(PML, "graphicFrame")
            .filterNot { it.presentationShapeName("nvGraphicFramePr").startsWith("decor-") }
            .flatMap { it.descendants(DRAW, "tbl") }
        val table = tables.singleOrNull()
        val rows = if (table == null) {
            val body = shapes.filter { it !== title && it !== subtitle }
            val indexed = body.mapNotNull { shape ->
                ROW_NAME.matchEntire(shape.presentationShapeName())?.destructured?.let { (row, column) ->
                    Triple(row.toInt(), column.toInt(), shape.drawingText())
                }
            }
            if (indexed.size == body.size) {
                indexed.groupBy { it.first }.toSortedMap().values.map { cells -> cells.sortedBy { it.second }.map { it.third } }
            } else {
                body.map { listOf(it.drawingText()) }
            }
        } else {
            table.children(DRAW, "tr").map { row ->
                row.children(DRAW, "tc").filterNot { cell ->
                    val merge = cell.getAttribute("hMerge")
                    merge == "1" || merge == "true"
                }.map { it.drawingText() }
            }
        }
        val layout = content.getAttribute("name").substringAfter(LAYOUT_NAME_PREFIX, "")
        OfficePage(title.drawingText(), rows, SlideLayout.entries.firstOrNull { layout == it.wireName }, subtitle?.drawingText())
    }

    private fun documentPages(part: PackagePart): List<OfficePage> {
        val root = part.read { DocumentDocument.Factory.parse(it, options()) }.element()
        val pages = mutableListOf<OfficePage>()
        var title: String? = null
        var subtitle: String? = null
        var rows = mutableListOf<List<String>>()
        for (element in root.child(WORD, "body").children()) {
            when (element.localName) {
                "p" -> {
                    val runs = element.descendants(WORD, "t")
                    val text = runs.joinToString("") { it.text() }
                    val style = element.descendants(WORD, "pStyle").firstOrNull()?.getAttributeNS(WORD, "val")
                    if (style == "Heading1" || title == null) {
                        title?.let { pages += OfficePage(it, rows, subtitle = subtitle) }
                        title = text
                        subtitle = null
                        rows = mutableListOf()
                    } else if (style == "Subtitle" && subtitle == null && rows.isEmpty()) {
                        subtitle = text
                    } else if (runs.isNotEmpty()) rows += listOf(text)
                }
                "tbl" -> for (row in element.children(WORD, "tr")) {
                    rows += row.children(WORD, "tc").map { cell -> cell.descendants(WORD, "t").joinToString("") { it.text() } }
                }
            }
        }
        title?.let { pages += OfficePage(it, rows, subtitle = subtitle) }
        require(pages.size in 1..MAX_PAGES)
        return pages
    }

    private fun workbookSheets(part: PackagePart): List<Pair<String, PackagePart>> =
        part.read { WorkbookDocument.Factory.parse(it, options()) }.element().child(SHEET, "sheets").children(SHEET, "sheet").map {
            it.getAttribute("name") to part.related(it.getAttributeNS(REL, "id"), "worksheet", "$OPEN_XML.spreadsheetml.worksheet+xml")
        }.also { require(it.size in 1..MAX_PAGES) }

    private fun workbookPages(part: PackagePart): List<OfficePage> = workbookSheets(part).map { (name, sheet) ->
        val root = sheet.read { WorksheetDocument.Factory.parse(it, options()) }.element()
        val rows = root.child(SHEET, "sheetData").children(SHEET, "row").map { row ->
            row.children(SHEET, "c").map { cell ->
                require(cell.getAttribute("t") == "inlineStr") { "Unsupported cell representation" }
                cell.child(SHEET, "is").descendants(SHEET, "t").joinToString("") { it.text() }
            }
        }
        OfficePage(name, rows)
    }

    private inline fun <T> withPackage(bytes: ByteArray, action: (OPCPackage) -> T): T {
        OfficeArchive.verify(bytes)
        val pkg = OPCPackage.open(bytes.inputStream())
        try {
            verifyPackageRelations(pkg)
            return action(pkg)
        } finally {
            pkg.revert()
        }
    }

    private fun verifyPackageRelations(pkg: OPCPackage) {
        for (relationship in pkg.relationships) {
            require(relationship.targetMode == TargetMode.INTERNAL && pkg.getPart(relationship) != null) {
                "Office package relationship target is missing or external"
            }
        }
        for (part in pkg.parts) {
            if (part.isRelationshipPart) continue
            for (relationship in part.relationships) {
                require(relationship.targetMode == TargetMode.INTERNAL && part.getRelatedPart(relationship) != null) {
                    "Office part relationship target is missing or external"
                }
            }
        }
    }

    private fun primaryPart(pkg: OPCPackage, format: OfficeFormat): PackagePart {
        val relation = pkg.getRelationshipsByType("$REL/officeDocument").single()
        require(relation.targetMode == TargetMode.INTERNAL)
        val expected = when (format) {
            OfficeFormat.Pptx -> presentationType
            OfficeFormat.Docx -> documentType
            OfficeFormat.Xlsx -> workbookType
        }
        return requireNotNull(pkg.getPart(relation)).also { require(it.contentType == expected) }
    }

    private fun PackagePart.related(id: String, type: String, content: String): PackagePart {
        val relationship = requireNotNull(getRelationship(id))
        require(relationship.targetMode == TargetMode.INTERNAL && relationship.relationshipType == "$REL/$type")
        return requireNotNull(getRelatedPart(relationship)).also { require(it.contentType == content) }
    }

    private fun OPCPackage.part(path: String, contentType: String): PackagePart =
        createPart(PackagingURIHelper.createPartName(path), contentType)

    private fun OPCPackage.attachMain(part: PackagePart) {
        addRelationship(part.partName, TargetMode.INTERNAL, "$REL/officeDocument", "rId1")
    }

    private fun PackagePart.attach(part: PackagePart, type: String, id: String) {
        addRelationship(part.partName, TargetMode.INTERNAL, "$REL/$type", id)
    }

    private inline fun <T> PackagePart.read(action: (InputStream) -> T): T = inputStream.use(action)

    private fun PackagePart.write(document: XmlObject) = outputStream.use { document.save(it) }

    private fun options() = XmlOptions().setLoadDTDGrammar(false).setLoadExternalDTD(false)

    private fun validate(args: OfficeArguments) {
        require(args.name.isNotBlank() && args.name.length <= 96 && args.name.none { it == '/' || it == '\\' || it.isISOControl() })
        require(args.pages.size in 1..MAX_PAGES)
        for (page in args.pages) {
            require(page.title.isNotBlank() && page.title.length <= 96)
            require(page.layout == null || args.format == OfficeFormat.Pptx)
            require(page.subtitle == null || (args.format != OfficeFormat.Xlsx && page.subtitle.length <= 160))
            if (args.format == OfficeFormat.Xlsx) require(page.title.length <= 31 && page.title.none { it in "[]:*?/\\" } &&
                !page.title.startsWith('\'') && !page.title.endsWith('\''))
            require(page.rows.size in 1..(if (args.format == OfficeFormat.Pptx) 18 else 128))
            require(page.rows.all { it.size in 1..16 && it.all { value -> value.length <= 512 } })
        }
        if (args.format == OfficeFormat.Xlsx) require(args.pages.map { it.title.lowercase(java.util.Locale.ROOT) }.distinct().size == args.pages.size)
        require(args.pages.sumOf { page ->
            page.title.length + (page.subtitle?.length ?: 0) + page.rows.sumOf { row -> row.sumOf(String::length) }
        } <= 256 * 1024)
    }

    private const val MAX_PAGES = 24
    private val ROW_NAME = Regex("row-(\\d{1,3})-col-(\\d{1,3})")
    private const val OPEN_XML = "application/vnd.openxmlformats-officedocument"
    private const val presentationType = "$OPEN_XML.presentationml.presentation.main+xml"
    private const val documentType = "$OPEN_XML.wordprocessingml.document.main+xml"
    private const val workbookType = "$OPEN_XML.spreadsheetml.sheet.main+xml"
}

internal const val REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
internal const val PML = "http://schemas.openxmlformats.org/presentationml/2006/main"
internal const val DRAW = "http://schemas.openxmlformats.org/drawingml/2006/main"
internal const val WORD = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
internal const val SHEET = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"

private fun XmlObject.element(): Element {
    val node = domNode
    return if (node is Element) node else node.elements().single()
}

private fun Node.elements(): List<Element> = buildList {
    var current = firstChild
    while (current != null) {
        if (current is Element) add(current)
        current = current.nextSibling
    }
}

private fun Element.children(): List<Element> = elements()
private fun Element.children(namespace: String, name: String): List<Element> =
    children().filter { it.namespaceURI == namespace && it.localName == name }
private fun Element.child(namespace: String, name: String): Element = children(namespace, name).single()
private fun Element.presentationShapeName(properties: String = "nvSpPr"): String =
    child(PML, properties).child(PML, "cNvPr").getAttribute("name")
private fun Element.presentationTextShapes(): List<Element> = children(PML, "sp")
    .filter { !it.presentationShapeName().startsWith("decor-") && it.children(PML, "txBody").isNotEmpty() }
private fun List<Element>.presentationTitle(): Element = firstOrNull { it.presentationShapeName() == "Title" } ?: first()
private fun Element.drawingText(): String = descendants(DRAW, "t").joinToString("") { it.text() }

private fun Element.replaceTextRuns(namespace: String, value: String) {
    val runs = descendants(namespace, "t")
    runs.first().replaceText(value)
    runs.drop(1).forEach { it.replaceText("") }
}

private fun Element.descendants(namespace: String, name: String): List<Element> {
    val nodes = getElementsByTagNameNS(namespace, name)
    return List(nodes.length) { nodes.item(it) as Element }
}

private fun Element.text(): String = buildString {
    var current = firstChild
    while (current != null) {
        if (current.nodeType == Node.TEXT_NODE || current.nodeType == Node.CDATA_SECTION_NODE) append(current.nodeValue)
        current = current.nextSibling
    }
}

private fun Element.replaceText(value: String) {
    while (firstChild != null) removeChild(firstChild)
    appendChild(ownerDocument.createTextNode(value))
}
