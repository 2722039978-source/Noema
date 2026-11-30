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
