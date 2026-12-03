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
        return output.toByteArray().also {
            val expected = args.pages.map { page -> page.copy(cellTypes = emptyList(), cellStyles = emptyList(), paragraphs = page.paragraphs.sortedBy { p -> p.row }) }
            check(verify(args.format, it).pages == expected)
        }
    }

    @Synchronized
    fun verify(format: OfficeFormat, bytes: ByteArray): OfficePreview = readPreview(format, bytes)

    private fun readPreview(format: OfficeFormat, bytes: ByteArray, checkContent: (PackagePart) -> Unit = {}): OfficePreview = withPackage(bytes) { pkg ->
        val primary = primaryPart(pkg, format)
        checkContent(primary)
        val pages = when (format) {
            OfficeFormat.Pptx -> presentationPages(primary)
            OfficeFormat.Docx -> documentPages(primary)
            OfficeFormat.Xlsx -> workbookPages(primary)
        }
        require(pages.isNotEmpty()) { "No editable Office content" }
        OfficePreview(format, pages)
    }

    /** Replaces a section title, a uniquely matched body passage, or an existing workbook cell. */
    @Synchronized
    fun edit(format: OfficeFormat, bytes: ByteArray, replacement: String, section: Int = 1, cellRef: String? = null,
             oldText: String? = null): ByteArray {
        require(section in 1..MAX_PAGES && (cellRef == null || format == OfficeFormat.Xlsx))
        require(oldText == null || (format != OfficeFormat.Xlsx && oldText.isNotEmpty() && oldText.length <= 512))
        require(replacement.length <= 512)
        xmlText(replacement)
        var expectedText: List<String>? = null
        val result = withPackage(bytes) { pkg ->
            val primary = primaryPart(pkg, format)
            when (format) {
                OfficeFormat.Pptx -> {
                    val slide = presentationSlides(primary).getOrNull(section - 1) ?: throw IllegalArgumentException("Slide not found")
                    val typed = slide.read { SldDocument.Factory.parse(it, options()) }
                    val tree = typed.element().child(PML, "cSld").child(PML, "spTree")
                    val shapes = tree.presentationTextShapes()
                    val title = shapes.presentationTitle()
                    if (oldText == null) title.replaceTextRuns(DRAW, replacement) else {
                        val paragraphs = shapes.filter { it !== title }.flatMap { it.descendants(DRAW, "p") } +
                            tree.children(PML, "graphicFrame").flatMap { it.descendants(DRAW, "tbl") }.flatMap { it.descendants(DRAW, "p") }
                        replacePassage(paragraphs, DRAW, oldText, replacement)
                        expectedText = typed.element().descendants(DRAW, "t").map { it.text() }
                    }
                    slide.write(typed)
                }
                OfficeFormat.Docx -> {
                    val typed = primary.read { DocumentDocument.Factory.parse(it, options()) }
                    val blocks = typed.element().child(WORD, "body").children()
                    val paragraphs = blocks.filter { it.namespaceURI == WORD && it.localName == "p" }
                    val headings = paragraphs.filterIndexed { index, para -> index == 0 ||
                        para.descendants(WORD, "pStyle").firstOrNull()?.getAttributeNS(WORD, "val") == "Heading1" }
                    val heading = requireNotNull(headings.getOrNull(section - 1))
                    if (oldText == null) heading.replaceTextRuns(WORD, replacement) else {
                        val start = blocks.indexOf(heading) + 1
                        val end = headings.getOrNull(section)?.let { blocks.indexOf(it) } ?: blocks.size
                        val body = blocks.subList(start, end).flatMap {
                            if (it.namespaceURI == WORD && it.localName == "p") listOf(it) else it.descendants(WORD, "p")
                        }
                        replacePassage(body, WORD, oldText, replacement)
                        expectedText = typed.element().descendants(WORD, "t").map { it.text() }
                    }
                    primary.write(typed)
                }
                OfficeFormat.Xlsx -> {
                    val sheet = requireNotNull(workbookSheets(primary).getOrNull(section - 1)).second
                    val typed = sheet.read { WorksheetDocument.Factory.parse(it, options()) }
                    val cells = typed.element().child(SHEET, "sheetData").descendants(SHEET, "c")
                    val cell = requireNotNull(if (cellRef == null) cells.firstOrNull() else cells.singleOrNull { it.getAttribute("r").equals(cellRef, ignoreCase = true) })
                    val doc = cell.ownerDocument
                    val inline = doc.createElementNS(SHEET, "is")
                    val text = doc.createElementNS(SHEET, "t").apply {
                        setAttributeNS("http://www.w3.org/XML/1998/namespace", "xml:space", "preserve")
                        appendChild(doc.createTextNode(replacement))
                    }
                    cell.children().filter { it.localName in setOf("f", "v", "is") }.forEach { cell.removeChild(it) }
                    inline.appendChild(text)
                    cell.insertBefore(inline, cell.firstChild)
                    cell.setAttribute("t", "inlineStr")
                    sheet.write(typed)
                    for (chain in primary.getRelationshipsByType("$REL/calcChain").toList()) {
                        val part = primary.getRelatedPart(chain)
                        require(part.contentType == "application/vnd.openxmlformats-officedocument.spreadsheetml.calcChain+xml")
                        primary.removeRelationship(chain.id)
                        pkg.removePart(part.partName)
                    }
                }
            }
            ByteArrayOutputStream().also { pkg.save(it) }.toByteArray()
        }
        readPreview(format, result) { primary ->
            expectedText?.let { expected ->
                val reopened = if (format == OfficeFormat.Pptx) presentationSlides(primary)[section - 1] else primary
                val namespace = if (format == OfficeFormat.Pptx) DRAW else WORD
                check(reopened.rootXml().descendants(namespace, "t").map { it.text() } == expected)
            }
        }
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
        val notesTemplate = if (pages.any { it.notes != null }) {
            pkg.part("/ppt/notesMasters/notesMaster1.xml", "$OPEN_XML.presentationml.notesMaster+xml").also {
                it.attach(theme, "theme", "rId1")
                main.attach(it, "notesMaster", "rIdNotesMaster")
                it.xml(notesMaster)
            }
        } else null

        val ids = buildString {
            for ((index, page) in pages.withIndex()) {
                val slide = pkg.part("/ppt/slides/slide${index + 1}.xml", "$OPEN_XML.presentationml.slide+xml")
                slide.attach(layout, "slideLayout", "rId1")
                val relation = "rId${index + 2}"
                main.attach(slide, "slide", relation)
                append("<p:sldId id=\"${256 + index}\" r:id=\"$relation\"/>")
                val picture = page.image?.let(OfficePng::decode)
                if (picture != null) {
                    val media = pkg.part("/ppt/media/image${index + 1}.png", "image/png")
                    media.outputStream.use { it.write(picture.bytes) }
                    slide.attach(media, "image", "rIdImage")
                }
                page.notes?.let { text ->
                    val notes = pkg.part("/ppt/notesSlides/notesSlide${index + 1}.xml", "$OPEN_XML.presentationml.notesSlide+xml")
                    notes.attach(requireNotNull(notesTemplate), "notesMaster", "rId1")
                    notes.attach(slide, "slide", "rId2")
                    slide.attach(notes, "notesSlide", "rIdNotes")
                    notes.xml(notesSlide(text))
                }
                slide.write(SldDocument.Factory.parse(presentationSlide(page, index, palette, picture), options()))
            }
        }
        val notesId = if (notesTemplate == null) "" else """<p:notesMasterIdLst><p:notesMasterId r:id="rIdNotesMaster"/></p:notesMasterIdLst>"""
        val xml = """<p:presentation xmlns:p="$PML" xmlns:r="$REL">
            <p:sldMasterIdLst><p:sldMasterId id="2147483648" r:id="rId1"/></p:sldMasterIdLst>
            $notesId<p:sldIdLst>$ids</p:sldIdLst><p:sldSz cx="${SLIDE_WIDTH * EMU}" cy="${SLIDE_HEIGHT * EMU}" type="screen16x9"/>
            <p:notesSz cx="6858000" cy="9144000"/></p:presentation>"""
        main.write(PresentationDocument.Factory.parse(xml, options()))
    }

    private fun createDocument(pkg: OPCPackage, pages: List<OfficePage>, palette: OfficePalette) {
        val part = pkg.part("/word/document.xml", documentType)
        pkg.attachMain(part)
        val styles = pkg.part("/word/styles.xml", "$OPEN_XML.wordprocessingml.styles+xml")
        part.attach(styles, "styles", "rId1")
        styles.outputStream.use { it.write(wordStyles(palette).encodeToByteArray()) }
        val footer = pkg.part("/word/footer1.xml", "$OPEN_XML.wordprocessingml.footer+xml")
        footer.xml(wordFooter)
        part.attach(footer, "footer", "rIdFooter")
        if (pages.any { p -> p.paragraphs.any { it.list != null } }) {
            val numbering = pkg.part("/word/numbering.xml", "$OPEN_XML.wordprocessingml.numbering+xml")
            numbering.xml(wordNumbering())
            part.attach(numbering, "numbering", "rIdNumbering")
        }
        val document = buildString {
            append("""<w:document xmlns:w="$WORD" xmlns:r="$REL"><w:body>""")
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
                val formats = page.paragraphs.associateBy { it.row }
                for ((rowIndex, row) in page.rows.withIndex()) {
                    if (row.size == 1) {
                        flushTable()
                        val format = formats[rowIndex + 1]
                        append(if (format == null) wordParagraph(row.single()) else styledParagraph(row.single(), format))
                    } else {
                        table += row
                    }
                }
                flushTable()
            }
            append("""<w:sectPr><w:footerReference w:type="default" r:id="rIdFooter"/><w:pgSz w:w="11906" w:h="16838"/>""")
            append("<w:pgMar w:top=\"1440\" w:right=\"1440\" w:bottom=\"1440\" w:left=\"1440\" w:header=\"720\" w:footer=\"720\" w:gutter=\"0\"/>")
            append("</w:sectPr></w:body></w:document>")
        }
        part.write(DocumentDocument.Factory.parse(document, options()))
    }

    private fun createWorkbook(pkg: OPCPackage, pages: List<OfficePage>) {
        val book = pkg.part("/xl/workbook.xml", workbookType)
        pkg.attachMain(book)
        val styles = pkg.part("/xl/styles.xml", "$OPEN_XML.spreadsheetml.styles+xml")
        styles.xml(excelStyles)
        book.attach(styles, "styles", "rIdStyles")
        val sheets = buildString {
            for ((index, page) in pages.withIndex()) {
                val number = index + 1
                val sheet = pkg.part("/xl/worksheets/sheet$number.xml", "$OPEN_XML.spreadsheetml.worksheet+xml")
                book.attach(sheet, "worksheet", "rId$number")
                append("<sheet name=\"${xmlText(page.title)}\" sheetId=\"$number\" r:id=\"rId$number\"/>")
                val types = page.cellTypes.associate { (it.row to it.column) to it.type }
                val cellStyles = page.cellStyles.associate { (it.row to it.column) to it.style }
                val grid = buildString {
                    for ((rowIndex, row) in page.rows.withIndex()) {
                        val rowNumber = rowIndex + 1
                        append("<row r=\"$rowNumber\">")
                        for ((column, value) in row.withIndex()) {
                            val cell = "${'A' + column}$rowNumber"
                            val position = rowNumber to (column + 1)
                            append(spreadsheetCell(cell, value, types[position], cellStyles[position]))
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
        val picture = tree.children(PML, "pic").singleOrNull { it.presentationShapeName("nvPicPr") == "Noema picture" }?.let {
            val alt = it.child(PML, "nvPicPr").child(PML, "cNvPr").getAttribute("descr")
            val id = it.child(PML, "blipFill").child(DRAW, "blip").getAttributeNS(REL, "embed")
            val image = slide.related(id, "image", "image/png").read { stream -> stream.readBytes() }
            require(image.size <= 1_048_576)
            OfficePng.read(image)
            SlideImage(java.util.Base64.getEncoder().encodeToString(image), alt)
        }
        val notes = slide.getRelationshipsByType("$REL/notesSlide").singleOrNull()?.let {
            val notePart = slide.related(it.id, "notesSlide", "$OPEN_XML.presentationml.notesSlide+xml")
            notePart.rootXml().descendants(PML, "sp").filter { shape ->
                shape.descendants(PML, "ph").any { ph -> ph.getAttribute("type") == "body" }
            }.flatMap { shape -> shape.descendants(DRAW, "p") }.joinToString("\n") { para -> para.drawingText() }
        }
        OfficePage(title.drawingText(), rows, SlideLayout.entries.firstOrNull { layout == it.wireName },
            subtitle?.drawingText(), image = picture, notes = notes)
    }

    private fun PackagePart.rootXml(): Element = read { XmlObject.Factory.parse(it, options().setDocumentType(XmlObject.type)).element() }

    private fun wordListIds(part: PackagePart): Map<String, WordList?> {
        val relation = part.getRelationshipsByType("$REL/numbering").singleOrNull() ?: return emptyMap()
        val numbering = part.related(relation.id, "numbering", "$OPEN_XML.wordprocessingml.numbering+xml").rootXml()
        val definitions = numbering.children(WORD, "abstractNum").associate { abstract ->
            val level = abstract.children(WORD, "lvl").firstOrNull { it.getAttributeNS(WORD, "ilvl") == "0" }
            val style = when (level?.children(WORD, "numFmt")?.firstOrNull()?.getAttributeNS(WORD, "val")) {
                "bullet" -> WordList.Bullet
                "decimal" -> WordList.Number
                else -> null
            }
            abstract.getAttributeNS(WORD, "abstractNumId") to style
        }
        return numbering.children(WORD, "num").associate {
            it.getAttributeNS(WORD, "numId") to definitions[it.child(WORD, "abstractNumId").getAttributeNS(WORD, "val")]
        }
    }

    private fun documentPages(part: PackagePart): List<OfficePage> {
        val root = part.read { DocumentDocument.Factory.parse(it, options()) }.element()
        val listIds = wordListIds(part)
        val pages = mutableListOf<OfficePage>()
        var title: String? = null
        var subtitle: String? = null
        var rows = mutableListOf<List<String>>()
        var paragraphs = mutableListOf<WordParagraph>()
        for (element in root.child(WORD, "body").children()) {
            when (element.localName) {
                "p" -> {
                    val runs = element.descendants(WORD, "t")
                    val text = runs.joinToString("") { it.text() }
                    val style = element.descendants(WORD, "pStyle").firstOrNull()?.getAttributeNS(WORD, "val")
                    if (style == "Heading1" || title == null) {
                        title?.let { pages += OfficePage(it, rows, subtitle = subtitle, paragraphs = paragraphs) }
                        title = text
                        subtitle = null
                        rows = mutableListOf()
                        paragraphs = mutableListOf()
                    } else if (style == "Subtitle" && subtitle == null && rows.isEmpty()) {
                        subtitle = text
                    } else if (runs.isNotEmpty()) {
                        rows += listOf(text)
                        val num = element.descendants(WORD, "numId").firstOrNull()?.getAttributeNS(WORD, "val")
                        val styled = element.children(WORD, "r").map { run ->
                            fun enabled(name: String) = run.descendants(WORD, name).any { it.getAttributeNS(WORD, "val") !in setOf("false", "off", "0") }
                            WordTextRun(run.descendants(WORD, "t").joinToString("") { it.text() }, enabled("b"), enabled("i"))
                        }
                        val rich = styled.takeIf { it.size > 1 || it.any { r -> r.bold || r.italic } }.orEmpty()
                        val list = listIds[num]
                        if (rich.isNotEmpty() || list != null) paragraphs += WordParagraph(rows.size, rich, list)
                    }
                }
                "tbl" -> for (row in element.children(WORD, "tr")) {
                    rows += row.children(WORD, "tc").map { cell -> cell.descendants(WORD, "t").joinToString("") { it.text() } }
                }
            }
        }
        title?.let { pages += OfficePage(it, rows, subtitle = subtitle, paragraphs = paragraphs) }
        require(pages.size in 1..MAX_PAGES)
        return pages
    }

    private fun workbookSheets(part: PackagePart): List<Pair<String, PackagePart>> =
        part.read { WorkbookDocument.Factory.parse(it, options()) }.element().child(SHEET, "sheets").children(SHEET, "sheet").map {
            it.getAttribute("name") to part.related(it.getAttributeNS(REL, "id"), "worksheet", "$OPEN_XML.spreadsheetml.worksheet+xml")
        }.also { require(it.size in 1..MAX_PAGES) }

    private fun workbookPages(part: PackagePart): List<OfficePage> {
        val date1904 = part.rootXml().children(SHEET, "workbookPr").firstOrNull()?.getAttribute("date1904") in setOf("true", "1")
        val dateStyles = part.getRelationshipsByType("$REL/styles").singleOrNull()?.let {
            val styles = part.related(it.id, "styles", "$OPEN_XML.spreadsheetml.styles+xml").rootXml()
            val formats = styles.descendants(SHEET, "numFmt").filter { fmt ->
                val code = fmt.getAttribute("formatCode").replace(formatLiterals, "")
                code.contains('y', true) || code.contains('d', true)
            }.map { fmt -> fmt.getAttribute("numFmtId").toInt() }.toSet()
            styles.children(SHEET, "cellXfs").firstOrNull()?.children(SHEET, "xf").orEmpty().mapIndexedNotNull { index, xf ->
                val id = xf.getAttribute("numFmtId").toIntOrNull() ?: 0
                index.takeIf { id in formats || id in 14..17 || id == 22 || id in 27..36 || id in 50..58 }
            }.toSet()
        }.orEmpty()
        val strings = part.getRelationshipsByType("$REL/sharedStrings").toList().let { relations ->
            require(relations.size <= 1)
            relations.firstOrNull()?.let { relation ->
                part.related(relation.id, "sharedStrings", "$OPEN_XML.spreadsheetml.sharedStrings+xml").read {
                    XmlObject.Factory.parse(it, options()).element().children(SHEET, "si").map { item -> item.cellText() }
                }
            }.orEmpty()
        }
        return workbookSheets(part).map { (name, sheet) ->
            val root = sheet.read { WorksheetDocument.Factory.parse(it, options()) }.element()
            val rows = root.child(SHEET, "sheetData").children(SHEET, "row").map { row ->
                row.children(SHEET, "c").map { cell ->
                    val scalar = cell.children(SHEET, "v").singleOrNull()?.text().orEmpty()
                    val formula = cell.children(SHEET, "f").singleOrNull()?.text()
                    if (!formula.isNullOrEmpty()) "=$formula" else when (cell.getAttribute("t")) {
                        "inlineStr" -> cell.children(SHEET, "is").singleOrNull()?.cellText().orEmpty()
                        "s" -> requireNotNull(scalar.toIntOrNull()?.let(strings::getOrNull)) { "Invalid shared string index" }
                        "", "n" -> if (cell.getAttribute("s").toIntOrNull() in dateStyles) displayExcelDate(scalar, date1904) else scalar
                        "str", "d", "e" -> scalar
                        "b" -> when (scalar) { "0" -> "FALSE"; "1" -> "TRUE"; else -> error("Invalid boolean cell") }
                        else -> throw IllegalArgumentException("Unknown spreadsheet cell type")
                    }
                }
            }
            OfficePage(name, rows)
        }
    }

    private fun Element.cellText(): String = children().joinToString("") {
        when (it.localName) {
            "t" -> it.text()
            "r" -> it.children(SHEET, "t").joinToString("") { run -> run.text() }
            else -> ""
        }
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
                if (relationship.targetMode == TargetMode.EXTERNAL) {
                    require(passiveHyperlink(relationship.relationshipType, relationship.targetURI.toString()))
                    continue
                }
                require(part.getRelatedPart(relationship) != null) {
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

    private fun PackagePart.xml(content: String) = outputStream.use { it.write(content.encodeToByteArray()) }

    private fun options() = XmlOptions().setDisallowDocTypeDeclaration(true).setLoadDTDGrammar(false).setLoadExternalDTD(false)

    private fun validate(args: OfficeArguments) {
        require(args.name.isNotBlank() && args.name.length <= 96 && args.name.none { it == '/' || it == '\\' || it.isISOControl() })
        require(args.pages.size in 1..MAX_PAGES)
        for (page in args.pages) {
            checkPageContent(args.format, page)
            require(page.title.isNotBlank() && page.title.length <= 96)
            require(page.layout == null || args.format == OfficeFormat.Pptx)
            require(page.cellTypes.size <= 2048 && (page.cellTypes.isEmpty() || args.format == OfficeFormat.Xlsx))
            require(page.cellTypes.distinctBy { it.row to it.column }.size == page.cellTypes.size)
            require(page.cellTypes.all { c -> c.row in 1..page.rows.size && c.column in 1..page.rows[c.row - 1].size })
            require(page.cellStyles.size <= 2048 && (page.cellStyles.isEmpty() || args.format == OfficeFormat.Xlsx))
            require(page.cellStyles.distinctBy { it.row to it.column }.size == page.cellStyles.size)
            require(page.cellStyles.all { c -> c.row in 1..page.rows.size && c.column in 1..page.rows[c.row - 1].size })
            require(page.subtitle == null || (args.format != OfficeFormat.Xlsx && page.subtitle.length <= 160))
            if (args.format == OfficeFormat.Xlsx) require(page.title.length <= 31 && page.title.none { it in "[]:*?/\\" } &&
                !page.title.startsWith('\'') && !page.title.endsWith('\''))
            require(page.rows.size in 1..(if (args.format == OfficeFormat.Pptx) 18 else 128))
            require(page.rows.all { it.size in 1..16 && it.all { value -> value.length <= 512 } })
        }
        require(args.pages.sumOf { it.image?.pngBase64?.length?.toLong() ?: 0L } <= 6L * 1024 * 1024)
        if (args.format == OfficeFormat.Xlsx) require(args.pages.map { it.title.lowercase(java.util.Locale.ROOT) }.distinct().size == args.pages.size)
        require(args.pages.sumOf { page ->
            page.title.length + (page.subtitle?.length ?: 0) + page.rows.sumOf { row -> row.sumOf(String::length) }
        } <= 256 * 1024)
    }

    private const val MAX_PAGES = 24
    private val formatLiterals = Regex(""""[^"]*"|\\.|\[[^\]]*\]""")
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
    val first = runs.firstOrNull() ?: run {
        val doc = ownerDocument
        val paragraph = if (namespace == WORD) this else descendants(DRAW, "p").firstOrNull()
            ?: doc.createElementNS(DRAW, "a:p").also { child(PML, "txBody").appendChild(it) }
        val prefix = if (namespace == WORD) "w" else "a"
        val textRun = doc.createElementNS(namespace, "$prefix:r")
        paragraph.insertBefore(textRun, paragraph.children(namespace, "endParaRPr").firstOrNull())
        doc.createElementNS(namespace, "$prefix:t").also { textRun.appendChild(it) }
    }
    first.replaceText(value)
    if (namespace == WORD) first.setAttributeNS("http://www.w3.org/XML/1998/namespace", "xml:space", "preserve")
    runs.drop(1).forEach { it.replaceText("") }
}

private fun replacePassage(paragraphs: List<Element>, namespace: String, old: String, replacement: String) {
    var match: List<Element>? = null
    var start = 0
    for (runs in paragraphs.asSequence().flatMap { it.passages(namespace) }) {
        val text = runs.joinToString("") { it.text() }
        val index = text.indexOf(old)
        if (index < 0) continue
        require(match == null && text.indexOf(old, index + 1) < 0) { "Passage matches more than once in this section" }
        match = runs
        start = index
    }
    var cursor = 0
    val end = start + old.length
    for (run in requireNotNull(match) { "Passage not found in section" }) {
        val original = run.text()
        val next = cursor + original.length
        if (original.isNotEmpty() && next > start && cursor < end) {
            val prefix = original.take((start - cursor).coerceAtLeast(0))
            val suffix = original.drop((end - cursor).coerceIn(0, original.length))
            val value = prefix + (if (cursor <= start) replacement else "") + suffix
            run.replaceText(value)
            if (namespace == WORD && value.isNotEmpty() && (value.first().isWhitespace() || value.last().isWhitespace())) {
                run.setAttributeNS("http://www.w3.org/XML/1998/namespace", "xml:space", "preserve")
            }
        }
        cursor = next
    }
}

/** Tabs, breaks, fields and inline objects interrupt the visible passage between adjacent runs. */
private fun Element.passages(namespace: String): Sequence<List<Element>> = sequence {
    val spans = mutableListOf<Element>()
    val nodes = getElementsByTagNameNS(namespace, "*")
    for (index in 0 until nodes.length) {
        val node = nodes.item(index) as Element
        when (node.localName) {
            "t" -> spans += node
            "br", "tab", "cr", "fld", "fldChar", "instrText", "drawing", "object", "sym" -> {
                if (spans.isNotEmpty()) yield(spans.toList())
                spans.clear()
            }
        }
    }
    if (spans.isNotEmpty()) yield(spans)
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
