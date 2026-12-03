package dev.noema.office

import kotlinx.serialization.json.Json
import org.apache.xmlbeans.XmlError
import org.apache.xmlbeans.XmlObject
import org.apache.xmlbeans.XmlOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openxmlformats.schemas.drawingml.x2006.main.ThemeDocument
import org.openxmlformats.schemas.presentationml.x2006.main.SldDocument
import org.openxmlformats.schemas.wordprocessingml.x2006.main.DocumentDocument
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class OfficeEngineTest {
    @Test fun editBodyMatchesOnlyOnceWithinAWordSectionAndPreservesRunStyles() {
        val page = OfficePage("First", listOf(listOf("one TWO three"), listOf("Do not modify")),
            paragraphs = listOf(WordParagraph(1, listOf(WordTextRun("one T", bold = true), WordTextRun("WO three", italic = true)))))
        val other = page.copy(title = "Second")
        val source = OfficeEngine.generate(OfficeArguments(OfficeFormat.Docx, "report", listOf(page, other)))
        val edited = OfficeEngine.edit(OfficeFormat.Docx, source, "two", section = 2, oldText = "TWO")
        val result = OfficeEngine.verify(OfficeFormat.Docx, edited)
        assertEquals(page, result.pages[0])
        assertEquals(listOf(listOf("one two three"), listOf("Do not modify")), result.pages[1].rows)
        assertEquals(listOf(WordTextRun("one two", bold = true), WordTextRun(" three", italic = true)),
            result.pages[1].paragraphs.single().runs)
        assertNativeSchema(DocumentDocument.Factory.parse(entry(edited, "word/document.xml")))
        assertThrows(IllegalArgumentException::class.java) { OfficeEngine.edit(OfficeFormat.Docx, source, "new", oldText = "Second") }
        assertThrows(IllegalArgumentException::class.java) { OfficeEngine.edit(OfficeFormat.Docx, source, "new", oldText = "o") }
    }

    @Test fun editSlideBodyAcrossRunsPreservesOtherSlidesShapesAndNotes() {
        val page = OfficePage("Title", listOf(listOf("prefix old suffix")), layout = SlideLayout.Cards, notes = "old")
        val source = OfficeEngine.generate(OfficeArguments(OfficeFormat.Pptx, "deck", listOf(page, page)))
        val split = rewrite(source, "ppt/slides/slide2.xml") {
            it.replace("<a:t>prefix old suffix</a:t>", """<a:t>prefix o</a:t></a:r><a:r><a:rPr i="1"/><a:t>ld suffix</a:t>""")
        }
        val edited = OfficeEngine.edit(OfficeFormat.Pptx, split, "new", section = 2, oldText = "old")
        assertEquals(listOf(page, page.copy(rows = listOf(listOf("prefix new suffix")))), OfficeEngine.verify(OfficeFormat.Pptx, edited).pages)
        val changed = entry(edited, "ppt/slides/slide2.xml")
        assertTrue(changed.contains("""i="1"""") && changed.contains("<a:t> suffix</a:t>"))
        assertNativeSchema(SldDocument.Factory.parse(changed))
        assertThrows(IllegalArgumentException::class.java) { OfficeEngine.edit(OfficeFormat.Pptx, source, "x", oldText = "Title") }
        assertThrows(IllegalArgumentException::class.java) { OfficeEngine.edit(OfficeFormat.Pptx, source, "x", oldText = "fix") }
    }

    @Test fun embedPictureAndSpeakerNotesSurviveNativeEditAndReopen() {
        val image = SlideImage("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGPgEpEDAABoAD1UCKP3AAAAAElFTkSuQmCC", "点 & 图")
        val page = OfficePage("演讲", listOf(listOf("背景")), image = image, notes = "第一页\n\n复查 <数据>")
        val args = OfficeArguments(OfficeFormat.Pptx, "deck", listOf(page))
        val file = OfficeEngine.generate(args)
        assertNativeSchema(SldDocument.Factory.parse(entry(file, "ppt/slides/slide1.xml")))
        assertNativeSchema(org.openxmlformats.schemas.presentationml.x2006.main.PresentationDocument.Factory.parse(entry(file, "ppt/presentation.xml")))
        assertNativeSchema(org.openxmlformats.schemas.presentationml.x2006.main.NotesDocument.Factory.parse(entry(file, "ppt/notesSlides/notesSlide1.xml")))
        assertNativeSchema(org.openxmlformats.schemas.presentationml.x2006.main.NotesMasterDocument.Factory.parse(entry(file, "ppt/notesMasters/notesMaster1.xml")))
        val edited = OfficeEngine.edit(args.format, file, "改后")
        assertEquals(page.copy(title = "改后"), OfficeEngine.verify(args.format, edited).pages.single())
        val corrupt = image.copy(pngBase64 = image.pngBase64.replace("GPg", "HPg"))
        for (bad in listOf(page.copy(image = corrupt), page.copy(image = image.copy(pngBase64 = "https://example.org/img")),
            page.copy(image = null, layout = SlideLayout.Picture), page.copy(layout = SlideLayout.Table),
            page.copy(notes = "x".repeat(4097)))) {
            assertThrows(IllegalArgumentException::class.java) { OfficeEngine.generate(args.copy(pages = listOf(bad))) }
        }
        assertThrows(IllegalArgumentException::class.java) { OfficeEngine.generate(args.copy(format = OfficeFormat.Docx)) }
    }

    @Test fun richRunsListsAndPageFieldsSurviveWordEdit() {
        val page = OfficePage("概览", listOf(listOf("优先项"), listOf("下一步")), paragraphs = listOf(
            WordParagraph(1, listOf(WordTextRun("优先", bold = true), WordTextRun("项", italic = true)), WordList.Bullet),
            WordParagraph(2, list = WordList.Number)))
        val args = OfficeArguments(OfficeFormat.Docx, "memo", listOf(page))
        val file = OfficeEngine.generate(args)
        val result = OfficeEngine.edit(args.format, file, "审核")
        assertEquals(page.copy(title = "审核"), OfficeEngine.verify(args.format, result).pages.single())
        val document = entry(result, "word/document.xml")
        assertNativeSchema(DocumentDocument.Factory.parse(document))
        assertTrue(document.contains("footerReference"))
        val footer = entry(result, "word/footer1.xml")
        assertNativeSchema(org.openxmlformats.schemas.wordprocessingml.x2006.main.FtrDocument.Factory.parse(footer))
        assertTrue(footer.contains("w:instr=\"PAGE\""))
        assertNativeSchema(org.openxmlformats.schemas.wordprocessingml.x2006.main.NumberingDocument.Factory.parse(entry(result, "word/numbering.xml")))
        for (bad in listOf(page.copy(rows = listOf(listOf("不匹配"), listOf("下一步"))),
            page.copy(paragraphs = page.paragraphs + WordParagraph(1, list = WordList.Bullet)))) {
            assertThrows(IllegalArgumentException::class.java) { OfficeEngine.generate(args.copy(pages = listOf(bad))) }
        }
    }

    @Test fun spreadsheetDateAndDisplayStylesSurviveReopen() {
        val page = OfficePage("Formats", listOf(listOf("2024-02-29", "0.25", "Column", "1.25")),
            cellTypes = listOf(ExcelCellType(1, 1, ExcelValueType.Date), ExcelCellType(1, 2, ExcelValueType.Number), ExcelCellType(1, 4, ExcelValueType.Number)),
            cellStyles = listOf(ExcelCellStyle(1, 1, ExcelStyle.Header), ExcelCellStyle(1, 2, ExcelStyle.Percent),
                ExcelCellStyle(1, 3, ExcelStyle.Header), ExcelCellStyle(1, 4, ExcelStyle.Decimal)))
        val args = OfficeArguments(OfficeFormat.Xlsx, "styled", listOf(page))
        val file = OfficeEngine.generate(args)
        val edited = OfficeEngine.edit(args.format, file, "Updated", cellRef = "C1")
        assertEquals(listOf("2024-02-29", "0.25", "Updated", "1.25"), OfficeEngine.verify(args.format, edited).pages.single().rows.single())
        val styles = entry(edited, "xl/styles.xml")
        assertNativeSchema(org.openxmlformats.schemas.spreadsheetml.x2006.main.StyleSheetDocument.Factory.parse(styles))
        assertTrue(styles.contains("yyyy-mm-dd"))
        val sheet = entry(edited, "xl/worksheets/sheet1.xml")
        for (style in listOf("2", "3", "4", "5")) assertTrue(sheet.contains("s=\"$style\""))
        assertThrows(IllegalArgumentException::class.java) {
            OfficeEngine.generate(args.copy(pages = listOf(page.copy(cellStyles = listOf(ExcelCellStyle(1, 3, ExcelStyle.Percent))))))
        }
    }
    @Test fun allPresentationLayoutsAndThemesRemainNativeAndEditable() {
        val palettes = mapOf(
            "editorial_blue" to "2454A3", "midnight_indigo" to "5342A1",
            "warm_terracotta" to "9E432E", "forest_slate" to "276550",
        )
        val layouts = mapOf(
            "cover" to "decor-cover-bar", "cards" to "decor-card-accent-0",
            "timeline" to "decor-milestone-0", "split" to "decor-kpi-panel", "table" to "<a:tbl>",
        )
        for ((theme, accent) in palettes) {
            for ((layout, nativeFeature) in layouts) {
                val args = Json.decodeFromString<OfficeArguments>("""{
                    "format":"Pptx", "name":"版式验证", "theme":"$theme", "pages":[{
                        "title":"可编辑中文 & <标题>", "layout":"$layout", "subtitle":"中文副标题",
                        "rows":[["阶段", "指标", "备注"], ["2024", "36%"], ["2025", "", "  首行\n第二行\t  "], ["2026"]]
                    }]
                }""")
                val bytes = OfficeEngine.generate(args)
                assertEquals("$theme/$layout", args.pages, OfficeEngine.verify(args.format, bytes).pages)
                val slide = entry(bytes, "ppt/slides/slide1.xml")
                assertNativeSchema(SldDocument.Factory.parse(slide))
                assertTrue("$theme/$layout", slide.contains(nativeFeature))
                assertTrue(slide.contains("decor-top-accent") && slide.contains("decor-page-number"))
                assertTrue(slide.contains("type=\"slidenum\""))
                assertTrue(slide.contains("typeface=\"Microsoft YaHei\""))
                val themeXml = entry(bytes, "ppt/theme/theme1.xml")
                assertNativeSchema(ThemeDocument.Factory.parse(themeXml))
                val master = entry(bytes, "ppt/slideMasters/slideMaster1.xml")
                assertTrue(master.contains("<p:sldLayoutIdLst>") && master.contains("<p:txStyles>"))
                assertTrue(master.contains("typeface=\"Microsoft YaHei\""))
                assertTrue(themeXml.contains("<a:accent1><a:srgbClr val=\"$accent\""))
                assertFalse(themeXml.contains("<a:ea typeface=\"\""))
                if (layout == "cards" || layout == "cover") assertTrue(slide.contains("prst=\"roundRect\""))
                if (layout == "table") {
                    assertTrue(slide.contains("hMerge=\"1\"") && slide.contains("gridSpan=\"2\""))
                    for (side in listOf("lnL", "lnR", "lnT", "lnB")) assertTrue(slide.contains("<a:$side "))
                    assertTrue(slide.contains("<a:tblPr firstRow=\"1\" bandRow=\"1\""))
                }

                val edited = OfficeEngine.edit(args.format, bytes, "复核后的演示文稿")
                val reopened = OfficeEngine.verify(args.format, edited)
                assertEquals(listOf(args.pages.single().copy(title = "复核后的演示文稿")), reopened.pages)
                assertTrue(entry(edited, "ppt/slides/slide1.xml").contains(nativeFeature))
                assertEquals(themeXml, entry(edited, "ppt/theme/theme1.xml"))
            }
        }
    }

    @Test fun legacyPagesInferCoverTimelineCardsAndTableInOrder() {
        val args = Json.decodeFromString<OfficeArguments>("""{
            "format":"Pptx", "name":"legacy", "pages":[
                {"title":"封面", "rows":[["汇报部门", "工程组"]]},
                {"title":"发布历程", "rows":[["2024", "立项"], ["阶段二", "完成"]]},
                {"title":"项目进展", "rows":[["交付", "完成"], ["验证", "完成"]]},
                {"title":"经营数据", "rows":[["部门", "收入", "利润"], ["销售", "25", "5"]]}
            ]
        }""")
        val result = OfficeEngine.generate(args)
        assertEquals(args.pages, OfficeEngine.verify(args.format, result).pages)
        listOf("decor-cover-bar", "decor-milestone-0", "decor-card-accent-0", "<a:tbl>")
            .forEachIndexed { index, feature -> assertTrue(entry(result, "ppt/slides/slide${index + 1}.xml").contains(feature)) }
    }

    @Test fun wordUsesNativeHeadingAndTableStylesAfterReopenAndEdit() {
        val args = Json.decodeFromString<OfficeArguments>("""{
            "format":"Docx", "name":"word", "theme":"warm_terracotta", "pages":[{
                "title":"中文主题", "subtitle":"中文副标题", "rows":[["概览"], ["部门", "收入", "利润"], ["销售", "25"], ["结束"]]
            }]
        }""")
        val bytes = OfficeEngine.generate(args)
        assertEquals(args.pages, OfficeEngine.verify(args.format, bytes).pages)
        val edited = OfficeEngine.edit(args.format, bytes, "编辑标题")
        assertEquals(listOf(args.pages.single().copy(title = "编辑标题")), OfficeEngine.verify(args.format, edited).pages)
        val styles = entry(bytes, "word/styles.xml")
        assertTrue(styles.contains("<w:docDefaults>") && styles.contains("w:eastAsia=\"Microsoft YaHei\""))
        assertEquals(styles, entry(edited, "word/styles.xml"))
        for (revision in listOf(bytes, edited)) {
            val word = entry(revision, "word/document.xml")
            assertNativeSchema(DocumentDocument.Factory.parse(word))
            assertTrue(word.contains("<w:pBdr>") && word.contains("w:color=\"9E432E\""))
            assertTrue(word.contains("<w:tblBorders>") && word.contains("<w:tcMar>"))
            assertTrue(word.contains("<w:tblHeader") && word.contains("w:fill=\"9E432E\""))
            assertTrue(word.contains("<w:gridSpan w:val=\"2\""))
            assertTrue(word.contains("w:eastAsia=\"Microsoft YaHei\""))
            assertEquals(1, Regex("<w:tbl>").findAll(word).count())
        }
    }

    @Test fun nativeContentSurvivesWriteReopenEditAndSaveAsInEveryFormat() {
        for (format in OfficeFormat.entries) {
            val source = OfficeArguments(format, "sample", listOf(OfficePage("Report", listOf(listOf("One & two", "42")))))
            val first = OfficeEngine.generate(source)
            val before = OfficeEngine.verify(format, first)
            assertEquals(source.pages, before.pages)

            val edited = OfficeEngine.edit(format, first, "已编辑 <示例>")
            val after = OfficeEngine.verify(format, edited)
            assertNotEquals(first.contentHashCode(), edited.contentHashCode())
            if (format == OfficeFormat.Xlsx) assertEquals("已编辑 <示例>", after.pages.first().rows.first().first())
            else assertEquals("已编辑 <示例>", after.pages.first().title)
            assertEquals("42", after.pages.first().rows.first()[1])
            assertEquals(source.pages, OfficeEngine.verify(format, first).pages)
        }
    }

    @Test fun largeWordTablesStillFitTheOfficeArchiveLimit() {
        val pages = List(8) { page ->
            OfficePage("报表 ${page + 1}", List(90) { row -> List(12) { column -> "字段$column-$row" } })
        }
        val args = OfficeArguments(OfficeFormat.Docx, "tables", pages, OfficeTheme.ForestSlate)
        val bytes = OfficeEngine.generate(args)
        assertEquals(pages, OfficeEngine.verify(args.format, bytes).pages)
    }

    @Test fun aLegacySlideWithoutLayoutOrSubtitleStillReadsAndEdits() {
        val source = OfficeArguments(OfficeFormat.Pptx, "legacy", listOf(OfficePage("旧标题", listOf(listOf("原内容", "42")))))
        val bytes = OfficeEngine.generate(source)
        val oldSlide = """<p:sld xmlns:p="$PML" xmlns:a="$DRAW"><p:cSld><p:spTree>$groupShape
            ${legacyTextShape(2, "Title", "旧标题")}
            ${legacyTextShape(3, "row-0-col-0", "原内容")}
            ${legacyTextShape(4, "row-0-col-1", "42")}
            </p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sld>"""
        val original = rewrite(bytes, "ppt/slides/slide1.xml") { oldSlide }
        assertEquals(source.pages, OfficeEngine.verify(source.format, original).pages)
        val edited = OfficeEngine.edit(source.format, original, "新标题")
        assertEquals(listOf(source.pages.single().copy(title = "新标题")), OfficeEngine.verify(source.format, edited).pages)
    }

    @Test fun anExternalRelationshipAndDocumentTypeAreRejectedBeforeOpen() {
        val args = OfficeArguments(OfficeFormat.Docx, "sample", listOf(OfficePage("Title", listOf(listOf("Text")))))
        val bytes = OfficeEngine.generate(args)
        val external = rewrite(bytes, "_rels/.rels") { original -> original.replace("</Relationships>",
            "<Relationship Id=\"bad\" Type=\"urn:test\" Target=\"https://example.org/data\" TargetMode=\"External\"/></Relationships>") }
        val dtd = rewrite(bytes, "word/document.xml") { original ->
            original.replace("?>", "?><!DOCTYPE w:document [<!ENTITY x SYSTEM 'file:///etc/passwd'>]>")
        }
        assertThrows(IllegalArgumentException::class.java) { OfficeEngine.verify(OfficeFormat.Docx, external) }
        assertThrows(IllegalArgumentException::class.java) { OfficeEngine.verify(OfficeFormat.Docx, dtd) }
    }

    @Test fun typedCellsRetainDatesNumbersFormulasAndUntargetedStylesAfterEdit() {
        val page = OfficePage("Data", listOf(listOf("2026-12-01", "2.5", "=SUM(B1:B1)")),
            cellTypes = listOf(ExcelCellType(1, 1, ExcelValueType.Date), ExcelCellType(1, 2, ExcelValueType.Number),
                ExcelCellType(1, 3, ExcelValueType.Formula)))
        val file = OfficeEngine.generate(OfficeArguments(OfficeFormat.Xlsx, "typed", listOf(page)))
        val edited = OfficeEngine.edit(OfficeFormat.Xlsx, file, "label", cellRef = "A1")
        assertEquals(listOf("label", "2.5", "=SUM(B1:B1)"), OfficeEngine.verify(OfficeFormat.Xlsx, edited).pages.single().rows.single())
        assertTrue(entry(edited, "xl/worksheets/sheet1.xml").contains("<f>SUM(B1:B1)</f>"))
        assertThrows(IllegalArgumentException::class.java) {
            spreadsheetCell("A1", "=SUM(WEBSERVICE(\"https://example.invalid\"))", ExcelValueType.Formula)
        }
        assertThrows(IllegalArgumentException::class.java) { spreadsheetCell("A1", "not a date", ExcelValueType.Date) }
    }

    @Test fun editingAFormulaRemovesTheCalculationChainPartAndItsReferences() {
        val original = OfficeEngine.generate(OfficeArguments(OfficeFormat.Xlsx, "formula", listOf(OfficePage("Data",
            listOf(listOf("=SUM(B1:B1)", "2")), cellTypes = listOf(ExcelCellType(1, 1, ExcelValueType.Formula))))))
        val out = ByteArrayOutputStream()
        val pkg = org.apache.poi.openxml4j.opc.OPCPackage.open(original.inputStream())
        try {
            val workbook = pkg.getPart(pkg.getRelationshipsByType("$REL/officeDocument").single())
            val name = org.apache.poi.openxml4j.opc.PackagingURIHelper.createPartName("/xl/calcChain.xml")
            val chain = pkg.createPart(name, "application/vnd.openxmlformats-officedocument.spreadsheetml.calcChain+xml")
            chain.outputStream.use { it.write("""<calcChain xmlns="$SHEET"><c r="A1" i="1"/></calcChain>""".encodeToByteArray()) }
            workbook.addRelationship(name, org.apache.poi.openxml4j.opc.TargetMode.INTERNAL, "$REL/calcChain")
            pkg.save(out)
        } finally { pkg.revert() }
        val edited = OfficeEngine.edit(OfficeFormat.Xlsx, out.toByteArray(), "replacement", cellRef = "a1")
        assertFalse(entry(edited, "[Content_Types].xml").contains("calcChain"))
        assertFalse(entry(edited, "xl/_rels/workbook.xml.rels").contains("calcChain"))
        assertEquals("replacement", OfficeEngine.verify(OfficeFormat.Xlsx, edited).pages.single().rows.first().first())
    }

    @Test fun editsLowercaseCellReferencesAndEmptyTitleParagraphs() {
        val content = listOf(OfficePage("Title", listOf(listOf("first"))))
        val book = OfficeEngine.generate(OfficeArguments(OfficeFormat.Xlsx, "workbook", content))
        val edited = OfficeEngine.edit(OfficeFormat.Xlsx, book, "changed", cellRef = "a1")
        assertEquals("changed", OfficeEngine.verify(OfficeFormat.Xlsx, edited).pages.single().rows.first().first())
        assertThrows(IllegalArgumentException::class.java) { OfficeEngine.edit(OfficeFormat.Xlsx, book, "none", cellRef = "z9") }
        val doc = OfficeEngine.generate(OfficeArguments(OfficeFormat.Docx, "paragraph", content))
        val emptyTitle = rewrite(doc, "word/document.xml") { xml -> xml.replace(Regex("<w:t(?: [^>]*)?>Title</w:t>"), "") }
        assertFalse(entry(emptyTitle, "word/document.xml").contains(">Title<"))
        val replaced = OfficeEngine.edit(OfficeFormat.Docx, emptyTitle, "Inserted")
        assertEquals("Inserted", OfficeEngine.verify(OfficeFormat.Docx, replaced).pages.single().title)
    }

    @Test fun passiveLinksArePreservedAndActiveTargetsAreRejected() {
        val args = OfficeArguments(OfficeFormat.Docx, "sample", listOf(OfficePage("Title", listOf(listOf("Body")))))
        fun docLink(target: String) = rewrite(OfficeEngine.generate(args), "word/_rels/document.xml.rels") {
            it.replace("</Relationships>", """<Relationship Id="link1" Type="$REL/hyperlink" Target="$target" TargetMode="External"/></Relationships>""")
        }
        assertEquals(args.pages, OfficeEngine.verify(args.format, docLink("https://example.org/doc")).pages)
        listOf("file:///priv", "javascript:alert(1)", "https://user@example.org/").forEach {
            assertThrows(IllegalArgumentException::class.java) { OfficeEngine.verify(args.format, docLink(it)) }
        }
    }

    @Test fun readsIndependentOpenpyxlAndSharedStringWorkbooks() {
        for ((file, label, number) in listOf(Triple("shared-strings", "standard text", "4.25"), Triple("openpyxl", "openpyxl", "7"))) {
            val bytes = requireNotNull(javaClass.getResourceAsStream("/workbooks/$file.xlsx")).use { it.readBytes() }
            val rows = OfficeEngine.verify(OfficeFormat.Xlsx, bytes).pages.single().rows
            assertEquals(listOf(label, number, "=SUM(B1:B1)"), rows.first().take(3))
            assertTrue(rows.first()[3].isNotBlank())
            if (file == "shared-strings") assertEquals("passive link", rows[1][0])
        }
    }

    private fun rewrite(input: ByteArray, path: String, update: (String) -> String): ByteArray {
        val output = ByteArrayOutputStream()
        ZipInputStream(input.inputStream()).use { original ->
            ZipOutputStream(output).use { edited ->
                while (true) {
                    val entry = original.nextEntry ?: break
                    val bytes = original.readBytes()
                    edited.putNextEntry(ZipEntry(entry.name))
                    edited.write(if (entry.name == path) update(bytes.decodeToString()).encodeToByteArray() else bytes)
                    edited.closeEntry()
                }
            }
        }
        return output.toByteArray()
    }

    private fun entry(input: ByteArray, path: String): String {
        ZipInputStream(input.inputStream()).use { archive ->
            while (true) {
                val entry = archive.nextEntry ?: error("Missing $path")
                if (entry.name == path) return archive.readBytes().decodeToString()
            }
        }
    }

    private fun assertNativeSchema(xml: XmlObject) {
        val errors = mutableListOf<XmlError>()
        val valid = xml.validate(XmlOptions().setErrorListener(errors))
        assertTrue(errors.joinToString("\n"), valid)
    }

    private fun legacyTextShape(id: Int, name: String, text: String) = """<p:sp><p:nvSpPr>
        <p:cNvPr id="$id" name="$name"/><p:cNvSpPr txBox="1"/><p:nvPr/></p:nvSpPr><p:spPr/>
        <p:txBody><a:bodyPr/><a:lstStyle/><a:p><a:r><a:rPr lang="zh-CN" sz="1200"/>
        <a:t>$text</a:t></a:r></a:p></p:txBody></p:sp>"""
}
